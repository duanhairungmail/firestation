package cn.firestation.acquisition;

import cn.firestation.station.ReadPlan;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.station.StationConfig.Bus;
import jakarta.annotation.PreDestroy;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * 每次重连建立新的 MQTT 客户端，只有全部上行主题收到 SUBACK 后才允许发布。
 * 线路槽由调度器在连接前注册一次，跨会话保留残留记录。旧回调必须经过双重代次检查。
 */
@Component
public final class MqttTransport {
    private static final Logger log = LoggerFactory.getLogger(MqttTransport.class);
    private final StationConfig config;
    private final AtomicReference<Session> active = new AtomicReference<>();
    private final Map<String, RequestSlot> byTopic = new HashMap<>();
    private final Map<String, SimulationChannel> simulationTopics = new HashMap<>();

    void bindSimulation(String topic, SimulationChannel receiver) {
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
        config = catalog.config();
    }

    public Session current() {
        Session session = active.get();
        return session != null && session.client.isConnected() ? session : null;
    }

    /** 连接阻塞或 Broker 离线时，Web 查询和数据库读取照常工作。 */
    public synchronized void ensureConnected() {
        if (closed || current() != null) return;
        retire();
        try {
            var client = new MqttClient("tcp://127.0.0.1:" + config.brokerPort(),
                    "firestation-" + config.id(), new MemoryPersistence());
            client.setTimeToWait(4000);
            previous = new Session(client, ++generation);
            client.setCallback(previous);
            var options = new MqttConnectOptions();
            options.setCleanSession(true);
            options.setConnectionTimeout(3);
            options.setKeepAliveInterval(10);
            String user = System.getenv("FIRE_MQTT_USER");
            if (user != null && !user.isBlank()) {
                options.setUserName(user);
                options.setPassword(System.getenv().getOrDefault("FIRE_MQTT_PASSWORD", "").toCharArray());
            }
            options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
            client.connect(options);
            for (Bus bus : config.buses()) {
                // QoS 0 是此模拟契约唯一允许的授予等级。0x80 表示 Broker 拒绝。
                var token = client.subscribeWithResponse(bus.up(), 0);
                if (token.getGrantedQos().length != 1 || token.getGrantedQos()[0] != 0) {
                    throw new IllegalStateException(bus.id() + " SUBACK");
                }
                log.info("MQTT SUBACK topic={} qos=0", bus.up());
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
            log.info("MQTT 已确认订阅，线路数={}", config.buses().size());
        } catch (MqttException | RuntimeException error) {
            retire();
            if (!outage) log.warn("MQTT 离线或订阅失败，等待重连 {}", error.getClass().getSimpleName());
            outage = true;
        }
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

    @PreDestroy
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
