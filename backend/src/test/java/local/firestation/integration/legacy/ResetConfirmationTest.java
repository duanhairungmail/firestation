package local.firestation.integration.legacy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import local.firestation.integration.legacy.ResetConfirmation.Target;
import local.firestation.integration.legacy.ResetConfirmation.Result;
import static org.junit.jupiter.api.Assertions.*;

class ResetConfirmationTest {
    private final Target target = new Target("sensor-1", "request-2");
    private final ResetConfirmation reset = new ResetConfirmation(target);
    private final List<Target> confirmed = new ArrayList<>();

    @Test
    void onlyExplicitSuccessForThisDeviceAndRequestConfirmsOnce() {
        reset.accept(target, Result.SENT, confirmed::add);
        reset.accept(target, Result.WRITE_ACK, confirmed::add);
        reset.accept(new Target("sensor-2", "request-2"), Result.RESET_CONFIRMED, confirmed::add);
        reset.accept(new Target("sensor-1", "request-1"), Result.RESET_CONFIRMED, confirmed::add);
        assertTrue(confirmed.isEmpty());

        reset.accept(target, Result.RESET_CONFIRMED, confirmed::add);
        reset.accept(target, Result.RESET_CONFIRMED, confirmed::add);
        assertEquals(List.of(target), confirmed);
    }

    @ParameterizedTest
    @EnumSource(value = Result.class, names = {"FAILED", "TIMEOUT", "DISCONNECTED"})
    void lateReplyCannotConfirmClosedRequest(Result terminal) {
        reset.accept(target, terminal, confirmed::add);
        reset.accept(target, Result.RESET_CONFIRMED, confirmed::add);
        assertTrue(confirmed.isEmpty());
    }
}
