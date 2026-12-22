package cn.firestation.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class PeripheralReadingTest {
    @Test void zeroDoesNotFillMissingCoilsOrProvideFeedback() {
        var channels = PeripheralReading.channels(new int[]{0}, 351);
        assertEquals(0,channels.getFirst().coil());
        assertEquals(351,channels.getFirst().coilAt());
        assertNull(channels.get(1).coil());
        assertNull(channels.get(1).coilAt());
        assertTrue(channels.stream().allMatch(c -> c.input()==null && c.inputAt()==null
                && c.feedback()==null && c.feedbackAt()==null));
    }

    @Test void signedLegacyAndUnsignedCandidatesRemainDistinct() {
        assertEquals(new PeripheralReading.Comparison(0,256,65536,2),
                PeripheralReading.compare(new int[]{1,0},0,2));
        assertEquals(new PeripheralReading.Comparison(0,-32768,32768,2),
                PeripheralReading.compare(new int[]{0,32768},0,2));
        assertEquals(4294967295L,PeripheralReading.compare(new int[]{65535,65535},0,4).unsigned());
    }

    private List<Integer> openings(int threshold, int limit) {
        var events = new ArrayList<Integer>();
        long count = 0;
        var v = BigDecimal.valueOf(limit);
        for (int n=1; n<=5; n++) {
            var result = PeripheralReading.evaluate(count,v.subtract(BigDecimal.ONE),v,threshold);
            count = result.count();
            if (result.opened()) events.add(n);
        }
        assertEquals(5,count);
        assertEquals(0,PeripheralReading.evaluate(count,v,v,threshold).count());
        return events;
    }

    @ParameterizedTest
    @CsvSource({"2,4","4,4","4,2"})
    void independentSharedAndSwappedThresholds(int ac, int dc) {
        assertEquals(List.of(ac),openings(ac,198));
        assertEquals(List.of(dc),openings(dc,21));
    }
}
