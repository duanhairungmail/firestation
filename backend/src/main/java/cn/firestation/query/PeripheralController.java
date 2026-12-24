package cn.firestation.query;

import cn.firestation.storage.NetworkStore;
import cn.firestation.storage.PeripheralStore;
import cn.firestation.storage.PeripheralStore.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static cn.firestation.query.StationController.*;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1")
public final class PeripheralController {
    private final StationRuntime runtime;
    private final PeripheralStore store;
    private final NetworkStore network;

    public PeripheralController(StationRuntime runtime, PeripheralStore store, NetworkStore network) {
        this.runtime = runtime;
        this.store = store;
        this.network = network;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(BAD_REQUEST,"请核对外设类型、目标和查询条件");
    }

    private void access(HttpServletRequest request, String... keys) {
        authorize(request,keys);
        if (!store.enabled()) throw new ResponseStatusException(NOT_FOUND,"本站未启用模拟外设");
    }

    private String module(String module) {
        if (module==null || !runtime.supports(module)) throw invalid();
        return module;
    }

    private static String meter(String type) {
        if (!"ac".equals(type) && !"dc".equals(type)) throw invalid();
        return type;
    }

    @GetMapping("/peripherals")
    public List<Latest> summary(HttpServletRequest request) {
        access(request,"module");
        return store.latest(module(request.getParameter("module")),runtime.status());
    }

    // 电表低压确认只登记站内知悉，不下发复位或修改绑定。
    private void powerAccess(HttpServletRequest request,String... keys) {
        permit(request,runtime.supports("smoke") ? Access.REPORT : Access.ADMIN,keys);
        if (!store.enabled()) throw new ResponseStatusException(NOT_FOUND,"本站未启用模拟外设");
    }

    @GetMapping("/operator/meters")
    public List<Latest> operatorMeters(HttpServletRequest request) {
        powerAccess(request);
        return store.latest(module("smoke"),runtime.status()).stream().filter(x -> !x.type().equals("io")).toList();
    }

    @GetMapping("/meters/latest")
    public List<Latest> meters(HttpServletRequest request) {
        return summary(request).stream().filter(x -> !x.type().equals("io")).toList();
    }

    @GetMapping("/io/latest")
    public Latest io(HttpServletRequest request) {
        return summary(request).stream().filter(x -> x.type().equals("io")).findFirst().orElseThrow();
    }

    @GetMapping("/devices/{id}/io")
    public Object device(HttpServletRequest request, @PathVariable String id) {
        access(request,"loop");
        var device = runtime.archivedDevice(id);
        long loop = number(request,"loop",0);
        if (loop>6 || loop>0 && !device.loops().contains((int)loop)) throw invalid();
        var io = store.latest(device.module(),runtime.status()).stream().filter(x -> x.type().equals("io")).findFirst().orElseThrow();
        return Map.of("io",io,"links",!io.view().equals("bound") ? List.of() : io.links().stream()
                .filter(l -> l.deviceId().equals(id) && l.loop()==loop).toList());
    }

    @PutMapping(value="/peripherals/{kind}", consumes="application/json")
    public Object visibility(HttpServletRequest request, @PathVariable String kind, @RequestBody Map<String,Object> body) {
        access(request);
        if (!kind.equals("io")) meter(kind);
        if (!body.keySet().equals(Set.of("module","view","revision")) || !(body.get("module") instanceof String m)
                || !(body.get("view") instanceof String view) || !Set.of("bound","off","unbound").contains(view)) throw invalid();
        store.visibility(kind,module(m),view,revision(body.get("revision")));
        return store.latest(m,runtime.status());
    }

    @GetMapping({"/reports/meters","/meters/alarms/history"})
    public Page history(HttpServletRequest request) {
        powerAccess(request,"type","from","to","order","page","limit","ceiling");
        long from = number(request,"from",0), to = number(request,"to",Long.MAX_VALUE), page = number(request,"page",1);
        String order = Objects.toString(request.getParameter("order"),"desc");
        if (from>=to || page<1 || page>100000000 || !Set.of("asc","desc").contains(order)) throw invalid();
        return store.history(meter(request.getParameter("type")),request.getRequestURI().endsWith("/history"),
                from,to,order.equals("asc"),page,limit(request),number(request,"ceiling",Long.MAX_VALUE));
    }

    @PostMapping(value="/meters/{type}/alarms/confirm", consumes="application/json")
    public Alarm confirm(HttpServletRequest request, @PathVariable String type,@RequestBody Map<String,Object> body) {
        powerAccess(request);
        if (body.size()!=1 || !(body.get("alarmId") instanceof String id) || !id.matches("[a-f0-9-]{36}")) throw invalid();
        return store.confirm(meter(type),id);
    }

    @GetMapping("/io/bindings")
    public Bindings bindings(HttpServletRequest request) {
        access(request);
        return store.bindings();
    }

    private static long revision(Object n) {
        if (!(n instanceof Integer || n instanceof Long) || ((Number)n).longValue()<0) throw invalid();
        return ((Number)n).longValue();
    }

    @PostMapping(value="/io/bindings/preview",consumes="application/json")
    public Bindings preview(HttpServletRequest request,@RequestBody Map<String,Object> body) {
        access(request);
        return change(body,true);
    }

    @PutMapping(value="/io/bindings",consumes="application/json")
    public Bindings save(HttpServletRequest request,@RequestBody Map<String,Object> body) {
        access(request);
        return runtime.configureAlarm(() -> change(body,false));
    }

    private Bindings change(Map<String,Object> body, boolean preview) {
        if (!body.keySet().equals(Set.of("revision","networkRevision","channel","signal","targets"))
                || !(body.get("channel") instanceof Integer channel) || channel<1 || channel>4
                || !(body.get("signal") instanceof String signal) || !Set.of("alarm","fault").contains(signal)
                || !(body.get("targets") instanceof List<?> targets)) throw invalid();
        var data = network.inventory();
        if (revision(body.get("networkRevision"))!=data.revision())
            throw new ResponseStatusException(CONFLICT,"设备档案已变更，请重新读取");
        var result = new LinkedHashSet<Link>();
        for (Object target : targets) {
            if (!(target instanceof Map<?,?> map) || map.size()!=2 || !(map.get("deviceId") instanceof String id)
                    || !(map.get("loop") instanceof Integer loop) || loop<0 || loop>6) throw invalid();
            var d = data.devices().stream().filter(x -> x.id().equals(id) && x.enabled()).findFirst()
                    .orElseThrow(PeripheralController::invalid);
            if (loop>0 && d.loops().stream().noneMatch(l -> l.loopNo()==loop && l.enabled())) throw invalid();
            if (!result.add(new Link(id,loop,signal,channel))) throw new ResponseStatusException(CONFLICT,"重复绑定对象");
        }
        return store.save(revision(body.get("revision")),channel,signal,List.copyOf(result),preview);
    }

    @ExceptionHandler({ResponseStatusException.class,HttpMessageNotReadableException.class,IllegalStateException.class})
    public ResponseEntity<StationController.Failure> failure(Exception e,HttpServletRequest request) {
        var error = e instanceof ResponseStatusException r ? r : e instanceof IllegalStateException ?
                new ResponseStatusException(SERVICE_UNAVAILABLE,"外设存储不可用") : invalid();
        return ResponseEntity.status(error.getStatusCode()).body(new StationController.Failure(
                (String)request.getAttribute("requestTraceId"),System.currentTimeMillis(),"PERIPHERAL_"+error.getStatusCode().value(),
                Objects.toString(error.getReason(),"请核对登录状态")));
    }
}
