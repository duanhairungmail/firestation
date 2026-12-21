package cn.firestation;

import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.storage.NetworkStore;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import java.util.Locale;

/** 单进程启动入口。Spring 完成全部配置、台账和数据库校验后才允许采集器启动。 */
@SpringBootApplication
@EnableConfigurationProperties(StationConfig.class)
public class FirestationApplication {
    /** 多个 Spring profile 会被合并，合并结果可能恰好合法却选错站点，因此先验明安装模式。 */
    @Bean
    StationCatalog stationCatalog(StationConfig config, Environment environment) {
        String[] profiles = environment.getActiveProfiles();
        if (profiles.length != 1 || !profiles[0].equals(String.valueOf(config.id()).toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("spring.profiles.active 必须唯一选择 W 或 K 系列测试站，并与 station.id 一致");
        }
        return NetworkStore.boot(config);
    }

    public static void main(String[] args) {
        SpringApplication.run(FirestationApplication.class, args);
    }
}
