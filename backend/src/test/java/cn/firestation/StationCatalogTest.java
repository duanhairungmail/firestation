package cn.firestation;

import cn.firestation.acquisition.FrameValidator;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.station.StationConfig.Bus;
import cn.firestation.station.StationConfig.Device;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 直接加载随包分发的 YAML，避免测试与实际配置各自维护一套站点定义。 */
class StationCatalogTest {
    private static StationConfig station(String mode) throws IOException {
        var loader = new YamlPropertySourceLoader();
        var sources = new ArrayList<>(loader.load("station", new ClassPathResource("application-w-" + mode + ".yml")));
        sources.addAll(loader.load("common", new ClassPathResource("application.yml")));
        return new Binder(ConfigurationPropertySources.from(sources)).bind("station", StationConfig.class).get();
    }

    @ParameterizedTest
    @ValueSource(strings = {"s", "c", "sc"})
    void moduleIsolationAndExactDownlinks(String mode) throws IOException {
        var catalog = new StationCatalog(station(mode));
        var frames = new ArrayList<String>();
        if (mode.contains("s")) frames.addAll(List.of("010400010001600a", "0104000e0004900a"));
        if (mode.contains("c")) frames.addAll(List.of("02030048004105df", "020300000006c5fb"));
        assertEquals(frames, catalog.plans().stream().map(p -> HexFormat.of().formatHex(FrameValidator.request(p))).toList());
        assertEquals(mode.contains("s"), catalog.modules().contains("smoke"));
        assertEquals(mode.contains("c"), catalog.modules().contains("current"));
        assertTrue(catalog.plans().stream().allMatch(p -> p.busId().equals("L1")));
    }

    private static void reject(String reason, Bus... buses) {
        var config = new StationConfig("W-SC", "SC", true, "mysql", "firestation_sim_sc",
                13306, 11883, 5000, 1200, 500, 15000, List.of(buses));
        var failure = assertThrows(IllegalArgumentException.class, () -> new StationCatalog(config));
        assertTrue(failure.getMessage().contains(reason), failure::getMessage);
    }

    @Test void rejectConflictingObjects() throws IOException {
        Bus line = station("sc").buses().getFirst();
        Device smoke = line.devices().getFirst();
        Device current = line.devices().getLast();
        reject("slave=1", new Bus("L1", "sim-a", 1, line.up(), line.down(), List.of(smoke,
                new Device("C-A", "current", 1, current.profile(), current.loops()))));
        reject("profile", new Bus("L1", "sim-a", 1, line.up(), line.down(), List.of(
                new Device("S-A", "smoke", 1, null, List.of()), current)));
        reject("主题", line, new Bus("L2", "sim-a", 2, line.up(), line.down(), List.of(smoke)));
        reject("主题", new Bus("L1", "sim-a", 1, "firetopic/+/up", line.down(), line.devices()));
        reject("物理口", line, new Bus("L2", "sim-a", 1, line.up(), line.down(), line.devices()));
    }

    @Test void sameAddressOnDifferentLinesAllowed() throws IOException {
        Bus first = station("sc").buses().getFirst();
        var second = new Bus("L2", "sim-b", 1, "firetopic/sim-b/up", "firetopic/sim-b/down",
                List.of(new Device("S-B", "smoke", 1, "SMOKE-V15-R1", List.of())));
        var config = new StationConfig("W-SC", "SC", true, "mysql", "firestation_sim_sc",
                13306, 11883, 5000, 1200, 500, 15000, List.of(first, second));
        assertEquals(6, new StationCatalog(config).plans().size());
    }

    @Test void rejectWrongDatabaseAndTiming() throws IOException {
        var lines = station("sc").buses();
        for (var config : List.of(
                new StationConfig("W-SC", "SC", false, "mysql", "firestation_sim_sc", 13306, 11883, 5, 2, 1, 10, lines),
                new StationConfig("W-SC", "SC", true, "mysql", "firestation_sim_c", 13306, 11883, 5, 2, 1, 10, lines),
                new StationConfig("W-SC", "SC", true, "other", "firestation_sim_sc", 13306, 11883, 5, 2, 1, 10, lines),
                new StationConfig("W-SC", "SC", true, "mysql", "firestation_sim_sc", 13306, 11883, 5, 0, 1, 10, lines))) {
            assertThrows(IllegalArgumentException.class, () -> new StationCatalog(config));
        }
    }

    /** 只校验麒麟模拟配置能独立装配，不能代替在真实 openGauss 上运行事务测试。 */
    @ParameterizedTest
    @ValueSource(strings = {"s", "c", "sc"})
    void gaussProfilesUseSamePlans(String mode) throws IOException {
        var loader = new YamlPropertySourceLoader();
        var sources = new ArrayList<>(loader.load("site", new ClassPathResource("application-k-" + mode + ".yml")));
        sources.addAll(loader.load("common", new ClassPathResource("application.yml")));
        var config = new Binder(ConfigurationPropertySources.from(sources)).bind("station", StationConfig.class).get();
        assertEquals("opengauss", config.database());
        assertEquals("K-" + mode.toUpperCase(Locale.ROOT),config.id());
        assertEquals(new StationCatalog(station(mode)).plans(),new StationCatalog(config).plans());
    }

    @Test void validZeroIsDifferentFromInvalidFrame() throws IOException {
        var first = new StationCatalog(station("s")).plans().getFirst();
        byte[] response = HexFormat.of().parseHex("0104020000b930");
        assertTrue(FrameValidator.matches(first, response));
        assertFalse(FrameValidator.matches(first, Arrays.copyOf(response, 6)));
        response[6] ^= 1;
        assertFalse(FrameValidator.matches(first, response));
    }
}
