package cn.firestation.query;

import cn.firestation.storage.NetworkStore;
import cn.firestation.storage.OperationStore;
import cn.firestation.storage.PeripheralReading;
import cn.firestation.storage.PeripheralStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

import java.util.*;
import java.util.stream.Collectors;

import static cn.firestation.query.PartnerRequest.*;
import static org.springframework.http.HttpStatus.*;

/** V1.1 第三方入口。站内控制器只认管理员会话，本控制器只认 token。 */
@RestController
public final class PartnerController {
    private final StationRuntime runtime;
    private final NetworkStore network;
    private final PartnerSession sessions;
    private final Optional<OperationStore> events;
    private final PeripheralStore peripherals;

    public PartnerController(StationRuntime runtime, NetworkStore network, PartnerSession sessions,
                             Optional<OperationStore> events, PeripheralStore peripherals) {
        this.runtime = runtime;
        this.network = network;
        this.sessions = sessions;
        this.events = events;
        this.peripherals = peripherals;
    }

    @PostMapping("/sys/login")
    public Object login(HttpServletRequest request) {
        var p = new PartnerRequest(request);
        p.only("userName","password");
        String token = sessions.login(p.required("userName"),p.required("password"));
        request.setAttribute("partnerAuthenticated",true);
        return Map.of("code",0,"token",token);
    }

    // 用 Spring 已匹配的路由模板决定模块，避免路径编码影响授权范围。
    private static boolean current(HttpServletRequest r) {
        return r.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE).toString().startsWith("/current/");
    }

    private PartnerRequest check(HttpServletRequest request, String module, String... keys) {
        sessions.require(request);
        if (!runtime.supports(module)) throw new ResponseStatusException(FORBIDDEN);
        var p = new PartnerRequest(request);
        p.only(keys);
        return p;
    }

    private void device(String id, String module) {
        if (!runtime.archivedDevice(id).module().equals(module)) throw new ResponseStatusException(NOT_FOUND);
    }

    @GetMapping({"/device/deviceinfo/list","/current/device/list"})
    public Object devices(HttpServletRequest request) {
        String module = current(request) ? "current" : "smoke";
        var p = check(request,module,"deviceName","comAddress","pageSize","page");
        var inventory = network.inventory();
        var matching = inventory.devices().stream().filter(d -> d.enabled() && module.equals(d.module()))
                .filter(d -> p.get("deviceName")==null || d.name().contains(p.get("deviceName")))
                .filter(d -> p.get("comAddress")==null || String.valueOf(d.slave()).equals(p.get("comAddress"))).toList();
        var rows = matching.stream().skip(p.offset()).limit(p.size()).map(d -> PartnerValues.device(inventory,d)).toList();
        if (module.equals("smoke")) sessions.require(request).listed = true;
        return page(matching.size(),rows);
    }

    private int[] status(String id) {
        return runtime.operations()==null ? null : runtime.operations().smokeStatus(id);
    }

    @GetMapping({"/api/getIndexDeviceSummaryList","/current/getIndexDeviceSummaryList"})
    public Object summary(HttpServletRequest request) {
        boolean residual = current(request);
        String module = residual ? "current" : "smoke";
        var p = check(request,module);
        if (!residual && !sessions.require(request).listed)
            throw new ResponseStatusException(CONFLICT,"请先获取设备清单");
        var result = new ArrayList<Map<String,Object>>();
        for (var d : network.inventory().devices()) {
            if (!d.enabled() || !module.equals(d.module())) continue;
            var latest = runtime.query().latest(p.trace(),d.id(),null);
            var row = new LinkedHashMap<String,Object>();
            row.put("id",d.id());
            row.put("deviceName",d.name());
            row.put("comStatus",latest.blocks().stream().allMatch(b -> "FRESH".equals(b.freshness())) ? "1" : "0");
            if (residual) {
                row.put("loops",latest.loops().stream().map(l -> Map.of("loopNo",l.loopNo(),"enabled",l.enabled())).toList());
            } else {
                var values = PartnerValues.smoke(latest,status(d.id()),List.of());
                row.put("alarmType",values.get("alarmtype"));
                row.put("smokeline",values.get("smokeline"));
            }
            result.add(row);
        }
        return result;
    }

    @GetMapping({"/index/getDeviceLastData","/current/getDeviceLastData"})
    public Object latest(HttpServletRequest request) {
        boolean residual = current(request);
        String module = residual ? "current" : "smoke";
        var p = residual ? check(request,module,"deviceId","loopNo") : check(request,module,"deviceId");
        String id = p.required("deviceId");
        device(id,module);
        var latest = runtime.query().latest(p.trace(),id,StationController.loop(request));
        if (!residual) {
            var ops = runtime.operations();
            var row = PartnerValues.smoke(latest,status(id),ops==null ? List.of() : ops.lastParameters(id));
            row.put("test",null);
            return Map.of("currentData",row);
        }
        var values = latest.blocks().stream().flatMap(b -> b.reading().points().stream()).toList();
        return Map.of("deviceId",id,"currentData",values);
    }

    @PostMapping("/index/readDeviceData")
    public Object partnerRead(HttpServletRequest request) {
        var p = check(request,"smoke","deviceId","startTime","deviceType");
        String id = p.required("deviceId");
        p.date("startTime");
        if (!"smoke".equals(p.required("deviceType"))) throw invalid();
        runtime.readLock().lock();
        try {
            device(id,"smoke");
            if (runtime.operations()==null) throw new ResponseStatusException(SERVICE_UNAVAILABLE);
            var snapshots = runtime.operations().smokeParameters(id,runtime.revision());
            var latest = runtime.query().latest(p.trace(),id,null);
            return Map.of("currentData",PartnerValues.smoke(latest,status(id),snapshots));
        } finally {
            runtime.readLock().unlock();
        }
    }

    @GetMapping({"/index/getDeviceHistoryDataByIdList","/current/getDeviceHistoryDataByIdList"})
    public Object history(HttpServletRequest request) {
        boolean residual = current(request);
        // 电表和烟雾共用正文路径。混合参数一律报错，不能静默切换设备类型。
        if (!residual && request.getParameter("deviceType")!=null) return meterHistory(request,false);
        String module = residual ? "current" : "smoke";
        var p = residual ? check(request,module,"deviceId","loopNo","paramName","beginDate","endDate")
                : check(request,module,"deviceId","paramName","beginDate","endDate");
        String id = p.required("deviceId"), metric = p.required("paramName");
        device(id,module);
        if (!residual && !"smokeline".equals(metric)) throw invalid();
        boolean status = metric.equals("statusWord4") || metric.equals("statusWord5");
        String block = !residual ? "S01" : status ? "C00" : "C72";
        Integer loop = StationController.loop(request);
        if (residual && !status && loop==null) throw invalid();
        var window = p.window(true);
        var rows = new ArrayList<Map<String,Object>>();
        String cursor = null;
        do {
            var batch = runtime.query().history(p.trace(),id,block,window.from(),window.to(),loop,metric,cursor,100,false);
            for (var reading : batch.items()) {
                // 协议没有测量历史分页。超出本机单次容量时明确拒绝，避免返回截断结果。
                if (rows.size()>=100000) throw new ResponseStatusException(UNPROCESSABLE_ENTITY);
                var row = new LinkedHashMap<String,Object>();
                row.put("dt",time(reading.receivedAt()));
                row.put("paramValue",String.valueOf(reading.diagnostics().getFirst().rawUint16()));
                if (residual) row.put("point",reading.points().getFirst());
                rows.add(row);
            }
            cursor = batch.nextCursor();
        } while (cursor != null);
        Collections.reverse(rows);
        return rows;
    }

    @GetMapping({"/index/getDeviceAlarmList","/current/getDeviceAlarmList"})
    public Object outstanding(HttpServletRequest request) { return alarms(request,false); }

    @GetMapping({"/index/getAlramHistoryList","/current/getAlarmHistoryList"})
    public Object historical(HttpServletRequest request) { return alarms(request,true); }

    private Object alarms(HttpServletRequest request, boolean history) {
        String module = current(request) ? "current" : "smoke";
        var p = history ? check(request,module,"id","beginDate","endDate","page","pageSize") : check(request,module);
        String id = history ? p.required("id") : null;
        if (history) device(id,module);
        var store = events.orElseThrow(() -> new ResponseStatusException(SERVICE_UNAVAILABLE));
        var w = p.window(false);
        var filter = new OperationStore.Filter(id,null,w.from(),w.to(),history ? "history" : "unconfirmed");
        var data = store.partnerAlarms(module,filter,history ? p.size() : 100000,p.offset());
        if (!history && data.total()>data.items().size()) throw new ResponseStatusException(UNPROCESSABLE_ENTITY);
        var names = network.inventory().devices().stream().filter(d -> module.equals(d.module()))
                .collect(Collectors.toMap(NetworkStore.Equipment::id,NetworkStore.Equipment::name));
        var rows = data.items().stream().map(a -> PartnerValues.alarm(a,names.get(a.event().deviceId()),history)).toList();
        return history ? page(data.total(),rows) : rows;
    }

    private List<PeripheralStore.Latest> bound(String module) {
        if (!peripherals.enabled()) throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        return peripherals.latest(module,runtime.status()).stream().filter(x -> "bound".equals(x.view())).toList();
    }

    @GetMapping("/index/getIOLastStatusData")
    public Object io(HttpServletRequest request) {
        sessions.require(request);
        new PartnerRequest(request).only();
        for (String module : List.of("smoke","current")) {
            if (!runtime.supports(module)) continue;
            for (var x : bound(module)) {
                if (!"io".equals(x.type())) continue;
                var row = new LinkedHashMap<String,Integer>();
                row.put("ioStatus","FRESH".equals(x.quality()) ? 1 : 0);
                for (int i=0;i<4;i++)
                    row.put("ioStatus_"+i,x.batch()==null ? null : x.batch().channels().get(i).coil());
                return row;
            }
        }
        throw new ResponseStatusException(FORBIDDEN);
    }

    @GetMapping("/index/getMeterLastData")
    public Object meters(HttpServletRequest request) {
        check(request,"smoke");
        if (!peripherals.enabled()) throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        var state = runtime.status();
        var meters = peripherals.latest("smoke",state).stream()
                .filter(x -> !"io".equals(x.type()) && "bound".equals(x.view())).toList();
        if (meters.isEmpty()) throw new ResponseStatusException(FORBIDDEN);
        var result = new LinkedHashMap<String,Object>();
        for (var x : meters) {
            if (x.batch()==null) continue;
            var plan = PeripheralStore.PLANS.stream().filter(p -> p.device().id().equals(x.deviceId())).findFirst().orElseThrow();
            var proof = state.observations().get(plan);
            // 本轮尚未成功采集时，旧库里的上次读数不能冒充本次启动后的电表数据。
            if (proof==null || proof.sampleId()==null) continue;
            var row = PartnerValues.meter(x.type(),x.batch(),false);
            row.put("alarmStatus",x.alarm()==null ? 0 : 1);
            result.put(x.type(),row);
        }
        return result;
    }

    private String meter(PartnerRequest p) {
        String kind = p.required("deviceType");
        if (!Set.of("ac","dc").contains(kind)) throw invalid();
        if (bound("smoke").stream().noneMatch(x -> kind.equals(x.type())))
            throw new ResponseStatusException(FORBIDDEN);
        return kind;
    }

    @GetMapping("/index/getMeterAlramHistoryList")
    public Object meterAlarms(HttpServletRequest request) { return meterHistory(request,true); }

    private Object meterHistory(HttpServletRequest request, boolean alarms) {
        var p = check(request,"smoke","deviceType","beginDate","endDate","page","pageSize","sort","dir");
        String kind = meter(p);
        var w = p.window(false);
        if (p.get("sort")!=null && !"dataTime".equals(p.get("sort"))) throw invalid();
        String direction = Objects.toString(p.get("dir"),"desc");
        if (!Set.of("asc","desc").contains(direction)) throw invalid();
        var data = peripherals.history(kind,alarms,w.from(),w.to(),direction.equals("asc"),p.page(),p.size(),Long.MAX_VALUE);
        return page(data.total(),data.items().stream().map(x -> alarms ?
                PartnerValues.meterAlarm(kind,(PeripheralStore.Alarm)x) :
                PartnerValues.meter(kind,(PeripheralReading)x,true)).toList());
    }

    @PostMapping("/index/resetMeterAlarm")
    public Object meterConfirm(HttpServletRequest request) {
        var p = check(request,"smoke","deviceType");
        runtime.readLock().lock();
        try {
            peripherals.confirmHistory(meter(p));
            return Map.of("success",true,"type",0);
        } finally {
            runtime.readLock().unlock();
        }
    }

    // 第三阶段保留设备写入路径并校验目标，禁止把第三方输入转交给站内模拟控制通道。
    @PostMapping({"/index/resetAlarm","/index/writeDeviceData","/current/resetAlarm","/current/writeDeviceData"})
    public Object partnerWrite(HttpServletRequest request) {
        sessions.require(request);
        String module = current(request) ? "current" : "smoke";
        if (!runtime.supports(module)) throw new ResponseStatusException(FORBIDDEN);
        var p = new PartnerRequest(request);
        String id = p.required("id");
        device(id,module);
        if (runtime.archivedDevice(id).slave()!=p.positive("address",0,255)
                || !module.equals(p.required("deviceType")) || !"modbus".equals(p.required("deviceProtocal")))
            throw invalid();
        if (request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE).toString().endsWith("/resetAlarm")) {
            if (!"1".equals(p.required("reset"))) throw invalid();
            p.required("resetPwd");
        }
        throw new ResponseStatusException(FORBIDDEN,"设备写入未开放");
    }

    @ExceptionHandler({ResponseStatusException.class,IllegalStateException.class})
    public ResponseEntity<?> failure(Exception error) {
        int code = error instanceof ResponseStatusException e ? e.getStatusCode().value() : 503;
        String message = switch (code) {
            case 401 -> "凭据或令牌无效";
            case 403 -> error instanceof ResponseStatusException e && e.getReason()!=null ? "设备写入未开放" : "模块或绑定未启用";
            case 404 -> "未找到设备";
            case 409 -> "请检查设备清单、通信状态或线路占用";
            case 422 -> "请缩小查询区间";
            case 429 -> "登录会话已满";
            case 503 -> "数据源未启用或暂不可用";
            default -> "请核对请求参数";
        };
        return ResponseEntity.status(code).body(Map.of("code",1,"success",false,"type",2,"message",message));
    }
}
