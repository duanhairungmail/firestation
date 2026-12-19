package cn.firestation.query;

import cn.firestation.acquisition.PollCoordinator;
import cn.firestation.station.StationCatalog;
import cn.firestation.storage.Sample;
import cn.firestation.storage.SampleWriter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Set;

/** 只读入口只看台账、通信状态和已提交数据。刷新页面不会向总线插队。 */
@Service
public final class MonitorQueryService {
    private final StationCatalog catalog;
    private final PollCoordinator coordinator;
    private final SampleWriter writer;

    public MonitorQueryService(StationCatalog catalog, PollCoordinator coordinator, SampleWriter writer) {
        this.catalog = catalog;
        this.coordinator = coordinator;
        this.writer = writer;
    }

    public record BlockStatus(String busId, String deviceId, String module, int slave, String block,
                              String profile, List<Integer> loops, String freshSampleId) {}
    public record StationView(String stationId, String mode, boolean simulation, String runId,
                              long serverTime, List<String> modules, String brokerState,
                              Set<String> pausedBuses, List<BlockStatus> plans) {}

    public StationView station() {
        var config = catalog.config();
        var status = coordinator.status();
        var blocks = catalog.plans().stream().map(p -> new BlockStatus(p.busId(), p.device().id(),
                p.device().module(), p.device().slave(), p.block().name(), p.device().profile(),
                p.device().loops(), status.fresh().get(p))).toList();
        return new StationView(config.id(), config.mode(), config.simulation(), coordinator.runId(),
                System.currentTimeMillis(), catalog.modules(), status.connected() ? "SUBSCRIBED" : "OFFLINE",
                status.pausedBuses(), blocks);
    }

    public List<Sample> history(String id) {
        var device = catalog.plans().stream().map(p -> p.device()).filter(d -> d.id().equals(id))
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        try {
            return writer.history(device);
        } catch (RuntimeException unavailable) {
            // 存储故障与没有采样必须可区分，禁止用空列表伪装查询成功。
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "存储不可用");
        }
    }
}
