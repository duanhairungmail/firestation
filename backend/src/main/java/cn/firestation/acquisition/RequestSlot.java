package cn.firestation.acquisition;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

import static java.util.concurrent.TimeUnit.*;

/**
 * 每条物理线一份，生命周期长于 MQTT 会话。BusWorker 独占登记、取结果和释放操作。
 * 回调和等待线程通过同一把线路锁排序，锁内只做有限长度的帧校验和内存状态转换，
 * 不做网络、SQL 或日志 I/O。即使 SQL 卡住也只保留一笔认领结果，噪声只累计计数。
 */
final class RequestSlot {
    record Decision(String reason, DecodedFrame frame) {}
    // 正常响应不回显起点。异常响应连数量也没有，检查时只比较站号和功能码。
    private record Signature(int slave, int function, int count) {
        Signature(PollPlan plan) { this(plan.slave(), plan.function(), plan.count()); }
    }

    private final String busId;
    private final boolean bounded;
    private final LongSupplier clock;
    private final Map<Signature, Long> exposed = new HashMap<>();
    private final Map<String, Long> rejects = new HashMap<>();
    private RequestContext current;
    private Decision result;
    private boolean taken;
    // 仅在当前槽记录，不能用累计的噪声计数判断下一笔请求是否见过坏帧。
    private boolean damagedC72;
    private boolean stopped;

    synchronized void stop() {
        stopped = true;
        if (current != null && result == null) decide("STOPPED", null);
    }
    private Long isolatedUntil;
    private String lastRequest;

    RequestSlot(String busId, boolean bounded, LongSupplier clock) {
        this.busId = busId;
        this.bounded = bounded;
        this.clock = clock;
    }

    /**
     * 负数表示无残留上界且同形，跳过本计划；正数表示还需等待的纳秒数。
     * 有界台架同站同码也需等 G，避免前一块的异常帧被下一块认领。
     * 无界场景中可区分的正常帧仍能接收，无法归属的异常帧只作通信计数。
     */
    synchronized long delay(PollPlan plan) {
        if (!busId.equals(plan.busId()) || current != null) throw new IllegalStateException("错线或槽已占用");
        long now = clock.getAsLong();
        if (isolatedUntil != null && isolatedUntil - now > 0) return isolatedUntil - now;
        if (!bounded) return exposed.containsKey(new Signature(plan)) ? -1 : 0;
        exposed.values().removeIf(end -> now - end >= 0);
        long wait = 0;
        for (var entry : exposed.entrySet()) {
            if (sameFunction(entry.getKey(), plan)) wait = Math.max(wait, entry.getValue() - now);
        }
        return wait;
    }

    private static boolean sameFunction(Signature sig, PollPlan plan) {
        return sig.slave == plan.slave() && sig.function == plan.function();
    }

    /** 请求号先产生，起点在占槽时读取。发布可能同步触发回调，所以绝不能发布后才登记。 */
    synchronized RequestContext begin(String runId, long generation, PollPlan plan, long seq, String requestId) {
        if (stopped) return null;
        if (delay(plan) != 0) throw new IllegalStateException("隔离中或同形响应未消歧");
        damagedC72 = false;
        long start = clock.getAsLong();
        current = new RequestContext(requestId, runId, generation, plan, seq, System.currentTimeMillis(),
                start, start + MILLISECONDS.toNanos(plan.timeoutMs()));
        return current;
    }

    /**
     * 接收器入口已取单调时间，不能以消费线程醒来的时间覆盖。即使回调在锁外被挂起，
     * 已结束的请求不能复活，早于新起点的帧也不能认领新槽。返回 null 表示本次成功认领。
     */
    synchronized String receive(long generation, long nanos, long millis, byte[] bytes) {
        if (current == null) {
            return reject(isolatedUntil != null && isolatedUntil - nanos > 0 ? "ISOLATED" : "NO_REQUEST");
        }
        if (generation != current.generation()) return reject("INACTIVE_SESSION");
        if (nanos - current.startNanos() < 0) return reject("BEFORE_REQUEST");
        if (result != null) return reject("ALREADY_ENDED");
        if (nanos - current.deadlineNanos() >= 0) {
            decide("TIMEOUT", null);
            return reject("LATE");
        }

        var p = current.plan();
        var check = FrameValidator.inspect(p.slave(), p.function(), p.count(), bytes);
        if (check == FrameValidator.Result.EXCEPTION) {
            if (!bounded && exposed.keySet().stream().anyMatch(sig -> sameFunction(sig, p))) {
                return reject("AMBIGUOUS_EXCEPTION");
            }
            decide("EXCEPTION_" + Byte.toUnsignedInt(bytes[2]), null);
        } else if (check == FrameValidator.Result.VALID) {
            decide("CLAIMED", new DecodedFrame(current, nanos, millis, bytes));
        } else {
            // 有界模拟台架的 C72 坏帧不提前结束请求，截止前仍可认领正确帧。
            // 限定本从站 03、完整长度坏 CRC 或少一个字，绝不以其他设备的噪声解除跳站。
            if (bounded && "C72".equals(p.blockCode()) && bytes.length >= 3
                    && Byte.toUnsignedInt(bytes[0]) == p.slave() && bytes[1] == 3) {
                int size = p.count() * 2;
                int declared = Byte.toUnsignedInt(bytes[2]);
                damagedC72 |= (check == FrameValidator.Result.BAD_CRC && bytes.length == size + 5)
                        || (bytes.length == size + 3 && (declared == size || declared == size - 2));
            }
            return reject(check.name());
        }
        return null;
    }

    synchronized String reject(String reason) {
        rejects.merge(reason, 1L, Long::sum);
        return reason;
    }

    synchronized Map<String, Long> drainRejects() {
        var snapshot = Map.copyOf(rejects);
        rejects.clear();
        return snapshot;
    }

    private void decide(String reason, DecodedFrame frame) {
        // 两个截止路径（迟到回调、等待线程）作同一裁决。无响应、无界线路沿用超时跳站。
        // DAMAGED_C72 无可提交帧，release 仍对整线执行 G，随后才可发不同长度的 C00。
        if (damagedC72 && "TIMEOUT".equals(reason)) reason = "DAMAGED_C72";
        result = new Decision(reason, frame);
        notifyAll();
    }

    /** 仅使未认领请求失效。已认领事务继续完成，旧会话的回执不能给新会话续期。 */
    synchronized void disconnect(long generation) {
        if (current != null && generation == current.generation() && result == null) decide("DISCONNECTED", null);
    }

    /**
     * 唯一消费者。发布结果未知时，即便发布栈内有同步回调也不得提交。
     * 超时和噪声共用原截止点。返回后槽仍被占用，直到事务和异常处理结束。
     */
    synchronized Decision take(boolean published) throws InterruptedException {
        if (current == null || taken) throw new IllegalStateException("没有可取的请求");
        if (!published && !stopped) decide("SEND_UNKNOWN", null);
        while (result == null) {
            long remaining = current.deadlineNanos() - clock.getAsLong();
            if (remaining <= 0) decide("TIMEOUT", null);
            else NANOSECONDS.timedWait(this, remaining);
        }
        taken = true;
        if (result.frame != null && result.frame.expired(clock.getAsLong())) decide("EXPIRED", null);
        return result;
    }

    /** 从释放时刻保守计算 G。成功包也可能有副本，断线、取消和发布不明都按可能已发处理。 */
    synchronized void release() {
        if (current == null || !taken) throw new IllegalStateException("请求尚未裁决");
        var plan = current.plan();
        long end = clock.getAsLong() + MILLISECONDS.toNanos(plan.guardMs());
        exposed.put(new Signature(plan), end);
        if (result.frame == null) isolatedUntil = end;
        lastRequest = current.requestId();
        current = null;
        result = null;
        taken = false;
    }

    /**
     * 仅供进程内独立模拟通道调用。证据必须覆盖整条线至最后一笔，且不能缩短隔离期。
     * 取走后即失效，旧证据无法解锁下一次发送。MQTT 重连、页面和定时器都没有此入口。
     */
    record DrainProof(String busId, String throughRequest, int pending, UUID evidenceId) {}

    synchronized boolean confirmDrain(DrainProof proof) {
        if (bounded || current != null || lastRequest == null || proof.evidenceId() == null
                || !busId.equals(proof.busId()) || !lastRequest.equals(proof.throughRequest())
                || proof.pending() != 0 || (isolatedUntil != null && isolatedUntil - clock.getAsLong() > 0)) {
            return false;
        }
        exposed.clear();
        lastRequest = null;
        return true;
    }
}
