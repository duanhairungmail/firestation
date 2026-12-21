package cn.firestation.query;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.UUID;

/** 只记录匹配后的路由模板。禁止记录原始 URL、查询串、Cookie、口令或请求正文。 */
@Component
public final class QueryTrace extends OncePerRequestFilter {
    private final StationRuntime runtime;

    public QueryTrace(StationRuntime runtime) { this.runtime = runtime; }
    private static final Logger log = LoggerFactory.getLogger(QueryTrace.class);

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(request.getContextPath() + "/api/v1/");
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                               FilterChain chain) throws ServletException, IOException {
        long start = System.nanoTime();
        String trace = UUID.randomUUID().toString();
        request.setAttribute("requestTraceId", trace);
        // 登录和退出沿用 204，追踪字段通过响应头提供。禁止缓存含站点信息的响应。
        response.setHeader("X-Request-Trace-Id", trace);
        response.setHeader("X-Server-Time", Long.toString(System.currentTimeMillis()));
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Session-Remaining-Ms", Long.toString(StationController.remaining(request.getSession(false))));
        boolean reading = request.getMethod().equals("GET") || request.getMethod().equals("HEAD");
        if (reading) runtime.readLock().lock();
        try {
            chain.doFilter(request, response);
        } finally {
            if (reading) runtime.readLock().unlock();
            log.info("API requestTraceId={} method={} route={} status={} elapsedUs={}", trace,
                    request.getMethod(), request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE),
                    response.getStatus(), (System.nanoTime() - start) / 1000);
        }
    }
}
