package local.firestation.integration.legacy;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import local.firestation.integration.legacy.LegacyAccess.Scope;
import local.firestation.integration.legacy.LegacyReadModel.*;
import local.firestation.station.StationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class LegacyApiTest {
    private final StationService station = mock(StationService.class);
    private final LegacyReadModel data = mock(LegacyReadModel.class);
    private final LegacySessions sessions = new LegacySessions("reader", "test-only", Duration.ofHours(1));
    private final LocalDateTime time = LocalDateTime.of(2026, 12, 17, 10, 0);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        when(station.enabledModules()).thenReturn(Set.of("smoke", "current"));
        mvc = MockMvcBuilders.standaloneSetup(new LegacyController(sessions, data))
                .addInterceptors(new LegacyAccess(station, sessions)).build();
    }

    private String login() throws Exception {
        var response = mvc.perform(post("/sys/login").param("userName", "reader").param("password", "test-only"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        return new JsonMapper().readTree(response.getContentAsByteArray()).get("token").asString();
    }

    @Test
    void authenticationRequiredBeforeReading() throws Exception {
        mvc.perform(post("/sys/login").param("userName", "reader").param("password", "wrong"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/device/deviceinfo/list")).andExpect(status().isUnauthorized());
        mvc.perform(get("/current/device/list").header("token", "invalid")).andExpect(status().isUnauthorized());
        when(station.enabledModules()).thenReturn(Set.of());
        mvc.perform(post("/sys/login").param("userName", "reader").param("password", "test-only"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(data);
    }

    @ParameterizedTest
    @ValueSource(strings = {"smoke", "current"})
    void singleModuleAllowsLoginButBlocksOtherBusiness(String module) throws Exception {
        when(station.enabledModules()).thenReturn(Set.of(module));
        var token = login();
        boolean smoke = module.equals("smoke");
        mvc.perform(get("/device/deviceinfo/list").header("token", token).param("deviceType", module))
                .andExpect(status().is(smoke ? 200 : 404));
        mvc.perform(get("/current/device/list").header("token", token))
                .andExpect(status().is(smoke ? 404 : 200));
        mvc.perform(post(smoke ? "/current/resetAlarm" : "/index/resetAlarm").header("token", token))
                .andExpect(status().isNotFound());
        mvc.perform(get("/index/getIOLastStatusData").header("token", token))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void sharedLoginAndLegacyPageContract() throws Exception {
        var token = login();
        when(data.devices(Scope.SMOKE)).thenReturn(List.of(
                new Device("a", "A", "1", "smoke_a", Map.of()),
                new Device("b", "B", "2", "smoke_b", Map.of())));
        mvc.perform(get("/device/deviceinfo/list").header("token", token).param("page", "2").param("pageSize", "1"))
                .andExpect(jsonPath("$.totalCount").value(2)).andExpect(jsonPath("$.Data[0].id").value("b"));
        mvc.perform(get("/current/device/list").header("token", token)).andExpect(jsonPath("$.totalCount").value(0));
        mvc.perform(get("/index/getIndexDeviceSummaryList").header("token", token)).andExpect(status().isOk());
        mvc.perform(get("/current/getIndexDeviceSummaryList").header("token", token)).andExpect(status().isOk());
        mvc.perform(get("/index/getAlramHistoryList").header("token", token).param("id", "b"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.Data").isArray());
        mvc.perform(get("/device/deviceinfo/list").header("token", token).param("page", "0"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void smokeReadingsAndSharedContactsKeepOriginalFields() throws Exception {
        var token = login();
        when(data.latest(Scope.SMOKE, "a", null)).thenReturn(Optional.of(Map.of("smokeline", "0.23")));
        when(data.history(Scope.SMOKE, "a", null, "smokeline", time, time)).thenReturn(
                List.of(new Point("a", null, "smokeline", time, "0.23")));
        when(data.io()).thenReturn(Optional.of(new Io(1, 0, 1, 0, 1)));
        mvc.perform(get("/index/getIOLastStatusData").header("token", token))
                .andExpect(jsonPath("$.ioStatus_3").value(1));
        mvc.perform(get("/index/getDeviceLastData").header("token", token).param("deviceId", "a"))
                .andExpect(jsonPath("$.currentData.smokeline").value("0.23"));
        mvc.perform(get("/index/getDeviceHistoryDataByIdList").header("token", token)
                        .param("deviceId", "a").param("paramName", "smokeline")
                        .param("beginDate", "2026-12-17 10:00:00").param("endDate", "2026-12-17 10:00:00"))
                .andExpect(jsonPath("$[0].paramValue").value("0.23"));
        mvc.perform(get("/index/getDeviceAlarmList").header("token", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isArray());
    }

    @Test
    void loopDataAndAlarmOwnership() throws Exception {
        var token = login();
        when(data.latest(Scope.CURRENT, "d", 6)).thenReturn(Optional.of(Map.of("ampere", "6.1")));
        mvc.perform(get("/current/getDeviceLastData").header("token", token).param("deviceId", "d").param("loopNo", "6"))
                .andExpect(jsonPath("$.currentData.ampere").value("6.1"));
        when(data.history(Scope.CURRENT, "d", 6, "ampere", time, time)).thenReturn(List.of(
                new Point("d", 5, "ampere", time, "5.1"), new Point("d", 6, "ampere", time, "6.1")));
        mvc.perform(get("/current/getDeviceHistoryDataByIdList").header("token", token)
                        .param("deviceId", "d").param("paramName", "ampere").param("loopNo", "6")
                        .param("beginDate", "2026-12-17 10:00:00").param("endDate", "2026-12-17 10:00:00"))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].paramValue").value("6.1"));
        when(data.alarms(Scope.CURRENT)).thenReturn(List.of(
                new Alarm("d", "A", time, "fault", "L5", 5, true),
                new Alarm("d", "A", time, "fault", "L6", 6, false)));
        mvc.perform(get("/current/getDeviceAlarmList").header("token", token))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].loopNo").value(6));
        mvc.perform(get("/current/getAlarmHistoryList").header("token", token).param("id", "d").param("loopNo", "5"))
                .andExpect(jsonPath("$.totalCount").value(1)).andExpect(jsonPath("$.Data[0].loopNo").value(5));
        mvc.perform(get("/current/getDeviceLastData").header("token", token).param("deviceId", "d").param("loopNo", "7"))
                .andExpect(status().isBadRequest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/index/resetAlarm", "/index/writeDeviceData", "/current/resetAlarm", "/current/writeDeviceData"})
    void neverReportUnsentCommandsAsSuccess(String path) throws Exception {
        mvc.perform(post(path)).andExpect(status().isUnauthorized());
        mvc.perform(post(path).header("token", login())).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false)).andExpect(jsonPath("$.type").value(2));
    }
}
