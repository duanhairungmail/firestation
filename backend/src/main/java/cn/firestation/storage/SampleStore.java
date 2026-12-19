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
    private final Set<SampleMapper.Binding> devices = new HashSet<>();
    private final Set<SampleMapper.Loop> loops = new HashSet<>();

    public SampleStore(StationCatalog catalog) {
        station = catalog.config();
        points = new PointTable(catalog);
        for (var bus : station.buses()) {
            for (var d : bus.devices()) {
                devices.add(new SampleMapper.Binding(d.id(), bus.id(), d.slave(), d.module(), d.profile(),
                        bus.gateway(), bus.port(), bus.up(), bus.down(), station.timeoutMs(), station.guardMs()));
                d.loops().forEach(n -> loops.add(new SampleMapper.Loop(d.id(), n)));
            }
        }
        String user = required("FIRE_DB_USER"), password = required("FIRE_DB_PASSWORD");
        var source = switch (station.database()) {
            case "mysql" -> MySqlDatabase.connect(station, user, password);
            case "opengauss" -> OpenGaussDatabase.connect(station, user, password);
            default -> throw new IllegalArgumentException("数据库类型未支持");
        };
        var configuration = new Configuration(new Environment(station.database(), new JdbcTransactionFactory(), source));
        configuration.addMapper(SampleMapper.class);
        factory = new SqlSessionFactoryBuilder().build(configuration);
        verify();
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
            var mapper = session.getMapper(SampleMapper.class);
            item = "station 站号、模式、时区、模拟标记和 schema_version=2";
            if (!new SampleMapper.Site(station.id(), station.mode(), "Asia/Shanghai", 2, 1).equals(mapper.site())) {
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

    private SqlSession snapshot() {
        return factory.openSession(TransactionIsolationLevel.REPEATABLE_READ);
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
            expect(session.getMapper(SampleMapper.class).event(event), 1);
        }
    }

    @Override public List<Sample> history(Device device) {
        try (var session = snapshot()) {
            return session.getMapper(SampleMapper.class).recent(device);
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

    @Override public Page history(Filter f, Cursor cursor, int limit) {
        var definitions = points.require(f.deviceId(), f.block());
        if (limit < 1 || limit > 100 || f.from() >= f.to() || (cursor != null && !cursor.filter().equals(f))
                || (f.loopNo() != null && (!"C72".equals(f.block()) || f.loopNo() < 1 || f.loopNo() > 6))
                || (f.metric() != null && definitions.stream().noneMatch(p -> p.metric().equals(f.metric())))) {
            throw new IllegalArgumentException("历史范围、回路、指标或分页条件错误");
        }
        try (var session = snapshot()) {
            var mapper = session.getMapper(SampleMapper.class);
            long ceiling = cursor == null ? mapper.maximum(f.deviceId(), f.block()) : cursor.ceiling();
            List<Sample> rows = mapper.page(f, cursor, ceiling, limit+1);
            Cursor next = null;
            if (rows.size() > limit) {
                rows = rows.subList(0, limit);
                Sample end = rows.getLast();
                next = new Cursor(f, ceiling, end.receivedAt(), end.blockSeq(), end.sampleId());
            }
            return new Page(load(mapper, rows, f), next);
        }
    }

    /** 只对当前页批量取明细，按批次原顺序装配。温度幅值必须带同批符号，不能另查最新符号。 */
    private List<Batch> load(SampleMapper mapper, List<Sample> rows, Filter f) {
        if (rows.isEmpty()) return List.of();
        var groups = mapper.details(rows).stream().collect(Collectors.groupingBy(Value::sampleId));
        return rows.stream().map(s -> {
            var values = groups.getOrDefault(s.sampleId(), List.of());
            if (values.size() != points.require(s.deviceId(), s.block()).size()) {
                throw new IllegalStateException("批次明细不完整 " + s.sampleId());
            }
            return new Batch(s, values.stream().filter(v -> f == null ||
                    ((f.loopNo() == null || f.loopNo() == v.scopeNo()) &&
                     (f.metric() == null || f.metric().equals(v.metricKey()) ||
                      ("temperature".equals(f.metric()) && "tempsign".equals(v.metricKey()))))).toList());
        }).toList();
    }
}
