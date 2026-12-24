package cn.firestation.smoke;

import cn.firestation.acquisition.FrameValidator;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.ReadPlan.Block;
import cn.firestation.station.StationConfig.Device;
import cn.firestation.storage.Sample;
import cn.firestation.storage.SampleWriter.Batch;
import cn.firestation.storage.SampleWriter.Value;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SmokeTest {
    private static final String VERSION = SmokeReadPlan.VERSION;
    private static final Device DEVICE = new Device("S-A", "smoke", 1, VERSION, List.of());
    private static final ReadPlan PLAN = new ReadPlan("L1", DEVICE, Block.S14);

    // 分册 03 的手工帧独立于被测解码器。按原始字而非显示值构造断言。
    private Sample sample(String version, int start, String frame) {
        return new Sample(UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                "L1", "S-A", 1, "smoke", version, "S14", 1, 4, start, 4, 100, 110,
                HexFormat.of().parseHex(frame));
    }

    private Sample negative() {
        return sample(VERSION, 14, "0104080001014500000960feab");
    }

    @Test void missingHasExactlyFourEngineeringPoints() {
        var points = SmokeReadPlan.blocks(DEVICE).stream().flatMap(b -> SmokeValueResolver.missing(b).stream()).toList();
        assertEquals(List.of("smokeline", "temperature", "humidity", "voltage"),
                points.stream().map(SmokeValueResolver.Point::metric).toList());
        assertTrue(points.stream().allMatch(p -> p.value() == null && p.raw() == null));
    }

    @Test void readsMagnitudeAsUnsignedAndPreservesDecimalScale() {
        var s = negative();
        var raw = SmokeDecoder.decode(PLAN, s, FrameValidator.decode(PLAN, s.rawFrame()));
        assertEquals(List.of(1, 325, 0, 2400), raw.stream().map(Value::rawUint16).toList());
        assertEquals(List.of(new BigDecimal("-3.25"), new BigDecimal("0.00"), new BigDecimal("24.00")),
                SmokeValueResolver.resolve(PLAN, new Batch(s, raw)).stream()
                        .map(SmokeValueResolver.Point::value).toList());
    }

    @ParameterizedTest
    @CsvSource({"14,2", "15,10000", "16,10000", "17,65535", "14,325", "15,-1"})
    void rejectsWholeBlockAtOffendingAddress(int address, int raw) {
        int[] words = {1, 325, 0, 2400};
        words[address - 14] = raw;
        assertEquals(address, assertThrows(SmokeDecoder.OutOfRange.class,
                () -> SmokeDecoder.decode(PLAN, negative(), words)).address());
    }

    @Test void refusesShiftedRequestAndIncompleteArray() {
        var shifted = sample(VERSION, 13, "0104080001014500000960feab");
        assertThrows(IllegalArgumentException.class, () -> SmokeDecoder.decode(PLAN, shifted, new int[4]));
        assertThrows(IllegalArgumentException.class, () -> SmokeDecoder.decode(PLAN, negative(), new int[3]));
    }

    @Test void noFallbackForUnknownVersionOrMissingSign() {
        var other = sample("UNKNOWN", 14, "0104080001014500000960feab");
        assertThrows(IllegalStateException.class, () -> SmokeValueResolver.resolve(PLAN, new Batch(other, List.of())));
        var s = negative();
        var raw = SmokeDecoder.decode(PLAN, s, new int[]{1, 325, 0, 2400});
        assertThrows(IllegalStateException.class, () -> SmokeValueResolver.resolve(PLAN, new Batch(s, raw.subList(1, 4))));
    }

    @Test void rejectsForeignSignAndDetailsInconsistentWithFrame() {
        var s = negative();
        var values = new ArrayList<>(SmokeDecoder.decode(PLAN, s, new int[]{1, 325, 0, 2400}));
        for (var sign : List.of(
                new Value(negative().sampleId(), 0, "tempsign", 14, 1, VERSION, "VALID"),
                new Value(s.sampleId(), 0, "tempsign", 14, 0, VERSION, "VALID"),
                new Value(s.sampleId(), 0, "tempsign", 14, 1, "UNKNOWN", "VALID"))) {
            values.set(0, sign);
            assertThrows(IllegalStateException.class, () -> SmokeValueResolver.resolve(PLAN, new Batch(s, values)));
        }
    }
}
