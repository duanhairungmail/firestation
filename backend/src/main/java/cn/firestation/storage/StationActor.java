package cn.firestation.storage;

import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/** 只使用认证后由服务端设置的请求属性，业务表和操作日志使用同一身份。 */
public final class StationActor {
    private StationActor() {}
    public static String current() {
        var request = RequestContextHolder.getRequestAttributes();
        if (request == null) return "系统";
        if (request.getAttribute("stationActor",RequestAttributes.SCOPE_REQUEST) instanceof String account) return account;
        return Boolean.TRUE.equals(request.getAttribute("partnerAuthenticated",RequestAttributes.SCOPE_REQUEST)) ? "第三方" : "系统";
    }
}
