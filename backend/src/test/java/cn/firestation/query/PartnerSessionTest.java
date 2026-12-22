package cn.firestation.query;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.time.Duration;
import java.util.Base64;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class PartnerSessionTest {
    @Test void encryptedCredentialsAndNoPlaintextFallback() throws Exception {
        // 仅用临时测试向量验证接口约定，和现场登录资料无关。
        String key = "k".repeat(32), iv = "i".repeat(16);
        var session = new PartnerSession(Duration.ofSeconds(10),"temporary-login",key,iv);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key.getBytes(UTF_8),"AES"),new IvParameterSpec(iv.getBytes(UTF_8)));
        String user = Base64.getEncoder().encodeToString(cipher.doFinal("admin".getBytes(UTF_8)));
        String pass = Base64.getEncoder().encodeToString(cipher.doFinal("temporary-login".getBytes(UTF_8)));
        assertFalse(session.login(user,pass).isBlank());
        assertThrows(ResponseStatusException.class,() -> session.login("admin","temporary-login"));
        assertThrows(ResponseStatusException.class,() -> session.login(user,"invalid"));
        assertThrows(IllegalArgumentException.class,() -> new PartnerSession(Duration.ofMinutes(1),"pw",key,""));
    }
}
