package cn.firestation.smoke;

import cn.firestation.acquisition.FrameValidator;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.ReadPlan.Block;
import cn.firestation.storage.Sample;
import cn.firestation.storage.SampleWriter.Value;

import java.util.ArrayList;
import java.util.List;

/**
 * V1.5 的点表是启动核对、采集解码和查询复核的共同依据。只列出有证据的五个字。
 * 帧层已校验 CRC 和字节数；这里再按请求快照确定业务地址，响应本身不携带起点。
 */
public final class SmokeDecoder {
    private SmokeDecoder() {}

    public record Register(int address, String metric, int maximum) {}

    private static final List<Register> SMOKE = List.of(new Register(1, "smokeline", 1000));
    private static final List<Register> ENVIRONMENT = List.of(
            new Register(14, "tempsign", 1), new Register(15, "temperature", 9999),
            new Register(16, "humidity", 9999), new Register(17, "voltage", 9999));

    public static List<Register> registers(Block block) {
        return switch (block) {
            case S01 -> SMOKE;
            case S14 -> ENVIRONMENT;
            default -> throw new IllegalArgumentException("非极早期区块");
        };
    }

    /** 地址可直接记入异常事件。不要将测试原帧或未校验的外部文本拼到事件码中。 */
    public static final class OutOfRange extends IllegalArgumentException {
        private final int address;

        private OutOfRange(int address) {
            super("极早期原值越界 address=" + address);
            this.address = address;
        }

        public int address() { return address; }
    }

    public static List<Value> decode(ReadPlan plan, Sample sample, int[] words) {
        var block = plan.block();
        var device = plan.device();
        var registers = registers(block);
        if (!SmokeReadPlan.VERSION.equals(sample.profile()) || !sample.profile().equals(device.profile())
                || !"smoke".equals(sample.module()) || !sample.module().equals(device.module())
                || !device.id().equals(sample.deviceId()) || device.slave() != sample.slaveAddr()
                || !plan.busId().equals(sample.busId()) || !block.name().equals(sample.block())
                || sample.functionCode() != 4 || sample.startAddr() != registers.getFirst().address()
                || sample.wordCount() != registers.size() || words.length != registers.size()) {
            throw new IllegalArgumentException("极早期请求快照与点表不符");
        }
        // 先在局部列表完成整块检查。任一字越界直接抛出，调用方此时尚未开启写事务，
        // 所以即使最后的电压非法，也不会只留下前三项或推进最新指针。
        var values = new ArrayList<Value>(words.length);
        for (var register : registers) {
            int raw = FrameValidator.wordAt(words, sample.startAddr(), register.address());
            if (raw < 0 || raw > register.maximum()) throw new OutOfRange(register.address());
            values.add(new Value(sample.sampleId(), 0, register.metric(), register.address(),
                    raw, sample.profile(), "VALID"));
        }
        return List.copyOf(values);
    }
}
