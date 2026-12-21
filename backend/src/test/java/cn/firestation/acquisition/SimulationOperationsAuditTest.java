package cn.firestation.acquisition;

import cn.firestation.station.StationConfig.Device;
import cn.firestation.storage.OperationStore.Signal;
import org.junit.jupiter.api.Test;

import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SimulationOperationsAuditTest {
    private static final Device SMOKE = new Device("S-A", "smoke", 1, "SMOKE-V15-R1", List.of());
    private static final Device CURRENT = new Device("C-A", "current", 2, "CURRENT-RAW-R1", List.of(1,2,3,4,5,6));

    @Test void separateLevelsBitsAndScopes() {
        for (int bit = 0; bit < 16; bit++) {
            assertEquals(Set.of(new Signal(0, "FAULT_" + bit), new Signal(0, "SMOKE_LEVEL_5")),
                    SimulationOperations.decode(true, new int[]{0, 1 << bit, 5, 1}));
        }
        assertEquals(Set.of(new Signal(0, "WORK_ABNORMAL")),
                SimulationOperations.decode(true, new int[]{0, 0, 0, 1}));
        assertEquals(Set.of(new Signal(1, "CURRENT_LIMIT"), new Signal(6, "CURRENT_LIMIT"), new Signal(0, "FAULT_15")),
                SimulationOperations.decode(false, new int[]{0, 0, 0, 0, 32768, 33}));
        assertThrows(IllegalArgumentException.class, () -> SimulationOperations.decode(true, new int[]{0,0,6,0}));
        assertThrows(IllegalArgumentException.class, () -> SimulationOperations.decode(false, new int[]{0,0,0,0,0,64}));
    }

    @Test void validateWholeEcho() {
        var reset = SimulationChannel.command(SMOKE, "RESET");
        assertEquals("ACKNOWLEDGED", SimulationChannel.validate(reset, reset));
        for (String other : List.of("MUTE", "UNMUTE", "TEST_STOP", "TEST_FIRE", "TEST_FAULT")) {
            assertEquals("INVALID_REPLY", SimulationChannel.validate(reset, SimulationChannel.command(SMOKE, other)));
        }
        assertNull(SimulationChannel.command(SMOKE, "CLEAR"));
        assertNull(SimulationChannel.command(CURRENT, "RESET"));
        var clear = SimulationChannel.command(CURRENT, "CLEAR");
        assertEquals("INVALID_REPLY", SimulationChannel.validate(clear, clear));
        assertEquals("INVALID_REPLY", SimulationChannel.validate(clear, new byte[0]));
    }

    @Test void corruptOrDifferentReplyCannotRestore() {
        var poll = SimulationChannel.status(CURRENT);
        var raw = HexFormat.of().parseHex("02030c0000000000000000000100020070");
        assertEquals("VALID", SimulationChannel.validate(poll, raw));
        raw[10] ^= 1;
        assertEquals("INVALID_REPLY", SimulationChannel.validate(poll, raw));
        assertEquals("REJECTED", SimulationChannel.validate(poll, HexFormat.of().parseHex("02830230f1")));
    }
}
