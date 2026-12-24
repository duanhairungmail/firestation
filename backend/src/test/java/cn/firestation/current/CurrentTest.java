package cn.firestation.current;

import cn.firestation.current.CurrentDecoder.Register;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.ReadPlan.Block;
import cn.firestation.station.StationConfig.Device;
import cn.firestation.storage.Sample;
import cn.firestation.storage.SampleWriter.Batch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CurrentTest {
    private static final List<Integer> SIX = List.of(1,2,3,4,5,6);
    private static final String VERSION = "CURRENT-RAW-R1";
    private static final Device DEVICE = new Device("C-A", "current", 2, VERSION, SIX, "SIM-C6");
    private static final ReadPlan LOOPS = new ReadPlan("L1", DEVICE, Block.C72);
    private static final ReadPlan STATUS = new ReadPlan("L1", DEVICE, Block.C00);

    private static String id() { return UUID.randomUUID().toString(); }

    private static Sample sample() {
        return new Sample(id(), id(), id(), "L1", "C-A", 2, "current", VERSION, "C00", 1,
                3, 0, 6, 1, 2, HexFormat.of().parseHex("02030c0000000000000000000100020070"));
    }

    @Test void onlyConfiguredModelAndSixPhysicalLoops() {
        assertEquals(List.of(Block.C72, Block.C00), CurrentReadPlan.blocks(DEVICE));
        for (Device wrong : List.of(new Device("C-A","current",2,VERSION,SIX,null),
                new Device("C-A","current",2,VERSION,SIX,"unknown"),
                new Device("C-A","current",2,"R2",SIX,"SIM-C6"),
                new Device("C-A","smoke",2,VERSION,SIX,"SIM-C6"),
                new Device("C-A","current",2,VERSION,List.of(1,2,3,4,5,5),"SIM-C6"))) {
            assertThrows(IllegalArgumentException.class, () -> CurrentReadPlan.blocks(wrong));
        }
    }

    @Test void rejectIncompleteOrDuplicateDefinitions() {
        var points = new ArrayList<>(CurrentDecoder.registers(Block.C72));
        assertThrows(IllegalArgumentException.class, () -> CurrentDecoder.validateLoops(points.subList(1,48)));
        for (var p : List.of(new Register(1,"totalLeakage",76), new Register(1,"totalLeakage",123),
                new Register(0,"totalLeakage",75), new Register(1,"powerFactor",75),
                new Register(7,"totalLeakage",75), new Register(1,"other",75))) {
            points.set(0, p);
            assertThrows(IllegalArgumentException.class, () -> CurrentDecoder.validateLoops(points));
        }
    }

    @Test void rejectCrossBlockAndMalformedBatch() {
        var sample = sample();
        assertThrows(IllegalArgumentException.class, () -> CurrentDecoder.decode(LOOPS, sample, new int[65]));
        assertThrows(IllegalArgumentException.class, () -> CurrentDecoder.decode(STATUS, sample, new int[5]));
        assertThrows(IllegalArgumentException.class, () -> CurrentDecoder.decode(STATUS, sample, new int[]{0,0,0,0,-1,2}));
        var words = new int[]{0,0,0,0,1,2};
        var other = new Batch(sample, CurrentDecoder.decode(STATUS, sample(), words));
        assertThrows(IllegalStateException.class, () -> CurrentValueResolver.resolve(STATUS,other,Map.of()));
        var wrong = new Batch(sample, CurrentDecoder.decode(STATUS,sample,new int[]{0,0,0,0,2,1}));
        assertThrows(IllegalStateException.class, () -> CurrentValueResolver.resolve(STATUS,wrong,Map.of()));
    }

    @ParameterizedTest
    @CsvSource({"0,0,0.000,0.00", "1000,1000,1.000,10.00", "32767,32767,32.767,327.67",
            "32768,-32768,-32.768,327.68", "65535,-1,-0.001,655.35"})
    void b04AllThirtyWavePoints(int raw, int signed, String legacy, String protocol) {
        int count = 0;
        for (var register : CurrentDecoder.registers(Block.C72)) {
            if (register.address() < 93) continue;
            var p = CurrentValueResolver.display(register,raw,true);
            assertEquals(raw,p.raw());
            assertEquals(signed,p.legacyShort());
            assertEquals(legacy,p.legacyValue().toPlainString());
            assertEquals(protocol,p.protocolValue().toPlainString());
            count++;
        }
        assertEquals(30,count);
    }
}
