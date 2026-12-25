package cn.firestation.storage;

import cn.firestation.station.StationConfig.Device;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.sql.*;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

/** 模拟站单进程独占一套库。确认、恢复按行加锁，只改各自动作负责的字段。 */
@Component
@ConditionalOnProperty(name="simulation.operations-enabled", havingValue="true")
public final class OperationStore {
    private final SampleStore store;
    private final boolean configured;
    private final String eventSelect;
    public record Alarm(String alarmId, String deviceId, String module, int loopNo, String location,
                        String type, String ruleVersion, long firstAt, long lastAt, long occurrences,
                        String lastBatch, String lastFrame, Long confirmedAt, String confirmedBy, Long recoveredAt,
                        String ruleId, String templateId, Integer threshold, String content, boolean sound) {}
    public record Change(String kind, long at, String actor, String requestId, String evidence) {}
    public record Control(String requestId, String deviceId, String action, String actor, long startedAt,
                          Long finishedAt, String outcome, String requestFrame, String responseFrame) {}
    public record Signal(int loop, String type) {}
    public record Filter(String device, Integer loop, long from, long to, String view) {}
    public record Stats(String deviceId, long total, long active, long unconfirmed) {}

    public OperationStore(SampleStore store) {
        this.store = store;
        configured = store.hasAlarmConfig();
        // 未安装增量表的旧库仍可接收、查询和确认原有告警。
        eventSelect = configured ? """
                SELECT a.*,s.rule_id,s.template_id,s.threshold,s.content,s.sound_enabled
                FROM sim_alarm a LEFT JOIN alarm_snapshot s ON s.alarm_id=a.alarm_id
                """ : "SELECT * FROM sim_alarm a ";
        // 进程退出前可能已发布，启动后不根据旧请求重新执行。
        tx(c -> update(c, "UPDATE sim_control SET outcome='UNKNOWN',finished_at=? WHERE outcome='PENDING'",
                System.currentTimeMillis()));
    }

    private interface Work<T> { T run(Connection c) throws SQLException; }
    private interface Read<T> { T row(ResultSet rs) throws SQLException; }

    private <T> T tx(Work<T> work) {
        try (var c = store.operationsConnection()) {
            c.setAutoCommit(false);
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException unavailable) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "模拟操作存储不可用");
        }
    }

    private static void bind(PreparedStatement p, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (var p = c.prepareStatement(sql)) {
            bind(p, args);
            return p.executeUpdate();
        }
    }

    private static <T> List<T> query(Connection c, String sql, Read<T> read, Object... args) throws SQLException {
        try (var p = c.prepareStatement(sql)) {
            bind(p, args);
            try (var rs = p.executeQuery()) {
                var rows = new ArrayList<T>();
                while (rs.next()) rows.add(read.row(rs));
                return rows;
            }
        }
    }

    private Alarm alarm(ResultSet r) throws SQLException {
        return new Alarm(r.getString("alarm_id"), r.getString("device_id"), r.getString("module"),
                r.getInt("loop_no"), r.getString("location"), r.getString("alarm_type"), r.getString("rule_version"),
                r.getLong("first_at"), r.getLong("last_at"), r.getLong("occurrences"), r.getString("last_batch"),
                r.getString("last_frame"), r.getObject("confirmed_at", Long.class), r.getString("confirmed_by"),
                r.getObject("recovered_at", Long.class), configured ? r.getString("rule_id") : null,
                configured ? r.getString("template_id") : null, configured ? r.getObject("threshold", Integer.class) : null,
                configured ? r.getString("content") : null,
                !configured || r.getString("rule_id") == null || r.getBoolean("sound_enabled"));
    }

    private static void log(Connection c, String id, String kind, long at, String actor, String request, String raw)
            throws SQLException {
        update(c, "INSERT INTO sim_alarm_log(alarm_id,change_kind,changed_at,actor,request_id,evidence) VALUES(?,?,?,?,?,?)",
                id, kind, at, actor, request, raw);
    }

    /** 一次完整响应对应一笔事务。只在同设备的有效全量状态中判定消失的事件。 */
    public void observe(Device device, Set<Signal> signals, String batch, String raw, long now) {
        tx(c -> {
            var previous = query(c, "SELECT alarm_id,loop_no,alarm_type FROM sim_alarm WHERE device_id=? AND active_key IS NOT NULL FOR UPDATE",
                    r -> Map.entry(r.getString(1), new Signal(r.getInt(2), r.getString(3))), device.id());
            Set<Signal> remaining = new HashSet<>(signals);
            for (var event : previous) {
                if (remaining.remove(event.getValue())) {
                    update(c, """
                        UPDATE sim_alarm SET last_at=?,occurrences=occurrences+1,last_batch=?,last_frame=?
                        WHERE alarm_id=? AND last_batch<>?
                        """, now, batch, raw, event.getKey(), batch);
                } else {
                    update(c, "UPDATE sim_alarm SET active_key=NULL,recovered_at=? WHERE alarm_id=?", now, event.getKey());
                    log(c, event.getKey(), "RECOVER", now, "simulator", batch, raw);
                }
            }
            // 新事件保存发生时的位置。后续移动设备不重写原告警，未升级的站库仍可告警。
            String deviceLocation = null;
            if (!remaining.isEmpty() && NetworkStore.table(c, "network_change")) {
                var locations = query(c, """
                        SELECT location FROM network_change WHERE kind='devices' AND object_id=?
                        ORDER BY revision DESC LIMIT 1
                        """, r -> r.getString(1), device.id());
                if (!locations.isEmpty() && !locations.getFirst().isBlank()) deviceLocation = locations.getFirst();
            }
            for (Signal signal : remaining) {
                String key = device.id() + "/" + signal.loop + "/" + signal.type;
                String id = UUID.randomUUID().toString();
                String location = deviceLocation;
                if (signal.loop > 0) {
                    var loops = query(c, "SELECT location FROM device_loop WHERE device_id=? AND loop_no=? AND enabled=1",
                            r -> r.getString(1), device.id(), signal.loop);
                    if (loops.isEmpty()) continue;
                    location = loops.getFirst();
                }
                var policy = configured ? AlarmConfigStore.policy(c, device.id(), signal) : null;
                update(c, """
                    INSERT INTO sim_alarm(alarm_id,active_key,device_id,module,loop_no,location,alarm_type,
                      rule_version,first_at,last_at,occurrences,last_batch,last_frame)
                    VALUES(?,?,?,?,?,?,?,?,?,?,1,?,?)
                    """, id, key, device.id(), device.module(), signal.loop, location, signal.type,
                        policy == null ? "SIM-OPS-1" : policy.version(), now, now, batch, raw);
                if (policy != null) {
                    update(c, """
                            INSERT INTO alarm_snapshot(alarm_id,rule_id,template_id,threshold,content,sound_enabled)
                            VALUES(?,?,?,?,?,?)
                            """, id, policy.ruleId(), policy.templateId(), policy.threshold(), policy.content(), policy.sound() ? 1 : 0);
                }
                log(c, id, "OPEN", now, "simulator", batch, raw);
            }
            return null;
        });
    }

    private Alarm find(Connection c, String id, boolean lock) throws SQLException {
        if (lock) query(c, "SELECT alarm_id FROM sim_alarm WHERE alarm_id=? FOR UPDATE", r -> r.getString(1), id);
        var rows = query(c, eventSelect + " WHERE a.alarm_id=?", this::alarm, id);
        if (rows.isEmpty()) throw new ResponseStatusException(NOT_FOUND);
        return rows.getFirst();
    }

    public Alarm confirm(String id, String trace) {
        return tx(c -> {
            var current = find(c, id, true);
            if (current.confirmedAt != null) return current;
            long now = System.currentTimeMillis();
            update(c, "UPDATE sim_alarm SET confirmed_at=?,confirmed_by=? WHERE alarm_id=?", now, StationActor.current(), id);
            log(c, id, "CONFIRM", now, StationActor.current(), trace, null);
            return find(c, id, false);
        });
    }

    public Map<String, Object> detail(String id) {
        return tx(c -> Map.of("alarm", find(c, id, false), "changes", query(c,
                "SELECT * FROM sim_alarm_log WHERE alarm_id=? ORDER BY changed_at,change_kind",
                r -> new Change(r.getString("change_kind"), r.getLong("changed_at"), r.getString("actor"),
                        r.getString("request_id"), r.getString("evidence")), id)));
    }

    private static String where(Filter filter, List<Object> values) {
        String sql = " WHERE first_at>=? AND first_at<?";
        values.add(filter.from);
        values.add(filter.to);
        if (filter.device != null) {
            sql += " AND device_id=?";
            values.add(filter.device);
        }
        if (filter.loop != null) {
            sql += " AND loop_no=?";
            values.add(filter.loop);
        }
        return sql + switch (filter.view) {
            case "active" -> " AND recovered_at IS NULL";
            case "unconfirmed" -> " AND confirmed_at IS NULL";
            default -> "";
        };
    }

    public record AlarmSnapshot(List<Alarm> active, long unconfirmed) {}

    // 已恢复的事件仍可能未确认。两次普通读必须共享同一快照，不能用活动数代替版本。
    public AlarmSnapshot snapshot() {
        return tx(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            long unconfirmed = query(c, "SELECT COUNT(*) FROM sim_alarm WHERE confirmed_at IS NULL",
                    r -> r.getLong(1)).getFirst();
            var active = query(c, eventSelect + " WHERE recovered_at IS NULL ORDER BY first_at DESC,a.alarm_id DESC",
                    this::alarm);
            return new AlarmSnapshot(active, unconfirmed);
        });
    }

    public List<Alarm> alarms(Filter filter, int limit, long offset) {
        var args = new ArrayList<>();
        String clause = where(filter, args);
        args.add(limit);
        args.add(offset);
        return tx(c -> query(c, eventSelect + clause + " ORDER BY first_at DESC,a.alarm_id DESC LIMIT ? OFFSET ?",
                this::alarm, args.toArray()));
    }

    /** 先按模块和协议支持的告警类型筛选，再统计和分页，避免另一模块挤占页内条数。 */
    public record PartnerAlarm(Alarm event, String openingFrame) {}
    public record PartnerPage(long total, List<PartnerAlarm> items) {}
    public PartnerPage partnerAlarms(String module, Filter filter, int limit, long offset) {
        var args = new ArrayList<>();
        String clause = where(filter,args) + " AND a.module=? AND " +
                ("smoke".equals(module) ? "a.alarm_type IN ('SMOKE_LEVEL_1','SMOKE_LEVEL_2','SMOKE_LEVEL_3','SMOKE_LEVEL_4','SMOKE_LEVEL_5')"
                        : "(a.alarm_type='CURRENT_LIMIT' OR a.alarm_type LIKE 'FAULT%')");
        args.add(module);
        return tx(c -> {
            long total = query(c,"SELECT COUNT(*) FROM sim_alarm a"+clause,r -> r.getLong(1),args.toArray()).getFirst();
            args.add(limit);
            args.add(offset);
            // 事件存续期间 last_frame 会更新，发生值必须读取首次 OPEN 留存的原帧。
            String statement = "SELECT ev.*,l.evidence AS opening_frame FROM (" + eventSelect + clause +
                    " ORDER BY a.first_at DESC,a.alarm_id DESC LIMIT ? OFFSET ?) ev" +
                    " LEFT JOIN sim_alarm_log l ON l.alarm_id=ev.alarm_id AND l.change_kind='OPEN'" +
                    " ORDER BY ev.first_at DESC,ev.alarm_id DESC";
            return new PartnerPage(total,query(c,statement,
                    r -> new PartnerAlarm(alarm(r),r.getString("opening_frame")),args.toArray()));
        });
    }

    public List<Stats> stats(Filter filter) {
        var args = new ArrayList<>();
        String clause = where(filter, args);
        return tx(c -> query(c, """
                SELECT device_id, COUNT(*), SUM(CASE WHEN recovered_at IS NULL THEN 1 ELSE 0 END),
                SUM(CASE WHEN confirmed_at IS NULL THEN 1 ELSE 0 END) FROM sim_alarm
                """ + clause + " GROUP BY device_id ORDER BY device_id",
                r -> new Stats(r.getString(1), r.getLong(2), r.getLong(3), r.getLong(4)), args.toArray()));
    }

    private static Control control(ResultSet r) throws SQLException {
        return new Control(r.getString("request_id"), r.getString("device_id"), r.getString("command_name"),
                r.getString("actor"), r.getLong("started_at"), r.getObject("finished_at", Long.class),
                r.getString("outcome"), r.getString("request_frame"), r.getString("response_frame"));
    }

    public Control control(String request) {
        var records = tx(c -> query(c, "SELECT * FROM sim_control WHERE request_id=?", OperationStore::control, request));
        return records.isEmpty() ? null : records.getFirst();
    }

    public List<Control> controls(String device, int limit, long offset) {
        return tx(c -> query(c, "SELECT * FROM sim_control WHERE device_id=? ORDER BY started_at DESC,request_id DESC LIMIT ? OFFSET ?",
                OperationStore::control, device, limit, offset));
    }

    public void begin(String id, String device, String action, String frame) {
        tx(c -> update(c, """
                INSERT INTO sim_control(request_id,device_id,command_name,actor,started_at,outcome,request_frame)
                VALUES(?,?,?,?,?,'PENDING',?)
                """, id, device, action, StationActor.current(), System.currentTimeMillis(), frame));
    }

    public Control finish(String id, String outcome, String response) {
        tx(c -> update(c, "UPDATE sim_control SET outcome=?,response_frame=?,finished_at=? WHERE request_id=? AND outcome='PENDING'",
                outcome, response, System.currentTimeMillis(), id));
        return control(id);
    }
}
