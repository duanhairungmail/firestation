package cn.firestation.query;

import org.slf4j.LoggerFactory;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.LongSupplier;

import static java.util.concurrent.TimeUnit.SECONDS;

/** 单站登录入口共用一个计数器。冷却中的请求不延长截止时间。 */
final class LoginThrottle {
    private final LongSupplier clock;
    private int failures;
    private long blockedAt;

    LoginThrottle(LongSupplier clock) { this.clock = clock; }

    boolean accept(BooleanSupplier credentials) {
        return authenticate(() -> credentials.getAsBoolean() ? Boolean.TRUE : null)!=null;
    }

    synchronized <T> T authenticate(Supplier<T> credentials) {
        long now = clock.getAsLong();
        if (failures == 5) {
            if (now - blockedAt < SECONDS.toNanos(30)) return null;
            failures = 0;
        }
        T identity = credentials.get();
        if (identity!=null) {
            failures = 0;
            return identity;
        }
        if (++failures == 5) {
            blockedAt = now;
            LoggerFactory.getLogger(LoginThrottle.class).warn("账号连续登录失败 5 次，暂停登录 30 秒");
        }
        return null;
    }
}
