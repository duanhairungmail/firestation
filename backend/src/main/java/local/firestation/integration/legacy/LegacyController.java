package local.firestation.integration.legacy;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import local.firestation.integration.legacy.LegacyAccess.Scope;
import local.firestation.integration.legacy.LegacyReadModel.Alarm;
import local.firestation.integration.legacy.LegacyReadModel.Device;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static local.firestation.integration.legacy.LegacyAccess.SCOPE;
import static org.springframework.http.HttpStatus.*;

@RestController
final class LegacyController {
    private static final String DATE = "yyyy-MM-dd HH:mm:ss";
    private static final DateTimeFormatter OUTPUT = DateTimeFormatter.ofPattern(DATE);
    private final LegacySessions sessions;
    private final LegacyReadModel data;

    LegacyController(LegacySessions sessions, LegacyReadModel data) {
        this.sessions = sessions;
        this.data = data;
    }

    @PostMapping("/sys/login")
    Map<String, Object> login(@RequestParam String userName, @RequestParam String password) {
        return Map.of("code", 200, "success", true, "token", sessions.login(userName, password));
    }

    @GetMapping({"/device/deviceinfo/list", "/current/device/list"})
    Map<String, Object> devices(@RequestAttribute(SCOPE) Scope scope,
            @RequestParam(defaultValue = "") String deviceName, @RequestParam(defaultValue = "") String comAddress,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        var rows = data.devices(scope).stream()
                .filter(d -> d.deviceName().contains(deviceName))
                .filter(d -> comAddress.isEmpty() || d.comAddress().equals(comAddress))
                .map(this::deviceRow).toList();
        return page(rows, page, pageSize);
    }

    private Map<String, String> deviceRow(Device d) {
        var row = new LinkedHashMap<>(d.details());
        row.put("id", d.id());
        row.put("deviceName", d.deviceName());
        row.put("comAddress", d.comAddress());
        row.put("deviceSpecType", d.deviceSpecType());
        return row;
    }

    @GetMapping({"/index/getIndexDeviceSummaryList", "/current/getIndexDeviceSummaryList"})
    List<Map<String, Object>> summary(@RequestAttribute(SCOPE) Scope scope) {
        return data.summary(scope);
    }

    @GetMapping("/index/getIOLastStatusData")
    LegacyReadModel.Io io() {
        return data.io().orElseThrow(() -> new ResponseStatusException(SERVICE_UNAVAILABLE));
    }

    @GetMapping({"/index/getDeviceLastData", "/current/getDeviceLastData"})
    Map<String, Object> latest(@RequestAttribute(SCOPE) Scope scope, @RequestParam String deviceId,
            @RequestParam(required = false) Integer loopNo) {
        checkTarget(scope, deviceId, loopNo);
        var values = data.latest(scope, deviceId, loopNo).orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
        return Map.of("currentData", values);
    }

    @GetMapping({"/index/getDeviceHistoryDataByIdList", "/current/getDeviceHistoryDataByIdList"})
    List<Map<String, String>> history(@RequestAttribute(SCOPE) Scope scope, @RequestParam String deviceId,
            @RequestParam String paramName, @RequestParam(required = false) Integer loopNo,
            @RequestParam @DateTimeFormat(pattern = DATE) LocalDateTime beginDate,
            @RequestParam @DateTimeFormat(pattern = DATE) LocalDateTime endDate) {
        checkTarget(scope, deviceId, loopNo);
        if (beginDate.isAfter(endDate) || paramName.isBlank()
                || scope == Scope.SMOKE && !paramName.equals("smokeline")) {
            throw new ResponseStatusException(BAD_REQUEST);
        }
        return data.history(scope, deviceId, loopNo, paramName, beginDate, endDate).stream()
                .filter(p -> deviceId.equals(p.deviceId()) && Objects.equals(loopNo, p.loopNo()))
                .filter(p -> paramName.equals(p.paramName()) && inRange(p.time(), beginDate, endDate))
                .map(p -> Map.of("dt", OUTPUT.format(p.time()), "paramValue", p.value())).toList();
    }

    @GetMapping({"/index/getDeviceAlarmList", "/current/getDeviceAlarmList"})
    List<Map<String, Object>> active(@RequestAttribute(SCOPE) Scope scope) {
        return data.alarms(scope).stream().filter(a -> !a.confirmed()).map(this::alarmRow).toList();
    }

    @GetMapping({"/index/getAlramHistoryList", "/current/getAlarmHistoryList"})
    Map<String, Object> alarms(@RequestAttribute(SCOPE) Scope scope, @RequestParam String id,
            @RequestParam(required = false) Integer loopNo,
            @RequestParam(required = false) @DateTimeFormat(pattern = DATE) LocalDateTime beginDate,
            @RequestParam(required = false) @DateTimeFormat(pattern = DATE) LocalDateTime endDate,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        checkTarget(scope, id, loopNo);
        if (beginDate != null && endDate != null && beginDate.isAfter(endDate)) {
            throw new ResponseStatusException(BAD_REQUEST);
        }
        var rows = data.alarms(scope).stream().filter(a -> id.equals(a.deviceId()))
                .filter(a -> loopNo == null || loopNo.equals(a.loopNo()))
                .filter(a -> inRange(a.time(), beginDate, endDate)).map(this::alarmRow).toList();
        return page(rows, page, pageSize);
    }

    private Map<String, Object> alarmRow(Alarm alarm) {
        var row = new LinkedHashMap<String, Object>();
        row.put("deviceId", alarm.deviceId());
        row.put("deviceName", alarm.deviceName());
        row.put("alarmTime", OUTPUT.format(alarm.time()));
        row.put("alarmType", alarm.alarmType());
        row.put("alarmContent", alarm.alarmContent());
        if (alarm.loopNo() != null) {
            row.put("loopNo", alarm.loopNo());
        }
        return row;
    }

    private static boolean inRange(LocalDateTime time, LocalDateTime begin, LocalDateTime end) {
        return (begin == null || !time.isBefore(begin)) && (end == null || !time.isAfter(end));
    }

    private static void checkTarget(Scope scope, String id, Integer loopNo) {
        if (id.isBlank() || loopNo != null && (scope != Scope.CURRENT || loopNo < 1 || loopNo > 6)) {
            throw new ResponseStatusException(BAD_REQUEST);
        }
    }

    private static Map<String, Object> page(List<?> rows, int page, int size) {
        if (page < 1 || size < 1) {
            throw new ResponseStatusException(BAD_REQUEST);
        }
        long offset = (long) (page - 1) * size;
        return Map.of("code", 0, "totalCount", rows.size(), "Data", rows.stream().skip(offset).limit(size).toList());
    }

    // 在设备协议、权限和真实应答链路验证前，任何写操作均明确失败。
    @PostMapping({"/index/resetAlarm", "/current/resetAlarm", "/index/writeDeviceData", "/current/writeDeviceData"})
    @ResponseStatus(SERVICE_UNAVAILABLE)
    Map<String, Object> controlUnavailable() {
        return Map.of("success", false, "type", 2);
    }
}
