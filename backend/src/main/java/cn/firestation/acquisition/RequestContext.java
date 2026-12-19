package cn.firestation.acquisition;

/**
 * 发布前写入唯一在途槽。只有 sentAt 用作 UTC 毫秒入库，裁决始终比较纳秒差值，
 * 避免系统时钟校准影响等待时间。内部序号和会话代次均不会放入 RTU 报文。
 */
public record RequestContext(String requestId, String runId, long generation, PollPlan plan,
                             long blockSeq, long sentAt, long startNanos, long deadlineNanos) {}
