package cn.firestation.acquisition;

import cn.firestation.storage.Sample;
import java.util.UUID;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * 仅在认领完整正常帧之后构造。Sample 保留不可变原帧、采集时间和可持久化的请求字段，
 * context 额外保留会话与单调时间，words 包含全部地址（包括点表中没有定义的空位）。
 */
public final class DecodedFrame {
    private final RequestContext context;
    private final Sample sample;
    private final long receivedNanos;
    private final int[] words;

    DecodedFrame(RequestContext request, long nanos, long millis, byte[] frame) {
        context = request;
        receivedNanos = nanos;
        var p = request.plan();
        sample = new Sample(UUID.randomUUID().toString(), request.requestId(), request.runId(), p.busId(),
                p.deviceId(), p.slave(), p.module(), p.profileVersion(), p.blockCode(), request.blockSeq(),
                p.function(), p.start(), p.count(), request.sentAt(), millis, frame);
        words = FrameValidator.words(frame, p.count());
    }

    public RequestContext context() { return context; }
    public Sample sample() { return sample; }
    public long receivedNanos() { return receivedNanos; }
    public int[] words() { return words.clone(); }

    public int wordAt(int address) {
        return FrameValidator.wordAt(words, context.plan().start(), address);
    }

    /** 等待消费者的时间计入有效期。恢复时丢弃过期结果，不能用消费时间伪造新采集。 */
    boolean expired(long now) {
        return now - receivedNanos >= MILLISECONDS.toNanos(context.plan().expiryMs());
    }
}
