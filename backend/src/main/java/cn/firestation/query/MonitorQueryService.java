package cn.firestation.query;

import cn.firestation.acquisition.PollCoordinator;
import cn.firestation.current.CurrentDecoder;
import cn.firestation.current.CurrentValueResolver;
import cn.firestation.smoke.SmokeDecoder;
import cn.firestation.smoke.SmokeValueResolver;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.ReadPlan.Block;
import cn.firestation.station.StationCatalog;
import cn.firestation.storage.Sample;
import cn.firestation.storage.MaintenanceStore.Display;
import cn.firestation.storage.SampleStore;
import cn.firestation.storage.SampleWriter;
import cn.firestation.storage.SampleWriter.Batch;
import cn.firestation.storage.SampleWriter.Filter;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** 只读取台账、通信状态和已提交数据。没有刷新设备、发送指令或补写样本的入口。 */
public final class MonitorQueryService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MonitorQueryService.class);
    private final StationCatalog catalog;
    // 固定帧站和交互站都标记为 simulation，客户端需要单独区分操作能力。
    private final boolean operationsEnabled;
    private final PollCoordinator coordinator;
    private final SampleWriter writer;
    private final PageTokens tokens = new PageTokens();
    private final Map<String, List<ReadPlan>> byDevice;
    // 无单调证明时，每个区块只记最近已判过期的批次，防止回拨到接收时间之后又变年轻。
    private final Map<ReadPlan, Long> expiredSequences = new java.util.concurrent.ConcurrentHashMap<>();

    public MonitorQueryService(StationCatalog catalog, PollCoordinator coordinator, SampleWriter writer) {
        this(catalog, coordinator, writer, false);
    }

    public MonitorQueryService(StationCatalog catalog, PollCoordinator coordinator, SampleWriter writer, boolean operationsEnabled) {
        this.operationsEnabled = operationsEnabled;
        this.catalog = catalog;
        this.coordinator = coordinator;
        this.writer = writer;
        // 设备编号在单站内唯一。从站地址只在线路内部唯一，绝不能用它关联跨线记录。
        byDevice = catalog.allPlans().stream().collect(Collectors.groupingBy(p -> p.device().id()));
    }

    // 纯编号变更不重建采集计划。与配置版本一起在站端写锁内发布。
    private Map<String,String> deviceCodes = Map.of(), busCodes = Map.of();

    void updateCodes(cn.firestation.storage.NetworkStore.Inventory data) {
        var devices = new HashMap<String,String>();
        var buses = new HashMap<String,String>();
        for (var d : data.devices()) if (!d.id().equals(d.code())) devices.put(d.id(), d.code());
        for (var b : data.buses()) if (!b.id().equals(b.code())) buses.put(b.id(), b.code());
        deviceCodes = Map.copyOf(devices);
        busCodes = Map.copyOf(buses);
    }

    public record BlockStatus(String busId, String deviceId, String module, int slave, String block,
                              String profile, List<Integer> loops, String freshSampleId) {}
    public record StationView(String requestTraceId, long serverTime, String stationId, String name, long profileRevision, long networkRevision,
                              String mode, String timeZone, boolean simulation, boolean pollingEnabled, boolean operationsEnabled, boolean alarmConfigEnabled, boolean peripheralsEnabled, String runId,
                              List<String> modules, String brokerState, String storageState,
                              Set<String> pausedBuses, List<BlockStatus> plans, Map<String, PollCoordinator.LineState> lines,
                              Display display, Map<String,String> deviceCodes, Map<String,String> busCodes) {}
    public record Page<T>(String requestTraceId, long serverTime, List<T> items, String nextCursor) {}
    public record DeviceView(String deviceId, String name, String module, String busId, int slaveAddr,
                             List<BlockView> blocks) {}
    public record Latest(String requestTraceId, long serverTime, String deviceId, String name, String module,
                         String busId, int slaveAddr, int expiryMs, List<BlockView> blocks,
                         Map<Integer, String> loopLocations, String location, String siteAddress,
                         List<cn.firestation.storage.NetworkStore.Circuit> loops) {}
    public record BlockView(String block, String sampleId, Long receivedAt, String ruleVersion, String brokerState,
                            Long lastAttemptAt, String lastResult, Long lastValidAt, String freshness,
                            Long ageMs, String reason, Reading reading, long remainingMs, PollCoordinator.LineState line) {}
    public record Reading(String block, String sampleId, String requestId, Long receivedAt, String ruleVersion,
                          Long blockSeq, List<?> points, List<SampleWriter.Value> diagnostics) {}

    private static String broker(PollCoordinator.Status status) {
        return status.connected() ? "SUBSCRIBED" : "OFFLINE";
    }

    public StationView station(String trace, String name, long profileRevision, long networkRevision, Display display) {
        var config = catalog.config();
        var status = coordinator.status();
        var plans = catalog.plans().stream().map(p -> new BlockStatus(p.busId(), p.device().id(),
                p.device().module(), p.device().slave(), p.block().name(), p.device().profile(),
                p.device().loops(), status.fresh().get(p))).toList();
        // 站名来自已提交的档案快照。断库时仍能立即提供采集状态和暂停线路。
        return new StationView(trace, System.currentTimeMillis(), config.id(), name, profileRevision, networkRevision, config.mode(),
                "Asia/Shanghai", config.simulation(), coordinator.pollingEnabled(), operationsEnabled, writer instanceof SampleStore db && db.hasAlarmConfig(), coordinator.peripheralsEnabled(), coordinator.runId(), catalog.modules(), broker(status),
                status.pausedBuses().isEmpty() ? "NOT_PAUSED" : "PAUSED", status.pausedBuses(), plans, status.lines(),display,deviceCodes,busCodes);
    }

    private List<ReadPlan> devicePlans(String id) {
        var plans = byDevice.get(id);
        if (plans == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本站未配置该设备");
        return plans;
    }

    private void checkModule(String module) {
        if (!Set.of("smoke", "current").contains(module)) throw invalid("模块名称无效");
        if (!catalog.modules().contains(module)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "本站未启用该模块");
        }
    }

    public Page<DeviceView> devices(String trace, String module, String keyword, String cursor, int limit) {
        if (module != null) checkModule(module);
        if (keyword != null && keyword.length() > 64) throw invalid("关键字不能超过 64 个字符");
        String context = "devices:" + module + ":" + Objects.toString(keyword, "");
        String after = tokens.decode(context, cursor);
        return stored(trace, () -> {
            var page = writer.devices(module, keyword, after, limit);
            var status = coordinator.status();
            long now = System.currentTimeMillis();
            var samples = page.samples().stream().collect(Collectors.groupingBy(Sample::deviceId));
            var devices = page.items().stream().map(row -> {
                var plans = devicePlans(row.deviceId());
                var first = plans.getFirst();
                var blocks = plans.stream().map(plan -> {
                    var sample = samples.getOrDefault(row.deviceId(), List.of()).stream()
                            .filter(s -> s.block().equals(plan.block().name())).findFirst().orElse(null);
                    return view(plan, sample, status, now, null);
                }).toList();
                return new DeviceView(row.deviceId(), row.name(), first.device().module(), first.busId(),
                        first.device().slave(), blocks);
            }).toList();
            return new Page<>(trace, now, devices, tokens.encode(context, page.nextId()));
        });
    }

    public Latest latest(String trace, String id, Integer loop) {
        if (catalog.disabled().contains(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "设备已停用");
        var plans = devicePlans(id);
        var first = plans.getFirst();
        var device = first.device();
        if (loop != null && !device.loops().contains(loop)) throw invalid("该设备没有指定回路");
        return stored(trace, () -> {
            // 先取同一读快照的指针、明细与配置，再观察通信。若两者之间有新提交，
            // 只有 sampleId 完全匹配才允许使用其单调时钟和本次连接的提交证明。
            var snapshot = writer.snapshot(device);
            var status = coordinator.status();
            long now = System.currentTimeMillis();
            var blocks = plans.stream().map(plan -> {
                var batch = snapshot.batches().stream().filter(b -> plan.block().name().equals(b.sample().block()))
                        .findFirst().orElse(null);
                // 回路筛选只收窄 C72，C00 的两个设备级状态字仍然各出现一次。
                var data = reading(trace, plan, batch, snapshot.settings(), plan.block() == Block.C72 ? loop : null, null);
                return view(plan, batch == null ? null : batch.sample(), status, now, data);
            }).toList();
            return new Latest(trace, now, id, snapshot.name(), device.module(), first.busId(), device.slave(),
                    catalog.config().expiryMs(), blocks, snapshot.loopLocations(), snapshot.location(),
                    snapshot.siteAddress(),snapshot.loops());
        });
    }

    /** 列表与详情共用四态裁决。无样本优先，随后判断过期。离线或失败不能改变原采集时刻。 */
    BlockView view(ReadPlan plan, Sample sample, PollCoordinator.Status status, long now, Reading reading) {
        var proof = status.observations().get(plan);
        String id = sample == null ? null : sample.sampleId();
        Long received = sample == null ? null : sample.receivedAt();
        Long age = null;
        var line = status.lines().get(plan.busId());
        String state = "UNKNOWN", reason = "NO_SAMPLE";
        if (sample != null) {
            var matchingProof = proof != null && id.equals(proof.sampleId()) ? proof : null;
            if (matchingProof != null) age = matchingProof.ageMs();
            else age = resolveWallAgeMs(plan, sample, now);
            if (age == null) {
                reason = "CLOCK_ANOMALY";
            } else if (age >= catalog.config().expiryMs()) {
                state = "STALE";
                reason = "EXPIRED";
            } else {
                reason = lastKnownReason(plan, status, matchingProof);
                state = reason == null ? "FRESH" : "LAST_KNOWN";
            }
        }
        return new BlockView(plan.block().name(), id, received, sample == null ? plan.device().profile() : sample.profile(),
                broker(status), proof == null ? null : proof.lastAttemptAt(), proof == null ? null : proof.lastResult(),
                received, state, age, reason, reading, "FRESH".equals(state) ? catalog.config().expiryMs() - age : 0, line);
    }

    /** 墙钟回拨后，已过期序号不能重新获得较小的年龄。 */
    private Long resolveWallAgeMs(ReadPlan plan, Sample sample, long now) {
        if (now < sample.receivedAt()) return null;
        long age = now - sample.receivedAt();
        if (age >= catalog.config().expiryMs()) {
            expiredSequences.merge(plan, sample.blockSeq(), Math::max);
            return age;
        }
        if (sample.blockSeq() <= expiredSequences.getOrDefault(plan, 0L)) return null;
        return age;
    }

    private static String lastKnownReason(ReadPlan plan, PollCoordinator.Status status,
                                          PollCoordinator.Observation matchingProof) {
        if ("FAILED".equals(status.lines().get(plan.busId()).task())) return "WORKER_FAILED";
        if (status.pausedBuses().contains(plan.busId())) return "STORAGE_PAUSED";
        if (!status.connected()) return "OFFLINE";
        if (matchingProof == null || !matchingProof.sampleId().equals(status.fresh().get(plan))) return "UNCONFIRMED";
        return matchingProof.failure();
    }

    public record HistoryPage(String requestTraceId, long serverTime, List<Reading> items, String nextCursor,
                              Long totalBatches, String firstCursor) {}

    public HistoryPage history(String trace, String id, String block, long from, long to, Integer loop,
                               String metric, String cursor, int limit, boolean report) {
        var plans = devicePlans(id);
        if (block == null || from >= to) throw invalid("请指定区块和有效时间范围");
        Block code;
        try {
            code = Block.valueOf(block);
        } catch (IllegalArgumentException unknown) {
            throw invalid("未知区块");
        }
        checkModule(switch (code) {
            case S01, S14 -> "smoke";
            case C00, C72 -> "current";
            default -> throw invalid("外设请使用专用查询");
        });
        var plan = plans.stream().filter(p -> p.block() == code).findFirst()
                .orElseThrow(() -> invalid("区块与设备不匹配"));
        if (loop != null && code != Block.C72) throw invalid("只有 C72 可指定回路");
        if (metric != null && !supports(code, metric)) throw invalid("指标不属于该区块");
        var filter = new Filter(id, block, from, to, loop, metric);
        var position = tokens.history(filter, cursor);
        return stored(trace, () -> {
            var page = writer.completeHistory(filter, position, limit, report);
            var items = page.batches().stream().map(batch -> reading(trace, plan, batch, page.settings(), loop, metric)).toList();
            // to 是排他上界，故以它作为首页之前的位置。返回首页和导出均沿用原上界及过滤条件。
            String first = report ? tokens.history(new SampleWriter.Cursor(filter, page.ceiling(), to,
                    0, new UUID(0, 0).toString())) : null;
            return new HistoryPage(trace, System.currentTimeMillis(), items, tokens.history(page.next()),
                    page.totalBatches(), first);
        });
    }

    private static boolean supports(Block block, String metric) {
        return switch (block) {
            case AC, DC, IO -> false;
            case S01, S14 -> SmokeDecoder.registers(block).stream().anyMatch(p -> p.metric().equals(metric));
            case C00, C72 -> CurrentDecoder.registers(block).stream().anyMatch(p -> p.metric().equals(metric));
        };
    }

    /** 先校验、换算完整批次，再裁剪返回点。只查温度时仍返回同批地址 14 与 15。
     * 符号本身是诊断字，单独查询 tempsign 时只在 diagnostics 返回，避免当作另一项温度。 */
    private static Reading reading(String trace, ReadPlan plan, Batch batch, Map<Integer, Boolean> settings,
                                   Integer loop, String metric) {
        try {
            return resolve(plan, batch, settings, loop, metric);
        } catch (RuntimeException error) {
            log.error("原帧复核失败 requestTraceId={} sampleId={} cause={}", trace,
                    batch == null ? null : batch.sample().sampleId(), error.getClass().getSimpleName());
            throw error;
        }
    }

    private static Reading resolve(ReadPlan plan, Batch batch, Map<Integer, Boolean> settings,
                                   Integer loop, String metric) {
        List<?> points = switch (plan.block()) {
            case AC, DC, IO -> throw invalid("外设请使用专用查询");
            case C72, C00 -> CurrentValueResolver.resolve(plan, batch, settings).stream()
                    .filter(p -> loop == null || loop == p.scopeNo())
                    .filter(p -> metric == null || metric.equals(p.metric())).toList();
            case S01, S14 -> (batch == null ? SmokeValueResolver.missing(plan.block())
                    : SmokeValueResolver.resolve(plan, batch)).stream()
                    .filter(p -> metric == null || metric.equals(p.metric())).toList();
        };
        if (batch == null) {
            return new Reading(plan.block().name(), null, null, null, plan.device().profile(), null, points, List.of());
        }
        var s = batch.sample();
        var diagnostics = batch.values().stream().filter(v -> loop == null || loop == v.scopeNo())
                .filter(v -> metric == null || metric.equals(v.metricKey())
                        || ("temperature".equals(metric) && "tempsign".equals(v.metricKey()))).toList();
        return new Reading(s.block(), s.sampleId(), s.requestId(), s.receivedAt(), s.profile(),
                s.blockSeq(), points, diagnostics);
    }

    public List<Sample> frames(String trace, String id) {
        var device = devicePlans(id).getFirst().device();
        return stored(trace, () -> writer.history(device));
    }

    private static ResponseStatusException invalid(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private static <T> T stored(String trace, Supplier<T> read) {
        try {
            return read.get();
        } catch (RuntimeException unavailable) {
            var cause = unavailable.getCause();
            log.error("查询失败 requestTraceId={} type={} cause={} sampleId={}", trace,
                    unavailable.getClass().getSimpleName(), cause == null ? null : cause.getClass().getSimpleName(),
                    unavailable instanceof SampleWriter.IncompleteBatch e ? e.sampleId : null);
            // 既不能把读失败包装为空集合，也不能返回无法与原帧核对的部分批次。
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "存储不可用或批次校验失败");
        }
    }
}
