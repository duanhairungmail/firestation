package cn.firestation.query;

import cn.firestation.acquisition.SimulationOperations;
import cn.firestation.storage.AlarmConfigStore;
import cn.firestation.storage.AlarmConfigStore.*;
import cn.firestation.storage.NetworkStore;
import cn.firestation.storage.OperationStore.Signal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static cn.firestation.query.StationController.authorize;
import static org.springframework.http.HttpStatus.*;

@RestController
@org.springframework.context.annotation.Profile("!production")
@RequestMapping("/api/v1")
public final class AlarmConfigController {
    private final StationRuntime runtime;
    private final AlarmConfigStore store;
    private final NetworkStore network;

    public AlarmConfigController(StationRuntime runtime, AlarmConfigStore store, NetworkStore network) {
        this.runtime = runtime;
        this.store = store;
        this.network = network;
    }

    private static ResponseStatusException invalid(String reason) { return new ResponseStatusException(BAD_REQUEST, reason); }

    private static long number(Object value, long min, long max) {
        if (!(value instanceof Integer || value instanceof Long)) throw invalid("请填写整数");
        long n = ((Number) value).longValue();
        if (n < min || n > max) throw invalid("数值超出范围 " + min + "～" + max);
        return n;
    }

    private static String id(String value) {
        if (value == null || !value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw invalid("配置编号无效");
        return value;
    }

    private void module(String module) {
        if (!runtime.supports(module)) throw new ResponseStatusException(FORBIDDEN, "本站未启用此模块");
    }

    private void signal(String module, String type) {
        module(module);
        if (type.matches("FAULT_([0-9]|1[0-5])")) return;
        if ("smoke".equals(module) ? !Set.of("SMOKE_LEVEL", "WORK_ABNORMAL").contains(type) :
                !"CURRENT_LIMIT".equals(type)) throw invalid("该模块没有此信号，未核实的状态位不可配置");
    }

    @GetMapping("/alarm-references")
    public References references(HttpServletRequest request) {
        authorize(request);
        module("smoke");
        return store.references();
    }

    @PutMapping(value="/alarm-references", consumes="application/json")
    public References references(HttpServletRequest request, @RequestBody Map<String,Object> body) {
        authorize(request);
        module("smoke");
        if (!body.keySet().equals(Set.of("revision", "levels")) || !(body.get("levels") instanceof List<?> values)
                || !(values.size()==5 || values.isEmpty())) throw invalid("请完整填写五级参考值或全部清空");
        var levels = values.stream().map(v -> (int)number(v,0,65535)).toList();
        return runtime.configureAlarm(() -> store.saveLevels(number(body.get("revision"),0,Long.MAX_VALUE), levels));
    }

    @GetMapping("/alarm-rules")
    public List<Rule> rules(HttpServletRequest request) {
        authorize(request, "module", "deviceId", "type");
        String module = request.getParameter("module"), device = request.getParameter("deviceId");
        if (module != null) module(module);
        if (device != null) runtime.archivedDevice(device);
        return store.rules(module, device, request.getParameter("type"));
    }

    @GetMapping("/alarm-templates")
    public List<Template> templates(HttpServletRequest request) {
        authorize(request, "module", "type");
        String module = request.getParameter("module");
        if (module != null) module(module);
        return store.templates(module, request.getParameter("type"));
    }

    @GetMapping("/{kind:alarm-rules|alarm-templates}/{key}")
    public Object detail(HttpServletRequest request, @PathVariable String kind, @PathVariable String key) {
        authorize(request);
        return kind.equals("alarm-rules") ? store.rule(id(key)) : store.template(id(key));
    }

    @DeleteMapping(value="/{kind:alarm-rules|alarm-templates}/{key}", consumes="application/json")
    public Object delete(HttpServletRequest request, @PathVariable String kind, @PathVariable String key,
                         @RequestBody Map<String,Object> body) {
        authorize(request);
        if (!body.keySet().equals(Set.of("revision"))) throw invalid("请核对删除版本");
        return runtime.configureAlarm(() -> {
            store.remove(kind.equals("alarm-rules"), id(key), number(body.get("revision"),1,Long.MAX_VALUE));
            return Map.of("removed", key);
        });
    }

    @PostMapping(value="/{kind:alarm-rules|alarm-templates}", consumes="application/json")
    public Object create(HttpServletRequest request, @PathVariable String kind, @RequestBody Map<String,Object> body) {
        authorize(request);
        return save(kind, null, body);
    }

    @PutMapping(value="/{kind:alarm-rules|alarm-templates}/{key}", consumes="application/json")
    public Object update(HttpServletRequest request, @PathVariable String kind, @PathVariable String key,
                         @RequestBody Map<String,Object> body) {
        authorize(request);
        return save(kind, id(key), body);
    }

    private Object save(String kind, String key, Map<String,Object> body) {
        long revision = number(body.get("revision"), key==null ? 0 : 1, key==null ? 0 : Integer.MAX_VALUE);
        String target = key == null ? UUID.randomUUID().toString() : key;
        if (kind.equals("alarm-rules"))
            return runtime.configureAlarm(() -> store.save(rule(target, revision, body)));
        if (!body.keySet().equals(Set.of("revision","module","type","content")) ||
                !(body.get("module") instanceof String module) || !(body.get("type") instanceof String type) ||
                !(body.get("content") instanceof String text)) throw invalid("模板字段不完整");
        signal(module, type);
        // 占位符只做字面替换，限制展开长度，避免过长文本导致采样事务失败。
        String rest = text.replace("{设备}", "").replace("{信号}", "").replace("{范围}", "");
        if (type.equals("SMOKE_LEVEL")) rest = rest.replace("{级别}", "");
        if (text.isBlank() || text.length()>200 || text.chars().anyMatch(Character::isISOControl)
                || rest.contains("{") || rest.contains("}") || text.chars().filter(ch -> ch=='{').count()>4)
            throw invalid("请填写 1～200 字单行文案，最多使用 4 个有效占位符");
        return runtime.configureAlarm(() -> store.save(new Template(target,module,type,text.strip(),revision,0)));
    }

    private Rule rule(String key, long revision, Map<String,Object> body) {
        if (!body.keySet().equals(Set.of("revision","networkRevision","module","deviceId","type","loopNo",
                "threshold","templateId","templateRevision","sound","enabled"))
                || !(body.get("deviceId") instanceof String device) || !(body.get("module") instanceof String module)
                || !(body.get("type") instanceof String type) || !(body.get("sound") instanceof Boolean sound)
                || !(body.get("enabled") instanceof Boolean enabled)) throw invalid("请核对规则字段");
        signal(module,type);
        int loop = type.equals("CURRENT_LIMIT") ? (int)number(body.get("loopNo"),1,6) : (int)number(body.get("loopNo"),0,0);
        int threshold = (int)number(body.get("threshold"),1,type.equals("SMOKE_LEVEL") ? 5 : 1);
        String template = body.get("templateId")==null ? null : id(body.get("templateId").toString());
        long version = number(body.get("templateRevision"),template==null ? 0 : 1, template==null ? 0 : Integer.MAX_VALUE);
        var data = network.inventory();
        if (number(body.get("networkRevision"),0,Long.MAX_VALUE)!=data.revision())
            throw new ResponseStatusException(CONFLICT, "设备档案已变化，请重新读取");
        var target = data.devices().stream().filter(d -> d.id().equals(device) && d.module().equals(module)).findFirst()
                .orElseThrow(() -> invalid("请核对模块和设备"));
        if (enabled && (!target.enabled() || loop>0 && target.loops().stream().noneMatch(l -> l.loopNo()==loop && l.enabled())))
            throw new ResponseStatusException(CONFLICT, "设备或回路已停用");
        return new Rule(key,device,module,type,loop,threshold,template,version,sound,enabled,revision,0);
    }

    /** 在内存中复用模拟协议解码和站内规则判定。预览不访问设备，也不创建事件。 */
    @PostMapping(value="/alarm-rules/preview", consumes="application/json")
    public Object preview(HttpServletRequest request, @RequestBody Map<String,Object> body) {
        authorize(request);
        var fields = new HashMap<>(body);
        var sample = fields.remove("words");
        runtime.readLock().lock();
        try {
            var draft = rule(null,number(fields.get("revision"),0,Integer.MAX_VALUE),fields);
            boolean smoke = draft.module().equals("smoke");
            if (!(sample instanceof List<?> words) || words.size()!=(smoke ? 4 : 6)) throw invalid("样本字数不正确");
            Set<Signal> signals;
            try {
                signals = SimulationOperations.decode(smoke, words.stream().mapToInt(v -> (int)number(v,0,65535)).toArray());
            } catch (IllegalArgumentException e) {
                throw invalid("状态样本超出模拟协议范围");
            }
            for (Signal s : signals) {
                if (s.loop()==draft.loopNo() && (draft.type().equals("SMOKE_LEVEL") ?
                        s.type().startsWith("SMOKE_LEVEL_") : draft.type().equals(s.type())))
                    return Map.of("signal", s.type(), "policy", store.preview(draft,s));
            }
            return Map.of("signal", "");
        } finally { runtime.readLock().unlock(); }
    }

    @ExceptionHandler({ResponseStatusException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<StationController.Failure> failure(Exception e, HttpServletRequest request) {
        var cause = e instanceof ResponseStatusException err ? err : invalid("请求格式无效");
        return ResponseEntity.status(cause.getStatusCode()).body(new StationController.Failure(
                (String)request.getAttribute("requestTraceId"), System.currentTimeMillis(),
                "ALARM_CONFIG_" + cause.getStatusCode().value(), Objects.toString(cause.getReason(),"请核对配置和登录状态")));
    }
}
