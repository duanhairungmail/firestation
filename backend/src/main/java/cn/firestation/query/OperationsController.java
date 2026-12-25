package cn.firestation.query;

import cn.firestation.storage.OperationStore;
import cn.firestation.storage.OperationStore.Filter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static cn.firestation.query.StationController.*;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1")
@ConditionalOnProperty(name="simulation.operations-enabled", havingValue="true")
public final class OperationsController {
    private final OperationStore store;
    private final StationRuntime runtime;

    public OperationsController(OperationStore store, StationRuntime runtime) {
        this.store = store;
        this.runtime = runtime;
    }

    private String uuid(String value) {
        if (value == null || !value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new ResponseStatusException(BAD_REQUEST, "需要小写 UUID");
        return value;
    }

    private Filter filter(HttpServletRequest r, String view) {
        String device = r.getParameter("deviceId");
        Integer loop = loop(r);
        if (device != null) {
            var archived = runtime.archivedDevice(device);
            if (loop != null && !archived.loops().contains(loop))
                throw new ResponseStatusException(BAD_REQUEST, "回路不属于该设备");
        }
        long from = number(r, "from", 0), to = number(r, "to", Long.MAX_VALUE);
        if (from >= to) throw new ResponseStatusException(BAD_REQUEST, "时间范围无效");
        return new Filter(device, loop, from, to, view);
    }

    private Map<String, Object> result(String trace, Object data) {
        return Map.of("simulation", true, "requestTraceId", trace, "serverTime", System.currentTimeMillis(), "data", data);
    }

    private Map<String, Object> page(List<?> rows, int limit, long offset) {
        return Map.of("items", rows.subList(0, Math.min(limit, rows.size())), "hasMore", rows.size() > limit, "offset", offset);
    }

    @GetMapping("/alarms/{view:history|active|unconfirmed}")
    public Object alarms(@PathVariable String view, HttpServletRequest r) {
        String trace = authorize(r, "deviceId", "loopNo", "from", "to", "offset", "limit");
        int size = limit(r);
        long offset = number(r, "offset", 0);
        return result(trace, page(store.alarms(filter(r, view), size + 1, offset), size, offset));
    }

    @org.springframework.beans.factory.annotation.Value("${simulation.public-monitor:true}")
    private boolean publicMonitor;

    // 首页只需要活动状态和数量，屏显不返回原帧、历史事件、确认人及变更流水。
    record LiveAlarm(String alarmId,String deviceId,String module,int loopNo,String type,long firstAt,Long confirmedAt,boolean sound) {}
    record LiveState(String deviceId,String state,Long lastValidAt) {}
    @GetMapping("/live/alerts")
    public Object liveAlerts(HttpServletRequest request) {
        if (!publicMonitor) throw new ResponseStatusException(UNAUTHORIZED);
        StationController.parameters(request);
        var status = runtime.operations().status().stream()
                .map(s -> new LiveState(s.deviceId(),s.state(),s.lastValidAt())).toList();
        var snapshot = store.snapshot();
        var active = snapshot.active().stream()
                .map(a -> new LiveAlarm(a.alarmId(),a.deviceId(),a.module(),a.loopNo(),a.type(),a.firstAt(),a.confirmedAt(),a.sound())).toList();
        return Map.of("status",status,"active",active,"unconfirmed",snapshot.unconfirmed());
    }

    @GetMapping("/alarms/snapshot")
    public Object snapshot(HttpServletRequest request) {
        String trace = authorize(request);
        var status = runtime.operations().status();
        var snapshot = store.snapshot();
        return result(trace, Map.of("status",status,"active",snapshot.active(),"unconfirmed",snapshot.unconfirmed()));
    }

    @GetMapping("/alarms/stats")
    public Object stats(HttpServletRequest r) {
        String trace = permit(r, Access.REPORT, "deviceId", "loopNo", "from", "to");
        return result(trace, store.stats(filter(r, "history")));
    }

    @GetMapping("/alarms/{id:[0-9a-f-]+}")
    public Object detail(@PathVariable String id, HttpServletRequest r) {
        String trace = authorize(r);
        return result(trace, store.detail(uuid(id)));
    }

    @PostMapping(value="/alarms/{id}/confirm", consumes="application/json")
    public Object confirm(@PathVariable String id, @RequestBody Map<String,Object> body, HttpServletRequest r) {
        String trace = authorize(r);
        if (!body.isEmpty()) throw new ResponseStatusException(BAD_REQUEST);
        return result(trace, store.confirm(uuid(id), trace));
    }

    @GetMapping("/operations/status")
    public Object status(HttpServletRequest r) {
        return result(authorize(r), runtime.operations().status());
    }

    // 读参数会发起一次模拟设备请求，必须由用户明确触发。普通 GET 不访问设备。
    @PostMapping(value="/devices/{id}/{kind:reads|settings}", consumes="application/json")
    public Object parameters(@PathVariable String id, @PathVariable String kind,
                             @RequestBody Map<String,Object> body, HttpServletRequest r) {
        String trace = authorize(r);
        boolean read = kind.equals("reads");
        var keys = read ? Set.of("group","revision") : Set.of("group","revision","expected","values","requestId");
        if (!body.keySet().equals(keys) || !(body.get("group") instanceof String group)
                || !(body.get("revision") instanceof Number revision)
                || !(revision instanceof Long || revision instanceof Integer))
            throw new ResponseStatusException(BAD_REQUEST, "参数请求格式无效");
        runtime.readLock().lock();
        try {
            long version = revision.longValue();
            if (version != runtime.revision()) throw new ResponseStatusException(CONFLICT, "设备档案已改变，请刷新后重新读取");
            if (read) return result(trace, runtime.operations().parameters(id, group, version));
            if (!(body.get("expected") instanceof List<?> expected) || !(body.get("values") instanceof List<?> values)
                    || !(body.get("requestId") instanceof String request))
                throw new ResponseStatusException(BAD_REQUEST, "请提供原值、设置值和请求号");
            return result(trace, runtime.operations().configure(id, group, version, uuid(request), expected, values));
        } finally {
            runtime.readLock().unlock();
        }
    }

    @GetMapping("/devices/{id}/controls")
    public Object history(@PathVariable String id, HttpServletRequest r) {
        String trace = authorize(r, "limit", "offset");
        runtime.archivedDevice(id);
        int size = limit(r);
        long offset = number(r, "offset", 0);
        return result(trace, page(store.controls(id, size + 1, offset), size, offset));
    }

    @GetMapping("/controls/{requestId}")
    public Object receipt(@PathVariable String requestId, HttpServletRequest r) {
        String trace = authorize(r);
        var action = store.control(uuid(requestId));
        if (action == null) throw new ResponseStatusException(NOT_FOUND);
        return result(trace, action);
    }

    @PostMapping(value="/devices/{id}/{operation:controls|reset}", consumes="application/json")
    public Object control(@PathVariable String id, @PathVariable String operation,
                          @RequestBody Map<String,Object> body, HttpServletRequest r) {
        String trace = authorize(r);
        boolean reset = "reset".equals(operation);
        if (!body.keySet().equals(reset ? Set.of("requestId") : Set.of("action", "requestId"))
                || !(body.get("requestId") instanceof String requestId))
            throw new ResponseStatusException(BAD_REQUEST);
        runtime.readLock().lock();
        try {
            String action = reset ? ("current".equals(runtime.operations().require(id).device().module()) ? "CLEAR" : "RESET")
                                  : Objects.toString(body.get("action"), "");
            return result(trace, runtime.operations().execute(id, action, uuid(requestId)));
        } finally {
            runtime.readLock().unlock();
        }
    }

    @ExceptionHandler({ResponseStatusException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Failure> failure(Exception error, HttpServletRequest r) {
        var cause = error instanceof ResponseStatusException ex ? ex : new ResponseStatusException(BAD_REQUEST);
        String code = switch (cause.getStatusCode().value()) {
            case 401 -> "UNAUTHORIZED";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT_FOUND";
            case 409 -> "CONFLICT";
            case 503 -> "UNAVAILABLE";
            default -> "INVALID_REQUEST";
        };
        return ResponseEntity.status(cause.getStatusCode()).body(new Failure((String) r.getAttribute("requestTraceId"),
                System.currentTimeMillis(), code, Objects.toString(cause.getReason(), code)));
    }
}
