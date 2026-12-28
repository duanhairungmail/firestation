package cn.firestation.storage;

import cn.firestation.acquisition.DecodedFrame;
import cn.firestation.station.StationCatalog;
import cn.firestation.station.StationConfig;
import cn.firestation.station.StationConfig.Device;
import cn.firestation.storage.mysql.MySqlDatabase;
import cn.firestation.storage.opengauss.OpenGaussDatabase;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 每次操作独占一个 SqlSession。写事务只覆盖一笔响应，读取一页或多个设备时则共用一个
 * 可重复读快照。构造和断库恢复只做只读检查，绝不自动建表、升级、清理或切换数据库。
 */
@Component
public final class SampleStore implements SampleWriter {
    private static final Logger log = LoggerFactory.getLogger(SampleStore.class);
    private final StationConfig station;
    private final SqlSessionFactory factory;
    private final PointTable points;
    private final Set<String> disabled;
    private volatile boolean hasNetwork, hasLoops, hasAlarmConfig;
    public boolean hasNetwork() { return hasNetwork; }
    public boolean hasAlarmConfig() { return hasAlarmConfig; }
    private final Set<SampleMapper.Binding> devices = new HashSet<>();
    private final Set<SampleMapper.Loop> loops = new HashSet<>();

    @org.springframework.beans.factory.annotation.Autowired
    public SampleStore(StationCatalog catalog) {
        this(catalog, true);
    }

    SampleStore(StationCatalog catalog, boolean verifyNow) {
        station = catalog.config();
        disabled = catalog.disabled();
        points = new PointTable(catalog);
        for (var bus : station.buses()) {
            for (var d : bus.devices()) {
                devices.add(new SampleMapper.Binding(d.id(), bus.id(), d.slave(), d.module(), d.profile(),
                        bus.gateway(), bus.port(), bus.up(), bus.down(),
                        catalog.timing(bus.id()).timeoutMs(), catalog.timing(bus.id()).guardMs()));
                d.loops().forEach(n -> loops.add(new SampleMapper.Loop(d.id(), n)));
            }
        }
        var configuration = new Configuration(new Environment(station.database(), new JdbcTransactionFactory(), source(station)));
        configuration.addMapper(SampleMapper.class);
        factory = new SqlSessionFactoryBuilder().build(configuration);
        if (verifyNow) verify();
    }

    static javax.sql.DataSource source(StationConfig station) {
        String user = required("FIRE_DB_USER"), password = required("FIRE_DB_PASSWORD");
        return switch (station.database()) {
            case "mysql" -> MySqlDatabase.connect(station, user, password);
            case "opengauss" -> OpenGaussDatabase.connect(station, user, password);
            default -> throw new IllegalArgumentException("数据库类型未支持");
        };
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("缺少环境变量 " + key);
        return value;
    }

    @Override public void verify() {
        String item = "驱动和数据库类型";
        try (var session = snapshot()) {
            String product = session.getConnection().getMetaData().getDatabaseProductName();
            if (!station.database().equalsIgnoreCase(product)) throw new IllegalStateException();
            item = "通信档案表、运行环境及库权限";
            detectProfiles(session);
            var mapper = session.getMapper(SampleMapper.class);
            item = "station 站号、模式、时区、模拟标记和 schema_version=2";
            if (!expectedSite().equals(mapper.site())) {
                throw new IllegalStateException();
            }
            item = "gateway/bus/device 主题、线路、计时、从站或版本";
            if (!devices.equals(Set.copyOf(mapper.bindings()))) throw new IllegalStateException();
            item = "device_loop 回路归属";
            if (!loops.equals(Set.copyOf(mapper.loops()))) throw new IllegalStateException();
            item = "point_definition 地址、回路和版本";
            points.verify(mapper.points());
            item = "采集表字段与读取权限";
            mapper.byRequest("schema-check");
            mapper.verifyColumns();
        } catch (Exception error) {
            // 不把连接串或包含认证信息的底层异常直接带到启动日志。
            throw new IllegalStateException(station.id() + " " + station.database() + " " + station.schema()
                    + " 端口 " + station.dbPort() + " 请核对 " + item + " (" + error.getClass().getSimpleName() + ")");
        }
    }

    // 升级前的模拟库仍能读取原回路位置，不为每次快照重复查询元数据。
    private void detectProfiles(SqlSession session) throws SQLException {
        hasNetwork = NetworkStore.table(session.getConnection(),"network_change");
        var c = session.getConnection();
        hasAlarmConfig = station.simulation() && NetworkStore.table(c,"alarm_reference") && NetworkStore.table(c,"alarm_rule")
                && NetworkStore.table(c,"alarm_template") && NetworkStore.table(c,"alarm_snapshot");
        hasLoops = hasNetwork && NetworkStore.table(c,"loop_profile");
        if (!station.simulation() && (!hasLoops || NetworkStore.table(c,"sim_alarm")
                || NetworkStore.table(c,"sim_control") || NetworkStore.table(c,"peripheral_state")))
            throw new SQLException("生产库缺少通信档案或包含模拟专用表");
    }

    private SampleMapper.Site expectedSite() {
        return new SampleMapper.Site(station.id(), station.mode(), "Asia/Shanghai", 2, station.simulation() ? 1 : 0);
    }

    // 复用配置事务，校验尚未提交的物理绑定和协议字典。
    void verifyPlan(SqlSession session) throws SQLException {
        detectProfiles(session);
        var mapper = session.getMapper(SampleMapper.class);
        if (!expectedSite().equals(mapper.site()))
            throw new IllegalStateException("站点归属或安装模式不一致");
        if (!devices.equals(Set.copyOf(mapper.bindings())) || !loops.equals(Set.copyOf(mapper.loops())))
            throw new IllegalStateException("设备归属不一致");
        points.verify(mapper.points());
    }

    SqlSession snapshot() {
        return factory.openSession(TransactionIsolationLevel.REPEATABLE_READ);
    }

    /** 站点档案和模拟告警使用独立连接，沿用本站已校验的最小权限账号。 */
    public java.sql.Connection operationsConnection() throws SQLException {
        return factory.getConfiguration().getEnvironment().getDataSource().getConnection();
    }

    @Override public long maxSequence(String deviceId, String block) {
        points.require(deviceId, block);
        try (var session = snapshot()) {
            return session.getMapper(SampleMapper.class).maximum(deviceId, block);
        }
    }

    @Override public Receipt commit(Sample sample) {
        return commit(sample, points.decode(sample, null));
    }

    @Override public Receipt commit(DecodedFrame response) {
        return commit(response.sample(), points.decode(response.sample(), response));
    }

    private Receipt commit(Sample sample, List<Value> values) {
        try {
            return write(sample, values);
        } catch (RuntimeException failure) {
            // 包括唯一键冲突、并发首次建指针、COMMIT 回包丢失。原连接已关闭，
            // 必须另开连接核对 request_id，不能在失败事务的旧快照里猜测是否成功。
            Receipt existing = reconcile(sample);
            if (existing != null) return existing;
            if (retryable(failure)) {
                // 仅对数据库明确回滚的竞争重试一次。连接状态未知时交给线路暂停、恢复核对。
                try {
                    return write(sample, values);
                } catch (RuntimeException second) {
                    existing = reconcile(sample);
                    if (existing != null) return existing;
                    throw second;
                }
            }
            throw failure;
        }
    }

    private static boolean retryable(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return sql.getErrorCode() == 1062 || "23505".equals(sql.getSQLState())
                        || "40001".equals(sql.getSQLState()) || "40P01".equals(sql.getSQLState());
            }
        }
        return false;
    }

    private Receipt write(Sample sample, List<Value> values) {
        // READ_COMMITTED 使首次指针插入竞争失败后，下一次事务可以看到胜者。
        try (var session = factory.openSession(TransactionIsolationLevel.READ_COMMITTED)) {
            var mapper = session.getMapper(SampleMapper.class);
            try {
                expect(mapper.append(sample), 1);
                // 每次最多 24 条，C72 分两次批量写入，任一部分失败必须撤销整笔。
                for (int start = 0; start < values.size(); start += 24) {
                    var part = values.subList(start, Math.min(start+24, values.size()));
                    expect(mapper.appendValues(sample, part), part.size());
                }
                // 已有指针只允许前进。首次插入由主键仲裁，冲突必须先整笔回滚再核读。
                boolean latest = mapper.advance(sample) == 1;
                if (!latest) {
                    if (mapper.pointer(sample) == null) {
                        expect(mapper.firstPointer(sample), 1);
                        latest = true;
                    } else {
                        // 首次 UPDATE 和核读之间可能刚有低序号事务建好指针，须再次比较。
                        latest = mapper.advance(sample) == 1;
                    }
                }
                session.commit();
                return new Receipt(sample.sampleId(), latest);
            } catch (RuntimeException failure) {
                session.rollback();
                throw failure;
            }
        }
    }

    private static void expect(int actual, int expected) {
        if (actual != expected) throw new IllegalStateException("写入行数异常 " + actual + "/" + expected);
    }

    /** 只核对，绝不补写。返回 null 表示此快照里尚无已提交的该请求。 */
    @Override public Receipt reconcile(Sample sample) {
        try (var session = snapshot()) {
            var mapper = session.getMapper(SampleMapper.class);
            Sample original = mapper.byRequest(sample.requestId());
            if (original == null) return null;
            if (original.sameResponse(sample)) {
                return new Receipt(original.sampleId(), original.sampleId().equals(mapper.pointer(original)));
            }
            // 独立事务保存冲突，防止和被拒绝的采样一起回滚。
            long now = System.currentTimeMillis();
            log.error("请求号内容冲突 requestId={} original={}", sample.requestId(), original.sampleId());
            event(new Event(UUID.randomUUID().toString(), sample.runId(), original.busId(), sample.requestId(),
                    "REQUEST_CONFLICT", now, now, 1));
            throw new IllegalArgumentException("request_id 内容冲突");
        }
    }

    @Override public void event(Event event) {
        try (var session = factory.openSession(true)) {
            var mapper = session.getMapper(SampleMapper.class);
            // 缺口事件提交后确认可能丢失。按相同事件号核实，避免重试生成第二个缺口。
            if ("STORAGE_GAP".equals(event.reason()) && mapper.matchingGap(event) == 1) return;
            expect(mapper.event(event), 1);
        }
    }

    @Override public List<Sample> history(Device device) {
        try (var session = snapshot()) {
            return session.getMapper(SampleMapper.class).recent(device);
        }
    }

    /** 查询时的启用标记随本页一并读取。历史采样没有持久化该标记，不据此删掉原始字。 */
    private Map<Integer, Boolean> settings(List<SampleMapper.Setting> rows) {
        var settings = rows.stream()
                .collect(Collectors.toUnmodifiableMap(SampleMapper.Setting::number, s -> s.enabled() == 1));
        if (settings.size() != 6) throw new IllegalStateException("device_loop 台账不完整");
        return settings;
    }

    @Override public DevicePage devices(String module, String keyword, String after, int limit) {
        try (var session = snapshot()) {
            var mapper = session.getMapper(SampleMapper.class);
            var rows = mapper.devices(module, keyword, after, limit + 1, disabled, hasNetwork);
            if (rows.isEmpty()) return new DevicePage(List.of(), List.of(), null);
            boolean more = rows.size() > limit;
            if (more) rows = rows.subList(0, limit);
            // 列表只需要指针指向的批次元信息。按整页读取，避免逐台查库或装配几千个测点。
            var ids = rows.stream().map(DeviceName::deviceId).collect(Collectors.toSet());
            return new DevicePage(rows, mapper.latest(ids), more ? rows.getLast().deviceId() : null);
        }
    }

    @Override public Snapshot snapshot(Device device) {
        try (var session = snapshot()) {
            var mapper = session.getMapper(SampleMapper.class);
            String id = device.id();
            String name = Objects.requireNonNull(mapper.deviceName(id), "设备台账缺失");
            var batches = load(mapper, mapper.latest(Set.of(id)), null);
            var install = hasNetwork ? mapper.installation(id) : null;
            String location = install == null ? "" : install.location();
            String address = install == null ? "" : install.siteAddress();
            if (!device.module().equals("current")) return new Snapshot(name,batches,Map.of(),Map.of(),location,address,List.of());
            // 同一次 SELECT 读取启用标志与位置。按本设备的回路号关联，避免依赖 SQL 行序，
            // 也避免把今天的安装位置写进历史批次，误当成采样时的现场记录。
            var loops = NetworkStore.circuits(session.getConnection(),hasLoops,id).getOrDefault(id,List.of());
            if (!loops.stream().map(NetworkStore.Circuit::loopNo).toList().equals(device.loops()))
                throw new IllegalStateException("回路台账不完整");
            var locations = loops.stream().filter(l -> !l.location().isBlank())
                    .collect(Collectors.toUnmodifiableMap(NetworkStore.Circuit::loopNo,NetworkStore.Circuit::location));
            var enabled = loops.stream().collect(Collectors.toUnmodifiableMap(NetworkStore.Circuit::loopNo,NetworkStore.Circuit::enabled));
            return new Snapshot(name,batches,enabled,locations,location,address,loops);
        } catch (SQLException e) {
            throw new IllegalStateException("回路台账不可用",e);
        }
    }

    @Override public List<Batch> latest(Set<String> ids) {
        if (ids.isEmpty()) return List.of();
        for (String id : ids) {
            if (devices.stream().noneMatch(d -> d.id().equals(id))) throw new IllegalArgumentException("未知设备");
        }
        try (var session = snapshot()) {
            var mapper = session.getMapper(SampleMapper.class);
            return load(mapper, mapper.latest(ids), null);
        }
    }

    private enum HistoryMode { RAW_PROJECTION, COMPLETE_BATCH, REPORT_START }

    @Override public Page history(Filter requestedFilter, Cursor cursor, int limit) {
        return history(requestedFilter, cursor, limit, HistoryMode.RAW_PROJECTION);
    }

    @Override public Page completeHistory(Filter requestedFilter, Cursor cursor, int limit, boolean report) {
        return history(requestedFilter, cursor, limit, report ? HistoryMode.REPORT_START : HistoryMode.COMPLETE_BATCH);
    }

    private void validateHistory(Filter f, Cursor cursor, int limit) {
        var definitions = points.require(f.deviceId(), f.block());
        if (limit < 1 || limit > 100 || f.from() >= f.to() || (cursor != null && !cursor.filter().equals(f))
                || (f.loopNo() != null && (!"C72".equals(f.block()) || f.loopNo() < 1 || f.loopNo() > 6))
                || (f.metric() != null && definitions.stream().noneMatch(p -> p.metric().equals(f.metric())))) {
            throw new IllegalArgumentException("历史范围、回路、指标或分页条件错误");
        }
    }

    private Page history(Filter requestedFilter, Cursor cursor, int limit, HistoryMode mode) {
        validateHistory(requestedFilter, cursor, limit);
        String deviceId = requestedFilter.deviceId();
        String block = requestedFilter.block();
        // 工程量查询先取整批，避免丢失明细的批次被 SQL 排除。游标始终绑定原条件。
        boolean complete = mode != HistoryMode.RAW_PROJECTION;
        Filter pageFilter = complete
                ? new Filter(deviceId, block, requestedFilter.from(), requestedFilter.to(), null, null)
                : requestedFilter;
        Filter detailFilter = complete ? null : requestedFilter;
        try (var session = snapshot()) {
            var mapper = session.getMapper(SampleMapper.class);
            long ceiling = cursor == null ? mapper.maximum(deviceId, block) : cursor.ceiling();
            List<Sample> rows = mapper.page(pageFilter, cursor, ceiling, limit + 1);
            Cursor next = null;
            if (rows.size() > limit) {
                rows = rows.subList(0, limit);
                Sample end = rows.getLast();
                next = new Cursor(requestedFilter, ceiling, end.receivedAt(), end.blockSeq(), end.sampleId());
            }
            Map<Integer, Boolean> settings = complete && "C72".equals(block)
                    ? settings(mapper.settings(deviceId)) : Map.of();
            // 只在报表首页计算总数，与上界、首批明细共用同一读事务。实时趋势无需扫描整个时窗。
            Long total = mode == HistoryMode.REPORT_START ? mapper.countBatches(pageFilter, ceiling) : null;
            return new Page(load(mapper, rows, detailFilter), next, settings, ceiling, total);
        }
    }

    /** 只对当前页批量取明细，按批次原顺序装配。温度幅值必须带同批符号，不能另查最新符号。 */
    private List<Batch> load(SampleMapper mapper, List<Sample> rows, Filter detailFilter) {
        if (rows.isEmpty()) return List.of();
        var groups = mapper.details(rows).stream().collect(Collectors.groupingBy(Value::sampleId));
        return rows.stream().map(s -> {
            var values = groups.getOrDefault(s.sampleId(), List.of());
            if (values.size() != points.require(s.deviceId(), s.block()).size()) {
                throw new IncompleteBatch(s.sampleId());
            }
            return new Batch(s, values.stream().filter(v -> matchesDetail(detailFilter, v)).toList());
        }).toList();
    }

    private static boolean matchesDetail(Filter filter, Value value) {
        if (filter == null) return true;
        if (filter.loopNo() != null && filter.loopNo() != value.scopeNo()) return false;
        String metric = filter.metric();
        if (metric == null || metric.equals(value.metricKey())) return true;
        return "temperature".equals(metric) && "tempsign".equals(value.metricKey());
    }
}
