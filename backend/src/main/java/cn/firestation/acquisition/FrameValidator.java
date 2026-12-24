package cn.firestation.acquisition;

import cn.firestation.station.ReadPlan;

/** 透传网关一条消息只传一帧完整 RTU。此处不做单位换算，也不根据数值猜起点。 */
public final class FrameValidator {
    private FrameValidator() {}

    public static byte[] request(ReadPlan plan) {
        var block = plan.block();
        byte[] frame = {(byte) plan.device().slave(), (byte) block.function,
                (byte) (block.start >>> 8), (byte) block.start,
                (byte) (block.count >>> 8), (byte) block.count, 0, 0};
        int crc = crc16(frame);
        frame[6] = (byte) crc;
        frame[7] = (byte) (crc >>> 8);
        return frame;
    }

    /** 原因名同时用于脱敏日志和 acquisition_event，保持在 32 字符内。 */
    public enum Result {
        VALID, SHORT_FRAME, WRONG_SLAVE, WRONG_FUNCTION, ODD_BYTE_COUNT, BYTE_COUNT, LENGTH, BAD_CRC, EXCEPTION
    }

    public static boolean matches(ReadPlan plan, byte[] response) {
        return inspect(plan, response) == Result.VALID;
    }

    /**
     * 按线路已有的请求快照逐项核对。第三字节在正常响应中是无符号字节数
     * （C72 为 0x82），在异常响应中则是异常码。异常帧必须恰好五字节且
     * CRC 正确，避免把损坏的噪声视作设备明确应答而提前结束等待。
     */
    public static Result inspect(ReadPlan plan, byte[] response) {
        return inspect(plan.device().slave(), plan.block().function, plan.block().count, response);
    }

    static Result inspect(int slave, int requestedFunction, int count, byte[] response) {
        if (response.length < 5) return Result.SHORT_FRAME;
        if (Byte.toUnsignedInt(response[0]) != slave) return Result.WRONG_SLAVE;
        int function = Byte.toUnsignedInt(response[1]);
        boolean exception = function == (requestedFunction | 0x80);
        if (!exception && function != requestedFunction) return Result.WRONG_FUNCTION;
        int bytes = Byte.toUnsignedInt(response[2]);
        if (!exception && requestedFunction != 1 && (bytes & 1) != 0) return Result.ODD_BYTE_COUNT;
        if (!exception && bytes != (requestedFunction == 1 ? (count + 7) / 8 : 2 * count)) return Result.BYTE_COUNT;
        int expected = exception ? 5 : 5 + bytes;
        if (response.length < expected) return Result.SHORT_FRAME;
        if (response.length != expected) return Result.LENGTH;
        int crc = Byte.toUnsignedInt(response[expected - 2]) | Byte.toUnsignedInt(response[expected - 1]) << 8;
        if (crc16(response) != crc) return Result.BAD_CRC;
        // 01 响应低位在前。未使用的高位不能携带其它通道的数据。
        if (!exception && function == 1 && count % 8 != 0
                && (Byte.toUnsignedInt(response[2 + bytes]) >>> (count % 8)) != 0) return Result.BYTE_COUNT;
        return exception ? Result.EXCEPTION : Result.VALID;
    }

    /** 仅供已通过 inspect 的正常帧使用。每个字节先转无符号，再按大端合成 0～65535。 */
    static int[] words(byte[] frame, int count) {
        int[] result = new int[count];
        for (int i = 0; i < count; i++) {
            if (frame[1] == 1) {
                result[i] = (frame[3 + i / 8] >>> (i % 8)) & 1;
                continue;
            }
            int offset = 3 + 2 * i;
            result[i] = Byte.toUnsignedInt(frame[offset]) << 8 | Byte.toUnsignedInt(frame[offset + 1]);
        }
        return result;
    }

    /** 独立数据库写入路径也必须验证原帧，不能从未验证的历史输入绕过 CRC。 */
    public static int[] decode(ReadPlan plan, byte[] frame) {
        if (!matches(plan, frame)) throw new IllegalArgumentException("响应与请求不符");
        return words(frame, plan.block().count);
    }

    public static int wordAt(int[] words, int start, int address) {
        int index = address - start;
        if (index < 0 || index >= words.length) throw new IllegalArgumentException("地址越界 " + address);
        return words[index];
    }

    // Modbus CRC 只覆盖末尾校验字之前的数据。寄存器高字节在前，CRC 则低字节在前。
    static int crc16(byte[] frame) {
        int crc = 0xffff;
        for (int i = 0; i < frame.length - 2; i++) {
            crc ^= Byte.toUnsignedInt(frame[i]);
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0xa001);
            }
        }
        return crc;
    }
}
