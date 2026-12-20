package cn.firestation.query;

import cn.firestation.acquisition.MqttTransport;
import cn.firestation.acquisition.PollCoordinator;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.storage.Sample;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class BackendAuditTest {
    private static StationConfig.Bus bus(String id, String gateway) {
        String topic = "firetopic/" + gateway;
        return new StationConfig.Bus(id, gateway, 1, topic + "/up", topic + "/down",
                List.of(new StationConfig.Device("S-" + id, "smoke", 1, "SMOKE-V15-R1", List.of())));
    }
    private final StationCatalog catalog = new StationCatalog(new StationConfig("W-S", "S", true, "mysql",
            "firestation_sim_s", 13306, 11883, 5000, 1200, 500, 15000,
            List.of(bus("L1", "sim-a"), bus("L2", "sim-b"))));

    @Test void rollbackWithoutProofAndMonotonicAgeWhilePaused() {
        var service = new MonitorQueryService(catalog, null, null);
        var plan = catalog.plans().getFirst();
        var id = UUID.randomUUID().toString();
        var sample = new Sample(id, id, id, "L1", "S-L1", 1, "smoke", "SMOKE-V15-R1",
                "S01", 1, 4, 1, 1, 990, 1000, new byte[0]);
        var offline = new PollCoordinator.Status(false, Set.of(), Map.of(), Map.of(), Map.of("L1",
                new PollCoordinator.LineState("OFFLINE", 0, null, false, "NOT_PAUSED", null, null)));
        assertEquals("LAST_KNOWN", service.view(plan, sample, offline, 15999, null).freshness());
        assertEquals("STALE", service.view(plan, sample, offline, 16000, null).freshness());
        assertEquals("CLOCK_ANOMALY", service.view(plan, sample, offline, 1100, null).reason());
        var rolled = service.view(plan, sample, offline, 500, null);
        assertNull(rolled.ageMs());
        assertEquals("CLOCK_ANOMALY", rolled.reason());
        assertEquals(1000L, rolled.receivedAt());
        var paused = new PollCoordinator.Status(true, Set.of("L1"), Map.of(), Map.of(plan,
                new PollCoordinator.Observation(id, 15000, null, 990, "COMMITTED")), Map.of("L1",
                new PollCoordinator.LineState("PROBING", 0, null, false, "PAUSED", 1234L, null)));
        for (long now : new long[]{9999999, 500}) {
            var block = service.view(plan, sample, paused, now, null);
            assertEquals(15000L, block.ageMs());
            assertEquals("STALE", block.freshness());
            assertEquals("PAUSED", block.line().storage());
            assertEquals(0, block.remainingMs());
        }
        assertEquals("PAUSED", service.view(plan, null, paused, 500, null).line().storage());
    }

    @Test void expiredSequenceDoesNotMaskNewerSampleAfterClockRollback() {
        var service = new MonitorQueryService(catalog, null, null);
        var plan = catalog.plans().getFirst();
        var offline = new PollCoordinator.Status(false, Set.of(), Map.of(), Map.of(), Map.of("L1",
                new PollCoordinator.LineState("OFFLINE", 0, null, false, "NOT_PAUSED", null, null)));
        var firstId = UUID.randomUUID().toString();
        var nextId = UUID.randomUUID().toString();
        var first = new Sample(firstId, firstId, firstId, "L1", "S-L1", 1, "smoke", "SMOKE-V15-R1",
                "S01", 1, 4, 1, 1, 990, 1000, new byte[0]);
        var next = new Sample(nextId, nextId, firstId, "L1", "S-L1", 1, "smoke", "SMOKE-V15-R1",
                "S01", 2, 4, 1, 1, 490, 500, new byte[0]);
        assertEquals("STALE", service.view(plan, first, offline, 16000, null).freshness());
        var block = service.view(plan, next, offline, 600, null);
        assertEquals(100L, block.ageMs());
        assertEquals("LAST_KNOWN", block.freshness());
        assertEquals("OFFLINE", block.reason());
    }

    @Test void concurrentFailuresAndCooldown() {
        var clock = new AtomicLong();
        var throttle = new LoginThrottle(clock::get);
        var evaluated = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 30; i++) pool.execute(() -> throttle.accept(() -> {
                evaluated.incrementAndGet();
                return false;
            }));
        }
        assertEquals(5, evaluated.get());
        clock.set(TimeUnit.SECONDS.toNanos(30) - 1);
        assertFalse(throttle.accept(() -> true));
        clock.incrementAndGet();
        for (int round = 0; round < 2; round++) {
            for (int i = 0; i < 4; i++) assertFalse(throttle.accept(() -> false));
            assertTrue(throttle.accept(() -> true));
        }
    }

    @Test void oneWorkerInterruptedOtherStopsNormally() throws Exception {
        // 只启动真实线路任务，不启动定时 MQTT 连接。断开状态不访问存储。
        var coordinator = new PollCoordinator(catalog, new MqttTransport(catalog), null, true, true);
        var field = PollCoordinator.class.getDeclaredField("workers");
        field.setAccessible(true);
        var workers = (List<?>) field.get(coordinator);
        var first = Thread.ofPlatform().start((Runnable) workers.get(0));
        var second = Thread.ofPlatform().start((Runnable) workers.get(1));
        try {
            first.interrupt();
            first.join(2000);
            var state = coordinator.status().lines().get("L1");
            assertFalse(state.expectedStop());
            assertEquals("FAILED", state.task());
            assertEquals("INTERRUPTED", state.exitReason());
            assertTrue(second.isAlive());
        } finally {
            coordinator.stop();
            second.join(2000);
        }
        assertEquals("STOPPED", coordinator.status().lines().get("L2").task());
        assertTrue(coordinator.status().lines().get("L2").expectedStop());
    }
}
