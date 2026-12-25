package cn.firestation.query;

import cn.firestation.acquisition.*;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.ProductionSettings;
import cn.firestation.storage.*;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.springframework.http.HttpStatus.*;

/** 一个进程只有一套活动采集计划。读请求、控制回执和采样事务都在同一版本内结束。 */
@Component
public final class StationRuntime {
    private final NetworkStore network;
    private final StationMqtt service;
    private final PeripheralStore peripherals;
    PollCoordinator.Status status() { return live.polls.status(); }
    private final OperationStore operationStore;
    private final boolean bounded, polling;
    private final String runId = UUID.randomUUID().toString();
    private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock(true);
    private volatile Live live;
    private volatile long revision;

    private record Live(StationCatalog catalog, MqttTransport mqtt, PollCoordinator polls,
                        SimulationOperations operations, MonitorQueryService query) {
        void start() {
            polls.start();
            if (operations != null) operations.start();
        }

        void close() {
            if (operations != null) operations.close();
            try {
                polls.stop();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                mqtt.close();
            }
        }
    }

    public StationRuntime(StationCatalog catalog, SampleStore writer, NetworkStore network, StationMqtt service,
                          Optional<OperationStore> operations, PeripheralStore peripherals, ProductionSettings production,
                          @Value("${simulation.bounded-residual:true}") boolean bounded,
                          @Value("${simulation.polling-enabled:true}") boolean polling) {
        this.network = network;
        this.service = service;
        this.peripherals = peripherals;
        this.operationStore = operations.orElse(null);
        boolean simulation = catalog.config().simulation();
        if (!simulation && (operationStore != null || peripherals.enabled()))
            throw new IllegalStateException("正式站不得接入模拟操作或外设");
        this.bounded = !simulation || bounded;
        this.polling = simulation ? polling : production.polling();
        revision = network.revision();
        live = build(catalog, writer, revision, 0);
        if (revision > 0) live.query.updateCodes(network.inventory());
    }

    private Live build(StationCatalog catalog, SampleStore writer, long version, int guard) {
        var mqtt = new MqttTransport(catalog, service);
        var polls = new PollCoordinator(catalog, mqtt, writer, bounded, polling, runId, gate.readLock(), version, guard, peripherals);
        var ops = operationStore == null ? null : new SimulationOperations(catalog,
                new SimulationChannel(catalog, mqtt), operationStore, polling, gate.readLock());
        return new Live(catalog, mqtt, polls, ops, new MonitorQueryService(catalog, polls, writer, ops != null));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() { live.start(); }

    @PreDestroy
    public void stop() { live.close(); }

    ReentrantReadWriteLock.ReadLock readLock() { return gate.readLock(); }
    // 规则修改与采样建档互斥，防止删除检查和事件快照之间插入新引用。
    <T> T configureAlarm(java.util.function.Supplier<T> change) {
        gate.writeLock().lock();
        try { return change.get(); }
        finally { gate.writeLock().unlock(); }
    }

    MonitorQueryService query() { return live.query; }
    StationMqtt.View mqtt() { return service.view(); }
    StationMqtt.View configureMqtt(StationMqtt.Edit edit) {
        gate.writeLock().lock();
        try {
            if (polling) throw new ResponseStatusException(CONFLICT, "请先切回建档停采，再修改 MQTT 服务");
            return live.mqtt.configure(edit);
        } finally {
            gate.writeLock().unlock();
        }
    }
    Map<String,MqttTransport.Uplink> uplinks() { return live.mqtt.uplinks(); }
    SimulationOperations operations() { return live.operations; }
    long revision() { return revision; }
    boolean supports(String module) { return live.catalog.modules().contains(module); }
    // 停用仅撤销实时采集和控制权限，历史告警、控制流水仍按原设备查询。
    cn.firestation.station.StationConfig.Device archivedDevice(String id) {
        return live.catalog.allPlans().stream().map(p -> p.device()).filter(d -> d.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
    }

    private static boolean samePlan(StationCatalog old, StationCatalog next) {
        // 安装文件和数据库的行序可能不同，按线路及设备集合核对实际请求内容。
        if (!old.disabled().equals(next.disabled()) || old.config().buses().size() != next.config().buses().size())
            return false;
        return old.config().buses().stream().allMatch(b -> next.config().buses().stream().anyMatch(n ->
                n.id().equals(b.id()) && n.gateway().equals(b.gateway()) && n.port() == b.port()
                && Set.copyOf(n.devices()).equals(Set.copyOf(b.devices()))
                && old.timing(b.id()).equals(next.timing(b.id()))));
    }

    NetworkStore.Inventory change(String kind, String method, String id, Map<String,Object> body, String trace) {
        try {
            if (!gate.writeLock().tryLock(5, TimeUnit.SECONDS))
                throw new ResponseStatusException(CONFLICT, "有采集或控制请求尚未结束，请稍后重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE,"保存中断");
        }
        try {
            var old = live;
            // 未绑定线路的网关不在读计划里，采集时也禁止通过接口改动通信档案。
            if (!old.catalog.config().simulation() && polling && Set.of("gateways","buses","devices").contains(kind))
                throw new ResponseStatusException(CONFLICT, "正式站采集中，请先切回建档模式再修改通信计划");
            var next = new java.util.concurrent.atomic.AtomicReference<Live>();
            var result = network.change(kind, method, id, body, trace, plan -> {
                if (samePlan(old.catalog, plan.catalog())) return;
                if (!old.catalog.config().simulation() && polling)
                    throw new ResponseStatusException(CONFLICT, "正式站采集中，请先切回建档模式再修改通信计划");
                if (!bounded || !old.polls.status().pausedBuses().isEmpty())
                    throw new ResponseStatusException(CONFLICT, "存储暂停或线路残留上界未确认，无法安全切换计划");
                int guard = old.catalog.config().buses().stream().mapToInt(b -> old.catalog.timing(b.id()).guardMs()).max().orElse(0);
                next.set(build(plan.catalog(), plan.writer(), plan.inventory().revision(), guard));
            });
            // 先提交，再关闭旧会话，最后订阅新主题。纯资料变更不打断 MQTT。
            if (next.get() != null) {
                old.close();
                live = next.get();
                service.plan(live.catalog.config().buses());
                live.start();
            }
            live.query.updateCodes(result);
            revision = result.revision();
            return result;
        } finally {
            gate.writeLock().unlock();
        }
    }
}
