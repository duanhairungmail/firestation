package cn.firestation.acquisition;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 截止点、清空边界和消费者暂停不依赖 Thread.sleep 的精度。
 * 各测试独占一条线和一个单调时钟，帧由独立模拟器预先计算，解析器看不到场景编号。
 */
class RequestSlotTest {
    private static final long MS = 1_000_000;
    private static final PollPlan A = plan(75, 6), B = plan(81, 6);
    private static final byte[] FIRST = hex("02030c004b00007fff8000ffff002a76c4");
    private static final byte[] SECOND = hex("02030c005100007fff8000ffff002a03dc");
    private final AtomicLong now = new AtomicLong();
    private final String run = id();
    private final RequestSlot slot = new RequestSlot("L1", false, now::get);

    private static String id() { return UUID.randomUUID().toString(); }
    private static byte[] hex(String s) { return HexFormat.of().parseHex(s); }

    private static PollPlan plan(int start, int count) {
        return new PollPlan("L1", "C-A", "current", 2, 3, start, count, "B" + start,
                "B06-TEST", "fixture", 200, 100, 50, 300);
    }

    private RequestContext begin(PollPlan plan, int generation) {
        return slot.begin(run, generation, plan, 1, id());
    }

    private String reply(int generation, byte[] frame) {
        return slot.receive(generation, now.get(), 1797673000000L + now.get() / MS, frame);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void t02Deadline(long offset) throws InterruptedException {
        var ctx = begin(A, 1);
        now.set(ctx.deadlineNanos() + offset);
        assertEquals(offset < 0 ? null : "LATE", reply(1, FIRST));
        // 消费时三种情况都已过截止点。唯一有效的是进入接收器时尚未超时的那一笔。
        now.addAndGet(10 * MS);
        var outcome = slot.take(true);
        assertEquals(offset < 0 ? "CLAIMED" : "TIMEOUT", outcome.reason());
        assertEquals(offset < 0, outcome.frame() != null);
        assertThrows(IllegalStateException.class, () -> slot.take(true));
        assertEquals("ALREADY_ENDED", reply(1, FIRST));
        System.out.printf("T02 request=%s deadline_ns=%d offset_ns=%d outcome=%s rejects=%s%n",
                ctx.requestId(), ctx.deadlineNanos(), offset, outcome.reason(), slot.drainRejects());
        slot.release();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void damagedC72WaitsForDeadlineAndGuard(boolean bounded) throws InterruptedException {
        var line = new RequestSlot("L1", bounded, now::get);
        var c72 = new PollPlan("L1","C-A","current",2,3,72,65,"C72","CURRENT-RAW-R1","test",200,100,50,300);
        var ctx = line.begin(run,1,c72,1,id());
        byte[] shortFrame = Arrays.copyOf(hex("020382"),133);
        assertEquals("SHORT_FRAME",line.receive(1,now.get(),0,shortFrame));
        now.set(ctx.deadlineNanos());
        assertEquals(bounded ? "DAMAGED_C72" : "TIMEOUT", line.take(true).reason());
        line.release();
        assertEquals(50*MS, line.delay(plan(0,6)));
        now.addAndGet(50*MS);
        assertEquals(0,line.delay(plan(0,6)));
        if (bounded) {
            var next = line.begin(run,1,c72,2,id());
            now.set(next.deadlineNanos());
            assertEquals("TIMEOUT",line.take(true).reason());
        }
    }

    @Test void t03NoiseCannotMoveDeadline() throws InterruptedException {
        var ctx = begin(A, 1);
        var cases = Map.of("09030c0000", "WRONG_SLAVE", "02040c0000", "WRONG_FUNCTION",
                "02030b0000", "ODD_BYTE_COUNT", "02030e0000", "BYTE_COUNT", "02030c0000", "SHORT_FRAME",
                "02830230f0", "BAD_CRC", "02830230f100", "LENGTH",
                "02030c004b00007fff8000ffff002a76c5", "BAD_CRC");
        for (var row : cases.entrySet()) {
            now.addAndGet(10 * MS);
            assertEquals(row.getValue(), reply(1, hex(row.getKey())));
        }
        now.set(ctx.deadlineNanos() - 1);
        assertEquals("LENGTH", reply(1, Arrays.copyOf(FIRST, FIRST.length * 2)));
        now.incrementAndGet();
        assertEquals("TIMEOUT", slot.take(true).reason());
        var reasons = slot.drainRejects();
        assertEquals(2L, reasons.get("BAD_CRC"));
        assertEquals(2L, reasons.get("LENGTH"));
        System.out.printf("T03 request=%s outcome=TIMEOUT at_ns=%d rejects=%s%n", ctx.requestId(), now.get(), reasons);
        slot.release();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void t04EqualLengths(boolean drain) throws InterruptedException {
        // 独立通道只有这一个延迟队列。超时后，第一份旧帧在隔离中到达，第二份仍留在队列。
        var pending = new ArrayDeque<>(List.of(FIRST, FIRST));
        var first = begin(A, 1);
        now.set(first.deadlineNanos());
        assertEquals("TIMEOUT", slot.take(true).reason());
        slot.release();
        now.addAndGet(25 * MS);
        assertEquals("ISOLATED", reply(1, pending.remove()));
        assertThrows(IllegalStateException.class, () -> begin(plan(72, 65), 1));
        now.addAndGet(25 * MS);
        slot.disconnect(1);
        assertEquals(-1, slot.delay(B));
        assertEquals(0, slot.delay(plan(72, 65)));
        assertThrows(IllegalStateException.class, () -> begin(B, 2));
        var evidence = UUID.randomUUID();
        if (drain) pending.clear();
        var proof = new RequestSlot.DrainProof("L1", first.requestId(), pending.size(), evidence);
        boolean granted = slot.confirmDrain(proof);
        assertEquals(drain, granted);
        System.out.printf("T04 start=75 request=%s timeout_ns=%d proof_ns=%d proof=%s granted=%s rejects=%s%n",
                first.requestId(), first.deadlineNanos(), now.get(), proof, granted, slot.drainRejects());
        if (!drain) {
            assertEquals("NO_REQUEST", reply(2, pending.remove()));
            assertThrows(IllegalStateException.class, () -> begin(B, 2));
            return;
        }
        var next = begin(B, 2);
        assertNull(reply(2, SECOND));
        var decoded = slot.take(true).frame();
        assertSame(next, decoded.context());
        assertArrayEquals(new int[]{81, 0, 32767, 32768, 65535, 42}, decoded.words());
        assertThrows(IllegalArgumentException.class, () -> decoded.wordAt(80));
        assertThrows(IllegalArgumentException.class, () -> decoded.wordAt(87));
        decoded.words()[0] = 75;
        assertEquals(81, decoded.wordAt(81));
        assertEquals(42, decoded.wordAt(86));
        slot.release();
        assertFalse(slot.confirmDrain(proof));
        assertEquals(-1, slot.delay(A)); // 成功响应的副本同样有风险
        System.out.printf("T04 request=%s send_ns=%d start=%d decoded=%s%n", next.requestId(), next.startNanos(),
                decoded.sample().startAddr(), Arrays.toString(decoded.words()));
    }

    @Test void ambiguousExceptionHasNoCount() throws InterruptedException {
        begin(A, 1);
        assertNull(reply(1, FIRST));
        assertNotNull(slot.take(true).frame());
        slot.release();
        begin(plan(72, 65), 1);
        assertEquals("AMBIGUOUS_EXCEPTION", reply(1, hex("02830230f1")));
        now.addAndGet(100 * MS);
        assertEquals("TIMEOUT", slot.take(true).reason());
        slot.release();
    }

    @Test void t05OldCallbacksAndDisconnectDuringCommit() throws InterruptedException {
        var ctx = begin(A, 2);
        assertEquals("INACTIVE_SESSION", reply(1, FIRST));
        slot.disconnect(1);
        assertNull(reply(2, FIRST));
        var decision = slot.take(true);
        slot.disconnect(2);
        assertEquals("ALREADY_ENDED", reply(2, FIRST));
        assertThrows(IllegalStateException.class, () -> begin(B, 3));
        assertThrows(IllegalStateException.class, () -> slot.take(true));
        assertEquals(ctx.requestId(), decision.frame().sample().requestId());
        slot.release();
        assertEquals("NO_REQUEST", reply(2, FIRST));
        System.out.printf("T05 request=%s generation=2 claims=1 rejects=%s%n", ctx.requestId(), slot.drainRejects());
    }

    @Test void t07ConsumerPausedAcrossExpiry() throws InterruptedException {
        var ctx = begin(A, 1);
        now.addAndGet(MS);
        assertNull(reply(1, FIRST));
        now.addAndGet(300 * MS);
        for (int i = 0; i < 10; i++) assertEquals("ALREADY_ENDED", reply(1, FIRST));
        var decision = slot.take(true);
        assertNull(decision.frame());
        assertEquals("EXPIRED", decision.reason());
        slot.release();
        assertEquals(50 * MS, slot.delay(B));
        System.out.printf("T07 request=%s age_ms=300 outcome=%s rejects=%s%n", ctx.requestId(), decision.reason(), slot.drainRejects());
    }

    @Test void unknownSendCannotCommitEvenWithEarlyReply() throws InterruptedException {
        begin(A, 1);
        assertNull(reply(1, FIRST));
        var outcome = slot.take(false);
        assertEquals("SEND_UNKNOWN", outcome.reason());
        assertNull(outcome.frame());
        slot.release();
        assertEquals(50 * MS, slot.delay(plan(72, 65)));
        now.addAndGet(50 * MS);
        assertEquals(-1, slot.delay(B));
    }

    @Test void stopCancelsWaitingSlot() throws InterruptedException {
        begin(A, 1);
        slot.stop();
        assertEquals("ALREADY_ENDED", reply(1, FIRST));
        assertEquals("STOPPED", slot.take(true).reason());
        slot.release();
        assertNull(begin(B, 2));
    }
}
