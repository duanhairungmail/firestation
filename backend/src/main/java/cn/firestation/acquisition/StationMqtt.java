package cn.firestation.acquisition;

import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.net.*;
import java.nio.file.Path;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

/** 正式站显式启用内置服务。未启用的老站和模拟站沿用安装时的独立 Broker。 */
@Component
public final class StationMqtt {
    public record View(String stationId, String revision, boolean enabled, String address, int port,
                       String username, boolean passwordSet, boolean listening, String issue,
                       List<String> addresses, Map<String, String> subscribers) {}
    public record Edit(String stationId, String revision, Boolean enabled, String address, String username, String password) {
        @Override public String toString() { return "Edit[已隐藏]"; }
    }

    private final StationConfig config;
    private final Path file;
    private MqttSettings settings = MqttSettings.initial();
    private List<StationConfig.Bus> buses;
    private ZlanBroker broker;
    private boolean unreadable;
    private boolean stopped;

    public StationMqtt(StationCatalog catalog) {
        config = catalog.config();
        file = Path.of("mqtt-" + config.id() + ".vault").toAbsolutePath();
        buses = config.buses();
        if (!config.simulation()) {
            try {
                settings = MqttSettings.read(file, config.id());
            } catch (Exception | LinkageError failure) {
                // 密文损坏时保持 HTTP 管理入口，禁止误连原有 Broker 或覆盖原文件。
                unreadable = true;
            }
        }
    }

    private static List<String> addresses() {
        var result = new TreeSet<String>();
        result.add("127.0.0.1");
        try {
            for (var card : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!card.isUp()) continue;
                card.inetAddresses().filter(ip -> ip instanceof Inet4Address && ip.isSiteLocalAddress())
                        .forEach(ip -> result.add(ip.getHostAddress()));
            }
        } catch (SocketException ignored) { /* 本机测试仍可用 */ }
        return List.copyOf(result);
    }

    public synchronized View view() {
        boolean listening = broker != null && broker.listening();
        String issue = unreadable ? "无法读取 MQTT 配置，请检查当前系统用户、密钥和备份"
                : settings.enabled() && !listening ? "监听失败，请检查网卡地址和端口占用" : "";
        return new View(config.id(), settings.revision(), settings.enabled(), settings.address(),
                config.brokerPort(), settings.username(), !settings.password().isEmpty(), listening,
                issue, addresses(), listening ? broker.online() : Map.of());
    }

    public synchronized void plan(List<StationConfig.Bus> next) {
        if (next.equals(buses)) return;
        buses = next;
        if (broker != null) broker.configure(settings, buses);
    }

    // 开机时网卡可能还未就绪。只重试已选的地址，不改为监听全部网卡。
    public synchronized void start() {
        if (!settings.enabled() || stopped || unreadable || broker != null && broker.listening()) return;
        if (broker != null) broker.close();
        broker = null;
        try {
            if (addresses().contains(settings.address())) {
                broker = new ZlanBroker(config.id(), settings.address(), config.brokerPort());
                broker.configure(settings, buses);
            }
        } catch (RuntimeException failure) {
            if (broker != null) broker.close();
            broker = null;
        }
    }

    synchronized MqttSettings connection() {
        if (stopped || unreadable || settings.enabled() && (broker == null || !broker.listening())) return null;
        return settings;
    }

    public synchronized View save(Edit input) {
        if (config.simulation() || stopped || unreadable)
            throw new ResponseStatusException(CONFLICT, "当前站端无法修改 MQTT 服务");
        if (!config.id().equals(input.stationId()) || input.enabled() == null)
            throw new ResponseStatusException(BAD_REQUEST, "请核对站号和启用状态");
        if (!settings.revision().equals(input.revision()))
            throw new ResponseStatusException(CONFLICT, "MQTT 设置已更新，请重新读取后再修改");
        String user = input.username();
        String secret = input.password() == null ? settings.password() : input.password();
        if (input.enabled()) {
            if (input.address() == null || !addresses().contains(input.address()))
                throw new ResponseStatusException(BAD_REQUEST, "请选择本站可用的网卡地址");
            if (user == null || user.isBlank() || !user.equals(user.strip()) || user.length() > 64
                    || user.chars().anyMatch(Character::isISOControl))
                throw new ResponseStatusException(BAD_REQUEST, "请输入 1～64 位用户名，首尾不能有空白");
            if (secret.isEmpty() || secret.codePointCount(0, secret.length()) > 128)
                throw new ResponseStatusException(BAD_REQUEST, "MQTT 密码长度为 1～128 个字符");
        }
        var next = new MqttSettings(UUID.randomUUID().toString(), input.enabled(),
                input.enabled() ? input.address() : "", input.enabled() ? user : "", input.enabled() ? secret : "");
        ZlanBroker target = null;
        if (next.enabled()) {
            try {
                target = broker != null && broker.listening() && next.address().equals(settings.address()) ?
                        broker : new ZlanBroker(config.id(), next.address(), config.brokerPort());
            } catch (RuntimeException failure) {
                throw new ResponseStatusException(CONFLICT, "监听失败，请检查网卡和 MQTT 端口是否被占用，原配置未变");
            }
        }
        try {
            next.save(file, config.id());
        } catch (Exception | LinkageError failure) {
            if (target != null && target != broker) target.close();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "无法保存加密配置，请核对目录权限和本站密钥");
        }
        if (broker != null && broker != target) broker.close();
        settings = next;
        broker = target;
        if (broker != null) broker.configure(next, buses);
        return view();
    }

    @PreDestroy
    public synchronized void close() {
        stopped = true;
        if (broker != null) broker.close();
        broker = null;
    }
}
