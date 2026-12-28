package cn.firestation.storage;

import cn.firestation.smoke.SmokeReadPlan;
import cn.firestation.current.CurrentReadPlan;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.station.StationConfig.Bus;
import cn.firestation.station.StationConfig.Device;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.sql.*;
import java.util.*;
import java.util.function.Consumer;

import static org.springframework.http.HttpStatus.*;

/** 单站配置事务。物理表保存现有绑定，附加资料按对象取最后一次提交的版本。 */
@Component
public final class NetworkStore {
    public record Gateway(String id, String code, String name, String key, String up, String down,
                          String busId, int port, int timeoutMs, int guardMs) {}
    public record Circuit(int loopNo, String alias, String location, boolean enabled, String startPoint,
                          String endPoint, String model, String specification) {}
    private static final List<Integer> SIX = List.of(1,2,3,4,5,6);
    public record Equipment(String id, String code, String name, String gatewayId, String busId, int slave, String module, String profile,
                            boolean enabled, boolean history, boolean activeAlarm, String location,
                            String manufacturer, String model, String owner, String phone, String siteAddress,
                            String remarks, int sort, List<Circuit> loops, long createdRevision) {}
    public record Inventory(String stationId, long revision, int timeoutMs, int guardMs, int expiryMs,
                            List<Gateway> gateways, List<Equipment> devices) {}
    public record Plan(Inventory inventory, StationCatalog catalog, SampleStore writer) {}

    private final StationConfig installation;
    private final SampleStore store;

    public NetworkStore(StationCatalog catalog, SampleStore store) {
        this.installation = catalog.config();
        this.store = store;
    }

    interface Row<T> { T read(ResultSet r) throws SQLException; }
    static void saveProfile(Connection c, long revision, Circuit l) throws SQLException {
        write(c,"""
                INSERT INTO loop_profile(revision,loop_no,alias_name,location,enabled,start_point,end_point,cable_model,specification)
                VALUES(?,?,?,?,?,?,?,?,?)
                """,revision,l.loopNo(),l.alias(),l.location(),l.enabled()?1:0,l.startPoint(),l.endPoint(),l.model(),l.specification());
    }

    static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static PreparedStatement bind(Connection c, String sql, Object... args) throws SQLException {
        var p = c.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
        return p;
    }

    static <T> List<T> rows(Connection c, String sql, Row<T> row, Object... args) throws SQLException {
        try (var p = bind(c, sql, args); var r = p.executeQuery()) {
            var result = new ArrayList<T>();
            while (r.next()) result.add(row.read(r));
            return List.copyOf(result);
        }
    }

    static void write(Connection c, String sql, Object... args) throws SQLException {
        try (var p = bind(c, sql, args)) {
            if (p.executeUpdate() != 1) throw new SQLException("配置写入行数不符");
        }
    }

    static boolean table(Connection c, String name) throws SQLException {
        try (var r = c.getMetaData().getTables(c.getCatalog(), null, name, new String[]{"TABLE"})) {
            while (r.next()) if (name.equalsIgnoreCase(r.getString("TABLE_NAME"))) return true;
            return false;
        }
    }

    static long version(Connection c) throws SQLException {
        return rows(c, "SELECT COALESCE(MAX(revision),0) FROM network_change", r -> r.getLong(1)).getFirst();
    }

    /** 第一次管理前仍严格比对安装文件。此后只从本站已提交的物理表编译，重新检查协议和归属。 */
    public static StationCatalog boot(StationConfig config) {
        // 新正式库没有预装设备，先检查站号和库名，再从物理表重建计划。
        var initial = new StationCatalog(config, Map.of(), Set.of(), !config.simulation());
        try (var c = SampleStore.source(config).getConnection()) {
            if (config.simulation() && (!table(c, "network_change") || version(c) == 0)) return initial;
            return compile(config, read(c, config));
        } catch (SQLException e) {
            throw new IllegalStateException("无法读取站点通信配置，请检查数据库及网络档案权限");
        }
    }

    private static String text(ResultSet r, String key) throws SQLException {
        return Objects.toString(r.getString(key), "");
    }

    private static Inventory read(Connection c, StationConfig config) throws SQLException {
        var gateways = readGateways(c, config);
        return new Inventory(config.id(), version(c), config.timeoutMs(), config.guardMs(), config.expiryMs(),
                gateways, devices(c, config.id()));
    }

    // 子查询仅按主键查最后一次修订，不把曾删除的同名对象或其他站资料带入本次视图。
    private static String details(String kind, String key) {
        return """
                LEFT JOIN network_change n ON n.revision=(SELECT MAX(h.revision) FROM network_change h
                    WHERE h.kind='%s' AND h.object_id=%s AND h.station_id=?)
                """.formatted(kind, key);
    }

    private static List<Gateway> readGateways(Connection c, StationConfig config) throws SQLException {
        // 老站可能已登记网关但未绑定串口。保留原主题，待管理员在网关表单确认串口。
        return rows(c, "SELECT g.*,b.bus_id,b.port_no,b.timeout_ms,b.guard_ms,n.business_code,n.display_name "
                + "FROM gateway g LEFT JOIN bus b ON b.gateway_id=g.gateway_id "
                + details("gateways", "g.gateway_id") + " WHERE g.station_id=? ORDER BY g.gateway_id",
                r -> new Gateway(r.getString("gateway_id"), Objects.toString(r.getString("business_code"), r.getString("gateway_id")),
                        Objects.toString(r.getString("display_name"), r.getString("gateway_id")), r.getString("gate_key"),
                        r.getString("up_topic"), r.getString("down_topic"), r.getString("bus_id"),
                        r.getInt("port_no"), r.getInt("timeout_ms"), r.getInt("guard_ms")), config.id(), config.id());
    }

    static List<Equipment> devices(Connection c, String stationId) throws SQLException {
        boolean alarms = table(c, "sim_alarm");
        if (alarms != table(c, "sim_control")) throw new SQLException("模拟告警及控制流水表不完整");
        String history = alarms ? """
                OR EXISTS(SELECT 1 FROM sim_alarm a WHERE a.device_id=d.device_id)
                OR EXISTS(SELECT 1 FROM sim_control s WHERE s.device_id=d.device_id)
                """ : "";
        // 配置仍绑定原从站，避免删除后同号新设备继承旧规则。
        if (table(c, "alarm_rule"))
            history += " OR EXISTS(SELECT 1 FROM alarm_rule ar WHERE ar.device_id=d.device_id AND ar.removed=0)";
        if (table(c, "io_link"))
            history += " OR EXISTS(SELECT 1 FROM io_link l WHERE l.device_id=d.device_id AND l.channel_no>0)";
        if (table(c, "floor_mark"))
            history += " OR EXISTS(SELECT 1 FROM floor_mark m WHERE m.device_id=d.device_id)";
        String active = alarms ? "EXISTS(SELECT 1 FROM sim_alarm a WHERE a.device_id=d.device_id AND a.active_key IS NOT NULL)" : "FALSE";
        var loops = circuits(c, table(c,"loop_profile"), null);
        var devices = rows(c, "SELECT d.*,n.*, (SELECT MAX(h.revision) FROM network_change h WHERE h.kind='devices' "
                + "AND h.object_id=d.device_id AND h.station_id=n.station_id AND h.action_name='POST') AS created_revision, "
                + "(EXISTS(SELECT 1 FROM sample_batch s WHERE s.device_id=d.device_id) "
                + history + ") AS recorded," + active + " AS active_alarm FROM device d "
                + details("devices","d.device_id") + " ORDER BY d.device_id",
                r -> new Equipment(r.getString("device_id"), Objects.toString(r.getString("business_code"), r.getString("device_id")), r.getString("name"), r.getString("gateway_id"), r.getString("bus_id"), r.getInt("slave_addr"),
                        r.getString("module"), r.getString("profile_version"), r.getObject("enabled")==null || r.getBoolean("enabled"),
                        r.getBoolean("recorded"), r.getBoolean("active_alarm"), text(r,"location"), text(r,"manufacturer"),
                        text(r,"model"), text(r,"owner_name"), text(r,"phone"), text(r,"site_address"),
                        text(r,"remarks"), r.getInt("sort_no"), loops.getOrDefault(r.getString("device_id"),List.of()),
                        r.getLong("created_revision")), stationId);
        for (var device : devices) {
            var expected = "current".equals(device.module()) ? SIX : List.<Integer>of();
            if (!device.loops().stream().map(Circuit::loopNo).toList().equals(expected))
                throw new SQLException("设备回路台账不完整");
        }
        return devices;
    }

    // 必须用设备编号和本机回路号关联。安装时尚无修订记录，仍读取原有的启用标记和位置。
    static Map<String,List<Circuit>> circuits(Connection c, boolean profiles, String id) throws SQLException {
        String columns = profiles ? "n.revision AS device_revision,p.alias_name,p.start_point,p.end_point,p.cable_model,p.specification" :
                "'' AS alias_name,'' AS start_point,'' AS end_point,'' AS cable_model,'' AS specification";
        String join = profiles ? """
                LEFT JOIN network_change n ON n.revision=(
                    SELECT MAX(h.revision) FROM network_change h WHERE h.kind='devices' AND h.object_id=l.device_id)
                LEFT JOIN loop_profile p ON p.loop_no=l.loop_no AND p.revision=n.revision
                """ : "";
        var result = new HashMap<String,List<Circuit>>();
        String sql = "SELECT l.*," + columns + " FROM device_loop l " + join
                + (id == null ? "" : " WHERE l.device_id=?") + " ORDER BY l.device_id,l.loop_no";
        try (var p = bind(c,sql,id == null ? new Object[0] : new Object[]{id}); var r = p.executeQuery()) {
            while (r.next()) {
                if (profiles && r.getObject("device_revision") != null && r.getString("alias_name") == null)
                    throw new SQLException("设备修订缺少回路快照");
                var item = new Circuit(r.getInt("loop_no"),text(r,"alias_name"),text(r,"location"),r.getBoolean("enabled"),
                        text(r,"start_point"),text(r,"end_point"),text(r,"cable_model"),text(r,"specification"));
                result.computeIfAbsent(r.getString("device_id"), ignored -> new ArrayList<>()).add(item);
            }
        }
        return result;
    }

    private static StationCatalog compile(StationConfig installation, Inventory data) {
        for (var gateway : data.gateways()) {
            String prefix = "firetopic/" + gateway.key() + "/";
            if (!StationCatalog.validGateway(gateway.key(), installation.simulation())
                    || !(prefix+"up").equals(gateway.up()) || !(prefix+"down").equals(gateway.down()))
                throw new IllegalArgumentException("网关标识或主题与本站运行类型不符");
        }
        var buses = new ArrayList<Bus>();
        var disabled = new HashSet<String>();
        var timings = new HashMap<String, StationCatalog.Timing>();
        for (var gateway : data.gateways()) {
            if (gateway.busId() == null) continue;
            var devices = new ArrayList<Device>();
            for (var d : data.devices()) {
                if (!gateway.id().equals(d.gatewayId())) continue;
                if ("current".equals(d.module())) {
                    // 正式站保留铭牌型号供启动时核对。六路始终共用一个从站和 C72/C00 两个读块。
                    devices.add(new Device(d.id(),d.module(),d.slave(),d.profile(),
                            d.loops().stream().map(Circuit::loopNo).toList(),installation.simulation() ? "SIM-C6" : d.model()));
                } else {
                    if (!"smoke".equals(d.module())) throw new IllegalArgumentException("未支持的模块");
                    devices.add(new Device(d.id(), d.module(), d.slave(), d.profile(), List.of(), installation.simulation() ? null : d.model()));
                }
                if (!d.enabled()) disabled.add(d.id());
            }
            devices.sort(Comparator.comparingInt(Device::slave));
            timings.put(gateway.busId(), new StationCatalog.Timing(gateway.timeoutMs(), gateway.guardMs()));
            buses.add(new Bus(gateway.busId(), gateway.key(), gateway.port(), gateway.up(), gateway.down(), devices));
        }
        var s = installation;
        var config = new StationConfig(s.id(), s.mode(), s.simulation(), s.database(), s.schema(), s.dbPort(),
                s.brokerPort(), s.periodMs(), s.timeoutMs(), s.guardMs(), s.expiryMs(), buses);
        return new StationCatalog(config, timings, disabled, true);
    }

    public long revision() {
        try (var c = store.operationsConnection()) {
            return table(c, "network_change") ? version(c) : 0;
        } catch (SQLException e) {
            throw unavailable();
        }
    }

    public Inventory inventory() {
        try (var c = store.operationsConnection()) {
            return read(c, installation);
        } catch (SQLException e) {
            throw unavailable();
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "通信档案不可用，请检查 06-network.sql、07-loop-profile.sql、旧库升级 13-network-code.sql 和 14-device-gateway.sql 和数据库权限后重新读取");
    }
    private static ResponseStatusException invalid(String reason) {
        return new ResponseStatusException(BAD_REQUEST, reason);
    }
    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(CONFLICT, reason);
    }

    public Inventory change(String kind, String method, String id, Map<String,Object> body, String trace,
                            Consumer<Plan> prepare) {
        try (var session = store.snapshot()) {
            var c = session.getConnection();
            try {
                var data = read(c, installation);
                if (!installation.id().equals(body.get("stationId"))) throw invalid("站点编号不一致");
                if (!(body.get("revision") instanceof Number revision) ||
                        !(revision instanceof Integer || revision instanceof Long)) throw invalid("缺少有效的配置版本");
                if (revision.longValue() < 0) throw invalid("配置版本无效");
                if (revision.longValue() != data.revision()) throw conflict("配置已更新至版本 " + data.revision() + "，请核对草稿");
                var fields = new HashMap<>(body);
                if (method.equals("POST")) {
                    // 老客户端的 id 仅作为编号输入，任何客户端都不能指定主键。
                    if (kind.equals("devices") && fields.containsKey("id") && !fields.containsKey("code"))
                        fields.put("code", fields.remove("id"));
                    if (!fields.containsKey("code") || fields.containsKey("id"))
                        throw invalid("请只填写业务编号，ID 由系统生成");
                    id = newId();
                }
                var change = new NetworkEdit(kind, method, id, fields, installation.simulation());
                change.apply(c, data, trace);
                var next = read(c, installation);
                var catalog = compile(installation, next);
                var writer = new SampleStore(catalog, false);
                writer.verifyPlan(session);
                // 在提交前构造完整的新计划，任何校验或构建异常均保留原版本。
                prepare.accept(new Plan(next, catalog, writer));
                session.commit(true);
                return next;
            } catch (SQLException | RuntimeException e) {
                session.rollback(true);
                throw e;
            }
        } catch (org.apache.ibatis.exceptions.PersistenceException | IllegalStateException e) {
            throw unavailable();
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        } catch (SQLException e) {
            if (e.getErrorCode() == 1062 || "23505".equals(e.getSQLState())) throw conflict("编号、主题、物理口或从站重复，请重新核对");
            throw unavailable();
        }
    }
    private record NetworkEdit(String kind, String method, String id, Map<String,Object> body, boolean simulation) {
        private String field(String key, int limit, boolean required) {
            Object value = body.getOrDefault(key, "");
            if (!(value instanceof String str) || str.length() > limit || str.chars().anyMatch(Character::isISOControl)
                    || (required && str.isBlank())) throw invalid("请检查字段 " + key + "，最多 " + limit + " 个字符");
            return str.strip();
        }

        private int number(String key, int min, int max) {
            if (!(body.get(key) instanceof Integer n) || n < min || n > max)
                throw invalid(key + " 应为 " + min + " 至 " + max + " 的整数");
            return n;
        }

        private boolean adding() { return method.equals("POST"); }
        private boolean deleting() { return method.equals("DELETE"); }

        private static String loopText(Map<?,?> item, String key, int max) {
            if (!(item.get(key) instanceof String value) || value.length()>max || value.chars().anyMatch(Character::isISOControl))
                throw invalid("回路资料 " + key + " 应为不超过 " + max + " 字的文本");
            return value.strip();
        }

        private List<Circuit> parseLoops() {
            if (!(body.get("loops") instanceof List<?> list) || list.size()!=6) throw invalid("请一次提交全部六个回路");
            var keys = Set.of("loopNo","alias","location","enabled","startPoint","endPoint","model","specification");
            var sorted = new TreeMap<Integer,Circuit>();
            for (Object value : list) {
                if (!(value instanceof Map<?,?> item) || !keys.equals(item.keySet())
                        || !(item.get("loopNo") instanceof Integer no) || !SIX.contains(no) || sorted.containsKey(no)
                        || !(item.get("enabled") instanceof Boolean flag))
                    throw invalid("回路号须为 1～6 且不能重复，请核对回路字段和启用状态");
                sorted.put(no,new Circuit(no,loopText(item,"alias",64),loopText(item,"location",128),flag,
                        loopText(item,"startPoint",100),loopText(item,"endPoint",100),loopText(item,"model",64),
                        loopText(item,"specification",100)));
            }
            return List.copyOf(sorted.values());
        }

        // 位置和回路的独立入口只替换目标字段，不能借此变更设备地址或覆盖其他资料。
        private void preserve(Equipment old) {
            body.putAll(Map.of("location",old.location(),"manufacturer",old.manufacturer(),"model",old.model(),
                    "owner",old.owner(),"phone",old.phone(),"siteAddress",old.siteAddress(),
                    "remarks",old.remarks(),"sort",old.sort()));
        }

        private List<Circuit> position(Equipment old) {
            if (!body.containsKey("location")) throw invalid("请提交安装位置，留空可清除");
            boolean loop = body.containsKey("loopNo");
            String location = field("location",loop ? 128 : 100,false);
            String address = body.containsKey("siteAddress") ? field("siteAddress",100,false) : old.siteAddress();
            preserve(old);
            if (!loop) {
                body.put("location",location);
                body.put("siteAddress",address);
                return old.loops();
            }
            int no = number("loopNo",1,6);
            if (old.loops().isEmpty()) throw invalid("该设备没有回路");
            return old.loops().stream().map(l -> l.loopNo()!=no ? l : new Circuit(no,l.alias(),location,l.enabled(),
                    l.startPoint(),l.endPoint(),l.model(),l.specification())).toList();
        }

        private void saveLoops(Connection c, long revision, List<Circuit> loops, Equipment old) throws SQLException {
            if (!table(c,"loop_profile")) throw unavailable();
            for (var l : loops) {
                var before = old == null ? null : old.loops().stream().filter(v -> v.loopNo()==l.loopNo())
                        .findFirst().orElseThrow(NetworkStore::unavailable);
                if (before == null) {
                    write(c,"INSERT INTO device_loop(device_id,loop_no,location,enabled) VALUES(?,?,?,?)",
                            id,l.loopNo(),l.location(),l.enabled()?1:0);
                } else if (!before.location().equals(l.location()) || before.enabled()!=l.enabled()) {
                    if (!l.enabled() && before.enabled() && old.activeAlarm() && !rows(c,
                            "SELECT loop_no FROM sim_alarm WHERE device_id=? AND loop_no=? AND active_key IS NOT NULL",
                            r -> r.getInt(1),id,l.loopNo()).isEmpty())
                        throw conflict("第 " + l.loopNo() + " 路仍有活动告警，不能停用");
                    write(c,"UPDATE device_loop SET location=?,enabled=? WHERE device_id=? AND loop_no=?",
                            l.location(),l.enabled()?1:0,id,l.loopNo());
                }
                saveProfile(c, revision, l);
            }
        }

        private void apply(Connection c, Inventory data, String trace) throws SQLException {
            if (!StationCatalog.validId(id) && !StationCatalog.generatedUuid(id))
                throw invalid("档案 ID 无效");
            var keys = new HashSet<>(Set.of("stationId", "revision"));
            if (kind.equals("loops")) keys.add("loops");
            else if (kind.equals("position")) {
                keys.add("location");
                keys.add(body.containsKey("loopNo") ? "loopNo" : "siteAddress");
            } else if (!deleting()) {
                keys.add("name");
                keys.add("code");
                keys.addAll(switch (kind) {
                    case "gateways" -> Set.of("port", "timeoutMs", "guardMs");
                    case "devices" -> Set.of("module","loops","gatewayId", "slave", "enabled", "location", "manufacturer", "model",
                            "owner", "phone", "siteAddress", "remarks", "sort");
                    default -> throw invalid("对象类型无效");
                });
            }
            if (!keys.containsAll(body.keySet())) throw invalid("包含不可修改的字段");
            String objectKind = kind.equals("position") || kind.equals("loops") ? "devices" : kind;
            var codes = new HashMap<String,String>();
            switch (objectKind) {
                case "gateways" -> data.gateways().forEach(g -> codes.put(g.id(), g.code()));
                case "devices" -> data.devices().forEach(d -> codes.put(d.id(), d.code()));
                default -> throw invalid("对象类型无效");
            }
            String code = body.containsKey("code") ? field("code",32,true) : codes.getOrDefault(id,id);
            if (!StationCatalog.validId(code)) throw invalid("编号限 1～32 位大写字母、数字、下划线或短横线，首位须为字母或数字");
            if (!adding()) codes.remove(id);
            if (codes.containsValue(code)) throw conflict("编号 " + code + " 已存在");
            var previous = data.devices().stream().filter(d -> d.id().equals(id)).findFirst().orElse(null);
            var circuits = List.<Circuit>of();
            String name = field("name",64,keys.contains("name"));
            String binding;
            boolean enabled = true;
            String action = method;
            switch (kind) {
                case "gateways" -> {
                    var old = data.gateways().stream().filter(g -> g.id().equals(id)).findFirst().orElse(null);
                    checkExisting(old != null);
                    String bus = old == null ? null : old.busId();
                    if (deleting()) {
                        var refs = data.devices().stream().filter(d -> id.equals(d.gatewayId())).map(Equipment::code).toList();
                        if (!refs.isEmpty()) throw conflict("请先处理网关下的设备 " + String.join("、", refs));
                        if (bus != null) {
                            if (!rows(c, "SELECT bus_id FROM acquisition_event WHERE bus_id=? LIMIT 1", r -> r.getString(1), bus).isEmpty())
                                throw conflict("该网关已有采集事件，需保留原记录");
                            write(c,"DELETE FROM bus WHERE bus_id=?",bus);
                        }
                        write(c,"DELETE FROM gateway WHERE gateway_id=?",id);
                        binding = old.key();
                    } else {
                        int port = number("port",1,65535);
                        int timeout = number("timeoutMs",1,data.expiryMs()-1);
                        int guard = number("guardMs",1,60000);
                        if (adding()) {
                            String prefix = "firetopic/" + id + "/";
                            write(c,"INSERT INTO gateway(gateway_id,station_id,gate_key,up_topic,down_topic) VALUES(?,?,?,?,?)",
                                    id,data.stationId(),id,prefix+"up",prefix+"down");
                        }
                        // bus 仅作为采集调度与历史外键，跟随网关在同一事务内维护。
                        if (bus == null) {
                            bus = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
                            write(c,"INSERT INTO bus(bus_id,gateway_id,port_no,timeout_ms,guard_ms) VALUES(?,?,?,?,?)",
                                    bus,id,port,timeout,guard);
                        } else {
                            if (old.port()!=port && data.devices().stream().anyMatch(d -> id.equals(d.gatewayId()) && d.history()))
                                throw conflict("网关下设备已有历史，不能更换串口");
                            write(c,"UPDATE bus SET port_no=?,timeout_ms=?,guard_ms=? WHERE bus_id=?",port,timeout,guard,bus);
                        }
                        binding = (adding()?id:old.key()) + "/" + port + " T=" + timeout + " G=" + guard;
                    }
                }
                case "devices", "loops", "position" -> {
                    var old = previous;
                    checkExisting(old != null);
                    String module = field("module",16,false);
                    if (!body.containsKey("module")) module = old == null ? "smoke" : old.module();
                    boolean current = module.equals("current");
                    if (!current && !module.equals("smoke")) throw invalid("设备模块无效");
                    if (old != null && !module.equals(old.module())) throw invalid("不允许切换设备模块");
                    if (!current && (kind.equals("loops") || body.containsKey("loops"))) throw invalid("极早期设备没有回路");
                    if (current && !table(c,"loop_profile")) throw unavailable();
                    if (kind.equals("loops") || kind.equals("position")) {
                        name = old.name();
                        enabled = old.enabled();
                        binding = old.gatewayId()+"/"+old.slave();
                        if (kind.equals("loops")) {
                            action = "LOOPS";
                            preserve(old);
                            circuits = parseLoops();
                        } else {
                            action = "POSITION";
                            circuits = position(old);
                            if (body.containsKey("loopNo")) binding += "/"+body.get("loopNo");
                        }
                    } else if (deleting()) {
                        if (old.activeAlarm()) throw conflict("设备存在活动告警，请先核实并等待恢复");
                        if (!old.enabled() && old.history()) throw conflict("该设备已停用，历史记录保留");
                        name = old.name();
                        if (old.history()) {
                            action = "DISABLE";
                            enabled = false;
                            preserve(old);
                            circuits = old.loops();
                        } else {
                            // 六个物理子项只允许在无历史的整机删除事务中一起移除。
                            for (var loop : old.loops())
                                write(c,"DELETE FROM device_loop WHERE device_id=? AND loop_no=?",id,loop.loopNo());
                            write(c,"DELETE FROM device WHERE device_id=? AND module=?",id,module);
                        }
                        binding = old.gatewayId()+"/"+old.slave();
                    } else {
                        String gatewayId = field("gatewayId",32,true);
                        var gateway = data.gateways().stream().filter(g -> g.id().equals(gatewayId)).findFirst()
                                .orElseThrow(() -> invalid("请选择本站网关"));
                        String bus = gateway.busId();
                        if (bus == null) throw invalid("请先在网关管理中配置串口");
                        int slave = number("slave",1,247);
                        if (!(body.getOrDefault("enabled", simulation) instanceof Boolean flag)) throw invalid("启用状态无效");
                        enabled = flag;
                        for (var d : data.devices()) if (!d.id().equals(id) && d.gatewayId().equals(gatewayId) && d.slave()==slave)
                            throw conflict("网关 " + gateway.code() + " 的从站 " + slave + " 已由 " + d.code() + " 占用");
                        if (old != null && old.history() && (!old.gatewayId().equals(gatewayId) || old.slave()!=slave))
                            throw conflict("已有历史，不能原地更换网关或从站，请停用原设备后另建档案");
                        if (old != null && old.activeAlarm() && !enabled) throw conflict("活动告警未恢复，不能停用");
                        if (adding()) write(c,"INSERT INTO device(device_id,bus_id,gateway_id,slave_addr,module,name,profile_version) VALUES(?,?,?,?,?,?,?)",
                                id,bus,gatewayId,slave,module,name,current ? CurrentReadPlan.VERSION : SmokeReadPlan.VERSION);
                        else write(c,"UPDATE device SET bus_id=?,gateway_id=?,slave_addr=?,name=? WHERE device_id=? AND module=?",bus,gatewayId,slave,name,id,module);
                        if (current) {
                            if (body.containsKey("loops")) circuits = parseLoops();
                            else if (adding()) circuits = SIX.stream().map(no -> new Circuit(no,"","",true,"","","","")).toList();
                            else circuits = old.loops();
                        }
                        binding = gatewayId + "/" + slave;
                    }
                }
                default -> throw invalid("对象类型无效");
            }
            String phone = field("phone",32,false);
            if (!phone.isEmpty() && !phone.matches("[+0-9 ()-]{5,32}")) throw invalid("联系电话格式无效");
            write(c, """
                    INSERT INTO network_change(revision,station_id,kind,object_id,business_code,action_name,display_name,binding_info,
                        enabled,location,manufacturer,model,owner_name,phone,site_address,remarks,sort_no,changed_at,changed_by,request_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,data.revision()+1,data.stationId(),objectKind,id,code,action,name,binding,enabled?1:0,field("location",100,false),
                    field("manufacturer",100,false),field("model",100,false),field("owner",100,false),phone,
                    field("siteAddress",100,false),field("remarks",256,false),body.containsKey("sort")?number("sort",0,999999):0,
                    System.currentTimeMillis(),StationActor.current(),trace);
            if (!circuits.isEmpty()) saveLoops(c,data.revision()+1,circuits,previous);
        }

        private void checkExisting(boolean exists) {
            if (adding() && exists) throw conflict("编号 " + id + " 已存在");
            if (!adding() && !exists) throw new ResponseStatusException(NOT_FOUND,"本站未找到 " + id);
        }

    }
}
