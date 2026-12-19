package cn.firestation.current;

import cn.firestation.station.ReadPlan.Block;
import cn.firestation.station.StationConfig.Device;
import java.util.List;

/** 六回路共用一个从站。先读回路区，再读设备状态区，不按回路重复下发整块。 */
public final class CurrentReadPlan {
    private CurrentReadPlan() {}

    public static List<Block> blocks(Device device) {
        if (!"CURRENT-RAW-R1".equals(device.profile()) || !List.of(1, 2, 3, 4, 5, 6).equals(device.loops())) {
            throw new IllegalArgumentException(device.id() + " 剩余电流点表 profile 应为 CURRENT-RAW-R1，loops 应为 1～6");
        }
        return List.of(Block.C72, Block.C00);
    }
}
