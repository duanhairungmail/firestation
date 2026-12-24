package cn.firestation.storage;

import cn.firestation.acquisition.DecodedFrame;
import cn.firestation.acquisition.PollCoordinator;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig.Bus;
import cn.firestation.station.StationConfig.Device;
import cn.firestation.storage.SampleWriter.Receipt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.sql.*;
import java.util.*;

import static cn.firestation.storage.NetworkStore.rows;
import static cn.firestation.storage.NetworkStore.write;
import static org.springframework.http.HttpStatus.*;

/** 模拟专线由安装开关启用。主题、地址和设备号均在普通设备可配置范围之外独立登记。 */
@Component
public final class PeripheralStore implements PollWriter {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static Bus line(String name, Device... devices) {
        String key = "sim_" + name;
        return new Bus(key, key, 1, "firetopic/"+key+"/up", "firetopic/"+key+"/down", List.of(devices));
    }
    public static final List<Bus> BUSES = List.of(
            line("meter", new Device("DC:1","dc",1,"SIM-U32-1",List.of(),"DJSU2108"),
                          new Device("AC:2","ac",2,"SIM-U32-1",List.of(),"DDSU2108")),
            line("io", new Device("IO:1","io",1,"SIM-COIL-1",List.of(),"JY-DAM0404")));
    public static final List<ReadPlan> PLANS = BUSES.stream().flatMap(b -> b.devices().stream()
            .map(d -> new ReadPlan(b.id(), d, ReadPlan.Block.valueOf(d.module().toUpperCase(Locale.ROOT))))).toList();

    private final SampleStore db;
    private final boolean enabled;
    private final int expiry;

    public PeripheralStore(SampleStore db, StationCatalog catalog,
                           @Value("${simulation.peripherals-enabled:false}") boolean enabled) {
        this.db = db;
        this.enabled = enabled;
        expiry = catalog.config().expiryMs();
        if (enabled) verify();
    }

    public boolean enabled() { return enabled; }

    private interface Work<T> { T run(Connection c) throws SQLException; }

    private <T> T transaction(Work<T> work) {
        try (var c = db.operationsConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("外设存储不可用，请检查 09-peripherals 表和授权",e);
        }
    }

    @Override public void verify() {
        transaction(c -> {
            for (String table : List.of("peripheral_sample","peripheral_issue","meter_alarm","io_link"))
                rows(c,"SELECT * FROM "+table+" WHERE 1=0",r -> true);
            for (var plan : PLANS) state(c,plan.device().module(),false);
            return null;
        });
    }

    private record State(long seq, long count, String interruption, String activeId, String smoke, String current, long revision) {}
    private static State state(Connection c, String kind, boolean lock) throws SQLException {
        return rows(c,"SELECT * FROM peripheral_state WHERE kind=?" + (lock ? " FOR UPDATE" : ""),
                r -> new State(r.getLong("latest_seq"),r.getLong("low_count"),r.getString("interrupted"),
                        r.getString("active_id"),r.getString("smoke_view"),r.getString("current_view"),r.getLong("revision")),
                kind).getFirst();
    }

    @Override public long maxSequence(String device, String block) {
        return transaction(c -> state(c,block.toLowerCase(Locale.ROOT),false).seq());
    }

    @Override public void interrupted(String kind, String reason) {
        if ("io".equals(kind)) return;
        transaction(c -> {
            write(c,"UPDATE peripheral_state SET interrupted=? WHERE kind=?",reason,kind);
            return null;
        });
    }

    @Override public void event(SampleWriter.Event e) {
        transaction(c -> {
            if (e.busId().equals("sim_meter") && "DISCONNECTED".equals(e.reason())) {
                for (var kind : List.of("dc","ac"))
                    write(c,"UPDATE peripheral_state SET interrupted=? WHERE kind=?",e.reason(),kind);
            }
            if (rows(c,"SELECT issue_id FROM peripheral_issue WHERE issue_id=?",r -> true,e.eventId()).isEmpty())
                write(c,"INSERT INTO peripheral_issue VALUES (?,?,?,?,?,?,?)",e.eventId(),e.busId(),e.requestId(),
                        e.reason(),e.startedAt(),e.endedAt(),e.count());
            return null;
        });
    }

    private static Receipt existing(Connection c, Sample s, State state) throws SQLException {
        return rows(c,"SELECT kind,sample_id,block_seq FROM peripheral_sample WHERE request_id=?",r -> {
            if (!s.module().equals(r.getString(1)) || !s.sampleId().equals(r.getString(2)) || s.blockSeq()!=r.getLong(3))
                throw new IllegalArgumentException("外设请求批次不一致");
            return new Receipt(s.sampleId(),s.blockSeq()==state.seq());
        },s.requestId()).stream().findFirst().orElse(null);
    }

    @Override public Receipt reconcile(Sample s) {
        return transaction(c -> existing(c,s,state(c,s.module(),false)));
    }

    @Override public Receipt commit(DecodedFrame frame) {
        var s = frame.sample();
        String kind = s.module();
        var plan = PLANS.stream().filter(p -> p.device().id().equals(s.deviceId()) && p.busId().equals(s.busId())
                && p.device().module().equals(kind) && p.block().name().equals(s.block())).findFirst().orElseThrow();
        return transaction(c -> {
            // 以物理表行锁串行化。指针、计数、首次事件和恢复与样本同事务提交。
            var prior = state(c,kind,true);
            if (s.blockSeq() <= prior.seq()) {
                var receipt = existing(c,s,prior);
                if (receipt == null) throw new IllegalArgumentException("旧序号");
                return receipt;
            }
            String gap = prior.interruption();
            if (prior.seq()>0 && !kind.equals("io")) {
                var reason = rows(c,"SELECT run_id,received_at,payload FROM peripheral_sample WHERE kind=? AND block_seq=?", r -> {
                    if (!s.runId().equals(r.getString(1))) return "RESTART";
                    if (s.blockSeq()>prior.seq()+1 || s.receivedAt()-r.getLong(2)>expiry) return "GAP";
                    // 将本轮低压序列里发生过的中断保留到触发事件的那一批。
                    return prior.count()>0 ? reading(r).interruption() : "";
                },kind,prior.seq()).getFirst();
                if (gap.isEmpty()) gap = reason;
                else if ("RESTART".equals(reason)) gap += " / RESTART";
            }
            var batch = PeripheralReading.decode(frame,plan.device().model(),prior.count(),gap);
            write(c,"INSERT INTO peripheral_sample VALUES (?,?,?,?,?,?,?)",kind,s.blockSeq(),s.sampleId(),
                    s.requestId(),s.runId(),s.receivedAt(),JSON.writeValueAsString(batch));
            String active = prior.activeId();
            if (batch.opened() && active==null) {
                active = s.sampleId();
                write(c,"INSERT INTO meter_alarm(alarm_id,kind,started_at) VALUES (?,?,?)",active,kind,s.receivedAt());
            } else if (active!=null && batch.lowCount()==0) {
                write(c,"UPDATE meter_alarm SET recovered_at=? WHERE alarm_id=?",s.receivedAt(),active);
                active = null;
            }
            write(c,"UPDATE peripheral_state SET latest_seq=?,low_count=?,active_id=?,interrupted='' WHERE kind=?",
                    s.blockSeq(),batch.lowCount(),active,kind);
            return new Receipt(s.sampleId(),true);
        });
    }

    private static PeripheralReading reading(ResultSet r) throws SQLException {
        return JSON.readValue(r.getString("payload"),PeripheralReading.class);
    }

    public record Alarm(String alarmId, long startedAt, Long recoveredAt, Long confirmedAt, String confirmedBy,
                        PeripheralReading trigger) {}
    private static Alarm alarm(ResultSet r) throws SQLException {
        return new Alarm(r.getString("alarm_id"),r.getLong("started_at"),r.getObject("recovered_at",Long.class),
                r.getObject("confirmed_at",Long.class),r.getString("confirmed_by"),reading(r));
    }

    public record Latest(String type, String deviceId, String model, String bus, int slave, String view,
                         long revision, String quality, long remainingMs, Long lastAttemptAt, PeripheralReading batch, Alarm alarm,
                         List<Link> links) {}

    public List<Latest> latest(String module, PollCoordinator.Status status) {
        return transaction(c -> {
            var result = new ArrayList<Latest>();
            for (var p : PLANS) {
                var d = p.device();
                String kind = d.module();
                State st = state(c,kind,false);
                String view = "smoke".equals(module) ? st.smoke() : st.current();
                boolean bound = view.equals("bound");
                var batch = !bound || st.seq()==0 ? null : rows(c,
                        "SELECT payload FROM peripheral_sample WHERE kind=? AND block_seq=?",
                        PeripheralStore::reading,kind,st.seq()).getFirst();
                var alarm = !bound || st.activeId()==null ? null : rows(c,
                        "SELECT a.*,s.payload FROM meter_alarm a JOIN peripheral_sample s ON s.sample_id=a.alarm_id WHERE a.alarm_id=?",
                        PeripheralStore::alarm,st.activeId()).getFirst();
                var observation = status.observations().get(p);
                String quality;
                if (!bound) quality = "UNBOUND";
                else if (!status.connected()) quality = "OFFLINE";
                else if (status.pausedBuses().contains(p.busId())) quality = "STORAGE";
                else if (observation==null) quality = "WAIT";
                else if (observation.failure()!=null) quality = observation.failure();
                else if (batch==null) quality = observation.lastResult();
                else quality = batch.sampleId().equals(status.fresh().get(p)) ? "FRESH" : "STALE";
                long remaining = quality.equals("FRESH") ? Math.max(0,expiry-observation.ageMs()) : 0;
                result.add(new Latest(kind,d.id(),d.model(),p.busId(),d.slave(),view,st.revision(),quality,remaining,
                        observation==null || !bound ? null : observation.lastAttemptAt(),batch,alarm,
                        bound && kind.equals("io") ? links(c) : List.of()));
            }
            return result;
        });
    }

    public record Page(long total, long ceiling, List<?> items) {}
    public Page history(String kind, boolean alarms, long from, long to, boolean asc, long page, int size, long ceiling) {
        return transaction(c -> {
            long upper = Math.min(ceiling,state(c,kind,false).seq());
            String join = alarms ? " JOIN meter_alarm a ON a.alarm_id=s.sample_id" : "";
            String where = " FROM peripheral_sample s"+join+" WHERE s.kind=? AND s.received_at>=? AND s.received_at<? AND s.block_seq<=?";
            long total = rows(c,"SELECT COUNT(*)"+where,r -> r.getLong(1),kind,from,to,upper).getFirst();
            String direction = asc ? " ASC" : " DESC";
            String sql = (alarms ? "SELECT a.*,s.payload" : "SELECT s.payload")+where+
                    " ORDER BY s.received_at"+direction+",s.block_seq"+direction+" LIMIT ? OFFSET ?";
            var items = rows(c,sql,r -> alarms ? alarm(r) : reading(r),kind,from,to,upper,size,(page-1)*size);
            return new Page(total,upper,items);
        });
    }

    /** V1.1 只指定电表类型，一次确认该表已有的未确认历史，不复位硬件或改变低压状态。 */
    public void confirmHistory(String kind) {
        transaction(c -> {
            // 和引用关系变更、低压事件建档共用行锁。进入事务后再次确认本站绑定。
            if (!"bound".equals(state(c,kind,true).smoke())) throw new ResponseStatusException(FORBIDDEN);
            try (var p = c.prepareStatement("UPDATE meter_alarm SET confirmed_at=?,confirmed_by='partner' WHERE kind=? AND confirmed_at IS NULL")) {
                p.setLong(1,System.currentTimeMillis());
                p.setString(2,kind);
                p.executeUpdate();
            }
            return null;
        });
    }

    public Alarm confirm(String kind, String id) {
        return transaction(c -> {
            String sql = "SELECT a.*,s.payload FROM meter_alarm a JOIN peripheral_sample s ON s.sample_id=a.alarm_id WHERE a.kind=? AND a.alarm_id=?";
            // 只锁定允许更新的事件行。原始批次表仅具备追加和读取权限。
            boolean confirmed = rows(c,"SELECT confirmed_at FROM meter_alarm WHERE kind=? AND alarm_id=? FOR UPDATE",
                    r -> r.getObject(1)!=null,kind,id).stream().findFirst()
                    .orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"没有此电表事件"));
            if (!confirmed)
                write(c,"UPDATE meter_alarm SET confirmed_at=?,confirmed_by=? WHERE alarm_id=?",System.currentTimeMillis(),StationActor.current(),id);
            return rows(c,sql,PeripheralStore::alarm,kind,id).getFirst();
        });
    }

    private static void check(State state, long revision) {
        if (state.revision()!=revision) throw new ResponseStatusException(CONFLICT,"共享档案已变更，请重新读取");
    }

    public void visibility(String kind, String module, String view, long revision) {
        transaction(c -> {
            check(state(c,kind,true),revision);
            String col = module.equals("smoke") ? "smoke_view" : "current_view";
            write(c,"UPDATE peripheral_state SET "+col+"=?,revision=revision+1 WHERE kind=?",view,kind);
            return null;
        });
    }

    public record Link(String deviceId, int loop, String signal, int channel) {}
    public record Bindings(long revision, List<Link> links) {}

    private static List<Link> links(Connection c) throws SQLException {
        return rows(c,"SELECT * FROM io_link WHERE channel_no>0 ORDER BY channel_no,device_id,loop_no,signal_type",
                r -> new Link(r.getString("device_id"),r.getInt("loop_no"),r.getString("signal_type"),r.getInt("channel_no")));
    }

    public Bindings bindings() {
        return transaction(c -> new Bindings(state(c,"io",false).revision(),links(c)));
    }

    /** 只替换预览通道的一类事件。零表示解除站内关系，绝不排入设备控制队列。 */
    public Bindings save(long revision, int channel, String signal, List<Link> targets, boolean preview) {
        return transaction(c -> {
            check(state(c,"io",true),revision);
            var next = new ArrayList<Link>();
            for (var old : links(c)) {
                if (old.channel()==channel && old.signal().equals(signal)) {
                    if (!preview && !targets.contains(old))
                        write(c,"UPDATE io_link SET channel_no=0 WHERE device_id=? AND loop_no=? AND signal_type=?",
                                old.deviceId(),old.loop(),signal);
                } else {
                    if (targets.contains(new Link(old.deviceId(),old.loop(),old.signal(),channel)))
                        throw new ResponseStatusException(CONFLICT,old.deviceId()+" 同一事件已绑定通道 "+old.channel());
                    next.add(old);
                }
            }
            next.addAll(targets);
            if (preview) return new Bindings(revision,next);
            for (var l : targets) {
                var prior = rows(c,"SELECT channel_no FROM io_link WHERE device_id=? AND loop_no=? AND signal_type=?",
                        r -> r.getInt(1),l.deviceId(),l.loop(),signal);
                if (prior.isEmpty()) write(c,"INSERT INTO io_link VALUES (?,?,?,?)",l.deviceId(),l.loop(),signal,channel);
                else if (prior.getFirst()!=channel)
                    write(c,"UPDATE io_link SET channel_no=? WHERE device_id=? AND loop_no=? AND signal_type=?",
                            channel,l.deviceId(),l.loop(),signal);
            }
            write(c,"UPDATE peripheral_state SET revision=revision+1 WHERE kind='io'");
            return new Bindings(revision+1,links(c));
        });
    }
}
