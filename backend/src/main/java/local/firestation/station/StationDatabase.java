package local.firestation.station;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class StationDatabase {
    @Bean
    @ConditionalOnProperty("station.jdbc.url")
    HikariDataSource dataSource(Installation installation, @Value("${station.jdbc.url}") String url,
            @Value("${station.jdbc.username}") String username, @Value("${station.jdbc.password}") String password) {
        if (!url.startsWith(installation.jdbcPrefix())) {
            throw new IllegalArgumentException("数据库连接与构建平台不匹配");
        }
        var pool = new HikariDataSource();
        pool.setDriverClassName(installation.driver());
        pool.setJdbcUrl(url);
        pool.setUsername(username);
        pool.setPassword(password);
        pool.setInitializationFailTimeout(-1);
        pool.setConnectionTimeout(3000);
        pool.setReadOnly(true);
        return pool;
    }
}
