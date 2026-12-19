package cn.firestation.storage;

import java.util.Arrays;
import java.util.UUID;

/**
 * 一条完整的区块响应。blockSeq 在发送前分配，即使接收时间相同或系统时钟回拨，
 * 也可以判断哪一次请求更新。原始帧包含站号、未映射寄存器和 CRC，不允许外部修改。
 */
public record Sample(String sampleId, String requestId, String runId, String busId, String deviceId,
                     int slaveAddr, String module, String profile, String block, long blockSeq,
                     int functionCode, int startAddr, int wordCount, long sentAt, long receivedAt, byte[] rawFrame) {
    public Sample {
        for (String id : new String[]{sampleId, requestId, runId}) {
            if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("编号必须是小写完整 UUID");
        }
        if (blockSeq <= 0) throw new IllegalArgumentException("blockSeq 必须为正");
        rawFrame = rawFrame.clone();
    }

    @Override public byte[] rawFrame() { return rawFrame.clone(); }

    /** 重新构造回调可能产生新的候选 sampleId，幂等键始终是 requestId。数组必须按内容比较。 */
    boolean sameResponse(Sample other) {
        return requestId.equals(other.requestId) && runId.equals(other.runId) && busId.equals(other.busId)
                && deviceId.equals(other.deviceId) && slaveAddr == other.slaveAddr && module.equals(other.module)
                && profile.equals(other.profile) && block.equals(other.block) && blockSeq == other.blockSeq
                && functionCode == other.functionCode && startAddr == other.startAddr && wordCount == other.wordCount
                && sentAt == other.sentAt && receivedAt == other.receivedAt && Arrays.equals(rawFrame, other.rawFrame);
    }
}
