package cn.firestation.acquisition;

import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig.Bus;
import cn.firestation.station.StationConfig.Device;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;

/** 只用于本地模拟器。独立主题和请求号使旧回执无法被普通采集槽或下一笔命令认领。 */
public final class SimulationChannel {
    public record Target(Bus bus, Device device) {}
    public record Reply(String outcome, byte[] frame) {}
    private record Pending(MqttTransport.Session session, String topic, CompletableFuture<byte[]> reply) {}
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private final MqttTransport transport;
    private final StationCatalog catalog;

    public SimulationChannel(StationCatalog catalog, MqttTransport transport) {
        this.transport = transport;
        var config = catalog.config();
        if (!config.simulation()) throw new IllegalStateException("仅限模拟站");
        this.catalog = catalog;
        for (Bus bus : config.buses()) {
            transport.bindSimulation(up(bus), this);
        }
    }

    private static String up(Bus bus) { return "firetopic/" + bus.gateway() + "/ops/up"; }

    void receive(MqttTransport.Session session, String topic, byte[] payload) {
        // 最大参数组 12 字，FS1 头 19 字节，正常读帧最多 29 字节。
        if (payload.length < 24 || payload.length > 51) return;
        var buf = ByteBuffer.wrap(payload);
        if (buf.get() != 'F' || buf.get() != 'S' || buf.get() != '1') return;
        Pending slot = pending.get(new UUID(buf.getLong(), buf.getLong()));
        if (slot != null && slot.session == session && slot.topic.equals(topic)) {
            slot.reply.complete(Arrays.copyOfRange(payload, 19, payload.length));
        }
    }

    static byte[] frame(int slave, int fc, int address, int value) {
        if (fc == 16) return writeGroup(slave, address, List.of(value));
        ByteBuffer b = ByteBuffer.allocate(8);
        b.put((byte) slave).put((byte) fc).putShort((short) address);
        b.putShort((short) value);
        int crc = FrameValidator.crc16(b.array());
        return b.put((byte) crc).put((byte) (crc >>> 8)).array();
    }

    static byte[] writeGroup(int slave, int address, List<Integer> words) {
        var b = ByteBuffer.allocate(9 + 2 * words.size());
        b.put((byte) slave).put((byte) 16).putShort((short) address)
                .putShort((short) words.size()).put((byte) (2 * words.size()));
        for (int word : words) b.putShort((short) word);
        int crc = FrameValidator.crc16(b.array());
        return b.put((byte) crc).put((byte) (crc >>> 8)).array();
    }

    public static byte[] status(Device device) {
        return device.module().equals("smoke") ? frame(device.slave(), 4, 1, 4) : frame(device.slave(), 3, 0, 6);
    }

    /** 只接受命名动作，不接受外部指定从站、功能码、地址或原始值。 */
    public static byte[] command(Device device, String action) {
        int slave = device.slave();
        if (device.module().equals("current")) {
            return "CLEAR".equals(action) ? frame(slave, 16, 11, 1) : null;
        }
        return switch (action) {
            case "RESET" -> frame(slave, 5, 7, 0xff00);
            case "MUTE" -> frame(slave, 5, 8, 0);
            case "UNMUTE" -> frame(slave, 5, 8, 0xff00);
            case "TEST_FIRE" -> frame(slave, 6, 38, 1);
            case "TEST_FAULT" -> frame(slave, 6, 38, 6);
            case "TEST_STOP" -> frame(slave, 6, 38, 0);
            default -> null;
        };
    }

    public Reply exchange(Target target, byte[] request) {
        var session = transport.current();
        if (session == null) return new Reply("OFFLINE", null);
        UUID id = UUID.randomUUID();
        var buf = ByteBuffer.allocate(19 + request.length);
        buf.put((byte)'F').put((byte)'S').put((byte)'1').putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).put(request);
        var slot = new Pending(session, up(target.bus), new CompletableFuture<>());
        pending.put(id, slot);
        try {
            session.sendSimulation(target.bus, buf.array());
            byte[] reply = slot.reply.get(catalog.timing(target.bus.id()).timeoutMs(), TimeUnit.MILLISECONDS);
            if (session != transport.current()) return new Reply("UNKNOWN", null);
            if (Arrays.equals(reply, "PROFILE".getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
                return new Reply("PROFILE_MISMATCH", null);
            return new Reply(validate(request, reply), reply);
        } catch (TimeoutException timeout) {
            return new Reply("TIMEOUT", null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Reply("UNKNOWN", null);
        } catch (ExecutionException | MqttException | IllegalStateException lost) {
            return new Reply("UNKNOWN", null);
        } finally {
            pending.remove(id);
        }
    }

    static String validate(byte[] request, byte[] reply) {
        if (reply.length < 5 || reply[0] != request[0]) return "INVALID_REPLY";
        int last = reply.length - 2;
        int crc = (reply[last] & 255) | ((reply[last + 1] & 255) << 8);
        if (FrameValidator.crc16(reply) != crc) return "INVALID_REPLY";
        if (reply.length == 5 && (reply[1] & 255) == (request[1] | 128) && reply[2] != 0) return "REJECTED";
        if (request[1] == 1) {
            int count = Byte.toUnsignedInt(request[5]);
            int bytes = (count + 7) / 8;
            // 线圈低位在前。末字节超出读取数量的高位必须为零。
            return reply[1] == 1 && reply.length == bytes + 5 && reply[2] == bytes
                    && (Byte.toUnsignedInt(reply[2 + bytes]) >>> ((count - 1) % 8 + 1)) == 0
                    ? "VALID" : "INVALID_REPLY";
        }
        if (request[1] == 3 || request[1] == 4) {
            return FrameValidator.inspect(request[0] & 255, request[1], request[5], reply)
                    == FrameValidator.Result.VALID ? "VALID" : "INVALID_REPLY";
        }
        return reply.length == 8 && Arrays.equals(request, 0, 6, reply, 0, 6) ? "ACKNOWLEDGED" : "INVALID_REPLY";
    }
}
