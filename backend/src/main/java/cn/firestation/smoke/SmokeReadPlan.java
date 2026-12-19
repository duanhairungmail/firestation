package cn.firestation.smoke;

import cn.firestation.station.ReadPlan.Block;
import cn.firestation.station.StationConfig.Device;
import java.util.List;

/** 极早期只读 V1.5 的两段输入寄存器，不合并读取中间未核实的地址。 */
public final class SmokeReadPlan {
    public static final String VERSION = "SMOKE-V15-R1";

    private SmokeReadPlan() {}

    public static List<Block> blocks(Device device) {
        if (!VERSION.equals(device.profile()) || !device.loops().isEmpty()) {
            throw new IllegalArgumentException(device.id() + " 极早期点表 profile 应为 SMOKE-V15-R1，不能绑定回路");
        }
        return List.of(Block.S01, Block.S14);
    }
}
