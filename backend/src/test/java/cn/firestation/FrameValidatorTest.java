package cn.firestation;

import cn.firestation.acquisition.FrameValidator;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.StationConfig.Device;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 分册 03 的固定异常帧及结构变体。异常也要校验 CRC，损坏帧不能提前结束原请求。 */
class FrameValidatorTest {
    @ParameterizedTest
    @CsvSource({
            "02830230f1, EXCEPTION",
            "02830230f0, BAD_CRC",
            "02830230f100, LENGTH",
            "02030b0000, ODD_BYTE_COUNT",
            "02030a0000, BYTE_COUNT",
            "02030c0000, SHORT_FRAME",
            "02030c000000000000000000010002007000, LENGTH",
            "02030c0000000000000000000100020070, VALID"
    })
    void classify(String hex, FrameValidator.Result expected) {
        var device = new Device("C-A", "current", 2, "CURRENT-RAW-R1", List.of(1, 2, 3, 4, 5, 6));
        var plan = new ReadPlan("L1", device, ReadPlan.Block.C00);
        var response = HexFormat.of().parseHex(hex);
        assertEquals(expected, FrameValidator.inspect(plan, response));
        assertEquals(expected == FrameValidator.Result.VALID, FrameValidator.matches(plan, response));
    }
}
