package local.firestation.integration.legacy;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import local.firestation.station.StationService;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Configuration(proxyBeanMethods = false)
class LegacyAccess implements WebMvcConfigurer, HandlerInterceptor {
    enum Scope { SMOKE, CURRENT, SHARED }
    static final String SCOPE = "legacy.scope";
    private final StationService station;
    private final LegacySessions sessions;

    LegacyAccess(StationService station, LegacySessions sessions) {
        this.station = station;
        this.sessions = sessions;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method) || method.getBeanType() != LegacyController.class) {
            return true;
        }
        response.setHeader("Cache-Control", "no-store");
        // 使用 Spring 匹配后的固定路由，禁止通过请求参数改变目标模块。
        var path = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE).toString();
        var modules = station.enabledModules();
        if (modules.isEmpty()) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }
        if (path.equals("/sys/login")) {
            return true;
        }
        if (!sessions.valid(request.getHeader("token"))) {
            throw new ResponseStatusException(UNAUTHORIZED);
        }
        var scope = path.equals("/index/getIOLastStatusData") ? Scope.SHARED
                : path.startsWith("/current/") ? Scope.CURRENT : Scope.SMOKE;
        if (scope == Scope.CURRENT && !modules.contains("current")
                || scope == Scope.SMOKE && !modules.contains("smoke")) {
            throw new ResponseStatusException(NOT_FOUND);
        }
        request.setAttribute(SCOPE, scope);
        return true;
    }
}
