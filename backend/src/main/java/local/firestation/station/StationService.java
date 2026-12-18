package local.firestation.station;

import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

@Service
public class StationService implements ApplicationRunner {
    enum State { INITIALIZING, CONFIG_INVALID, DATABASE_UNAVAILABLE, UNCONFIGURED }
    record Snapshot(String platform, State state, String message, Set<String> modules) {}

    private static final Logger log = LoggerFactory.getLogger(StationService.class);
    private final Installation installation;
    private final ObjectProvider<StationMapper> database;
    private volatile Snapshot snapshot;

    StationService(Installation installation, ObjectProvider<StationMapper> database) {
        this.installation = installation;
        this.database = database;
        snapshot = blocked(State.INITIALIZING, "正在核对本站配置");
    }

    @Override
    public void run(ApplicationArguments args) {
        snapshot = inspect();
        log.info("站点启动检查 platform={} state={} modules={} message={}", snapshot.platform(),
                snapshot.state(), snapshot.modules(), snapshot.message());
    }

    private Snapshot inspect() {
        if (installation.error() != null) {
            return blocked(State.CONFIG_INVALID, installation.error());
        }
        var mapper = database.getIfAvailable();
        if (mapper == null) {
            return blocked(State.DATABASE_UNAVAILABLE, "尚未配置数据库连接");
        }
        try {
            var stored = Set.copyOf(mapper.modules());
            if (!stored.equals(installation.modules())) {
                return blocked(State.CONFIG_INVALID, "请核对库版本、站点和启用模块，数据库模块为 " + stored);
            }
            // 首批未接入设备，不根据服务启动成功推断现场状态。
            return new Snapshot(installation.platform(), State.UNCONFIGURED, "待配置设备", stored);
        } catch (DataAccessException ex) {
            log.error("读取站点配置失败，异常类型为 {}", ex.getMostSpecificCause().getClass().getName());
            return blocked(State.DATABASE_UNAVAILABLE, "无法读取站点配置，请检查连接、权限和表结构");
        }
    }

    private Snapshot blocked(State state, String reason) {
        return new Snapshot(installation.platform(), state, reason, Set.of());
    }

    public Set<String> enabledModules() {
        return snapshot.modules();
    }

    Snapshot snapshot() {
        return snapshot;
    }
}
