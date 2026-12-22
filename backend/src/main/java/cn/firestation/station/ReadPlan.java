package cn.firestation.station;

import cn.firestation.station.StationConfig.Device;

/**
 * 下行只能取自固化区块。网页和配置均不能指定功能码或寄存器范围。
 * C72 跨越未映射地址，读取字数与业务测点数不同。
 */
public record ReadPlan(String busId, Device device, Block block) {
    public enum Block {
        S01(4, 1, 1), S14(4, 14, 4), C72(3, 72, 65), C00(3, 0, 6),
        DC(3, 0, 17), AC(3, 0, 14), IO(1, 0, 4);

        public final int function, start, count;

        Block(int function, int start, int count) {
            this.function = function;
            this.start = start;
            this.count = count;
        }
    }
}
