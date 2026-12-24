package cn.firestation.acquisition;

import cn.firestation.station.ReadPlan;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.station.StationConfig.Bus;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * 每次重连建立新的 MQTT 客户端，只有全部上行主题收到 SUBACK 后才允许发布。
 * 线路槽由调度器在连接前注册一次，跨会话保留残留记录。旧回调必须经过双重代次检查。
 */
public final class MqttTransport {
    private static final Logger log = LoggerFactory.getLogger(MqttTransport.class);
    private final StationConfig config;
    private final StationMqtt service;
    private final AtomicReference<Session> active = new AtomicReference<>();
    private final Map<String, RequestSlot> byTopic = new java.util.LinkedHashMap<>();
    private final Map<String, SimulationChannel> simulationTopics = new HashMap<>();
    private final Map<String, Uplink> uplinks = new java.util.concurrent.ConcurrentHashMap<>();
    public record Uplink(long receivedAt, long messages, int bytes, String result) {}
    public Map<String,Uplink> uplinks() { return Map.copyOf(uplinks); }

    /** 被动核线只保留长度、时间和外层帧检查结果。没有请求上下文时不能判断测点归属。 */
    private static String envelope(byte[] frame) {
        if (frame.length < 5 || frame.length > 135) return "LENGTH";
        int function = Byte.toUnsignedInt(frame[1]);
        if (function != 3 && function != 4 && function != 131 && function != 132) return "FUNCTION";
        int count = Byte.toUnsignedInt(frame[2]) / 2;
        int slave = Byte.toUnsignedInt(frame[0]);
        if (slave < 1 || slave > 247) return "ADDRESS";
        if (function < 128 && count == 0) return "LENGTH";
        return FrameValidator.inspect(slave, function & 127, count, frame).name();
    }

    void bindSimulation(String topic, SimulationChannel receiver) {
        if (!config.simulation()) throw new IllegalStateException("正式站禁止模拟通道");
        simulationTopics.put(topic, receiver);
    }
    private long generation;
    private Session previous;
    private boolean closed;
    private boolean outage;
    private final LongAdder unknownTopics = new LongAdder();

    void bind(Bus bus, RequestSlot slot) {
        if (byTopic.putIfAbsent(bus.up(), slot) != null) throw new IllegalStateException("重复的线路接收器");
    }

    public MqttTransport(StationCatalog catalog) {
        this(catalog, new StationMqtt(catalog));
    }

    public MqttTransport(StationCatalog catalog, StationMqtt service) {
        config = catalog.config();
        this.service = service;
    }

    public Session current() {
        Session session = active.get();
        return session != null && session.client.isConnected() ? session : null;
    }

    /** 连接阻塞或 Broker 离线时，Web 查询和数据库读取照常工作。 */
    public synchronized void ensureConnected() {
        if (closed) return;
        service.start();
        var settings = service.connection();
        if (settings == null || current() != null) return;
        if (!config.simulation() && byTopic.isEmpty()) return;
        retire();
        try {
            String host = settings.enabled() ? settings.address() : "127.0.0.1";
            var client = new MqttClient("tcp://" + host + ":" + config.brokerPort(),
                    "firestation-" + config.id(), new MemoryPersistence());
            client.setTimeToWait(4000);
            previous = new Session(client, ++generation);
            client.setCallback(previous);
            var options = new MqttConnectOptions();
            options.setCleanSession(true);
            options.setConnectionTimeout(3);
            options.setKeepAliveInterval(10);
            String user = settings.enabled() ? settings.username() : System.getenv("FIRE_MQTT_USER");
            if (user != null && !user.isBlank()) {
                options.setUserName(user);
                String password = settings.enabled() ? settings.password() : System.getenv().getOrDefault("FIRE_MQTT_PASSWORD", "");
                options.setPassword(password.toCharArray());
            }
            options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
            client.connect(options);
            for (String topic : byTopic.keySet()) {
                // 本站仅接受 QoS 0。0x80 表示 Broker 拒绝。
                var token = client.subscribeWithResponse(topic, 0);
                if (token.getGrantedQos().length != 1 || token.getGrantedQos()[0] != 0) {
                    throw new IllegalStateException(topic + " SUBACK");
                }
                log.info("MQTT SUBACK topic={} qos=0", topic);
            }
            for (String topic : simulationTopics.keySet()) {
                int[] qos = client.subscribeWithResponse(topic, 0).getGrantedQos();
                if (qos.length != 1 || qos[0] != 0) throw new IllegalStateException("模拟操作订阅失败");
            }
            // connectionLost 可能在最后一个 SUBACK 与发布会话之间发生。
            // 先发布再复查连接，配合回调中的 CAS，断线不会重新激活旧会话。
            active.set(previous);
            if (current() != previous) throw new IllegalStateException("订阅期间断线");
            outage = false;
            log.info("MQTT 已确认订阅，线路数={}", byTopic.size());
        } catch (MqttException | RuntimeException error) {
            retire();
            if (!outage) log.warn("MQTT 离线或订阅失败，等待重连 {}", error.getClass().getSimpleName());
            outage = true;
        }
    }

    public synchronized StationMqtt.View configure(StationMqtt.Edit edit) {
        var saved = service.save(edit);
        retire();
        uplinks.clear();
        return saved;
    }

    private void retire() {
        active.set(null);
        if (previous == null) return;
        byTopic.values().forEach(slot -> slot.disconnect(previous.generation));
        try {
            previous.client.disconnectForcibly(500, 1000);
        } catch (MqttException ignored) {
            // 连接可能在回调中已经关闭，仍需释放客户端线程。
        }
        try {
            previous.client.close(true);
        } catch (MqttException error) {
            log.warn("MQTT 关闭异常 code={}", error.getReasonCode());
        }
        previous = null;
    }

    public synchronized void close() {
        closed = true;
        retire();
    }

    public final class Session implements MqttCallback {
        private final MqttClient client;
        final long generation;

        private Session(MqttClient client, long generation) {
            this.client = client;
            this.generation = generation;
        }

        void send(Bus bus, ReadPlan plan) throws MqttException {
            if (!config.simulation() && plan.block().function != 3 && plan.block().function != 4)
                throw new IllegalStateException("正式站仅允许读寄存器");
            if (current() != this || !bus.id().equals(plan.busId())) {
                throw new IllegalStateException("会话失效或线路不匹配");
            }
            client.publish(bus.down(), FrameValidator.request(plan), 0, false);
        }

        void sendSimulation(Bus bus, byte[] payload) throws MqttException {
            if (current() != this || simulationTopics.isEmpty()) throw new IllegalStateException("模拟通道未就绪");
            client.publish("firetopic/" + bus.gateway() + "/ops/down", payload, 0, false);
        }

        @Override public void connectionLost(Throwable cause) {
            if (active.compareAndSet(this, null)) {
                byTopic.values().forEach(slot -> slot.disconnect(generation));
                log.warn("MQTT 连接断开，旧会话已失效 generation={}", generation);
            }
        }

        @Override public void messageArrived(String topic, MqttMessage message) {
            long nanos = System.nanoTime();
            long millis = System.currentTimeMillis();
            var simulator = simulationTopics.get(topic);
            if (simulator != null) {
                if (!message.isRetained() && message.getQos() == 0 && current() == this) {
                    simulator.receive(this, topic, message.getPayload());
                }
                return;
            }
            RequestSlot slot = byTopic.get(topic);
            if (slot == null) {
                // 未知主题没有唯一线路，不能计入任意一条总线或打印外部传入的主题内容。
                unknownTopics.increment();
                log.debug("MQTT discard reason=UNKNOWN_TOPIC count={}", unknownTopics.sum());
                return;
            }
            byte[] payload = message.getPayload();
            if (!config.simulation() && current() == this) {
                String result = message.isRetained() ? "RETAINED" : envelope(payload);
                uplinks.compute(topic, (key, last) -> new Uplink(millis,
                        last == null ? 1 : last.messages() + 1, payload.length, result));
            }
            // 保留消息可能紧跟 SUBACK 抵达。拒收时不能先放入等待队列，避免被后续请求消费。
            String reason;
            if (message.isRetained()) reason = slot.reject("RETAINED");
            else if (current() != this) reason = slot.reject("INACTIVE_SESSION");
            else if (payload.length > 135) reason = slot.reject("OVERSIZE");
            else {
                reason = slot.receive(generation, nanos, millis, payload);
                log.debug("MQTT receive topic={} bytes={}", topic, payload.length);
            }
            if (reason != null) log.debug("MQTT discard topic={} reason={} bytes={}", topic, reason, payload.length);
        }

        @Override public void deliveryComplete(IMqttDeliveryToken token) {
            // MQTT 投递成功不代表设备有响应，不能用它刷新有效时间。
        }
    }
}
