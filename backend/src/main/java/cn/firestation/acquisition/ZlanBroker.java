package cn.firestation.acquisition;

import cn.firestation.station.StationConfig.Bus;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.mqtt.*;

import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static io.netty.handler.codec.mqtt.MqttConnectReturnCode.*;
import static io.netty.handler.codec.mqtt.MqttMessageType.*;
import static io.netty.handler.codec.mqtt.MqttQoS.AT_MOST_ONCE;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 专供本站和串口网关使用。只转发在册线路上的即时 QoS 0 二进制帧，不排队、不保留。 */
final class ZlanBroker implements AutoCloseable {
    private final String stationClient;
    private final EventLoopGroup loop = new NioEventLoopGroup(1);
    private final Map<String, Peer> clients = new HashMap<>();
    private final Set<Channel> connections = new HashSet<>();
    private final Map<String, String> online = new ConcurrentHashMap<>();
    private Channel listener;
    private MqttSettings settings;
    private List<Bus> buses = List.of();

    ZlanBroker(String stationId, String host, int port) {
        stationClient = "firestation-" + stationId;
        try {
            var bind = new ServerBootstrap().group(loop).channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override protected void initChannel(Channel channel) {
                            channel.pipeline().addLast(new MqttDecoder(2048, 128), MqttEncoder.INSTANCE, new Peer());
                        }
                    }).bind(host, port).awaitUninterruptibly();
            if (!bind.isSuccess()) throw new IllegalStateException("无法监听本站 MQTT 地址");
            listener = bind.channel();
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    boolean listening() { return listener.isActive(); }
    Map<String, String> online() { return Map.copyOf(online); }

    // 单个事件线程串行完成身份切换、旧连接失效和转发。切换后旧账号不能沿用已登录连接。
    void configure(MqttSettings next, List<Bus> plan) {
        loop.submit(() -> {
            settings = next;
            buses = plan;
            disconnectAll();
        }).syncUninterruptibly();
    }

    private void disconnectAll() {
        clients.clear();
        online.clear();
        for (var channel : List.copyOf(connections)) channel.close();
    }

    @Override public void close() {
        if (listener != null) {
            listener.close().awaitUninterruptibly();
            loop.submit(this::disconnectAll).syncUninterruptibly();
        }
        loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
    }

    private final class Peer extends SimpleChannelInboundHandler<MqttMessage> {
        private Channel channel;
        private String id;
        private boolean station;
        private final Set<String> subscriptions = new HashSet<>();
        private long lastPacket = System.nanoTime();
        private int timeout = 10;
        private java.util.concurrent.ScheduledFuture<?> timer;

        @Override public void channelActive(ChannelHandlerContext ctx) {
            channel = ctx.channel();
            if (settings == null || connections.size() >= 256) {
                channel.close();
                return;
            }
            connections.add(channel);
            timer = channel.eventLoop().scheduleAtFixedRate(() -> {
                if (System.nanoTime() - lastPacket >= TimeUnit.SECONDS.toNanos(timeout)) channel.close();
            }, 5, 5, TimeUnit.SECONDS);
        }

        @Override public void channelInactive(ChannelHandlerContext ctx) {
            if (timer != null) timer.cancel(false);
            connections.remove(ctx.channel());
            if (id != null && clients.remove(id, this)) online.values().removeIf(id::equals);
        }

        @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close(); // 外部报文、认证失败和解析异常不写入日志
        }

        @Override protected void channelRead0(ChannelHandlerContext ctx, MqttMessage msg) {
            if (!msg.decoderResult().isSuccess() || settings == null || !channel.isActive()) {
                ctx.close();
                return;
            }
            lastPacket = System.nanoTime();
            if (id == null) {
                if (msg instanceof MqttConnectMessage connect) connect(connect);
                else ctx.close();
                return;
            }
            if (clients.get(id) != this) { ctx.close(); return; }
            switch (msg.fixedHeader().messageType()) {
                case SUBSCRIBE -> subscribe((MqttSubscribeMessage) msg);
                case PUBLISH -> publish((MqttPublishMessage) msg);
                case UNSUBSCRIBE -> {
                    var unsub = (MqttUnsubscribeMessage) msg;
                    for (String topic : unsub.payload().topics()) {
                        subscriptions.remove(topic);
                        online.remove(topic, id);
                    }
                    channel.writeAndFlush(MqttMessageBuilders.unsubAck().packetId(unsub.variableHeader().messageId()).build());
                }
                case PINGREQ -> channel.writeAndFlush(new MqttMessage(
                        new MqttFixedHeader(PINGRESP, false, AT_MOST_ONCE, false, 0)));
                default -> channel.close();
            }
        }

        private void connect(MqttConnectMessage msg) {
            var header = msg.variableHeader();
            var payload = msg.payload();
            var client = payload.clientIdentifier();
            var secret = payload.passwordInBytes();
            var result = CONNECTION_ACCEPTED;
            if (header.version() != 4) result = CONNECTION_REFUSED_UNACCEPTABLE_PROTOCOL_VERSION;
            else if (client == null || client.isBlank() || clients.containsKey(client))
                result = CONNECTION_REFUSED_IDENTIFIER_REJECTED;
            else if (header.isWillFlag() || !header.isCleanSession()
                    || (stationClient.equals(client) && !localStation())) result = CONNECTION_REFUSED_NOT_AUTHORIZED;
            else if (!settings.username().equals(payload.userName()) || secret == null ||
                    !MessageDigest.isEqual(settings.password().getBytes(UTF_8), secret))
                result = CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD;
            var ack = channel.writeAndFlush(MqttMessageBuilders.connAck().returnCode(result).sessionPresent(false).build());
            if (result != CONNECTION_ACCEPTED) {
                ack.addListener(ChannelFutureListener.CLOSE);
                return;
            }
            id = client;
            station = stationClient.equals(id);
            clients.put(id, this);
            int seconds = header.keepAliveTimeSeconds();
            timeout = seconds == 0 ? 300 : (seconds * 3 + 1) / 2;
        }

        private boolean localStation() {
            return ((InetSocketAddress)channel.remoteAddress()).getAddress()
                    .equals(((InetSocketAddress)channel.localAddress()).getAddress());
        }

        private void subscribe(MqttSubscribeMessage msg) {
            var requests = msg.payload().topicSubscriptions();
            var codes = new ArrayList<Integer>();
            for (var request : requests) {
                String topic = request.topicFilter();
                boolean allowed = buses.stream().anyMatch(b -> topic.equals(station ? b.up() : b.down()));
                // 同一条下行只交给一个网关，避免同一请求被多台设备重复执行。
                if (allowed && !station && !id.equals(online.getOrDefault(topic, id))) allowed = false;
                if (allowed) {
                    subscriptions.add(topic);
                    if (!station) online.put(topic, id);
                }
                codes.add(allowed ? 0 : 128);
            }
            channel.writeAndFlush(new MqttSubAckMessage(new MqttFixedHeader(SUBACK, false, AT_MOST_ONCE, false, 0),
                    msg.variableHeader(), new MqttSubAckPayload(codes)));
        }

        private void publish(MqttPublishMessage msg) {
            String topic = msg.variableHeader().topicName();
            if (msg.fixedHeader().qosLevel() != AT_MOST_ONCE || msg.fixedHeader().isRetain()
                    || msg.payload().readableBytes() > 135 || buses.stream().noneMatch(b -> station ?
                    b.down().equals(topic) : b.up().equals(topic) && subscriptions.contains(b.down()))) {
                channel.close();
                return;
            }
            for (var peer : clients.values()) {
                if (peer.station != station && peer.subscriptions.contains(topic) && peer.channel.isWritable())
                    peer.channel.writeAndFlush(msg.retainedDuplicate());
            }
        }
    }
}
