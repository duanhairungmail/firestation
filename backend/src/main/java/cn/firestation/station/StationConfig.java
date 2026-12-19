package cn.firestation.station;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import java.util.List;

/**
 * 配置仅在启动时绑定。口令独立提供，避免在 record 的 toString 中出现。
 * 端点只允许指定端口，主机由适配器固定为 127.0.0.1。
 */
@ConfigurationProperties(prefix = "station", ignoreUnknownFields = false)
public record StationConfig(String id, String mode, boolean simulation, String database, String schema,
                            int dbPort, int brokerPort, int periodMs, int timeoutMs, int guardMs,
                            int expiryMs, List<Bus> buses) {
    public StationConfig {
        buses = buses == null ? List.of() : List.copyOf(buses);
    }

    /** 主题定位物理线路，从站地址只在线路内部唯一。 */
    public record Bus(String id, String gateway, int port, String up, String down, List<Device> devices) {
        public Bus {
            devices = devices == null ? List.of() : List.copyOf(devices);
        }
    }

    /** 回路号显式列出，避免把设备级状态字当作第七路。 */
    public record Device(String id, String module, int slave, String profile, List<Integer> loops, String model) {
        @ConstructorBinding
        public Device {
            loops = loops == null ? List.of() : List.copyOf(loops);
        }

        /** 保留已有单元测试和数据库模拟器的构造方式。外部 YAML 走上面的完整构造器。 */
        public Device(String id, String module, int slave, String profile, List<Integer> loops) {
            this(id, module, slave, profile, loops, "current".equals(module) ? "SIM-C6" : null);
        }
    }
}
