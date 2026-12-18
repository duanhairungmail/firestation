package local.firestation.integration.legacy;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import local.firestation.integration.legacy.LegacyAccess.Scope;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;

/** 兼容接口的只读投影。由业务层按模块、装置、回路限定数据来源。 */
interface LegacyReadModel {
    record Device(String id, String deviceName, String comAddress, String deviceSpecType,
                  Map<String, String> details) {}
    record Point(String deviceId, Integer loopNo, String paramName, LocalDateTime time, String value) {}
    record Alarm(String deviceId, String deviceName, LocalDateTime time, String alarmType,
                 String alarmContent, Integer loopNo, boolean confirmed) {}
    record Io(int ioStatus, int ioStatus_0, int ioStatus_1, int ioStatus_2, int ioStatus_3) {}

    List<Device> devices(Scope scope);
    List<Map<String, Object>> summary(Scope scope);
    Optional<Map<String, Object>> latest(Scope scope, String deviceId, Integer loopNo);
    List<Point> history(Scope scope, String deviceId, Integer loopNo, String paramName,
                        LocalDateTime begin, LocalDateTime end);
    List<Alarm> alarms(Scope scope);
    Optional<Io> io();
}

@Configuration(proxyBeanMethods = false)
class StationReadConfiguration {
    // 当前工程只有空站状态。接入设备前不构造虚拟设备、零值读数或正常触点。
    @Bean
    @ConditionalOnMissingBean(LegacyReadModel.class)
    LegacyReadModel emptyStation() {
        return new LegacyReadModel() {
            public List<Device> devices(Scope scope) { return List.of(); }
            public List<Map<String, Object>> summary(Scope scope) { return List.of(); }
            public Optional<Map<String, Object>> latest(Scope scope, String deviceId, Integer loopNo) {
                return Optional.empty();
            }
            public List<Point> history(Scope scope, String deviceId, Integer loopNo, String paramName,
                                       LocalDateTime begin, LocalDateTime end) { return List.of(); }
            public List<Alarm> alarms(Scope scope) { return List.of(); }
            public Optional<Io> io() { return Optional.empty(); }
        };
    }
}
