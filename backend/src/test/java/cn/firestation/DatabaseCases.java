package cn.firestation;

import cn.firestation.station.*;
import cn.firestation.station.StationConfig.*;
import cn.firestation.storage.*;
import cn.firestation.storage.SampleWriter.*;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 由 tests/d02.py 或 tests/kylin.py 传入临时实例端口、一次性凭据与固定上行帧。
 * JDBC 单独开自动提交连接观察结果，防止从写事务自己的缓存中误读“已提交”证据。
 */
public final class DatabaseCases {
    private static final String RUN = id();
    private static final long T = 1797673000000L;
    private static final int[][] ADDRESSES = {
            {75,81,87,93,94,95,96,97}, {76,82,88,98,99,100,101,102},
            {77,83,89,103,104,105,106,107}, {78,84,90,108,109,110,111,112},
            {79,85,91,113,114,115,116,117}, {80,86,92,118,119,120,121,122}};
    private static final String[] KEYS = {"totalLeakage","resistiveLeakage","powerFactor","fundamental","h3","h5","h7","h9"};
    private final StationCatalog catalog;
    private final SampleStore store;
    private final String[] frames;
    private final Statement sql;
    private static final boolean KYLIN = Boolean.getBoolean("test.kylin");
    private static final String ENGINE = KYLIN ? "opengauss" : "mysql";
    private static final String PREFIX = KYLIN ? "K-" : "W-";

    private static String id() { return UUID.randomUUID().toString(); }

    private DatabaseCases(int port, String[] frames, Statement sql) {
        this.frames = frames;
        this.sql = sql;
        var bus = new Bus("L1", "sim-a", 1, "firetopic/sim-a/up", "firetopic/sim-a/down", List.of(
                new Device("S-A", "smoke", 1, "SMOKE-V15-R1", List.of()),
                new Device("C-A", "current", 2, "CURRENT-RAW-R1", List.of(1,2,3,4,5,6))));
        catalog = new StationCatalog(new StationConfig(PREFIX + "SC", "SC", true, ENGINE, "firestation_sim_sc",
                port, 11883, 5000, 1200, 500, 15000, List.of(bus)));
        store = new SampleStore(catalog);
    }

    private Sample sample(int index, long seq, long time) {
        return sample(index, seq, time, id(), frames[index]);
    }

    private Sample sample(int index, long seq, long time, String request, String frame) {
        var plan = catalog.plans().get(index);
        var d = plan.device();
        var b = plan.block();
        return new Sample(id(), request, RUN, plan.busId(), d.id(), d.slave(), d.module(), d.profile(),
                b.name(), seq, b.function, b.start, b.count, time-5, time, HexFormat.of().parseHex(frame));
    }

    private String one(String query) throws SQLException {
        try (var result = sql.executeQuery(query)) {
            assertTrue(result.next());
            return result.getString(1);
        }
    }

    private void counts(String step, String expected) throws SQLException {
        String actual = one("SELECT CONCAT_WS('/',(SELECT COUNT(*) FROM sample_batch)," +
                "(SELECT COUNT(*) FROM sample_value),(SELECT COUNT(*) FROM latest_block))");
        assertEquals(expected, actual, step);
        System.out.println(step + " " + actual);
    }

    private Batch latest(String block) {
        return store.latest(Set.of("S-A","C-A")).stream().filter(b -> b.sample().block().equals(block))
                .findFirst().orElseThrow();
    }

    private void run() throws Exception {
        counts("start", "0/0/0");
        var first = new ArrayList<Sample>();
        for (int i = 0; i < 4; i++) {
            var s = sample(i, 1, T+i);
            assertEquals(new Receipt(s.sampleId(), true), store.commit(s));
            first.add(s);
        }
        counts("D01", "4/55/4");
        var values = latest("C72").values();
        assertEquals(48, values.size());
        for (int i = 0; i < 6; i++) {
            for (int j = 0; j < 8; j++) {
                int address = ADDRESSES[i][j];
                assertTrue(values.contains(new Value(first.get(2).sampleId(), i+1, KEYS[j],
                        address, address, "CURRENT-RAW-R1", "RAW_ONLY")));
            }
        }
        var temp = new Filter("S-A","S14", T, T+10, null, "temperature");
        var pair = store.history(temp, null, 1).batches().getFirst().values();
        assertEquals(List.of(1,325), pair.stream().map(Value::rawUint16).toList());
        assertTrue(pair.stream().allMatch(v -> v.sampleId().equals(first.get(1).sampleId())));
        assertEquals(List.of(1,2), latest("C00").values().stream().map(Value::rawUint16).toList());

        var c72 = first.get(2);
        assertEquals(c72.sampleId(), store.commit(sample(2,1,T+2,c72.requestId(),frames[2])).sampleId());
        counts("D02-replay", "4/55/4");
        var second = sample(2,2,T+4);
        store.commit(second);
        counts("D02-new", "5/103/4");
        assertThrows(IllegalArgumentException.class, () -> store.commit(sample(2,2,T+5,second.requestId(),frames[2])));
        assertEquals("1", one("SELECT COUNT(*) FROM acquisition_event WHERE reason='REQUEST_CONFLICT'"));
        assertEquals(second.sampleId(), latest("C72").sample().sampleId());

        // 第一次只命中第二组明细。第二次在全部明细写完、指针即将移动时失败。
        rollback("BEFORE INSERT ON sample_value FOR EACH ROW BEGIN IF NEW.scope_no=5 THEN " +
                "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='detail_abort'; END IF; END", "detail_abort", 3);
        rollback("BEFORE UPDATE ON latest_block FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='pointer_abort'",
                "pointer_abort", 4);

        var older = sample(1,2,T+7);
        var newer = sample(1,3,T+7);
        store.commit(older);
        store.commit(newer);
        assertEquals(new Receipt(older.sampleId(), false), store.commit(older));
        assertEquals(newer.sampleId(), latest("S14").sample().sampleId());
        var sameTime = new Filter("S-A","S14",T+7,T+8,null,null);
        var page = store.history(sameTime,null,1);
        assertEquals(3, page.batches().getFirst().sample().blockSeq());
        var tail = store.history(sameTime,page.next(),1);
        assertEquals(2,tail.batches().getFirst().sample().blockSeq());
        assertNull(tail.next());
        assertThrows(IllegalArgumentException.class, () -> store.history(temp,page.next(),1));
        counts("D04", "7/111/4");

        store.commit(sample(0,2,T+8));
        store.event(new Event(id(),RUN,"L1",id(),"TIMEOUT",T+9,T+1209,1));
        assertEquals(T+8,latest("S01").sample().receivedAt());
        assertEquals(T+7,latest("S14").sample().receivedAt());
        assertEquals(newer.sampleId(), latest("S14").sample().sampleId());
        assertArrayEquals(newer.rawFrame(),latest("S14").sample().rawFrame());
        counts("D05", "8/112/4");

        // 在两页之间插入更高序号但较早时间的批次，证明排除新行依赖序号上界。
        var loop = new Filter("C-A","C72", T, T+20,6,null);
        var head = store.history(loop,null,1);
        assertEquals(8, head.batches().getFirst().values().size());
        var high = sample(2,5,T+3,id(),frames[4]);
        store.commit(high);
        var rest = store.history(loop,head.next(),1);
        assertNull(rest.next());
        assertEquals(1,rest.batches().getFirst().sample().blockSeq());
        var saved = latest("C72");
        assertArrayEquals(high.rawFrame(),saved.sample().rawFrame());
        assertEquals(List.of(0,32768,65535),saved.values().stream().limit(3).map(Value::rawUint16).toList());
        assertEquals("剩余电流一号",one("SELECT name FROM device WHERE device_id='C-A'"));
        assertEquals("6",one("SELECT COUNT(*) FROM device_loop WHERE location IS NULL"));
        assertEquals(5, new SampleStore(catalog).maxSequence("C-A","C72"));
        counts("D06", "9/160/4");
        // 不比较每次生成的 UUID。以业务键排序，逐字节对照双库历史数据。
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        try (var rows = sql.executeQuery("""
                SELECT b.device_id,b.block_code,b.block_seq,v.scope_no,v.address,v.metric_key,
                       v.raw_uint16,v.quality,v.rule_version,b.sent_at,b.received_at,b.raw_frame
                FROM sample_batch b JOIN sample_value v ON v.sample_id=b.sample_id
                ORDER BY b.device_id,b.block_code,b.block_seq,v.scope_no,v.address,v.metric_key
                """)) {
            int n = 0;
            while (rows.next()) {
                for (int i = 1; i <= 11; i++) {
                    digest.update(rows.getString(i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    digest.update((byte) 0);
                }
                digest.update(rows.getBytes(12));
                n++;
            }
            assertEquals(160, n);
        }
        String hash = HexFormat.of().formatHex(digest.digest());
        System.out.println("D06 SHA256 " + hash);
        assertEquals("bb18eb99cea54ab73de32b17c990cb433c3f6a7186db4ec5bdfd24f164d5fa09", hash);

        // 数据库约束是最后一道防线。直接绕过应用写错归属、越界值或篡改旧版本都必须失败。
        assertThrows(SQLException.class, () -> sql.executeUpdate("UPDATE latest_block SET sample_id='" +
                high.sampleId() + "' WHERE block_code='S14'"));
        assertThrows(SQLException.class, () -> sql.executeUpdate("UPDATE point_definition SET metric_key='renamed' WHERE address=15"));
        assertThrows(SQLException.class, () -> sql.executeUpdate("UPDATE sample_value SET raw_uint16=65536 WHERE address=75"));
        assertThrows(SQLException.class, () -> sql.executeUpdate("UPDATE device SET slave_addr=3 WHERE device_id='S-A'"));
        assertThrows(IllegalArgumentException.class, () -> store.commit(sample(0,3,T+9,id(),"0104020000b931")));
        assertThrows(IllegalArgumentException.class, () -> store.history(new Filter("C-A","C00",T,T+100,1,null),null,1));
        counts("constraints", "9/160/4");
    }

    private void rollback(String ddl, String marker, int seq) throws SQLException {
        var before = latest("C72");
        // openGauss 在同一写入位置注入命名 CHECK，避免依赖 MySQL 触发器语法。
        var failed = sample(2,seq,T+5);
        boolean detail = marker.equals("detail_abort");
        String table = detail ? "sample_value" : "latest_block";
        sql.execute(KYLIN ? "ALTER TABLE " + table + " ADD CONSTRAINT " + marker +
                " CHECK (sample_id <> '" + failed.sampleId() + "'" + (detail ? " OR scope_no<>5" : "") + ")"
                : "CREATE TRIGGER inject " + ddl);
        try {
            var error = assertThrows(RuntimeException.class, () -> store.commit(failed));
            assertTrue(error.getMessage().contains(marker), error::getMessage);
            assertNull(store.reconcile(failed));
            assertEquals(before.sample().sampleId(),latest("C72").sample().sampleId());
            assertEquals(before.values(),latest("C72").values());
            counts("D03-" + marker, "5/103/4");
        } finally {
            sql.execute(KYLIN ? "ALTER TABLE " + table + " DROP CONSTRAINT " + marker : "DROP TRIGGER inject");
        }
    }

    /** 单独使用极早期空库，避免并发批次改变 D01~07 的计数基准。 */
    private void race(int port) throws Exception {
        var smoke = catalog.config().buses().getFirst().devices().getFirst();
        var bus = new Bus("L1", "sim-s", 1, "firetopic/sim-s/up", "firetopic/sim-s/down", List.of(smoke));
        var single = new SampleStore(new StationCatalog(new StationConfig(PREFIX + "S","S",true,ENGINE,
                "firestation_sim_s",port,11883,5000,1200,500,15000,List.of(bus))));
        var ready = new CyclicBarrier(4);
        var low = sample(0,1,T);
        var high = sample(0,4,T);
        var middle = sample(0,3,T);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<Future<Receipt>>();
            // 两次提交同一个请求，另两笔竞争首次创建。所有线程必须拿到已提交的原始标识。
            var submissions = List.of(low,high,middle,high);
            for (var s : submissions) {
                tasks.add(pool.submit(() -> {
                    ready.await(5, TimeUnit.SECONDS);
                    return single.commit(s);
                }));
            }
            for (int i = 0; i < tasks.size(); i++) {
                assertEquals(submissions.get(i).sampleId(), tasks.get(i).get(10, TimeUnit.SECONDS).sampleId());
            }
        }
        assertFalse(single.commit(sample(0,2,T+1)).latest());
        assertEquals(high.sampleId(),single.latest(Set.of("S-A")).getFirst().sample().sampleId());
        assertEquals(4,single.history(smoke).size());
        System.out.println(PREFIX + "S concurrent first insert, duplicate and late arrival OK");
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        try (Connection db = DriverManager.getConnection("jdbc:" + ENGINE + "://127.0.0.1:" + port + "/firestation_sim_sc",
                System.getenv("FIRE_DB_USER"), System.getenv("FIRE_DB_PASSWORD")); var sql = db.createStatement()) {
            var meta = db.getMetaData();
            System.out.println(meta.getDatabaseProductName() + " " + meta.getDriverVersion());
            for (int level : List.of(Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ)) {
                db.setTransactionIsolation(level);
                assertEquals(level, db.getTransactionIsolation());
            }
            if (KYLIN) {
                var duplicate = assertThrows(SQLException.class,
                        () -> sql.executeUpdate("INSERT INTO station SELECT * FROM station"));
                assertEquals("23505", duplicate.getSQLState());
                System.out.println("READ_COMMITTED, REPEATABLE_READ and SQLSTATE 23505 OK");
            }
            var checks = new DatabaseCases(port,Arrays.copyOfRange(args,1,args.length),sql);
            checks.run();
            checks.race(port);
        }
    }
}
