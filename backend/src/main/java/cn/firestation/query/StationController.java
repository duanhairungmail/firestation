package cn.firestation.query;

import cn.firestation.storage.Sample;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * 隔离原型仅提供 admin 会话和两个只读查询。口令从进程环境注入，不在配置、
 * 响应或日志中展示。会话只保存登录标记，不保存请求正文。
 */
@RestController
@RequestMapping("/api/v1")
public final class StationController {
    private final MonitorQueryService query;
    private final byte[] password;

    public StationController(MonitorQueryService query) {
        this.query = query;
        String secret = System.getenv("FIRE_ADMIN_PASSWORD");
        if (secret == null || secret.isBlank()) throw new IllegalStateException("缺少 FIRE_ADMIN_PASSWORD");
        this.password = secret.getBytes(StandardCharsets.UTF_8);
    }

    public record Login(String account, String password) {
        @Override public String toString() { return "Login[已隐藏]"; }
    }

    @PostMapping(value = "/session", consumes = "application/json")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void login(@RequestBody Login login, HttpServletRequest request) {
        if (!"admin".equals(login.account()) || login.password() == null ||
                !MessageDigest.isEqual(password, login.password().getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        logout(request);
        request.getSession(true).setAttribute("admin", true);
    }

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) session.invalidate();
    }

    @GetMapping("/station")
    public MonitorQueryService.StationView station(@SessionAttribute(value = "admin", required = false) Boolean admin) {
        authorize(admin);
        return query.station();
    }

    @GetMapping("/devices/{id}/history")
    public List<Sample> history(@SessionAttribute(value = "admin", required = false) Boolean admin,
                                @PathVariable String id) {
        authorize(admin);
        return query.history(id);
    }

    private static void authorize(Boolean admin) {
        if (!Boolean.TRUE.equals(admin)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
}
