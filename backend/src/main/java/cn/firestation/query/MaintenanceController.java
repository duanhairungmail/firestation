package cn.firestation.query;

import cn.firestation.storage.MaintenanceStore;
import cn.firestation.storage.MaintenanceStore.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;

import static cn.firestation.query.StationController.*;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1")
public final class MaintenanceController {
    private final MaintenanceStore store;
    private final PageTokens tokens = new PageTokens();

    public MaintenanceController(MaintenanceStore store) { this.store = store; }

    @GetMapping({"/settings","/retention"})
    public Settings settings(HttpServletRequest request) {
        authorize(request);
        return store.load();
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(BAD_REQUEST,"请核对站点、版本和填写范围");
    }

    private Settings base(Map<String,Object> body, String... keys) {
        var fields = new HashSet<>(Set.of(keys));
        fields.add("stationId");
        fields.add("version");
        if (!body.keySet().equals(fields) || !store.current().stationId().equals(body.get("stationId"))
                || !(body.get("version") instanceof Number version)
                || !(version instanceof Integer || version instanceof Long)) throw invalid();
        var base = store.load();
        if (version.longValue()!=base.version()) throw MaintenanceStore.conflict();
        return base;
    }

    private static int choice(Object value, Set<Integer> choices) {
        if (!(value instanceof Integer n) || !choices.contains(n)) throw invalid();
        return n;
    }

    @PutMapping(value="/settings",consumes="application/json")
    public Settings saveDisplay(HttpServletRequest request, @RequestBody Map<String,Object> body) {
        var trace = authorize(request);
        var base = base(body,"refreshSeconds","smokeSize","currentSize","view");
        var sizes = Set.of(2,4,6,8,16);
        if (!(body.get("view") instanceof String view) || !Set.of("list","cards").contains(view)) throw invalid();
        var display = new Display(choice(body.get("refreshSeconds"),Set.of(1,2,5,10,30)),
                choice(body.get("smokeSize"),sizes),choice(body.get("currentSize"),sizes),view);
        if (display.equals(base.display())) throw new ResponseStatusException(BAD_REQUEST,"首页设置没有变化");
        return store.save(base,display,base.policy(),trace);
    }

    private static int months(Object value) {
        if (!(value instanceof Integer n) || n<1 || n>1200)
            throw new ResponseStatusException(BAD_REQUEST,"保留期须为 1～1200 的整数月");
        return n;
    }

    private static Policy policy(Map<String,Object> body) {
        return new Policy(months(body.get("measurements")),months(body.get("alarms")),months(body.get("logs")));
    }

    // 预览只对本会话、当天、原版本和三个确切月数有效。跨日或改值后必须重新核对。
    private String proof(HttpServletRequest request, Settings base, Policy draft, LocalDate day) {
        var session = request.getSession(false);
        if (remaining(session)==0) throw new ResponseStatusException(UNAUTHORIZED);
        return tokens.encode("retention:"+session.getId()+":"+base.version()+":"+draft,day.toString());
    }

    public record Preview(String day, List<Impact> items, String proof) {}

    @PostMapping(value="/retention/preview",consumes="application/json")
    public Preview preview(HttpServletRequest request, @RequestBody Map<String,Object> body) {
        authorize(request);
        var base = base(body,"measurements","alarms","logs");
        var draft = policy(body);
        var day = LocalDate.now(ZoneOffset.ofHours(8));
        return new Preview(day.toString(),store.preview(base.policy(),draft,day),proof(request,base,draft,day));
    }

    @PutMapping(value="/retention",consumes="application/json")
    public Settings saveRetention(HttpServletRequest request, @RequestBody Map<String,Object> body) {
        var trace = authorize(request);
        var base = base(body,"measurements","alarms","logs","proof");
        var draft = policy(body);
        if (draft.equals(base.policy())) throw new ResponseStatusException(BAD_REQUEST,"保留期没有变化");
        if (!proof(request,base,draft,LocalDate.now(ZoneOffset.ofHours(8))).equals(body.get("proof")))
            throw new ResponseStatusException(CONFLICT,"预览已失效，请重新预览影响");
        return store.save(base,base.display(),draft,trace);
    }

    @GetMapping("/logs")
    public MonitorQueryService.Page<Entry> logs(HttpServletRequest request) {
        String trace = permit(request,Access.LOG,"type","from","to","keyword","cursor","limit");
        String type = request.getParameter("type"), keyword = request.getParameter("keyword");
        long from = number(request,"from",0), to = number(request,"to",Long.MAX_VALUE);
        int size = limit(request);
        if (from>=to || (type!=null && !Set.of("运行","操作").contains(type))
                || (keyword!=null && (keyword.length()>80 || keyword.chars().anyMatch(Character::isISOControl))))
            throw new ResponseStatusException(BAD_REQUEST,"请检查日志类别、关键字和时间范围");
        String context = "logs:"+from+":"+to+":"+type+":"+Objects.toString(keyword,"");
        String position = tokens.decode(context,request.getParameter("cursor"));
        int split = position.indexOf('_');
        var page = store.logs(from,to,type,keyword,split<0 ? 0 : Long.parseLong(position.substring(0,split)),
                split<0 ? null : position.substring(split+1),size+1);
        String next = null;
        if (page.size()>size) {
            page = page.subList(0,size);
            var last = page.getLast();
            next = tokens.encode(context,last.at()+"_"+last.id());
        }
        return new MonitorQueryService.Page<>(trace,System.currentTimeMillis(),page,next);
    }

    @ExceptionHandler({ResponseStatusException.class,HttpMessageNotReadableException.class})
    public ResponseEntity<Failure> failure(Exception e,HttpServletRequest request) {
        var error = e instanceof ResponseStatusException r ? r : invalid();
        return ResponseEntity.status(error.getStatusCode()).body(new Failure((String)request.getAttribute("requestTraceId"),
                System.currentTimeMillis(),"MAINTENANCE_"+error.getStatusCode().value(),
                Objects.toString(error.getReason(),"请核对登录状态")));
    }
}
