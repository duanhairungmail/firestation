package cn.firestation.query;

import cn.firestation.storage.MaintenanceStore;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/** 文件日志只记录匹配后的路由模板。禁止记录原始 URL、查询串、Cookie、口令或请求正文。 */
@Component
public final class QueryTrace extends OncePerRequestFilter {
    private final StationRuntime runtime;
    private final MaintenanceStore maintenance;
    public QueryTrace(StationRuntime runtime, MaintenanceStore maintenance) {
        this.runtime = runtime;
        this.maintenance = maintenance;
    }
    private static final Logger log = LoggerFactory.getLogger(QueryTrace.class);

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !(path.startsWith("/api/") || path.startsWith("/index/") || path.startsWith("/current/")
                || path.startsWith("/device/") || path.equals("/sys/login"));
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
        boolean completed = false;
        if (reading) runtime.readLock().lock();
        try {
            chain.doFilter(request, response);
            completed = true;
        } finally {
            if (reading) runtime.readLock().unlock();
            int status = completed ? response.getStatus() : 500;
            log.info("API requestTraceId={} method={} route={} status={} elapsedUs={}", trace,
                    request.getMethod(), request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE),
                    status, (System.nanoTime() - start) / 1000);
            if (!reading || status>=500 || status==403) audit(request,trace,status,reading);
        }
    }

    // 只登记服务端已匹配的动作。取成功操作已校验的对象编号，不记录表单、地址、查询串或登录输入。
    private void audit(HttpServletRequest request, String trace, int status, boolean reading) {
        if (!(request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) instanceof HandlerMethod handler)) return;
        String method = handler.getMethod().getName();
        boolean success = status>=200 && status<300;
        if (success && (method.equals("changeUser") || handler.getBeanType()==MaintenanceController.class || handler.getBeanType()==FloorController.class)) return; // 保存已在同一事务记账
        Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        Map<?,?> vars = variables instanceof Map<?,?> map ? map : Map.of();
        String kind = String.valueOf(vars.get("kind"));
        String object = switch (kind) {
            case "gateways" -> "网关";
            case "buses" -> "通信线路";
            case "devices" -> "设备";
            case "alarm-rules" -> "告警规则";
            case "alarm-templates" -> "告警模板";
            default -> "档案";
        };
        String action = reading ? (status==403?"权限拒绝":"查询异常") : switch (method) {
            case "changeUser" -> "用户管理";
            case "login" -> "登录";
            case "partnerRead" -> "第三方读取设备参数";
            case "partnerWrite" -> "第三方设备写入请求";
            case "meterConfirm" -> "第三方确认低压告警";
            case "logout" -> "退出登录";
            case "saveDisplay" -> "保存系统设置";
            case "saveRetention" -> "保存保留策略";
            case "editLayout" -> "编辑平面图";
            case "uploadPlan" -> "上传平面图";
            case "saveProfile" -> "保存站点信息";
            case "saveMqtt" -> "配置站端 MQTT 服务";
            case "create" -> "新增"+object;
            case "update","change","delete" -> ("DELETE".equals(request.getMethod()) ? "删除" : "修改")+object;
            case "saveLoops" -> "保存六回路";
            case "position" -> "保存安装位置";
            case "control" -> "设备控制请求";
            case "parameters" -> "reads".equals(kind) ? "读取设备参数" : "设置设备参数";
            case "confirm" -> handler.getBeanType()==PeripheralController.class ? "确认低压告警" : "确认设备告警";
            case "references" -> "保存五级参考值";
            case "visibility" -> "修改外设引用";
            case "save" -> "保存干接点绑定";
            case "preview" -> "配置预览";
            default -> "站内操作";
        };
        String target = "本站";
        if (reading) target = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        else if (success) {
            for (String key : new String[]{"id","key","type","kind"}) {
                if (vars.get(key) instanceof String value && value.matches("[A-Za-z0-9_-]{1,64}")) {
                    target = value;
                    break;
                }
            }
        }
        String actor = Boolean.TRUE.equals(request.getAttribute("partnerAuthenticated")) ? "第三方" :
                request.getAttribute("stationActor") instanceof String account ? account : "未认证";
        maintenance.record(trace,reading && status!=403 ? "运行" : "操作",actor,action,target,status);
    }
}
