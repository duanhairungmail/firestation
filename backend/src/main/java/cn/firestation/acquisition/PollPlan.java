package cn.firestation.acquisition;

import cn.firestation.station.ReadPlan;
import cn.firestation.station.StationConfig;

/**
 * 台账在启动时冻结，每条线路从已启用模块的 ReadPlan 生成执行快照。
 * P/T/G/E 都是毫秒。配置版本标识本次启动加载的整套配置，profileVersion 单独标识点表。
 * 独立 B06 台架可以构造等长计划，但 MQTT 发布入口仍只接受台账中的四种 ReadPlan。
 */
public record PollPlan(String busId, String deviceId, String module, int slave, int function, int start,
                       int count, String blockCode, String profileVersion, String configVersion,
                       int periodMs, int timeoutMs, int guardMs, int expiryMs) {
    public PollPlan {
        if (slave < 1 || slave > 247 || (function != 3 && function != 4)
                || count < 1 || count > 125 || start < 0 || start > 65536 - count
                || periodMs <= 0 || timeoutMs <= 0 || guardMs <= 0
                || expiryMs < periodMs || expiryMs <= timeoutMs) {
            throw new IllegalArgumentException("读计划地址、功能码或计时无效");
        }
    }

    static PollPlan from(ReadPlan read, StationConfig config, String version) {
        var device = read.device();
        var block = read.block();
        return new PollPlan(read.busId(), device.id(), device.module(), device.slave(), block.function,
                block.start, block.count, block.name(), device.profile(), version,
                config.periodMs(), config.timeoutMs(), config.guardMs(), config.expiryMs());
    }
}
