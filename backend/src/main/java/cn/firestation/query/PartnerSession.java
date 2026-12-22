package cn.firestation.query;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

/** 第三方令牌只用于协议接口。进程重启、绝对时限到期后需重新登录并获取清单。 */
@Component
final class PartnerSession {
    static final class Access {
        final long until;
        volatile boolean listed;
        Access(long until) { this.until = until; }
    }

    private final Map<String, Access> sessions = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final LoginThrottle throttle = new LoginThrottle(System::nanoTime);
    private final long lifetime;
    private final byte[] password;
    private final byte[] key;
    private final byte[] iv;

    PartnerSession(@Value("${partner.lifetime:20m}") Duration lifetime,
                   @Value("${FIRE_ADMIN_PASSWORD}") String secret,
                   @Value("${FIRE_PARTNER_KEY:}") String encryptionKey,
                   @Value("${FIRE_PARTNER_IV:}") String vector) {
        this.lifetime = lifetime.toNanos();
        if (this.lifetime <= 0) throw new IllegalArgumentException("第三方令牌时限必须为正");
        if (secret.isBlank()) throw new IllegalArgumentException("缺少 FIRE_ADMIN_PASSWORD");
        password = secret.getBytes(StandardCharsets.UTF_8);
        // 安全检测版从部署环境注入密钥，既不提交文档中的密钥，也不回退到明文。
        key = encryptionKey.getBytes(StandardCharsets.UTF_8);
        iv = vector.getBytes(StandardCharsets.UTF_8);
        if ((key.length != 0 || iv.length != 0) && (key.length != 32 || iv.length != 16))
            throw new IllegalArgumentException("第三方登录密钥或向量长度错误");
    }

    private byte[] credential(String value) throws GeneralSecurityException {
        if (key.length == 0) return value.getBytes(StandardCharsets.UTF_8);
        var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key,"AES"), new IvParameterSpec(iv));
        return cipher.doFinal(Base64.getDecoder().decode(value));
    }

    private boolean valid(String name, String secret) {
        try {
            return MessageDigest.isEqual(credential(name), "admin".getBytes(StandardCharsets.UTF_8))
                    & MessageDigest.isEqual(credential(secret), password);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    synchronized String login(String name, String secret) {
        if (!throttle.accept(() -> valid(name, secret))) throw new ResponseStatusException(UNAUTHORIZED);
        long now = System.nanoTime();
        sessions.values().removeIf(s -> now - s.until >= 0);
        if (sessions.size() >= 256) throw new ResponseStatusException(TOO_MANY_REQUESTS);
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, new Access(now + lifetime));
        return token;
    }

    synchronized Access require(HttpServletRequest request) {
        var headers = request.getHeaders("token");
        var session = headers.hasMoreElements() ? sessions.get(headers.nextElement()) : null;
        if (session == null || headers.hasMoreElements() || System.nanoTime() - session.until >= 0)
            throw new ResponseStatusException(UNAUTHORIZED);
        request.setAttribute("partnerAuthenticated",true);
        return session;
    }
}
