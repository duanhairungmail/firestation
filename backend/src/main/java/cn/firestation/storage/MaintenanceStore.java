package cn.firestation.storage;

import cn.firestation.station.StationCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static cn.firestation.storage.NetworkStore.rows;
import static cn.firestation.storage.NetworkStore.write;
import static org.springframework.http.HttpStatus.*;

/** 单站配置按版本追加。监测首页只读取已提交的内存快照，断库仍可显示采集状态。 */
@Component
public final class MaintenanceStore {
    public record Display(int refreshSeconds, int smokeSize, int currentSize, String view) {}
    public record Policy(int measurements, int alarms, int logs) {}
    public record Settings(String stationId, long version, Display display, Policy policy, long updatedAt,
                           int periodMs, int expiryMs) {}
    public record Impact(String key, String oldDate, String newDate, long total, long affected, Long earliest) {}
    public record Entry(String id, long at, String type, String actor, String action, String target, int status,
                        String requestId) {}

    private static final Logger logger = LoggerFactory.getLogger(MaintenanceStore.class);
    private final SampleStore db;
    private final AtomicReference<Settings> snapshot;
    private final String stationId;
    private final int period, expiry;
    private final boolean simulation;

    public MaintenanceStore(SampleStore db, StationCatalog catalog) {
        this.db = db;
        var config = catalog.config();
        stationId = config.id();
        simulation = config.simulation();
        period = config.periodMs();
        expiry = config.expiryMs();
        snapshot = new AtomicReference<>(new Settings(stationId, 0, new Display(2,8,6,"cards"),
                new Policy(6,6,6), 0, period, expiry));
        try { load(); }
        catch (ResponseStatusException unavailable) {
            logger.warn("未读取系统设置，首页使用默认值，请检查 10-maintenance.sql 及授权");
        }
    }

    public Settings current() { return snapshot.get(); }

    public Settings load() {
        try (var c = db.operationsConnection()) {
            var list = rows(c, "SELECT * FROM station_settings ORDER BY revision DESC LIMIT 1", r ->
                    new Settings(stationId, r.getLong("revision"), new Display(r.getInt("refresh_seconds"),
                            r.getInt("smoke_size"), r.getInt("current_size"), r.getString("view_mode")),
                            new Policy(r.getInt("measurements"),r.getInt("alarms"),r.getInt("logs")),
                            r.getLong("updated_at"),period,expiry));
            if (list.isEmpty()) throw unavailable();
            return snapshot.updateAndGet(old -> old.version() > list.getFirst().version() ? old : list.getFirst());
        } catch (SQLException e) { throw unavailable(); }
    }

    public static ResponseStatusException conflict() {
        return new ResponseStatusException(CONFLICT, "设置版本已变化，请重新读取后核对");
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "运维数据不可用，请检查站库、增量表和权限");
    }

    // 设置和对应操作日志必须同时落库。并发提交同一旧版本时，下一版主键只允许一笔成功。
    public Settings save(Settings base, Display d, Policy p, String trace) {
        var saved = new Settings(stationId,base.version()+1,d,p,System.currentTimeMillis(),period,expiry);
        try (var c = db.operationsConnection()) {
            c.setAutoCommit(false);
            try {
                write(c, "INSERT INTO station_settings VALUES (?,?,?,?,?,?,?,?,?,?)", saved.version(),
                        d.refreshSeconds(), d.smokeSize(), d.currentSize(), d.view(),
                        p.measurements(), p.alarms(), p.logs(), saved.updatedAt(), trace);
                boolean retention = !base.policy().equals(p);
                String summary = retention ? "测量/告警/日志 " + p.measurements()+"/"+p.alarms()+"/"+p.logs()+" 月"
                        : d.refreshSeconds()+" 秒 · "+d.smokeSize()+"/"+d.currentSize()+" 台 · "+(d.view().equals("list")?"台账":"卡片");
                append(c, trace, "操作", StationActor.current(), retention ? "保存保留策略" : "保存系统设置",
                        "v"+saved.version()+" · "+summary, 200);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            if (e.getErrorCode()==1062 || "23505".equals(e.getSQLState())) throw conflict();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "保存结果未核实，请重新读取设置");
        }
        snapshot.updateAndGet(old -> old.version() > saved.version() ? old : saved);
        return saved;
    }

    static void append(Connection c, String trace, String type, String actor, String action,
                               String target, int status) throws SQLException {
        write(c,"INSERT INTO station_log VALUES (?,?,?,?,?,?,?)", trace, System.currentTimeMillis(),
                type,actor,action,target,status);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void started() {
        record(UUID.randomUUID().toString(),"运行","系统","站端启动",stationId,0);
    }

    // 已结束的业务请求不能因记录失败被误报为未执行。断库时仍在本地保留可关联的追踪号。
    public void record(String trace, String type, String actor, String action, String target, int status) {
        try (var c = db.operationsConnection()) {
            append(c,trace,type,actor,action,target,status);
        } catch (SQLException e) {
            logger.warn("运维日志未落库 requestTraceId={} action={} status={}",trace,action,status);
        }
    }

    // 运行日志直接引用采集端的异常汇总，避免复制样本和每轮成功轮询。来源前缀区分同毫秒事件。
    private static final String LOGS = """
            SELECT CONCAT('s',request_id) AS row_id,logged_at,category,actor,action_name,target_name,http_status,request_id
              FROM station_log
            UNION ALL
            SELECT CONCAT('a',event_id),started_at,'运行','系统',CONCAT('采集 · ',reason),bus_id,0,COALESCE(request_id,event_id)
              FROM acquisition_event
            """;
    private static final String PERIPHERAL_LOGS = """
            UNION ALL
            SELECT CONCAT('p',issue_id),started_at,'运行','系统',CONCAT('外设 · ',reason),bus_id,0,COALESCE(request_id,issue_id)
              FROM peripheral_issue
            """;

    public List<Entry> logs(long from, long to, String type, String keyword, long before, String id, int limit) {
        String sql = "SELECT * FROM ("+LOGS+(simulation ? PERIPHERAL_LOGS : "")+") events WHERE logged_at>=? AND logged_at<?";
        var args = new ArrayList<Object>(List.of(from,to));
        if (type != null) {
            sql += " AND category=?";
            args.add(type);
        }
        if (keyword != null) {
            sql += " AND POSITION(LOWER(?) IN LOWER(CONCAT(actor,' ',action_name,' ',target_name,' ',http_status,' ',request_id)))>0";
            args.add(keyword);
        }
        if (id != null) {
            sql += " AND (logged_at<? OR (logged_at=? AND row_id<?))";
            Collections.addAll(args,before,before,id);
        }
        sql += " ORDER BY logged_at DESC,row_id DESC LIMIT ?";
        args.add(limit);
        try (var c = db.operationsConnection()) {
            return rows(c,sql,r -> new Entry(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),
                    r.getString(5),r.getString(6),r.getInt(7),r.getString(8)), args.toArray());
        } catch (SQLException e) { throw unavailable(); }
    }

    // 按站端自然日回推整月。这里仅统计新旧边界之间的数据，绝不修改采集、告警或日志。
    public List<Impact> preview(Policy old, Policy draft, LocalDate day) {
        try (var c = db.operationsConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            var items = List.of(
                    impact(c, "measurements", day, old.measurements(), draft.measurements(),
                            simulation ? new String[]{"sample_batch.received_at","peripheral_sample.received_at"}
                                    : new String[]{"sample_batch.received_at"}),
                    impact(c, "alarms", day, old.alarms(), draft.alarms(),
                            simulation ? new String[]{"sim_alarm.first_at","meter_alarm.started_at"} : new String[0]),
                    impact(c, "logs", day, old.logs(), draft.logs(),
                            simulation ? new String[]{"station_log.logged_at","acquisition_event.started_at","peripheral_issue.started_at"}
                                    : new String[]{"station_log.logged_at","acquisition_event.started_at"}));
            c.commit();
            return items;
        } catch (SQLException e) { throw unavailable(); }
    }

    private static Impact impact(Connection c, String key, LocalDate day, int old, int months, String... sources) throws SQLException {
        var a = day.minusMonths(old);
        var b = day.minusMonths(months);
        if (sources.length == 0) return new Impact(key,a.toString(),b.toString(),0,0,null);
        long start = a.atStartOfDay().toInstant(ZoneOffset.ofHours(8)).toEpochMilli();
        long end = b.atStartOfDay().toInstant(ZoneOffset.ofHours(8)).toEpochMilli();
        // 每个源表先汇总一行，避免把所有历史时间戳合并到临时表。表名和列名仅来自上面的固定清单。
        var parts = new StringJoiner(" UNION ALL ");
        var args = new ArrayList<Long>();
        for (String source : sources) {
            String table = source.substring(0,source.indexOf('.'));
            parts.add("SELECT COUNT(*) AS n,COUNT(CASE WHEN "+source+">=? AND "+source+"<? THEN 1 END) AS hits,"
                    +"MIN("+source+") AS earliest FROM "+table);
            args.add(Math.min(start,end));
            args.add(Math.max(start,end));
        }
        return rows(c,"SELECT SUM(n),SUM(hits),MIN(earliest) FROM ("+parts+") totals",
                r -> new Impact(key,a.toString(),b.toString(),r.getLong(1),r.getLong(2),r.getObject(3,Long.class)),
                args.toArray()).getFirst();
    }
}
