package cn.firestation.storage;

import cn.firestation.acquisition.DecodedFrame;

/** 线路只持有提交和故障恢复能力，外设和探测器使用各自的表。 */
public interface PollWriter {
    void verify();
    default void interrupted(String kind, String reason) {}
    long maxSequence(String deviceId, String block);
    SampleWriter.Receipt commit(DecodedFrame response);
    SampleWriter.Receipt reconcile(Sample sample);
    void event(SampleWriter.Event event);
}
