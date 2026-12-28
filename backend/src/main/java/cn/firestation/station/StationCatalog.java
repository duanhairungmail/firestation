package cn.firestation.station;

import cn.firestation.current.CurrentReadPlan;
import cn.firestation.smoke.SmokeReadPlan;
import cn.firestation.station.StationConfig.Bus;
import cn.firestation.station.StationConfig.Device;

import java.util.*;

/**
 * 把配置一次性编译成只读台账。菜单、查询白名单与轮询计划从同一份台账产生，
 * 防止某个入口自行解释安装模式，意外展示另一模块的历史或生成跨模块任务。
 */
public final class StationCatalog {
    private final StationConfig config;
    private final List<String> modules;
    private final List<ReadPlan> plans;
    private final List<ReadPlan> allPlans;
    private final Set<String> disabled;
    private final Map<String, Timing> timings;
    public record Timing(int timeoutMs, int guardMs) {}

    public StationCatalog(StationConfig config) {
        this(config, Map.of(), Set.of(), false);
    }

    /** 初始安装严格核对 YAML。已管理的站点可以先建空线路，也可以停用最后一台设备。 */
    public StationCatalog(StationConfig config, Map<String, Timing> timings, Set<String> disabled, boolean managed) {
        this.config = config;
        this.timings = Map.copyOf(timings);
        this.disabled = Set.copyOf(disabled);
        modules = switch (Objects.toString(config.mode(), "")) {
            case "S" -> List.of("smoke");
            case "C" -> List.of("current");
            case "SC" -> List.of("smoke", "current");
            default -> throw new IllegalArgumentException("station.mode 仅支持 S、C、SC");
        };
        String prefix = switch (Objects.toString(config.database(), "")) {
            case "mysql" -> "W-";
            case "opengauss" -> "K-";
            default -> throw new IllegalArgumentException("station.database 仅支持 mysql/opengauss");
        };
        if (config.simulation()) {
            check((prefix + config.mode()).equals(config.id()), "station.id 与 mode/database 不符");
            check(("firestation_sim_" + config.mode().toLowerCase(Locale.ROOT)).equals(config.schema()),
                    config.id() + " database/schema 必须使用对应模拟库");
        } else {
            check(config.id() != null && config.id().matches("[A-Z][A-Z0-9]{0,7}"), "正式站号应为大写字母开头的 1～8 位字母数字");
            check(("firestation_prod_" + config.id().toLowerCase(Locale.ROOT)).equals(config.schema()),
                    "正式站必须使用与站号对应的独立生产库");
        }
        check(validPort(config.dbPort()) && validPort(config.brokerPort()) && config.dbPort() != config.brokerPort(),
                config.id() + " db-port/broker-port 配置错误");
        check(config.timeoutMs() > 0 && config.guardMs() > 0 && config.periodMs() > 0 &&
                config.expiryMs() >= config.periodMs() && config.expiryMs() > config.timeoutMs(),
                config.id() + " period-ms/timeout-ms/guard-ms 必须为正，expiry-ms 应覆盖周期并超过超时");
        allPlans = compilePlans(managed);
        plans = allPlans.stream().filter(p -> !disabled.contains(p.device().id())).toList();
    }

    private List<ReadPlan> compilePlans(boolean managed) {
        var lines = new HashSet<String>();
        var ports = new HashSet<String>();
        var topics = new HashSet<String>();
        var ids = new HashSet<String>();
        var enabled = new HashSet<String>();
        var result = new ArrayList<ReadPlan>();
        for (Bus bus : config.buses()) {
            check(validId(bus.id()) && lines.add(bus.id()), "bus.id 缺失或重复 " + bus.id());
            check(validGateway(bus.gateway(), config.simulation()) && validPort(bus.port())
                    && ports.add(bus.gateway() + "/" + bus.port()), bus.id() + " gateway/port 与站点类型不符或物理口重复");
            // 一个逻辑网关标识对应一个透传串口，拒绝通配符、方向反接和主题复用。
            String prefix = "firetopic/" + bus.gateway() + "/";
            check((prefix + "up").equals(bus.up()) && (prefix + "down").equals(bus.down())
                    && topics.add(bus.up()) && topics.add(bus.down()), bus.id() + " up/down 主题归属不唯一或方向错误");
            check(managed || !bus.devices().isEmpty(), bus.id() + " devices 缺失");
            var timing = timing(bus.id());
            check(timing.timeoutMs() > 0 && timing.timeoutMs() < config.expiryMs() && timing.guardMs() > 0,
                    bus.id() + " 线路超时或隔离时间无效");
            var slaves = new HashSet<Integer>();
            for (Device d : bus.devices().stream().sorted(Comparator.comparingInt(Device::slave)).toList()) {
                String object = bus.id() + "/" + d.id();
                check((generatedUuid(d.id()) || config.simulation() && validId(d.id())) && ids.add(d.id()),
                        object + " device.id 非法或重复，请核对设备 UUID 迁移");
                check(d.slave() >= 1 && d.slave() <= 247 && slaves.add(d.slave()),
                        object + " slave=" + d.slave() + " 越界或同线冲突");
                check(d.module() != null && modules.contains(d.module()), object + " module 未启用");
                if (!config.simulation()) {
                    check(d.model() != null && !d.model().isBlank() && !d.model().strip().toUpperCase(Locale.ROOT).startsWith("SIM-"),
                            object + " 请填写实际设备型号");
                }
                enabled.add(d.module());
                var blocks = switch (d.module()) {
                    case "smoke" -> SmokeReadPlan.blocks(d);
                    case "current" -> config.simulation() ? CurrentReadPlan.blocks(d) : CurrentReadPlan.protocolBlocks(d);
                    default -> throw new IllegalArgumentException(object + " module 未知");
                };
                for (var block : blocks) result.add(new ReadPlan(bus.id(), d, block));
            }
        }
        check(managed || enabled.containsAll(modules), config.id() + " buses/devices 未覆盖启用模块 " + modules);
        return List.copyOf(result);
    }

    public static boolean generatedUuid(String id) {
        return id != null && id.matches("[0-9a-f]{12}4[0-9a-f]{3}[89ab][0-9a-f]{15}");
    }

    public static boolean validGateway(String key, boolean simulation) {
        if (key == null) return false;
        if (simulation) return generatedUuid(key) || key.matches("sim-[a-z0-9-]{1,24}");
        return key.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,31}") && !key.matches("(?i)sim([-_].*)?");
    }

    private static boolean validPort(int port) {
        return port > 0 && port <= 65535;
    }

    public static boolean validId(String id) {
        return id != null && id.matches("[A-Z0-9][A-Z0-9_-]{0,31}");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    public StationConfig config() { return config; }
    public List<String> modules() { return modules; }
    public List<ReadPlan> plans() { return plans; }
    public List<ReadPlan> allPlans() { return allPlans; }
    public Set<String> disabled() { return disabled; }
    public Timing timing(String bus) {
        return timings.getOrDefault(bus, new Timing(config.timeoutMs(), config.guardMs()));
    }
}
