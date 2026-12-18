package local.firestation.station;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.stereotype.Component;

@Component
record Installation(String platform, String jdbcPrefix, String driver, Set<String> modules, String error) {
    static final Set<String> SUPPORTED = Set.of("smoke", "current");

    @Autowired
    Installation(@Value("${station.manifest:station.properties}") Path file) throws IOException {
        this(PropertiesLoaderUtils.loadProperties(new ClassPathResource("platform.properties")), read(file));
    }

    Installation(Properties build, Properties site) {
        this(build.getProperty("platform"), build.getProperty("jdbcPrefix"), build.getProperty("driver"),
                parse(site.getProperty("modules", "")), validate(build, site));
    }

    private static Properties read(Path file) throws IOException {
        var site = new Properties();
        if (Files.notExists(file)) {
            return site;
        }
        try (var input = Files.newBufferedReader(file)) {
            site.load(input);
        }
        return site;
    }

    private static Set<String> parse(String value) {
        return Set.copyOf(Arrays.stream(value.split(",", -1)).map(String::trim).toList());
    }

    private static String validate(Properties build, Properties site) {
        if (site.isEmpty()) {
            return "缺少本站安装清单";
        }
        if (!build.getProperty("platform").equals(site.getProperty("platform"))) {
            return "安装清单与构建平台不一致";
        }
        var raw = site.getProperty("modules", "");
        var modules = parse(raw);
        if (!SUPPORTED.containsAll(modules) || modules.size() != raw.split(",", -1).length) {
            return "模块选择为空、重复或包含未知模块";
        }
        return null;
    }
}
