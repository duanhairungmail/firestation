package cn.firestation.acquisition;

import cn.firestation.acquisition.MqttTransport.Session;
import cn.firestation.smoke.SmokeDecoder;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.station.StationConfig.Bus;
import cn.firestation.storage.Sample;
import cn.firestation.storage.PeripheralStore;
import cn.firestation.storage.PollWriter;
import cn.firestation.storage.SampleWriter;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

import static java.util.concurrent.TimeUnit.*;

/**
 * 所有模块共用这一调度器，每条物理线只有一个顺序执行的任务。
 * 同线执行顺序为登记请求、发送、等待、提交，直到上一步结束才进入下一步。
 * 线路间可以并行，慢库、超时均不会制造持续增长的待发队列。
 */
public final class PollCoordinator {
    private static final Logger log = LoggerFactory.getLogger(PollCoordinator.class);
    private final String runId;
    private final java.util.concurrent.locks.Lock planLock;
    private final int previousGuard;
    private final StationConfig config;
    private final boolean boundedResidual;
    private final boolean pollingEnabled;
    private final List<BusWorker> workers;
    // 版本覆盖安装模式、物理口、主题、点表和计时，口令没有进入配置对象。
    private final String configVersion;
    private final StationCatalog catalog;
    private final MqttTransport mqtt;
    private final boolean peripheralsEnabled;
    public boolean pollingEnabled() { return pollingEnabled; }
    public boolean peripheralsEnabled() { return peripheralsEnabled; }
    private final ScheduledExecutorService executor;
    public record LineState(String task, long progressAt, String exitReason, boolean expectedStop,
                            String storage, Long gapStartedAt, Long recoveredAt) {}
    // 每个区块仅保留一条不可变记录。即使从未成功，查询也能区分尚未发送与已超时。
    private final ConcurrentMap<ReadPlan, Attempt> attempts = new ConcurrentHashMap<>();
    private record Attempt(long sentAt, String result, Confirmation valid) {}

    /** 内存只记录本会话的提交证明，启动时绝不从历史恢复在线状态。 */
    private record Confirmation(Session session, String sampleId, long receivedNanos, String failure) {}

    public PollCoordinator(StationCatalog catalog, MqttTransport mqtt, SampleWriter writer,
                           boolean boundedResidual,
                           boolean pollingEnabled) {
        this(catalog, mqtt, writer, boundedResidual, pollingEnabled, UUID.randomUUID().toString(),
                new java.util.concurrent.locks.ReentrantReadWriteLock().readLock(), 0, 0);
    }

    public PollCoordinator(StationCatalog catalog, MqttTransport mqtt, SampleWriter writer,
                           boolean boundedResidual, boolean pollingEnabled, String runId,
                           java.util.concurrent.locks.Lock planLock, long revision, int previousGuard) {
        this(catalog, mqtt, writer, boundedResidual, pollingEnabled, runId, planLock, revision, previousGuard, null);
    }

    public PollCoordinator(StationCatalog catalog, MqttTransport mqtt, SampleWriter writer,
                           boolean boundedResidual, boolean pollingEnabled, String runId,
                           java.util.concurrent.locks.Lock planLock, long revision, int previousGuard, PeripheralStore peripherals) {
        this.runId = runId;
        this.planLock = planLock;
        this.previousGuard = previousGuard;
        this.pollingEnabled = pollingEnabled;
        this.boundedResidual = boundedResidual;
        this.catalog = catalog;
        this.config = catalog.config();
        this.mqtt = mqtt;
        peripheralsEnabled = peripherals != null && peripherals.enabled();
        configVersion = UUID.nameUUIDFromBytes((config.toString()+revision).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        workers = new java.util.ArrayList<>();
        config.buses().forEach(b -> workers.add(new BusWorker(b, writer, catalog.plans())));
        // 固定模拟专线在模块引用之外登记一次，共用原有会话、隔离和提交时序。
        if (peripheralsEnabled) PeripheralStore.BUSES.forEach(b ->
                workers.add(new BusWorker(b, peripherals, PeripheralStore.PLANS)));
        executor = Executors.newScheduledThreadPool(workers.size() + 1);
    }

    public void start() {
        log.info("启动检查通过 station={} mode={} simulation={} database={} schema={} runId={} plans={}",
                config.id(), config.mode(), config.simulation(), config.database(), config.schema(),
                runId, catalog.plans().size());
        if (config.simulation() || !workers.isEmpty())
            executor.scheduleWithFixedDelay(mqtt::ensureConnected, 0, 2, SECONDS);
        log.info("采集参数 version={} P={} T={} G={} E={} ms bounded={}", configVersion, config.periodMs(),
                config.timeoutMs(), config.guardMs(), config.expiryMs(), boundedResidual);
        // 隔离验收时可只建立订阅而不启动定时轮询，便于独立统计 HTTP 查询产生的下行。
        // 此开关仅在启动时读取，不提供通过页面或站内接口启停采集的途径。
        if (pollingEnabled) workers.stream().filter(w -> !w.plans.isEmpty()).forEach(executor::execute);
        else log.warn("定时轮询已关闭，保留 MQTT 订阅与只读查询");
    }

    public String runId() { return runId; }
    public record Observation(String sampleId, long ageMs, String failure, long lastAttemptAt, String lastResult) {}
    public record Status(boolean connected, Set<String> pausedBuses, Map<ReadPlan, String> fresh,
                         Map<ReadPlan, Observation> observations, Map<String, LineState> lines) {}

    /** 一次查询只读取一个会话和一个时刻，防止重连瞬间出现“已离线但部分块仍新鲜”。 */
    public Status status() {
        Session session = mqtt.current();
        long now = System.nanoTime();
        var lines = new HashMap<String, LineState>();
        var faults = new java.util.HashSet<String>();
        for (var worker : workers) {
            var state = worker.state;
            lines.put(worker.bus.id(), state);
            if (state.gapStartedAt() != null) faults.add(worker.bus.id());
        }
        var fresh = new HashMap<ReadPlan, String>();
        var observations = new HashMap<ReadPlan, Observation>();
        attempts.forEach((plan, attempt) -> {
            var last = attempt.valid();
            if (last == null) {
                observations.put(plan, new Observation(null, 0, null, attempt.sentAt(), attempt.result()));
                return;
            }
            long age = now - last.receivedNanos;
            observations.put(plan, new Observation(last.sampleId, NANOSECONDS.toMillis(Math.max(0, age)),
                    last.failure, attempt.sentAt(), attempt.result()));
            // 阶段 04 的站点摘要只证明本会话曾在有效期内成功提交。
            // 详情另外检查该批之后最近一次尝试的结果，不能以失败时刻重置样本年龄。
            if (session != null && last.session == session && !faults.contains(plan.busId()) && age >= 0
                    && !"FAILED".equals(lines.get(plan.busId()).task())
                    && age < MILLISECONDS.toNanos(config.expiryMs())) {
                fresh.put(plan, last.sampleId);
            }
        });
        return new Status(session != null, Set.copyOf(faults), Map.copyOf(fresh), Map.copyOf(observations), Map.copyOf(lines));
    }

    public void stop() throws InterruptedException {
        // 先关调度入口并唤醒未认领的等待。避免 shutdownNow 打断已进入数据库的事务。
        executor.shutdown();
        workers.forEach(worker -> worker.slot.stop());
        if (!executor.awaitTermination(8, SECONDS)) log.warn("退出时仍有未结束的任务 runId={}", runId);
        attempts.clear();
    }

    /** 每轮直接遍历台账生成的不可变有序清单，不为每次周期到期分配一份队列。 */
    private final class BusWorker implements Runnable {
        private final RequestSlot slot;
        private final Map<ReadPlan, PollPlan> snapshots = new HashMap<>();
        private long round;
        private final Bus bus;
        private final int guardMs;
        private final List<ReadPlan> plans;
        private long sent, accepted, rejected, timeouts;
        // 每条总线只有本线程分配序号。每块首次发送前从已提交最大值续号，
        // 失败、超时均保留空号。内存最多保留一笔待核对响应，没有用于补写的队列。
        private final Map<ReadPlan, Long> sequences = new HashMap<>();
        private Sample uncertain;
        private String failedRequest;
        private SampleWriter.Event pendingGap;
        private long lastReport = System.nanoTime();
        private long rejectStart = System.currentTimeMillis();
        // 只有线路线程写状态。读者一次取得不可变快照，试采期间仍显示同一缺口。
        private volatile LineState state = new LineState(pollingEnabled ? "STARTING" : "DISABLED",
                System.currentTimeMillis(), null, !pollingEnabled, "NOT_PAUSED", null, null);
        private String probeError;
        private long probeLogTime;

        private void progress(String task) {
            state = new LineState(task, System.currentTimeMillis(), null, false,
                    state.storage(), state.gapStartedAt(), state.recoveredAt());
        }

        // TRIAL 仍有未关闭的存储缺口，但允许发送新请求验证采样事务。
        private boolean pollingPausedForStorage() { return "PAUSED".equals(state.storage()); }

        private void probeStorage() {
            writer.verify();
            if (uncertain != null) {
                var result = writer.reconcile(uncertain);
                log.info("恢复核对 bus={} requestId={} committed={}", bus.id(), uncertain.requestId(), result != null);
                uncertain = null;
            }
            if (pendingGap != null) {
                closeGap();
                return;
            }
            state = new LineState("RUNNING", System.currentTimeMillis(), null, false,
                    "TRIAL", state.gapStartedAt(), null);
        }

        private void revoke() {
            // 仅撤销会话归属，保留原样本的单调计时和最近裁决。
            for (var plan : plans) attempts.computeIfPresent(plan, (key, prior) -> {
                var last = prior.valid();
                return last == null ? prior : new Attempt(prior.sentAt(), prior.result(),
                        new Confirmation(null, last.sampleId(), last.receivedNanos(), last.failure()));
            });
        }
        private final PollWriter writer;

        BusWorker(Bus bus, PollWriter writer, List<ReadPlan> source) {
            this.writer = writer;
            this.bus = bus;
            var timing = catalog.timing(bus.id());
            guardMs = timing.guardMs();
            slot = new RequestSlot(bus.id(), boundedResidual, System::nanoTime);
            mqtt.bind(bus, slot);
            this.plans = source.stream().filter(p -> bus.id().equals(p.busId())).toList();
            if (plans.isEmpty()) state = new LineState("IDLE", System.currentTimeMillis(), null, true, "NOT_PAUSED", null, null);
            plans.forEach(p -> snapshots.put(p, PollPlan.from(p, config, configVersion, timing)));
        }

        @Override public void run() {
            Session last = null;
            long due = 0;
            long period = MILLISECONDS.toNanos(config.periodMs());
            String exit = null;
            try {
                while (!executor.isShutdown()) {
                    if (pollingPausedForStorage()) {
                        // 只探测数据库，不重放上次失败的帧。重新轮询时会生成新请求号。
                        SECONDS.sleep(2);
                        if (executor.isShutdown()) break;
                        progress("PROBING");
                        try {
                            probeStorage();
                            due = System.nanoTime();
                        } catch (RuntimeException unavailable) {
                            storageWarning(unavailable);
                            continue;
                        }
                    }
                    Session session = mqtt.current();
                    if (session == null) {
                        if (!"OFFLINE".equals(state.task())) progress("OFFLINE");
                        if (last != null && planLock.tryLock(0, MILLISECONDS)) {
                            try {
                                last = null;
                                flushRejects(null);
                                report(null, "DISCONNECTED", System.currentTimeMillis(), 1);
                            } finally {
                                planLock.unlock();
                            }
                        }
                        MILLISECONDS.sleep(100);
                        continue;
                    }
                    if (last != session) {
                        progress("RUNNING");
                        last = session;
                        due = System.nanoTime() + MILLISECONDS.toNanos(Math.max(guardMs, previousGuard));
                    }
                    if (!waitUntil(session, due)) continue;
                    long start = System.nanoTime();
                    round++;
                    scan(session, due);
                    long end = System.nanoTime();
                    // 只保留一次到期机会。多个周期重叠时保留最早待执行时刻用于测量延迟，
                    // 再从实际开轮时间计算下次到期，避免恢复后按缺失周期连续补发。
                    long elapsed = end - start;
                    log.debug("BUS_ROUND bus={} round={} start={} duration={} delay={} pending={} merged={}",
                            bus.id(), round, start, elapsed, start - due, elapsed >= period ? 1 : 0,
                            Math.max(0, elapsed / period - 1));
                    due = start + period;
                }
            } catch (InterruptedException stopping) {
                if (!executor.isShutdown()) exit = "INTERRUPTED";
                Thread.currentThread().interrupt();
            } catch (RuntimeException | Error failure) {
                exit = failure.getClass().getSimpleName();
                throw failure;
            } finally {
                state = new LineState(exit == null ? "STOPPED" : "FAILED", state.progressAt(), exit,
                        exit == null, state.storage(), state.gapStartedAt(), state.recoveredAt());
                revoke();
                if (exit != null) log.error("线路异常退出 runId={} bus={} cause={} lastProgress={}",
                        runId, bus.id(), exit, state.progressAt());
                log.info("线路任务结束 bus={} sent={} committed={} rejected={} timeouts={}",
                        bus.id(), sent, accepted, rejected, timeouts);
            }
        }

        /** 长间隔分段等待，使断线和退出不会卡在一个完整轮询周期里。 */
        private boolean waitUntil(Session session, long end) throws InterruptedException {
            while (!executor.isShutdown() && mqtt.current() == session && !pollingPausedForStorage()) {
                long remaining = end - System.nanoTime();
                if (remaining <= 0) return true;
                NANOSECONDS.sleep(Math.min(remaining, MILLISECONDS.toNanos(100)));
            }
            return false;
        }

        private void scan(Session session, long due) throws InterruptedException {
            int skipSlave = -1;
            boolean blocked = true;
            for (ReadPlan plan : plans) {
                if (plan.device().slave() == skipSlave) continue;
                var snapshot = snapshots.get(plan);
                long delay = slot.delay(snapshot);
                if (delay < 0) {
                    log.debug("MQTT hold bus={} block={} reason=AMBIGUOUS", bus.id(), plan.block());
                    continue;
                }
                blocked = false;
                if (!waitUntil(session, System.nanoTime() + delay)) break;
                progress("RUNNING");
                // 写者等待旧请求和入库完成。写锁排队后不再登记新请求。
                if (!planLock.tryLock(0, MILLISECONDS)) break;
                try {
                    if (!poll(session, plan, snapshot, due)) skipSlave = plan.device().slave();
                } finally {
                    planLock.unlock();
                }
                if (pollingPausedForStorage()) break;
            }
            if (blocked) progress("BLOCKED");
            // 末块也留出观察窗口，及时归档无在途时的重复包；接收器本身不访问数据库。
            if (waitUntil(session, System.nanoTime() + MILLISECONDS.toNanos(guardMs))
                    && planLock.tryLock(0, MILLISECONDS)) {
                try {
                    flushRejects(null);
                } finally {
                    planLock.unlock();
                }
            }
            if (System.nanoTime() - lastReport >= MINUTES.toNanos(1)) {
                log.info("bus={} sent={} committed={} rejected={} timeouts={}", bus.id(), sent, accepted, rejected, timeouts);
                lastReport = System.nanoTime();
            }
        }

        private void record(String requestId, String reason, long start, long count) {
            writer.event(new SampleWriter.Event(UUID.randomUUID().toString(), runId, bus.id(), requestId,
                    reason, start, System.currentTimeMillis(), count));
        }

        private void report(String requestId, String reason, long start, long count) {
            if (count == 0) return;
            try {
                record(requestId, reason, start, count);
            } catch (RuntimeException error) {
                log.warn("异常事件未入库 bus={} reason={} start={} count={}", bus.id(), reason, start, count);
                pause(requestId, null, error);
            }
        }

        private void pause(String requestId, Sample sample, RuntimeException error) {
            if (pollingPausedForStorage()) return;
            long now = System.currentTimeMillis();
            if (state.gapStartedAt() == null) failedRequest = requestId;
            state = new LineState("PROBING", now, null, false, "PAUSED",
                    state.gapStartedAt() == null ? now : state.gapStartedAt(), null);
            revoke();
            uncertain = sample;
            storageWarning(error);
        }

        private void storageWarning(RuntimeException error) {
            String type = error.getClass().getSimpleName();
            long now = System.nanoTime();
            if (!type.equals(probeError) || now - probeLogTime >= MINUTES.toNanos(1)) {
                log.error("存储失败，暂停采集 runId={} bus={} requestId={} start={} reason={}",
                        runId, bus.id(), failedRequest, state.gapStartedAt(), type);
                probeError = type;
                probeLogTime = now;
            }
        }

        /** 失败重试使用同一事件和首次新事务返回时间，绝不重放样本。 */
        private void closeGap() {
            writer.event(pendingGap);
            long recovered = pendingGap.endedAt();
            pendingGap = null;
            state = new LineState("RUNNING", System.currentTimeMillis(), null, false, "NOT_PAUSED", null, recovered);
            probeError = null;
            log.info("采样提交恢复 bus={} recoveredAt={}，缺口不补写", bus.id(), recovered);
        }

        private void failed(ReadPlan plan, long sentAt, String reason) {
            attempts.compute(plan, (key, prior) -> {
                var last = prior == null ? null : prior.valid();
                return new Attempt(sentAt, reason, last == null ? null :
                        new Confirmation(last.session, last.sampleId, last.receivedNanos, reason));
            });
        }

        /** 噪声在内存中按原因合并。无归属的消息只挂线路，不能给下一笔请求记错。 */
        private void flushRejects(String requestId) {
            var counts = slot.drainRejects();
            for (var entry : counts.entrySet()) {
                String reason = entry.getKey();
                String owner = switch (reason) {
                    case "WRONG_SLAVE", "WRONG_FUNCTION", "SHORT_FRAME", "BYTE_COUNT", "ODD_BYTE_COUNT",
                         "LENGTH", "BAD_CRC", "LATE" -> requestId;
                    default -> null;
                };
                rejected += entry.getValue();
                report(owner, reason, rejectStart, entry.getValue());
            }
            rejectStart = System.currentTimeMillis();
        }

        private boolean poll(Session session, ReadPlan plan, PollPlan snapshot, long due) throws InterruptedException {
            String requestId = UUID.randomUUID().toString();
            long seq;
            try {
                seq = sequences.compute(plan, (key, previous) -> Math.incrementExact(previous == null
                        ? writer.maxSequence(key.device().id(), key.block().name()) : previous));
            } catch (RuntimeException error) {
                pause(requestId, null, error);
                return false;
            }
            if (executor.isShutdown() || mqtt.current() != session) return false;
            var ctx = slot.begin(runId, session.generation, snapshot, seq, requestId);
            if (ctx == null) return false; // 停止与登记同时发生，停止先获得线路锁。
            // 在途只改变最近尝试，保留上一笔已完成结果对时效的影响。失败后重试
            // 也必须等新事务成功才能恢复有效，不能因为又发出了一笔就解除失败。
            attempts.compute(plan, (key, prior) -> new Attempt(ctx.sentAt(), "IN_FLIGHT",
                    prior == null ? null : prior.valid()));
            boolean published = false;
            try {
                if (!executor.isShutdown()) {
                    session.send(bus, plan);
                    sent++;
                    published = true;
                }
            } catch (MqttException | IllegalStateException error) {
                log.warn("下行结果未知 bus={} requestId={}，进入隔离", bus.id(), requestId);
            }

            // 记录的是发布前登记时刻。把日志 I/O 放到发布后，缩短占槽到真正发送之间的窗口。
            log.debug("BUS_BEGIN bus={} round={} request={} generation={} block={} seq={} start={} deadline={} wait={} utc={}",
                    bus.id(), round, requestId, session.generation, plan.block(), seq, ctx.startNanos(),
                    ctx.deadlineNanos(), ctx.startNanos() - due, ctx.sentAt());
            var decision = slot.take(published);
            String outcome = decision.reason();
            try {
                if (decision.frame() != null) {
                    outcome = commit(session, plan, decision.frame());
                }
                if (!"COMMITTED".equals(outcome) && !"STORAGE_FAILURE".equals(outcome)) {
                    // 在事件写入前一次发布终态。写事件失败导致的整线暂停不能被覆盖。
                    failed(plan, ctx.sentAt(), outcome);
                    if ("TIMEOUT".equals(outcome)) timeouts++;
                    try {
                        writer.interrupted(plan.device().module(), outcome);
                    } catch (RuntimeException error) {
                        pause(requestId, null, error);
                    }
                    report(requestId, outcome, ctx.sentAt(), 1);
                }
                flushRejects(requestId);
                // 完全无响应或发布结果未知时跳站。明确异常或有界台架 DAMAGED_C72
                // 仍须经过 slot.release 和下一计划的隔离检查，不能直接发送或自动拆读。
                return !outcome.equals("TIMEOUT") && !outcome.equals("SEND_UNKNOWN");
            } finally {
                slot.release();
                log.debug("BUS_END bus={} request={} end={} outcome={} received={} sample={}", bus.id(),
                        requestId, System.nanoTime(), outcome, decision.frame() == null ? "-" : decision.frame().receivedNanos(),
                        decision.frame() == null ? "-" : decision.frame().sample().sampleId());
            }
        }

        /** 只在新事务返回后关闭缺口。事件失败时保留 pendingGap，已提交的样本无需再核对。 */
        private boolean closeGapAfterCommit(ReadPlan plan, Sample sample) {
            if (state.gapStartedAt() == null) return true;
            long recovered = System.currentTimeMillis();
            pendingGap = new SampleWriter.Event(UUID.randomUUID().toString(), runId, bus.id(),
                    failedRequest, "STORAGE_GAP", state.gapStartedAt(), recovered, 1);
            try {
                closeGap();
                return true;
            } catch (RuntimeException eventFailure) {
                failed(plan, sample.sentAt(), "STORAGE_FAILURE");
                pause(sample.requestId(), null, eventFailure);
                return false;
            }
        }

        private String commit(Session session, ReadPlan plan, DecodedFrame frame) {
            var sample = frame.sample();
            try {
                // 阶段 08 只在隔离台架开启 DEBUG。计时覆盖解码复核和完整事务返回，
                // 与 BUS_END 的接收至释放耗时分开，避免将排队和日志开销算进提交。
                long beforeCommit = System.nanoTime();
                var receipt = writer.commit(frame);
                if (!closeGapAfterCommit(plan, sample)) return "STORAGE_FAILURE";
                log.debug("BUS_COMMIT request={} duration={}", sample.requestId(), System.nanoTime() - beforeCommit);
                // 即使提交途中重连也要保留事务结果。status 按会话对象核对，不会给新会话续期。
                if (receipt.latest()) {
                    attempts.put(plan, new Attempt(sample.sentAt(), "COMMITTED",
                            new Confirmation(session, receipt.sampleId(), frame.receivedNanos(), null)));
                } else {
                    // 迟提交的批次可进入历史，但不能给更高序号的指针提供在线证明。
                    attempts.put(plan, new Attempt(sample.sentAt(), "SUPERSEDED", null));
                }
                accepted++;
                return "COMMITTED";
            } catch (SmokeDecoder.OutOfRange invalid) {
                // 事件与原请求关联，便于用隔离网关留存的测试帧逐字复查。拒收帧不进入有效历史。
                return "SMOKE_RANGE_" + invalid.address();
            } catch (IllegalArgumentException invalid) {
                return "INVALID_SAMPLE";
            } catch (RuntimeException error) {
                failed(plan, sample.sentAt(), "STORAGE_FAILURE");
                pause(sample.requestId(), sample, error);
                return "STORAGE_FAILURE";
            }
        }
    }
}
