package local.firestation.integration.legacy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
final class LegacySessions {
    private static final int MAX_SESSIONS = 256;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Instant> sessions = new HashMap<>();
    private final String username;
    private final byte[] password;
    private final Clock clock;
    private final Duration lifetime;

    @Autowired
    LegacySessions(@Value("${legacy.username:}") String username, @Value("${legacy.password:}") String password,
                   @Value("${legacy.token-ttl:PT8H}") Duration lifetime) {
        this(username, password, lifetime, Clock.systemUTC());
    }

    LegacySessions(String username, String password, Duration lifetime, Clock clock) {
        this.username = username;
        this.password = password.isBlank() ? null : password.getBytes(StandardCharsets.UTF_8);
        this.clock = clock;
        this.lifetime = lifetime;
        if (!lifetime.isPositive()) {
            throw new IllegalArgumentException("令牌有效期必须大于零");
        }
    }

    // 单站第三方专用账号，未配置时关闭登录。令牌仅在当前进程内有效。
    synchronized String login(String name, String secret) {
        if (username.isBlank() || password == null) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }
        if (!MessageDigest.isEqual(password, secret.getBytes(StandardCharsets.UTF_8)) || !username.equals(name)) {
            throw new ResponseStatusException(UNAUTHORIZED);
        }
        var now = clock.instant();
        sessions.values().removeIf(expiry -> !expiry.isAfter(now));
        if (sessions.size() >= MAX_SESSIONS) {
            throw new ResponseStatusException(TOO_MANY_REQUESTS);
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        var token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, now.plus(lifetime));
        return token;
    }

    synchronized boolean valid(String token) {
        var expiry = sessions.get(token);
        return expiry != null && expiry.isAfter(clock.instant());
    }
}
