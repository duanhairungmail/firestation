package cn.firestation.storage;

import cn.firestation.station.StationCatalog;
import cn.firestation.storage.NetworkStore.Equipment;

import java.sql.*;
import java.util.*;

import static cn.firestation.storage.NetworkStore.*;

/** 停站后由维护账号单独运行。默认只读，整个站的换号不执行 DDL，也不关闭外键。 */
public final class DeviceIdMigration {
    private DeviceIdMigration() {}

    public static void main(String[] args) throws Exception {
        boolean apply = args.length == 4 && "--apply".equals(args[3]);
        if (args.length != 3 && !apply)
            throw new IllegalArgumentException("用法 mysql|opengauss 端口 站号 [--apply]");
        String engine = args[0], site = args[2];
        int port = Integer.parseInt(args[1]);
        boolean mysql = engine.equals("mysql");
        boolean simulation = site.matches((mysql ? "W" : "K") + "-(S|C|SC)");
        if ((!mysql && !engine.equals("opengauss")) || port < 1 || port > 65535 ||
                (!simulation && !site.matches("[A-Z][A-Z0-9]{0,7}")))
            throw new IllegalArgumentException("请核对数据库类型、端口及站号");
        String db = (simulation ? "firestation_sim_" + site.substring(2) : "firestation_prod_" + site)
                .toLowerCase(Locale.ROOT);
        String user = System.getenv("FIRE_DB_USER"), password = System.getenv("FIRE_DB_PASSWORD");
        if (user == null || user.isBlank() || password == null || password.isBlank())
            throw new IllegalArgumentException("请设置 FIRE_DB_USER 和 FIRE_DB_PASSWORD");
        Class.forName(mysql ? "com.mysql.cj.jdbc.Driver" : "org.opengauss.Driver");
        String url = "jdbc:" + engine + "://127.0.0.1:" + port + "/" + db;
        try (var c = DriverManager.getConnection(url, user, password)) {
            c.setReadOnly(!apply);
            c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            c.setAutoCommit(false);
            try {
                var stations = rows(c, "SELECT station_id FROM station WHERE singleton=1 AND simulation=? AND schema_version=2",
                        r -> r.getString(1), simulation ? 1 : 0);
                if (!stations.equals(List.of(site)) || !table(c,"loop_profile"))
                    throw new SQLException("站号、运行类型或表结构不匹配");
                var all = devices(c, site);
                var pending = all.stream().filter(d -> !StationCatalog.generatedUuid(d.id())).toList();
                System.out.printf("%s/%s total=%d pending=%d%n", db, site, all.size(), pending.size());
                if (!apply || pending.isEmpty()) {
                    c.rollback();
                    return;
                }
                migrate(c, site, pending);
                var after = devices(c, site);
                if (after.size() != all.size() || after.stream().anyMatch(d -> !StationCatalog.generatedUuid(d.id())))
                    throw new SQLException("设备 ID 校验失败");
                c.commit();
                System.out.printf("committed=%d%n", pending.size());
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static void migrate(Connection c, String site, List<Equipment> pending) throws SQLException {
        // 设备地址唯一且采样有复合外键。事务内借用独立网关暂存子记录，原网关即使满载也能迁移。
        String scratch = newId();
        write(c, "INSERT INTO gateway(gateway_id,station_id,gate_key,up_topic,down_topic) VALUES(?,?,?,?,?)",
                scratch, site, scratch, "firetopic/"+scratch+"/up", "firetopic/"+scratch+"/down");
        write(c, "INSERT INTO bus(bus_id,gateway_id,port_no,timeout_ms,guard_ms) VALUES(?,?,1,1,1)", scratch, scratch);
        long revision = version(c);
        var optional = new ArrayList<String>();
        for (String name : List.of("sim_control","alarm_rule","io_link"))
            if (table(c, name)) optional.add(name);
        boolean floor = table(c, "floor_mark");
        boolean alarms = table(c, "sim_alarm");
        for (var d : pending) {
            String id = newId();
            movePhysical(c, d, scratch, id, floor);
            for (String name : optional)
                update(c, "UPDATE "+name+" SET device_id=? WHERE device_id=?", id, d.id());
            if (alarms) update(c, """
                    UPDATE sim_alarm SET device_id=?, active_key=CASE WHEN active_key IS NULL THEN NULL
                        ELSE CONCAT(?, '/', loop_no, '/', alarm_type) END WHERE device_id=?
                    """, id, id, d.id());
            update(c, "UPDATE network_change SET object_id=? WHERE station_id=? AND kind='devices' AND object_id=?",
                    id, site, d.id());
            write(c, """
                    INSERT INTO network_change(revision,station_id,kind,object_id,business_code,action_name,display_name,
                        binding_info,enabled,location,manufacturer,model,owner_name,phone,site_address,remarks,sort_no,
                        changed_at,changed_by,request_id)
                    VALUES (?,?,'devices',?,?,'UUID',?,?,?,?,?,?,?,?,?,?,?,?,'migration',?)
                    """, ++revision, site, id, d.code(), d.name(), d.gatewayId()+"/"+d.slave(), d.enabled()?1:0,
                    d.location(), d.manufacturer(), d.model(), d.owner(), d.phone(), d.siteAddress(), d.remarks(),
                    d.sort(), System.currentTimeMillis(), UUID.randomUUID().toString());
            for (var loop : d.loops()) saveProfile(c, revision, loop);
        }
        write(c, "DELETE FROM bus WHERE bus_id=?", scratch);
        write(c, "DELETE FROM gateway WHERE gateway_id=?", scratch);
    }

    private record Latest(String block, long seq, String sample) {}

    private static void movePhysical(Connection c, Equipment d, String scratch, String id, boolean floor)
            throws SQLException {
        String old = d.id();
        var latest = rows(c, "SELECT block_code,block_seq,sample_id FROM latest_block WHERE device_id=?",
                r -> new Latest(r.getString(1),r.getLong(2),r.getString(3)), old);
        update(c, "DELETE FROM latest_block WHERE device_id=?", old);
        write(c, """
                INSERT INTO device(device_id,bus_id,slave_addr,module,name,profile_version,gateway_id)
                SELECT ?,?,slave_addr,module,name,profile_version,? FROM device WHERE device_id=?
                """, scratch, scratch, scratch, old);
        String batches = "UPDATE sample_batch SET device_id=?,bus_id=? WHERE device_id=?";
        long moved = update(c, batches, scratch, scratch, old);
        String loops = "UPDATE device_loop SET device_id=? WHERE device_id=?";
        String marks = "UPDATE floor_mark SET device_id=? WHERE device_id=?";
        update(c, loops, scratch, old);
        if (floor) update(c, marks, scratch, old);
        write(c, "UPDATE device SET device_id=? WHERE device_id=?", id, old);
        if (update(c, batches, id, d.busId(), scratch) != moved) throw new SQLException("采样批数不符");
        update(c, loops, id, scratch);
        if (floor) update(c, marks, id, scratch);
        for (var p : latest)
            write(c, "INSERT INTO latest_block(device_id,block_code,block_seq,sample_id) VALUES(?,?,?,?)",
                    id, p.block(), p.seq(), p.sample());
        write(c, "DELETE FROM device WHERE device_id=?", scratch);
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (var p = bind(c, sql, args)) {
            return p.executeUpdate();
        }
    }
}
