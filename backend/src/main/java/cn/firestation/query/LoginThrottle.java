package cn.firestation.query;

import org.slf4j.LoggerFactory;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static java.util.concurrent.TimeUnit.SECONDS;

/** 单站唯一管理员共用一个计数器。冷却中的请求不延长截止时间。 */
final class LoginThrottle {
    private final LongSupplier clock;
    private int failures;
    private long blockedAt;

    LoginThrottle(LongSupplier clock) { this.clock = clock; }

    synchronized boolean accept(BooleanSupplier credentials) {
        long now = clock.getAsLong();
        if (failures == 5) {
            if (now - blockedAt < SECONDS.toNanos(30)) return false;
            failures = 0;
        }
        if (credentials.getAsBoolean()) {
            failures = 0;
            return true;
        }
        if (++failures == 5) {
            blockedAt = now;
            LoggerFactory.getLogger(LoginThrottle.class).warn("管理员连续登录失败 5 次，暂停登录 30 秒");
        }
        return false;
    }
}
