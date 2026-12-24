package cn.firestation.current;

import cn.firestation.station.ReadPlan.Block;
import cn.firestation.station.StationConfig.Device;
import java.util.List;

/** 六回路共用一个从站。先读回路区，再读设备状态区，不按回路重复下发整块。 */
public final class CurrentReadPlan {
    public static final String VERSION = "CURRENT-RAW-R1";
    private CurrentReadPlan() {}

    public static List<Block> blocks(Device device) {
        if (!"SIM-C6".equals(device.model())) throw new IllegalArgumentException(device.id() + " 模拟站仅支持 SIM-C6");
        return protocolBlocks(device);
    }

    /** 正式站按安装清单核对铭牌型号。解码只依赖已选定的点表和回路。 */
    public static List<Block> protocolBlocks(Device device) {
        if (!"current".equals(device.module()) || !VERSION.equals(device.profile())
                || !List.of(1, 2, 3, 4, 5, 6).equals(device.loops())) {
            throw new IllegalArgumentException(device.id() + " 仅支持 current / " + VERSION + "，loops 应为 1～6");
        }
        return List.of(Block.C72, Block.C00);
    }
}
