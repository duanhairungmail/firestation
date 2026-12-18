package local.firestation;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

// 未配置数据库时仍需展示启动诊断，数据源由本站配置显式创建。
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class FireStationApplication {
    public static void main(String[] args) {
        SpringApplication.run(FireStationApplication.class, args);
    }
}
