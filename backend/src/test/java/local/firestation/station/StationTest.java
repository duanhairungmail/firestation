package local.firestation.station;

import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StationTest {
    private Installation install(String platform, String selected, String modules) {
        var build = new Properties();
        build.setProperty("platform", platform);
        var site = new Properties();
        site.setProperty("platform", selected);
        site.setProperty("modules", modules);
        return new Installation(build, site);
    }

    private StationService boot(Installation site, StationMapper mapper) {
        var beans = new StaticListableBeanFactory();
        if (mapper != null) {
            beans.addBean("mapper", mapper);
        }
        var service = new StationService(site, beans.getBeanProvider(StationMapper.class));
        service.run(null);
        return service;
    }

    @ParameterizedTest
    @CsvSource({"windows,smoke", "windows,current", "windows,'smoke,current'",
                "kylin,smoke", "kylin,current", "kylin,'smoke,current'"})
    void onlyInstalledModulesAreAccessible(String platform, String modules) throws Exception {
        var site = install(platform, platform, modules);
        StationMapper mapper = () -> List.of(modules.split(","));
        var service = boot(site, mapper);
        assertEquals(StationService.State.UNCONFIGURED, service.snapshot().state());
        assertEquals(Set.copyOf(mapper.modules()), service.snapshot().modules());
        assertEquals(service.snapshot(), boot(site, mapper).snapshot());
        var mvc = MockMvcBuilders.standaloneSetup(new StationController(service))
                .setControllerAdvice(new ApiErrors()).build();
        for (var code : List.of("smoke", "current", "unknown")) {
            mvc.perform(get("/api/v1/modules/" + code))
                    .andExpect(status().is(mapper.modules().contains(code) ? 200 : 404));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "smoke,", "smoke,smoke", "cable", "smoke,current,other"})
    void invalidModulesBlockAccess(String modules) {
        var service = boot(install("windows", "windows", modules), null);
        assertEquals(StationService.State.CONFIG_INVALID, service.snapshot().state());
        assertTrue(service.snapshot().modules().isEmpty());
    }

    @Test
    void noImplicitDefaults() {
        assertNotNull(install("windows", "kylin", "smoke").error());
        var site = install("windows", "windows", "smoke");
        assertEquals(StationService.State.DATABASE_UNAVAILABLE, boot(site, null).snapshot().state());
        assertTrue(boot(site, () -> List.of("current")).snapshot().modules().isEmpty());
        assertTrue(boot(site, List::of).snapshot().modules().isEmpty());
    }
}
