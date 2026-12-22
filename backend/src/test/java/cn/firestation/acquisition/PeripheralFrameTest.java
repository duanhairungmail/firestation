package cn.firestation.acquisition;

import cn.firestation.storage.PeripheralStore;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PeripheralFrameTest {
    private byte[] reply(int mask) {
        var data = new byte[]{1,1,1,(byte)mask,0,0};
        int crc = FrameValidator.crc16(data);
        data[4] = (byte)crc;
        data[5] = (byte)(crc >>> 8);
        return data;
    }

    @Test void onlyFourBitsFromValidatedIoFrames() {
        var plan = PeripheralStore.PLANS.getLast();
        for (int value=0;value<16;value++) {
            var words = FrameValidator.decode(plan,reply(value));
            for (int n=0;n<4;n++) assertEquals((value>>n)&1,words[n]);
        }
        assertEquals(FrameValidator.Result.BYTE_COUNT,FrameValidator.inspect(plan,reply(16)));
        byte[] damaged = reply(1);
        damaged[3] = 0;
        assertEquals(FrameValidator.Result.BAD_CRC,FrameValidator.inspect(plan,damaged));
        assertFalse(FrameValidator.matches(PeripheralStore.PLANS.getFirst(),reply(1)));
        assertThrows(IllegalArgumentException.class,() -> FrameValidator.decode(plan,damaged));
    }
}
