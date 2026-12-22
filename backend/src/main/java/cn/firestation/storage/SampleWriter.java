package cn.firestation.storage;

import cn.firestation.acquisition.DecodedFrame;
import cn.firestation.station.StationConfig.Device;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 两库共用同一读写契约。所有查询只读已提交数据，当前会话的有效时间另由调度器维护。 */
public interface SampleWriter {
    final class IncompleteBatch extends IllegalStateException {
        public final String sampleId;
        public IncompleteBatch(String sampleId) {
            super("批次明细不完整 " + sampleId);
            this.sampleId = sampleId;
        }
    }
    record Value(String sampleId, int scopeNo, String metricKey, int address, int rawUint16,
                 String ruleVersion, String quality) {}
    record Batch(Sample sample, List<Value> values) {}
    record Receipt(String sampleId, boolean latest) {}
    record Event(String eventId, String runId, String busId, String requestId, String reason,
                 long startedAt, long endedAt, long count) {}

    /** 内部游标携带完整过滤条件，防止换设备、时段或回路时误用旧页边界。 */
    record Filter(String deviceId, String block, long from, long to, Integer loopNo, String metric) {}
    record Cursor(Filter filter, long ceiling, long receivedAt, long blockSeq, String sampleId) {}
    record Page(List<Batch> batches, Cursor next, Map<Integer, Boolean> settings,
                long ceiling, Long totalBatches) {}
    record DeviceName(String deviceId, String name) {}
    record DevicePage(List<DeviceName> items, List<Sample> samples, String nextId) {}
    // 位置是当前设备台账的属性。未配置的位置省略，不能用回路序号推断实际地点。
    record Snapshot(String name, List<Batch> batches, Map<Integer, Boolean> settings,
                    Map<Integer, String> loopLocations, String location, String siteAddress,
                    List<NetworkStore.Circuit> loops) {}

    void verify();
    long maxSequence(String deviceId, String block);
    Receipt commit(Sample sample);
    Receipt commit(DecodedFrame response);
    Receipt reconcile(Sample sample);
    void event(Event event);
    List<Batch> latest(Set<String> deviceIds);
    DevicePage devices(String module, String keyword, String after, int limit);
    Snapshot snapshot(Device device);
    /** HTTP 先按批次分页，复核原帧之后才可以按回路或指标裁剪明细。 */
    Page completeHistory(Filter filter, Cursor cursor, int limit, boolean report);
    Page history(Filter filter, Cursor cursor, int limit);

    /** 独立的原帧核对入口保留阶段 01 的返回形状，便于原有页面查询最近 50 条原帧。 */
    List<Sample> history(Device device);
}
