package cn.firestation.current;

import cn.firestation.acquisition.FrameValidator;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.ReadPlan.Block;
import cn.firestation.storage.Sample;
import cn.firestation.storage.SampleWriter.Value;
import java.util.*;

/**
 * R1 点表只定义原始字的物理归属。写入和历史复核共用同一份不可变映射。
 * 完整 RTU 帧另存于 Sample，保留未定义位置，不在业务表造占位行。
 */
public final class CurrentDecoder {
    private CurrentDecoder() {}

    public record Register(int scope, String metric, int address) {}

    private static final List<String> METRICS = List.of("totalLeakage", "resistiveLeakage", "powerFactor",
            "fundamental", "h3", "h5", "h7", "h9");
    private static final List<Register> LOOPS = buildLoops();
    private static final List<Register> STATUS = List.of(
            new Register(0, "statusWord4", 4), new Register(0, "statusWord5", 5));

    private static List<Register> buildLoops() {
        var points = new ArrayList<Register>(48);
        for (int n = 1; n <= 6; n++) {
            // 前三项分别按指标横跨六路，频谱则每路连续占五个字。
            int base = 93 + 5 * (n - 1);
            int[] addresses = {74+n, 80+n, 86+n, base, base+1, base+2, base+3, base+4};
            for (int i = 0; i < METRICS.size(); i++) {
                points.add(new Register(n, METRICS.get(i), addresses[i]));
            }
        }
        // 校验后封存，任何提交都只能遍历这份完整点表。排序与持久层按地址取明细一致。
        validateLoops(points);
        points.sort(Comparator.comparingInt(Register::address));
        return List.copyOf(points);
    }

    static void validateLoops(List<Register> points) {
        var addresses = new HashSet<Integer>();
        var groups = new HashMap<Integer, Set<String>>();
        for (var p : points) {
            if (p.scope < 1 || p.scope > 6 || p.address < 75 || p.address > 122
                    || !addresses.add(p.address) || !METRICS.contains(p.metric)
                    || !groups.computeIfAbsent(p.scope, k -> new HashSet<>()).add(p.metric)) {
                throw new IllegalArgumentException("C72 回路、地址或指标越界或重复 " + p);
            }
        }
        // 每路最多八个不同键，且总数恰好 48，因而六路各有八项。
        if (points.size() != 48) throw new IllegalArgumentException("C72 明细不足 48 项");
    }

    public static List<Register> registers(Block block) {
        return switch (block) {
            case C72 -> LOOPS;
            case C00 -> STATUS;
            default -> throw new IllegalArgumentException("非剩余电流区块");
        };
    }

    /** words 由帧校验器在核对站号、功能码、无符号长度和 CRC 后按大端生成。 */
    public static List<Value> decode(ReadPlan plan, Sample sample, int[] words) {
        var block = plan.block();
        var device = plan.device();
        if (!CurrentReadPlan.protocolBlocks(device).contains(block) || !block.name().equals(sample.block())
                || !plan.busId().equals(sample.busId()) || !device.id().equals(sample.deviceId())
                || !device.module().equals(sample.module()) || !device.profile().equals(sample.profile())
                || device.slave() != sample.slaveAddr() || sample.functionCode() != block.function
                || sample.startAddr() != block.start || sample.wordCount() != block.count || words.length != block.count) {
            throw new IllegalArgumentException("剩余电流批次与设备、区块或字数不符");
        }
        for (int raw : words) {
            if (raw < 0 || raw > 65535) throw new IllegalArgumentException("原始字不在 UINT16 范围内");
        }
        var result = new ArrayList<Value>();
        for (var p : registers(block)) {
            // 起点取自当前请求，绝不能先去掉空位。118 在 C72 下标 46，125 仍在 53；
            // C00 从 0 起读，4 和 5 为设备级状态，均不属于任何回路。
            int raw = FrameValidator.wordAt(words, block.start, p.address);
            result.add(new Value(sample.sampleId(), p.scope, p.metric, p.address, raw,
                    CurrentReadPlan.VERSION, "RAW_ONLY"));
        }
        return List.copyOf(result);
    }
}
