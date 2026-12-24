package cn.firestation.station;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.env.Environment;

import java.util.Set;

/** 正式站先订阅核线。只有安装人员核实型号和旧包滞留上界后，才允许周期下发。 */
@ConfigurationProperties(prefix = "production", ignoreUnknownFields = false)
public record ProductionSettings(String acquisition, int residualLimitMs,
                                 Set<String> smokeModels, Set<String> currentModels) {
    public boolean polling() { return "read-only".equals(acquisition); }

    public void checkInstallation(StationConfig station, Environment env) {
        if (!station.buses().isEmpty())
            throw new IllegalArgumentException("正式站仅从本站数据库读取通信档案，不能混入 YAML 线路");
        if (!"commissioning".equals(acquisition) && !polling())
            throw new IllegalArgumentException("production.acquisition 仅支持 commissioning 或 read-only");
        if (env.getProperty("simulation.operations-enabled", Boolean.class, false)
                || env.getProperty("simulation.peripherals-enabled", Boolean.class, false)
                || env.containsProperty("simulation.polling-enabled") || env.containsProperty("simulation.bounded-residual"))
            throw new IllegalArgumentException("正式站禁止启用模拟操作、模拟外设或模拟轮询配置");
        if (!"127.0.0.1".equals(env.getProperty("server.address"))
                || !env.getProperty("simulation.public-monitor", Boolean.class, true))
            throw new IllegalArgumentException("正式客户端需要本机回环监听及只读监测入口");
        for (String key : Set.of("FIRE_MQTT_USER", "FIRE_MQTT_PASSWORD")) {
            if (System.getenv().getOrDefault(key, "").isBlank())
                throw new IllegalArgumentException("正式站缺少环境变量 " + key);
        }
    }

    public void checkPlan(StationCatalog catalog) {
        if (!polling()) return;
        if (residualLimitMs <= 0 || catalog.plans().isEmpty())
            throw new IllegalArgumentException("请先建档并启用设备，填写实测 production.residual-limit-ms");
        for (var plan : catalog.plans()) {
            if (catalog.timing(plan.busId()).guardMs() < residualLimitMs)
                throw new IllegalArgumentException(plan.busId() + " 隔离时间不足以覆盖旧报文滞留上界");
            var device = plan.device();
            var allowed = "smoke".equals(device.module()) ? smokeModels : currentModels;
            if (allowed == null || !allowed.contains(device.model()))
                throw new IllegalArgumentException(device.id() + " 型号未列入本站 " + device.profile() + " 适配清单");
        }
    }
}
