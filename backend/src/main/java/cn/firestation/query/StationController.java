package cn.firestation.query;

import cn.firestation.acquisition.StationMqtt;
import cn.firestation.storage.Sample;
import cn.firestation.storage.AccountStore;
import cn.firestation.storage.AccountStore.Identity;
import cn.firestation.storage.NetworkStore;
import cn.firestation.storage.MaintenanceStore;
import cn.firestation.storage.StationProfileStore;
import cn.firestation.storage.StationProfileStore.Fields;
import cn.firestation.storage.StationProfileStore.Profile;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 未显式开放给其他角色的接口均要求管理员。所有读取在解析筛选项及访问台账前先检查当前会话。 */
@RestController
@RequestMapping("/api/v1")
public final class StationController {
    @Value("${simulation.public-monitor:true}") private boolean publicMonitor;
    private final StationRuntime runtime;
    private final NetworkStore network;
    private final MaintenanceStore maintenance;
    private final StationProfileStore profiles;
    private final AccountStore accounts;
    private final byte[] password;
    private final LoginThrottle throttle = new LoginThrottle(System::nanoTime);
    private final long lifetime;

    public StationController(StationRuntime runtime, AccountStore accounts, StationProfileStore profiles, NetworkStore network, MaintenanceStore maintenance,
                             @Value("${admin.session-lifetime:20m}") Duration duration) {
        this.runtime = runtime;
        this.accounts = accounts;
        this.network = network;
        this.maintenance = maintenance;
        this.profiles = profiles;
        lifetime = duration.toNanos();
        if (lifetime < 1_000_000) throw new IllegalArgumentException("会话时限必须为正");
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
        var identity = throttle.authenticate(() -> {
            if (login.account()==null || !login.account().matches("[a-z][a-z0-9_-]{0,15}") || login.password()==null) return null;
            if ("admin".equals(login.account())) {
                return MessageDigest.isEqual(password,login.password().getBytes(StandardCharsets.UTF_8))
                        ? new Identity(AccountStore.ROOT) : null;
            }
            return login.password().length()<=128 ? accounts.authenticate(login.account(),login.password()) : null;
        });
        if (identity==null || !identity.valid()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        // 每次成功登录都更换会话，旧 Cookie 即使被重放也不能再读取。
        HttpSession previous = request.getSession(false);
        invalidate(previous);
        var session = request.getSession(true);
        session.setAttribute("identity",identity);
        request.setAttribute("stationActor",identity.user().account());
        response.setHeader("X-Station-Role",identity.user().role());
        response.setHeader("X-Station-Account",identity.user().account());
        session.setAttribute("adminDeadline", System.nanoTime() + lifetime);
        response.setHeader("X-Session-Remaining-Ms", Long.toString(remaining(session)));
    }

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(HttpServletRequest request) {
        permit(request, Access.SESSION);
        invalidate(request.getSession(false));
    }

    // 受限角色只加载自己的工作区，不调用管理首页或设备控制接口。
    @GetMapping("/workspace")
    public Object workspace(HttpServletRequest request) {
        String trace = permit(request,Access.SESSION);
        var profile = profiles.current();
        if ("audit".equals(request.getAttribute("stationRole")))
            return Map.of("stationId",profile.stationId(),"name",profile.fields().name());
        var info = runtime.query().station(trace,profile.fields().name(),profile.revision(),runtime.revision(),maintenance.current().display());
        var devices = network.inventory().devices().stream().filter(d -> d.enabled() && runtime.supports(d.module()))
                .map(d -> Map.of("deviceId",d.id(),"code",d.code(),"name",d.name(),"module",d.module())).toList();
        return Map.of("stationId",info.stationId(),"name",info.name(),"serverTime",info.serverTime(),
                "modules",info.modules(),"devices",devices,"operationsEnabled",info.operationsEnabled(),
                "peripheralsEnabled",info.peripheralsEnabled(),"plans",info.plans().stream()
                        .map(p -> Map.of("deviceId",p.deviceId(),"module",p.module(),"block",p.block(),"loops",p.loops())).toList());
    }

    @GetMapping("/users")
    public List<AccountStore.User> users(HttpServletRequest request) {
        authorize(request);
        return accounts.users();
    }

    public record UserEdit(String account,String name,String role,String password,String revision) {
        @Override public String toString() { return "UserEdit[已隐藏]"; }
    }

    @RequestMapping(value="/users",method={RequestMethod.POST,RequestMethod.PUT,RequestMethod.DELETE},consumes="application/json")
    public AccountStore.User changeUser(HttpServletRequest request,@RequestBody UserEdit edit) {
        String trace = authorize(request);
        if (request.getMethod().equals("POST") != (edit.revision()==null)) throw badRequest();
        return accounts.change((String)request.getAttribute("stationActor"),trace,edit.account(),edit.name(),edit.role(),
                edit.password(),edit.revision(),request.getMethod().equals("DELETE"));
    }

    // 默认首页只取屏显快照。保留独立的只读接口，历史补查、原帧和管理接口仍需认证。
    @GetMapping("/live/station")
    public Object liveStation(HttpServletRequest request) {
        if (!publicMonitor) return Map.of("enabled",false);
        String trace = parameters(request);
        var profile = profiles.current();
        var info = runtime.query().station(trace,profile.fields().name(),profile.revision(),runtime.revision(),maintenance.current().display());
        // 公开屏显只包含已启用设备的业务编号。
        var visibleCodes = new java.util.HashMap<String,String>();
        for (var plan : info.plans()) {
            var code = info.deviceCodes().get(plan.deviceId());
            if (code != null) visibleCodes.put(plan.deviceId(),code);
        }
        return new MonitorQueryService.StationView(trace,info.serverTime(),info.stationId(),info.name(),info.profileRevision(),
                info.networkRevision(),info.mode(),info.timeZone(),info.simulation(),info.pollingEnabled(),info.operationsEnabled(),false,false,
                info.runId(),info.modules(),info.brokerState(),info.storageState(),info.pausedBuses(),info.plans(),info.lines(),info.display(),visibleCodes,info.busCodes());
    }

    @GetMapping("/live/devices")
    public Object liveDevices(HttpServletRequest request) {
        if (!publicMonitor) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        String trace = parameters(request,"module","keyword","cursor","limit");
        checkNetworkRevision(request);
        var page = runtime.query().devices(trace,request.getParameter("module"),request.getParameter("keyword"),
                request.getParameter("cursor"),limit(request));
        return new MonitorQueryService.Page<>(trace,page.serverTime(),
                page.items().stream().map(d -> Map.of("deviceId",d.deviceId())).toList(),page.nextCursor());
    }

    @GetMapping("/live/devices/{id}/latest")
    public Object liveLatest(HttpServletRequest request,@PathVariable String id) {
        if (!publicMonitor) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        String trace = parameters(request);
        checkNetworkRevision(request);
        var d = runtime.query().latest(trace,id,null);
        var loops = d.loops().stream().map(l -> new NetworkStore.Circuit(l.loopNo(),l.alias(),l.location(),l.enabled(),"","","","")).toList();
        return new MonitorQueryService.Latest(trace,d.serverTime(),id,d.name(),d.module(),d.busId(),d.slaveAddr(),
                d.expiryMs(),d.blocks(),d.loopLocations(),d.location(),"",loops);
    }

    @GetMapping("/station")
    public MonitorQueryService.StationView station(HttpServletRequest request) {
        String trace = authorize(request);
        Profile profile = profiles.current();
        return runtime.query().station(trace, profile.fields().name(), profile.revision(), runtime.revision(), maintenance.current().display());
    }

    @GetMapping("/station/mqtt")
    public StationMqtt.View mqtt(HttpServletRequest request) {
        authorize(request);
        return runtime.mqtt();
    }

    @PutMapping(value = "/station/mqtt", consumes = "application/json")
    public StationMqtt.View saveMqtt(HttpServletRequest request, @RequestBody StationMqtt.Edit edit) {
        authorize(request);
        return runtime.configureMqtt(edit);
    }

    @GetMapping("/station/profile")
    public Profile profile(HttpServletRequest request) {
        authorize(request);
        return profiles.load();
    }

    @PutMapping(value = "/station/profile", consumes = "application/json")
    public Profile saveProfile(HttpServletRequest request, @RequestBody Map<String, Object> body) {
        String trace = authorize(request);
        // 站号只用于核对客户端上下文。写入目标始终取自安装配置。
        if (!body.keySet().equals(Set.of("stationId", "revision", "fields"))
                || !profiles.current().stationId().equals(body.get("stationId"))
                || !(body.get("revision") instanceof Number revision)
                || !(revision instanceof Integer || revision instanceof Long) || revision.longValue() < 0
                || !(body.get("fields") instanceof Map<?, ?> fields)
                || !fields.keySet().equals(Set.of("name", "code", "address", "server", "mqtt", "user"))) {
            throw badRequest();
        }
        var values = new Fields(field(fields, "name", 100, true), field(fields, "code", 64, true),
                field(fields, "address", 256, false), endpoint(fields, "server", Set.of("http", "https")),
                endpoint(fields, "mqtt", Set.of("tcp", "ssl", "mqtt", "mqtts", "ws", "wss")),
                field(fields, "user", 64, false));
        return profiles.save(revision.longValue(), values, trace);
    }

    private static String field(Map<?, ?> fields, String key, int limit, boolean required) {
        if (!(fields.get(key) instanceof String value) || value.length() > limit
                || value.chars().anyMatch(Character::isISOControl)) throw badRequest();
        String trimmed = value.strip();
        if (required && trimmed.isBlank()) throw badRequest();
        return trimmed;
    }

    // 只登记平台端点，不解析 DNS、不发起连接，也不允许 URL 夹带用户名、密码或查询串。
    private static String endpoint(Map<?, ?> fields, String key, Set<String> schemes) {
        String value = field(fields, key, 256, false);
        if (value.isEmpty()) return value;
        try {
            boolean explicit = value.contains("://");
            URI uri = URI.create(explicit ? value : "//" + value);
            if ((!explicit || uri.getScheme() != null && schemes.contains(uri.getScheme().toLowerCase(Locale.ROOT)))
                    && uri.getHost() != null && !uri.getRawAuthority().endsWith(":")
                    && uri.getPort() != 0 && uri.getPort() <= 65535 && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null) return value;
        } catch (IllegalArgumentException invalid) {
            // 统一返回字段提示，避免在错误中回显地址。
        }
        String label = key.equals("server") ? "平台服务器" : "平台 MQTT";
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "地址无效，请核对协议、主机和端口，勿填写凭据或查询参数");
    }

    @GetMapping("/network")
    public NetworkStore.Inventory network(HttpServletRequest request) {
        authorize(request);
        return network.inventory();
    }

    @GetMapping("/network/uplinks")
    public Object uplinks(HttpServletRequest request) {
        authorize(request);
        return runtime.uplinks();
    }

    @GetMapping({"/{kind:gateways|buses}", "/{kind:gateways|buses|devices}/{id}"})
    public Object networkItem(HttpServletRequest request, @PathVariable String kind,
                              @PathVariable(required=false) String id) {
        authorize(request);
        var data = network.inventory();
        if (id == null) return kind.equals("gateways") ? data.gateways() : data.buses();
        Object item = switch (kind) {
            case "gateways" -> data.gateways().stream().filter(g -> g.id().equals(id)).findFirst()
                    .map(g -> Map.of("id", g.id(), "code", g.code(), "name", g.name(), "key", g.key(), "up", g.up(), "down", g.down(),
                            "buses", data.buses().stream().filter(b -> b.gatewayId().equals(id)).toList()))
                    .orElse(null);
            case "buses" -> data.buses().stream().filter(b -> b.id().equals(id)).findFirst().orElse(null);
            default -> data.devices().stream().filter(d -> d.id().equals(id)).findFirst().orElse(null);
        };
        if (item == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本站没有该档案");
        return item;
    }

    @PostMapping(value="/{kind:gateways|buses|devices}", consumes="application/json")
    public NetworkStore.Inventory create(HttpServletRequest request, @PathVariable String kind,
                                         @RequestBody Map<String,Object> body) {
        return change(request, kind, body.get("id") instanceof String id ? id : null, body);
    }

    @RequestMapping(value="/{kind:gateways|buses|devices}/{id}", consumes="application/json",
            method={RequestMethod.PUT, RequestMethod.DELETE})
    public NetworkStore.Inventory change(HttpServletRequest request, @PathVariable String kind,
                                         @PathVariable String id, @RequestBody Map<String,Object> body) {
        String trace = authorize(request);
        if (kind.equals("devices") && (request.getMethod().equals("POST") || body.containsKey("module"))) {
            if (!(body.getOrDefault("module","smoke") instanceof String module)
                    || !Set.of("smoke","current").contains(module)) throw badRequest();
            if (!runtime.supports(module)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"本站未启用该模块");
        }
        return runtime.change(kind, request.getMethod(), id, body, trace);
    }

    @GetMapping("/devices/{id}/loops")
    public List<NetworkStore.Circuit> loops(HttpServletRequest request, @PathVariable String id) {
        authorize(request);
        if (!runtime.supports("current")) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"本站未启用剩余电流");
        var device = network.inventory().devices().stream().filter(d -> d.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"本站没有该档案"));
        if (!device.module().equals("current")) throw badRequest();
        return device.loops();
    }

    @GetMapping("/devices/{id}/loops/{number}")
    public NetworkStore.Circuit circuit(HttpServletRequest request, @PathVariable String id, @PathVariable String number) {
        var all = loops(request,id);
        if (!number.matches("[1-6]")) throw badRequest();
        return all.stream().filter(l -> l.loopNo()==Integer.parseInt(number)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"回路不存在"));
    }

    public record CircuitView(String deviceId, String deviceName, boolean deviceEnabled, NetworkStore.Circuit circuit) {}

    @GetMapping("/current/loops")
    public List<CircuitView> circuits(HttpServletRequest request) {
        authorize(request,"deviceId","location");
        if (!runtime.supports("current")) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"本站未启用剩余电流");
        var id = request.getParameter("deviceId");
        var location = request.getParameter("location");
        if (location != null && location.length()>128) throw badRequest();
        return network.inventory().devices().stream().filter(d -> d.module().equals("current"))
                .filter(d -> id==null || d.id().equals(id))
                .flatMap(d -> d.loops().stream().filter(l -> location==null || l.location().contains(location))
                        .map(l -> new CircuitView(d.id(),d.name(),d.enabled(),l))).toList();
    }

    @PutMapping(value="/devices/{id}/loops", consumes="application/json")
    public NetworkStore.Inventory saveLoops(HttpServletRequest request, @PathVariable String id,
                                             @RequestBody Map<String,Object> body) {
        String trace = authorize(request);
        if (!runtime.supports("current")) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"本站未启用剩余电流");
        return runtime.change("loops","PUT",id,body,trace);
    }

    @PatchMapping(value="/devices/{id}/position", consumes="application/json")
    public NetworkStore.Inventory position(HttpServletRequest request, @PathVariable String id,
                                           @RequestBody Map<String,Object> body) {
        return runtime.change("position","PATCH",id,body,authorize(request));
    }

    @GetMapping("/devices")
    public MonitorQueryService.Page<?> devices(HttpServletRequest request) {
        String trace = authorize(request, "module", "keyword", "cursor", "limit");
        checkNetworkRevision(request);
        return runtime.query().devices(trace, request.getParameter("module"), request.getParameter("keyword"),
                request.getParameter("cursor"), limit(request));
    }

    @GetMapping("/devices/{id}/latest")
    public MonitorQueryService.Latest latest(HttpServletRequest request, @PathVariable String id) {
        String trace = authorize(request, "loopNo");
        checkNetworkRevision(request);
        return runtime.query().latest(trace, id, loop(request));
    }

    // 首页先读站点，再并行获取各设备。与查询共用读锁，避免使用旧游标或把新设备挂到旧计划。
    private void checkNetworkRevision(HttpServletRequest request) {
        String expected = request.getHeader("X-Network-Revision");
        if (expected == null) return;
        if (!expected.matches("0|[1-9][0-9]{0,18}")) throw badRequest();
        if (!expected.equals(Long.toString(runtime.revision())))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"设备配置已变化，请刷新站点");
    }

    @GetMapping("/devices/{id}/history")
    public MonitorQueryService.HistoryPage history(HttpServletRequest request, @PathVariable String id) {
        String trace = permit(request, Access.REPORT, "block", "from", "to", "metric", "loopNo", "limit", "cursor", "report");
        String report = request.getParameter("report");
        if (report != null && (!"1".equals(report) || request.getParameter("cursor") != null)) throw badRequest();
        return runtime.query().history(trace, id, request.getParameter("block"), number(request, "from", 0),
                number(request, "to", Long.MAX_VALUE), loop(request), request.getParameter("metric"),
                request.getParameter("cursor"), limit(request), report != null);
    }

    /** 单独保留早期模拟器的原帧核对能力，避免遗漏 block 时退回无过滤原帧。 */
    @GetMapping("/devices/{id}/frames")
    public List<Sample> frames(HttpServletRequest request, @PathVariable String id) {
        return runtime.query().frames(authorize(request), id);
    }

    // 自动查询会刷新容器的空闲时间，绝对截止点仅在登录成功时设置。
    static long remaining(HttpSession session) {
        try {
            if (session != null && session.getAttribute("identity") instanceof Identity identity && identity.valid()
                    && session.getAttribute("adminDeadline") instanceof Long deadline) {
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

    static String authorize(HttpServletRequest request, String... names) {
        return permit(request,Access.ADMIN,names);
    }

    enum Access { ADMIN, REPORT, LOG, SESSION }

    static String permit(HttpServletRequest request, Access access, String... names) {
        var session = request.getSession(false);
        Identity identity = null;
        try {
            if (session!=null) identity = (Identity)session.getAttribute("identity");
        } catch (IllegalStateException closed) { /* 同时退出 */ }
        if (identity==null || remaining(session) == 0) {
            invalidate(session);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        // 空值、重复值和拼错的键都不能悄悄变成默认条件，特别是回路和时间边界。
        var user = identity.user();
        request.setAttribute("stationActor",user.account());
        request.setAttribute("stationRole",user.role());
        if (!"admin".equals(user.role()) && access!=Access.SESSION
                && !(access==Access.REPORT && "oper".equals(user.role()))
                && !(access==Access.LOG && "audit".equals(user.role())))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"当前角色无权执行此操作");
        return parameters(request,names);
    }

    static String parameters(HttpServletRequest request, String... names) {
        var allowed = Set.of(names);
        request.getParameterMap().forEach((key, values) -> {
            if (!allowed.contains(key) || values.length != 1 || values[0].isBlank()) throw badRequest();
        });
        return (String) request.getAttribute("requestTraceId");
    }

    static long number(HttpServletRequest request, String key, long fallback) {
        String text = request.getParameter(key);
        if (text == null) return fallback;
        try {
            if (!text.matches("[0-9]{1,19}")) throw badRequest();
            return Long.parseLong(text);
        } catch (NumberFormatException overflow) {
            throw badRequest();
        }
    }

    static int limit(HttpServletRequest request) {
        long size = number(request, "limit", 20);
        if (size < 1 || size > 100) throw badRequest();
        return (int) size;
    }

    static Integer loop(HttpServletRequest request) {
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
            case 403 -> "当前角色无权执行此操作".equals(cause.getReason()) ? "FORBIDDEN" : "MODULE_DISABLED";
            case 404 -> "DEVICE_NOT_FOUND";
            case 409 -> request.getRequestURI().endsWith("/users") ? "USER_CONFLICT" : request.getRequestURI().endsWith("/station/profile") ? "PROFILE_CONFLICT" : "NETWORK_CONFLICT";
            case 503 -> "STORAGE_UNAVAILABLE";
            default -> "INVALID_QUERY";
        };
        String message = "UNAUTHORIZED".equals(reason) ? "请使用有效的账号和口令登录" : cause.getReason();
        return ResponseEntity.status(cause.getStatusCode()).body(new Failure(
                (String) request.getAttribute("requestTraceId"), System.currentTimeMillis(), reason, message));
    }
}
