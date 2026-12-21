package cn.firestation.acquisition;

import cn.firestation.acquisition.SimulationChannel.Target;
import cn.firestation.station.StationCatalog;
import cn.firestation.storage.OperationStore;
import cn.firestation.storage.OperationStore.Control;
import cn.firestation.storage.OperationStore.Signal;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

import static org.springframework.http.HttpStatus.*;

@Service
@ConditionalOnProperty(name="simulation.operations-enabled", havingValue="true")
public final class SimulationOperations {
    public record Observation(String deviceId, String state, long lastAttemptAt, Long lastValidAt, String lastValidFrame) {}
    private final Map<String, Target> targets = new LinkedHashMap<>();
    private final Map<String, ReentrantLock> busLocks = new HashMap<>();
    private final Map<String, Observation> status = new ConcurrentHashMap<>();
    private final ScheduledExecutorService workers;
    private final SimulationChannel channel;
    private final OperationStore store;
    private final long interval, expiry;
    private final boolean enabled;

    public SimulationOperations(StationCatalog catalog, SimulationChannel channel, OperationStore store,
                                @Value("${simulation.polling-enabled:true}") boolean enabled) {
        this.channel = channel;
        this.store = store;
        this.enabled = enabled;
        interval = catalog.config().periodMs();
        expiry = catalog.config().expiryMs();
        for (var bus : catalog.config().buses()) {
            busLocks.put(bus.id(), new ReentrantLock(true));
            for (var device : bus.devices()) {
                targets.put(device.id(), new Target(bus, device));
                status.put(device.id(), new Observation(device.id(), enabled ? "WAITING" : "DISABLED", 0, null, null));
            }
        }
        workers = Executors.newScheduledThreadPool(busLocks.size());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!enabled) return;
        for (var target : targets.values()) {
            workers.scheduleWithFixedDelay(() -> read(target), 0, interval, TimeUnit.MILLISECONDS);
        }
    }

    @PreDestroy public void close() { workers.shutdownNow(); }

    public Target require(String id) {
        var target = targets.get(id);
        if (target == null) throw new ResponseStatusException(NOT_FOUND);
        return target;
    }

    private Observation observation(String id) {
        var last = status.get(id);
        long age = System.currentTimeMillis() - last.lastAttemptAt;
        if ("VALID".equals(last.state) && (age < 0 || age >= expiry)) {
            return new Observation(id, "STALE", last.lastAttemptAt, last.lastValidAt, last.lastValidFrame);
        }
        return last;
    }

    public List<Observation> status() { return targets.keySet().stream().map(this::observation).toList(); }

    // 只解码专用模拟通道的完整响应。普通 C00、历史原帧、测量值均不能触发此路径。
    static Set<Signal> decode(boolean smoke, int[] words) {
        Set<Signal> signals = new LinkedHashSet<>();
        int faults = smoke ? words[1] : words[4];
        if (smoke) {
            if (words[0] > 1000 || words[2] > 5 || words[3] > 1) throw new IllegalArgumentException();
            if (words[2] != 0) signals.add(new Signal(0, "SMOKE_LEVEL_" + words[2]));
            // 模拟器工作状态是各故障的汇总，只有独立异常才另建事件。
            if (words[3] == 1 && faults == 0) signals.add(new Signal(0, "WORK_ABNORMAL"));
        } else {
            if (words[5] > 63) throw new IllegalArgumentException();
            for (int loop = 1; loop <= 6; loop++) {
                if ((words[5] & (1 << (loop - 1))) != 0) signals.add(new Signal(loop, "CURRENT_LIMIT"));
            }
        }
        for (int bit = 0; bit < 16; bit++) {
            if ((faults & (1 << bit)) != 0) signals.add(new Signal(0, "FAULT_" + bit));
        }
        return signals;
    }

    private void read(Target target) {
        var lock = busLocks.get(target.bus().id());
        lock.lock();
        try {
            if (workers.isShutdown()) return;
            var device = target.device();
            String id = device.id();
            var prior = status.get(id);
            String result;
            try {
                var reply = channel.exchange(target, SimulationChannel.status(device));
                result = reply.outcome();
                if (result.equals("VALID")) {
                    boolean smoke = device.module().equals("smoke");
                    var signals = decode(smoke, FrameValidator.words(reply.frame(), smoke ? 4 : 6));
                    String raw = HexFormat.of().formatHex(reply.frame());
                    long now = System.currentTimeMillis();
                    store.observe(device, signals, UUID.randomUUID().toString(), raw, now);
                    status.put(id, new Observation(id, "VALID", now, now, raw));
                    return;
                }
            } catch (IllegalArgumentException invalid) {
                result = "INVALID_STATUS";
            } catch (RuntimeException failure) {
                result = "STORAGE_ERROR";
                LoggerFactory.getLogger(getClass()).warn("模拟状态未提交 device={} cause={}", id, failure.getClass().getSimpleName());
            }
            status.put(id, new Observation(id, result, System.currentTimeMillis(), prior.lastValidAt, prior.lastValidFrame));
        } finally {
            lock.unlock();
        }
    }

    /** 按请求号返回首次结果。控制回执只更新操作流水，恢复与人工确认各走独立事务。 */
    public Control execute(String id, String action, String request) {
        var target = require(id);
        byte[] frame = SimulationChannel.command(target.device(), action);
        if (frame == null) throw new ResponseStatusException(BAD_REQUEST, "此设备不支持该动作");
        var lock = busLocks.get(target.bus().id());
        try {
            if (!lock.tryLock(2, TimeUnit.SECONDS)) throw new ResponseStatusException(CONFLICT, "线路忙");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }
        try {
            var previous = store.control(request);
            if (previous != null) {
                if (!previous.deviceId().equals(id) || !previous.action().equals(action))
                    throw new ResponseStatusException(CONFLICT, "请求号已用于其他操作");
                return previous;
            }
            if (!enabled || workers.isShutdown() || !"VALID".equals(observation(id).state))
                throw new ResponseStatusException(CONFLICT, "没有有效的模拟设备状态");
            store.begin(request, id, action, HexFormat.of().formatHex(frame));
            var reply = channel.exchange(target, frame);
            return store.finish(request, reply.outcome(),
                    reply.frame() == null ? null : HexFormat.of().formatHex(reply.frame()));
        } finally {
            lock.unlock();
        }
    }
}
