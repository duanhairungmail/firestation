package local.firestation.integration.legacy;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * 每次第三方复位请求独立持有一个实例。通信层负责校验报文并判定其归属，
 * 本地事务号不能用于推断无法区分的迟到报文属于哪次请求。
 */
final class ResetConfirmation {
    record Target(String deviceId, String transactionId) {
        Target {
            if (deviceId == null || deviceId.isBlank() || transactionId == null || transactionId.isBlank()) {
                throw new IllegalArgumentException("复位必须关联设备和事务");
            }
        }
    }

    enum Result { SENT, WRITE_ACK, RESET_CONFIRMED, FAILED, TIMEOUT, DISCONNECTED }

    private final Target target;
    private boolean finished;

    ResetConfirmation(Target target) {
        this.target = Objects.requireNonNull(target);
    }

    // 仅在设备明确回复复位成功后调用历史确认。失败或超时结束事务，迟到回复不能补确认。
    synchronized void accept(Target source, Result result, Consumer<Target> confirmHistory) {
        if (finished || !target.equals(source)) {
            return;
        }
        switch (result) {
            case SENT, WRITE_ACK -> { /* 发送或写入应答不证明复位完成。 */ }
            case FAILED, TIMEOUT, DISCONNECTED -> finished = true;
            case RESET_CONFIRMED -> {
                finished = true;
                confirmHistory.accept(target);
            }
        }
    }
}
