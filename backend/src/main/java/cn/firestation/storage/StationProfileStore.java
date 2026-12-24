package cn.firestation.storage;

import cn.firestation.station.StationCatalog;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;

import static org.springframework.http.HttpStatus.*;

/** 站点资料独立于采集配置。每次保存只追加一行，档案和操作记录一并提交。 */
@Component
public final class StationProfileStore {
    public record Fields(String name, String code, String address, String server, String mqtt, String user) {}
    public record Profile(String stationId, long revision, Fields fields, Long updatedAt, String updatedBy) {}

    private final SampleStore store;
    private final String stationId;
    private final AtomicReference<Profile> snapshot;

    public StationProfileStore(SampleStore store, StationCatalog catalog) {
        this.store = store;
        stationId = catalog.config().id();
        snapshot = new AtomicReference<>(new Profile(stationId, 0,
                new Fields(stationId, stationId, "", "", "", ""), null, null));
        // 旧库尚未装增量表时保留监测入口，管理页重新读取时明确报告不可用。
        try {
            load();
        } catch (ResponseStatusException unavailable) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("站点档案未加载，请检查 05-station-profile.sql 和读取权限");
        }
    }

    public Profile current() { return snapshot.get(); }

    // 延迟到达的读取结果不能覆盖已经提交的更高版本。
    private Profile publish(Profile profile) {
        return snapshot.updateAndGet(old -> old.revision() > profile.revision() ? old : profile);
    }

    public Profile load() {
        try (var c = store.operationsConnection(); var p = c.prepareStatement("""
                SELECT revision,display_name,station_code,address,platform_server,platform_mqtt,platform_user,
                       updated_at,updated_by
                FROM station_profile WHERE station_id=? ORDER BY revision DESC LIMIT 1
                """)) {
            p.setString(1, stationId);
            try (var r = p.executeQuery()) {
                if (!r.next()) return current();
                var fields = new Fields(r.getString("display_name"), r.getString("station_code"),
                        r.getString("address"), r.getString("platform_server"),
                        r.getString("platform_mqtt"), r.getString("platform_user"));
                return publish(new Profile(stationId, r.getLong("revision"), fields,
                        r.getLong("updated_at"), r.getString("updated_by")));
            }
        } catch (SQLException error) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "无法读取站点档案，请检查数据库、档案表和权限");
        }
    }

    public Profile save(long revision, Fields fields, String trace) {
        if (revision != load().revision()) throw conflict();
        long now = System.currentTimeMillis();
        // 即使两个请求同时通过版本检查，主键也只允许其中一个写入下一版。
        try (var c = store.operationsConnection(); var p = c.prepareStatement("""
                INSERT INTO station_profile (station_id,revision,display_name,station_code,address,
                    platform_server,platform_mqtt,platform_user,updated_at,updated_by,request_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            p.setString(1, stationId);
            p.setLong(2, revision + 1);
            p.setString(3, fields.name());
            p.setString(4, fields.code());
            p.setString(5, fields.address());
            p.setString(6, fields.server());
            p.setString(7, fields.mqtt());
            p.setString(8, fields.user());
            p.setLong(9, now);
            p.setString(10, StationActor.current());
            p.setString(11, trace);
            p.executeUpdate();
        } catch (SQLException error) {
            if (error.getErrorCode() == 1062 || "23505".equals(error.getSQLState())) throw conflict();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "无法确认保存结果，请重新读取站点档案后核对");
        }
        var saved = new Profile(stationId, revision + 1, fields, now, StationActor.current());
        publish(saved);
        return saved;
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(CONFLICT, "站点资料已更新，请核对最新版本");
    }
}
