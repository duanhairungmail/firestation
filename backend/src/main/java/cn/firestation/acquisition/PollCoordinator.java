package cn.firestation.acquisition;

import cn.firestation.acquisition.MqttTransport.Session;
import cn.firestation.smoke.SmokeDecoder;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.station.StationConfig.Bus;
import cn.firestation.storage.Sample;
import cn.firestation.storage.SampleWriter;
import jakarta.annotation.PreDestroy;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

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
@Component
public final class PollCoordinator {
    private static final Logger log = LoggerFactory.getLogger(PollCoordinator.class);
    private final String runId = UUID.randomUUID().toString();
    private final StationConfig config;
    private final boolean boundedResidual;
    private final boolean pollingEnabled;
    private final List<BusWorker> workers;
    // 站端不支持热加载。版本覆盖安装模式、物理口、主题、点表和计时，口令没有进入配置对象。
    private final String configVersion;
    private final StationCatalog catalog;
    private final MqttTransport mqtt;
    private final SampleWriter writer;
    private final ScheduledExecutorService executor;
    private final Set<String> paused = ConcurrentHashMap.newKeySet();
    // 每个区块仅保留一条不可变记录。即使从未成功，查询也能区分尚未发送与已超时。
    private final ConcurrentMap<ReadPlan, Attempt> attempts = new ConcurrentHashMap<>();
    private record Attempt(long sentAt, String result, Confirmation valid) {}

    /** 内存只记录本会话的提交证明，启动时绝不从历史恢复在线状态。 */
    private record Confirmation(Session session, String sampleId, long receivedNanos, String failure) {}

    public PollCoordinator(StationCatalog catalog, MqttTransport mqtt, SampleWriter writer,
                           @Value("${simulation.bounded-residual:true}") boolean boundedResidual,
                           @Value("${simulation.polling-enabled:true}") boolean pollingEnabled) {
        this.pollingEnabled = pollingEnabled;
        this.boundedResidual = boundedResidual;
        this.catalog = catalog;
        this.config = catalog.config();
        this.mqtt = mqtt;
        this.writer = writer;
        configVersion = UUID.nameUUIDFromBytes(config.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        workers = config.buses().stream().map(BusWorker::new).toList();
        executor = Executors.newScheduledThreadPool(config.buses().size() + 1);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        log.info("启动检查通过 station={} mode={} simulation={} database={} schema={} runId={} plans={}",
                config.id(), config.mode(), config.simulation(), config.database(), config.schema(),
                runId, catalog.plans().size());
        executor.scheduleWithFixedDelay(mqtt::ensureConnected, 0, 2, SECONDS);
        log.info("采集参数 version={} P={} T={} G={} E={} ms bounded={}", configVersion, config.periodMs(),
                config.timeoutMs(), config.guardMs(), config.expiryMs(), boundedResidual);
        // 隔离验收时可只建立订阅而不启动定时轮询，便于独立统计 HTTP 查询产生的下行。
        // 此开关仅在启动时读取，不提供通过页面或站内接口启停采集的途径。
        if (pollingEnabled) workers.forEach(executor::execute);
        else log.warn("模拟站定时轮询已关闭，保留 MQTT 订阅与只读查询");
    }

    public String runId() { return runId; }
    public record Observation(String sampleId, long ageMs, String failure, long lastAttemptAt, String lastResult) {}
    public record Status(boolean connected, Set<String> pausedBuses, Map<ReadPlan, String> fresh,
                         Map<ReadPlan, Observation> observations) {}

    /** 一次查询只读取一个会话和一个时刻，防止重连瞬间出现“已离线但部分块仍新鲜”。 */
    public Status status() {
        Session session = mqtt.current();
        long now = System.nanoTime();
        var faults = Set.copyOf(paused);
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
            if (last.session == session && !faults.contains(plan.busId()) && age >= 0
                    && age < MILLISECONDS.toNanos(config.expiryMs())) {
                fresh.put(plan, last.sampleId);
            }
        });
        return new Status(session != null, faults, Map.copyOf(fresh), Map.copyOf(observations));
    }

    @PreDestroy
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
        private final List<ReadPlan> plans;
        private long sent, accepted, rejected, timeouts;
        // 每条总线只有本线程分配序号。每块首次发送前从已提交最大值续号，
        // 失败、超时均保留空号。内存最多保留一笔待核对响应，没有用于补写的队列。
        private final Map<ReadPlan, Long> sequences = new HashMap<>();
        private Sample uncertain;
        private String failedRequest;
        private long gapStart;
        private long lastReport = System.nanoTime();
        private long rejectStart = System.currentTimeMillis();

        BusWorker(Bus bus) {
            this.bus = bus;
            slot = new RequestSlot(bus.id(), boundedResidual, System::nanoTime);
            mqtt.bind(bus, slot);
            this.plans = catalog.plans().stream().filter(p -> bus.id().equals(p.busId())).toList();
            plans.forEach(p -> snapshots.put(p, PollPlan.from(p, config, configVersion)));
        }

        @Override public void run() {
            Session last = null;
            long due = 0;
            long period = MILLISECONDS.toNanos(config.periodMs());
            try {
                while (!executor.isShutdown()) {
                    if (paused.contains(bus.id())) {
                        // 只探测数据库，不重放上次失败的帧。重新轮询时会生成新请求号。
                        SECONDS.sleep(2);
                        try {
                            writer.verify();
                            if (uncertain != null) {
                                var result = writer.reconcile(uncertain);
                                log.info("恢复核对 bus={} requestId={} committed={}", bus.id(), failedRequest, result != null);
                                uncertain = null;
                            }
                            record(failedRequest, "STORAGE_GAP", gapStart, 1);
                            paused.remove(bus.id());
                            due = System.nanoTime();
                            log.info("存储探测恢复 bus={}，重新轮询，缺口不补写", bus.id());
                        } catch (RuntimeException unavailable) {
                            continue;
                        }
                    }
                    Session session = mqtt.current();
                    if (session == null) {
                        if (last != null) {
                            last = null;
                            flushRejects(null);
                            report(null, "DISCONNECTED", System.currentTimeMillis(), 1);
                        }
                        MILLISECONDS.sleep(100);
                        continue;
                    }
                    if (last != session) {
                        last = session;
                        due = System.nanoTime() + MILLISECONDS.toNanos(config.guardMs());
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
                Thread.currentThread().interrupt();
            } finally {
                log.info("线路任务结束 bus={} sent={} committed={} rejected={} timeouts={}",
                        bus.id(), sent, accepted, rejected, timeouts);
            }
        }

        /** 长间隔分段等待，使断线和退出不会卡在一个完整轮询周期里。 */
        private boolean waitUntil(Session session, long end) throws InterruptedException {
            while (!executor.isShutdown() && mqtt.current() == session && !paused.contains(bus.id())) {
                long remaining = end - System.nanoTime();
                if (remaining <= 0) return true;
                NANOSECONDS.sleep(Math.min(remaining, MILLISECONDS.toNanos(100)));
            }
            return false;
        }

        private void scan(Session session, long due) throws InterruptedException {
            int skipSlave = -1;
            for (ReadPlan plan : plans) {
                if (plan.device().slave() == skipSlave) continue;
                var snapshot = snapshots.get(plan);
                long delay = slot.delay(snapshot);
                if (delay < 0) {
                    log.debug("MQTT hold bus={} block={} reason=AMBIGUOUS", bus.id(), plan.block());
                    continue;
                }
                if (!waitUntil(session, System.nanoTime() + delay)) break;
                if (!poll(session, plan, snapshot, due)) skipSlave = plan.device().slave();
            }
            // 末块也留出观察窗口，及时归档无在途时的重复包；接收器本身不访问数据库。
            if (waitUntil(session, System.nanoTime() + MILLISECONDS.toNanos(config.guardMs()))) {
                flushRejects(null);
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
            if (!paused.add(bus.id())) return;
            // 暂停使整线的有效证明失效。探测恢复本身不能把旧样本重新标成 FRESH。
            plans.forEach(attempts::remove);
            gapStart = System.currentTimeMillis();
            failedRequest = requestId;
            uncertain = sample;
            log.error("存储失败，暂停采集 runId={} bus={} requestId={} start={} reason={}",
                    runId, bus.id(), requestId, gapStart, error.getClass().getSimpleName());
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
                } else {
                    if ("TIMEOUT".equals(outcome)) timeouts++;
                    report(requestId, outcome, ctx.sentAt(), 1);
                }
                if (!"COMMITTED".equals(outcome)) {
                    String failure = outcome;
                    attempts.compute(plan, (key, prior) -> {
                        var last = prior == null ? null : prior.valid();
                        return new Attempt(ctx.sentAt(), failure, last == null ? null :
                                new Confirmation(last.session, last.sampleId, last.receivedNanos, failure));
                    });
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

        private String commit(Session session, ReadPlan plan, DecodedFrame frame) {
            var sample = frame.sample();
            try {
                // 阶段 08 只在隔离台架开启 DEBUG。计时覆盖解码复核和完整事务返回，
                // 与 BUS_END 的接收至释放耗时分开，避免将排队和日志开销算进提交。
                long beforeCommit = System.nanoTime();
                var receipt = writer.commit(frame);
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
                String reason = "SMOKE_RANGE_" + invalid.address();
                report(sample.requestId(), reason, sample.sentAt(), 1);
                return reason;
            } catch (IllegalArgumentException invalid) {
                report(sample.requestId(), "INVALID_SAMPLE", sample.sentAt(), 1);
                return "INVALID_SAMPLE";
            } catch (RuntimeException error) {
                pause(sample.requestId(), sample, error);
                return "STORAGE_FAILURE";
            }
        }
    }
}
