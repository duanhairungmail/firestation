package cn.firestation.query;

import cn.firestation.storage.Sample;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/** 隔离站只有一个管理员。所有读取在解析筛选项及访问台账前先检查当前会话。 */
@RestController
@RequestMapping("/api/v1")
public final class StationController {
    private final MonitorQueryService query;
    private final byte[] password;
    private final LoginThrottle throttle = new LoginThrottle(System::nanoTime);
    private final long lifetime;

    public StationController(MonitorQueryService query, @Value("${admin.session-lifetime:20m}") Duration duration) {
        this.query = query;
        lifetime = duration.toNanos();
        if (lifetime < 1_000_000) throw new IllegalArgumentException("管理员会话时限必须为正");
        String secret = System.getenv("FIRE_ADMIN_PASSWORD");
        if (secret == null || secret.isBlank()) throw new IllegalStateException("缺少 FIRE_ADMIN_PASSWORD");
        this.password = secret.getBytes(StandardCharsets.UTF_8);
    }

    public record Login(String account, String password) {
        @Override public String toString() { return "Login[已隐藏]"; }
    }

    @PostMapping(value = "/session", consumes = "application/json")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void login(@RequestBody Login login, HttpServletRequest request, HttpServletResponse response) {
        if (!request.getParameterMap().isEmpty()) throw badRequest();
        if (!throttle.accept(() -> "admin".equals(login.account()) && login.password() != null &&
                MessageDigest.isEqual(password, login.password().getBytes(StandardCharsets.UTF_8)))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        // 每次成功登录都更换会话，旧 Cookie 即使被重放也不能再读取。
        HttpSession previous = request.getSession(false);
        invalidate(previous);
        var session = request.getSession(true);
        session.setAttribute("adminDeadline", System.nanoTime() + lifetime);
        response.setHeader("X-Session-Remaining-Ms", Long.toString(remaining(session)));
    }

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(HttpServletRequest request) {
        authorize(request);
        invalidate(request.getSession(false));
    }

    @GetMapping("/station")
    public MonitorQueryService.StationView station(HttpServletRequest request) {
        return query.station(authorize(request));
    }

    @GetMapping("/devices")
    public MonitorQueryService.Page<?> devices(HttpServletRequest request) {
        String trace = authorize(request, "module", "keyword", "cursor", "limit");
        return query.devices(trace, request.getParameter("module"), request.getParameter("keyword"),
                request.getParameter("cursor"), limit(request));
    }

    @GetMapping("/devices/{id}/latest")
    public MonitorQueryService.Latest latest(HttpServletRequest request, @PathVariable String id) {
        return query.latest(authorize(request, "loopNo"), id, loop(request));
    }

    @GetMapping("/devices/{id}/history")
    public MonitorQueryService.Page<?> history(HttpServletRequest request, @PathVariable String id) {
        String trace = authorize(request, "block", "from", "to", "metric", "loopNo", "limit", "cursor");
        return query.history(trace, id, request.getParameter("block"), number(request, "from", 0),
                number(request, "to", Long.MAX_VALUE), loop(request), request.getParameter("metric"),
                request.getParameter("cursor"), limit(request));
    }

    /** 单独保留早期模拟器的原帧核对能力，避免遗漏 block 时退回无过滤原帧。 */
    @GetMapping("/devices/{id}/frames")
    public List<Sample> frames(HttpServletRequest request, @PathVariable String id) {
        return query.frames(authorize(request), id);
    }

    // 自动查询会刷新容器的空闲时间，绝对截止点仅在登录成功时设置。
    static long remaining(HttpSession session) {
        try {
            if (session != null && session.getAttribute("adminDeadline") instanceof Long deadline) {
                return Math.max(0, (deadline - System.nanoTime()) / 1_000_000);
            }
        } catch (IllegalStateException invalidated) {
            // 另一标签页已注销。
        }
        return 0;
    }

    private static void invalidate(HttpSession session) {
        if (session == null) return;
        try { session.invalidate(); } catch (IllegalStateException alreadyClosed) { /* 另一请求已退出 */ }
    }

    private static String authorize(HttpServletRequest request, String... names) {
        var session = request.getSession(false);
        if (remaining(session) == 0) {
            invalidate(session);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        // 空值、重复值和拼错的键都不能悄悄变成默认条件，特别是回路和时间边界。
        var allowed = Set.of(names);
        request.getParameterMap().forEach((key, values) -> {
            if (!allowed.contains(key) || values.length != 1 || values[0].isBlank()) throw badRequest();
        });
        return (String) request.getAttribute("requestTraceId");
    }

    private static long number(HttpServletRequest request, String key, long fallback) {
        String text = request.getParameter(key);
        if (text == null) return fallback;
        try {
            if (!text.matches("[0-9]{1,19}")) throw badRequest();
            return Long.parseLong(text);
        } catch (NumberFormatException overflow) {
            throw badRequest();
        }
    }

    private static int limit(HttpServletRequest request) {
        long size = number(request, "limit", 20);
        if (size < 1 || size > 100) throw badRequest();
        return (int) size;
    }

    private static Integer loop(HttpServletRequest request) {
        if (request.getParameter("loopNo") == null) return null;
        long value = number(request, "loopNo", 0);
        if (value < 1 || value > 6) throw badRequest();
        return (int) value;
    }

    private static ResponseStatusException badRequest() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查参数名称、格式、范围和重复项");
    }

    public record Failure(String requestTraceId, long serverTime, String reason, String message) {}

    /** 只输出受控文案，不把 JSON 解析器、SQL 驱动或认证异常的原文带到客户端。 */
    @ExceptionHandler({ResponseStatusException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Failure> failure(Exception error, HttpServletRequest request) {
        var cause = error instanceof ResponseStatusException e ? e : badRequest();
        String reason = switch (cause.getStatusCode().value()) {
            case 401 -> "UNAUTHORIZED";
            case 403 -> "MODULE_DISABLED";
            case 404 -> "DEVICE_NOT_FOUND";
            case 503 -> "STORAGE_UNAVAILABLE";
            default -> "INVALID_QUERY";
        };
        String message = "UNAUTHORIZED".equals(reason) ? "请使用有效的管理员凭据登录" : cause.getReason();
        return ResponseEntity.status(cause.getStatusCode()).body(new Failure(
                (String) request.getAttribute("requestTraceId"), System.currentTimeMillis(), reason, message));
    }
}
