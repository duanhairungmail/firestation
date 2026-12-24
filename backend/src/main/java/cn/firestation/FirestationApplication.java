package cn.firestation;

import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.station.ProductionSettings;
import cn.firestation.storage.NetworkStore;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import java.util.Locale;

/** 单进程启动入口。Spring 完成全部配置、台账和数据库校验后才允许采集器启动。 */
@SpringBootApplication
@EnableConfigurationProperties({StationConfig.class, ProductionSettings.class})
public class FirestationApplication {
    /** 多个 Spring profile 会被合并，合并结果可能恰好合法却选错站点，因此先验明安装模式。 */
    @Bean
    StationCatalog stationCatalog(StationConfig config, ProductionSettings production, Environment environment) {
        String[] profiles = environment.getActiveProfiles();
        String expected = config.simulation() ? String.valueOf(config.id()).toLowerCase(Locale.ROOT) : "production";
        if (profiles.length != 1 || !profiles[0].equals(expected)) {
            throw new IllegalArgumentException("spring.profiles.active 必须唯一选择与运行类型一致的模拟站或 production");
        }
        if (!config.simulation()) production.checkInstallation(config, environment);
        var catalog = NetworkStore.boot(config);
        if (!config.simulation()) production.checkPlan(catalog);
        return catalog;
    }

    public static void main(String[] args) {
        var context = SpringApplication.run(FirestationApplication.class, args);
        // 仅本机托管入口提供专用管道。停站或管理进程退出时关闭应用，不增加 HTTP 停机接口。
        if (Boolean.getBoolean("firestation.managed")) {
            Thread.ofPlatform().daemon().name("station-supervisor").start(() -> {
                try {
                    System.in.transferTo(java.io.OutputStream.nullOutputStream());
                } catch (java.io.IOException ignored) {
                    // 管道异常断开同样表示失去托管。
                }
                context.close();
            });
        }
    }
}
