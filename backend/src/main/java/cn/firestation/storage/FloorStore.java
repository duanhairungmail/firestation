package cn.firestation.storage;

import cn.firestation.station.StationCatalog;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import static cn.firestation.storage.NetworkStore.*;
import static org.springframework.http.HttpStatus.*;

/** 区域和图纸全站共用。读写标点时以当前模块的实体台账为准。 */
@Component
public final class FloorStore {
    public record Area(long id, long parentId, String name) {}
    public record Plan(long id, long areaId, String name, long version, int width, int height) {}
    public record Mark(String deviceId, int scope, long planId, long version, double x, double y) {}
    public record Target(String id, String name, String location, boolean enabled, List<Circuit> loops) {}
    public record Layout(String stationId, String module, long revision, long networkRevision,
                         List<Area> areas, List<Plan> plans, List<Target> devices, List<Mark> marks) {}
    public record Image(String type, byte[] data, int width, int height) {}
    public record Stamp(String stationId, long revision, long networkRevision) {}
    private record Audit(String action, String target) {}

    private final SampleStore db;
    private final NetworkStore network;
    private final String station;

    public FloorStore(SampleStore db, NetworkStore network, StationCatalog catalog) {
        this.db = db;
        this.network = network;
        station = catalog.config().id();
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE,"平面图存储不可用，请检查 11-floor、11-image 和站库权限后重新读取");
    }
    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(CONFLICT,reason);
    }
    private static ResponseStatusException invalid() {
        return new ResponseStatusException(BAD_REQUEST,"请核对区域、图纸、设备、回路及坐标");
    }
    private static ResponseStatusException missing() {
        return new ResponseStatusException(NOT_FOUND,"本站没有该对象或图纸版本已失效");
    }

    public Image image(String site, long id, long version) {
        if (!station.equals(site)) throw missing();
        try (var c = db.operationsConnection()) {
            return rows(c,"SELECT mime_type,image_data,width_px,height_px FROM floor_plan WHERE station_id=? AND plan_id=? AND image_version=?",
                    r -> new Image(r.getString(1),r.getBytes(2),r.getInt(3),r.getInt(4)),station,id,version)
                    .stream().findFirst().orElseThrow(FloorStore::missing);
        } catch (SQLException e) { throw unavailable(); }
    }

    public Layout load(String module) {
        var inventory = network.inventory();
        try (var session = db.snapshot()) {
            var c = session.getConnection();
            long revision = rows(c,"SELECT revision FROM floor_state WHERE station_id=?",r -> r.getLong(1),station)
                    .stream().findFirst().orElseThrow(FloorStore::unavailable);
            return read(c,module,revision,inventory);
        } catch (SQLException | org.apache.ibatis.exceptions.PersistenceException e) { throw unavailable(); }
    }

    // 只传图纸元数据。图片按站点、图号和图版单独鉴权，避免将旧图套到新点。
    private Layout read(Connection c, String module, long revision, Inventory inventory) throws SQLException {
        var areas = rows(c,"SELECT area_id,parent_id,area_name FROM floor_area WHERE station_id=? ORDER BY area_id",
                r -> new Area(r.getLong(1),r.getLong(2),r.getString(3)),station);
        var plans = rows(c,"SELECT plan_id,area_id,plan_name,image_version,width_px,height_px FROM floor_plan WHERE station_id=? ORDER BY plan_id",
                r -> new Plan(r.getLong(1),r.getLong(2),r.getString(3),r.getLong(4),r.getInt(5),r.getInt(6)),station);
        var devices = inventory.devices().stream().filter(d -> d.module().equals(module))
                .map(d -> new Target(d.id(),d.name(),d.location(),d.enabled(),d.loops())).toList();
        var marks = rows(c,"""
                SELECT m.device_id,scope_no,plan_id,image_version,pos_x,pos_y
                FROM floor_mark m JOIN device d ON d.device_id=m.device_id
                WHERE m.station_id=? AND d.module=? ORDER BY m.device_id,scope_no
                """,r -> new Mark(r.getString(1),r.getInt(2),r.getLong(3),r.getLong(4),r.getDouble(5),r.getDouble(6)),station,module);
        return new Layout(station,module,revision,inventory.revision(),areas,plans,devices,marks);
    }

    // 同一版本只能有一次提交。先锁定版本，再校验全站引用，日志失败时连同图片和标点一起回滚。
    public Layout save(String module, Stamp base, Map<String,Object> body, Image image, String trace) {
        if (!station.equals(base.stationId()) || base.revision()<0 || base.networkRevision()<0) throw invalid();
        var inventory = network.inventory();
        if (inventory.revision()!=base.networkRevision()) throw conflict("设备档案已更新，请重新读取");
        try (var c = db.operationsConnection()) {
            c.setAutoCommit(false);
            try {
                try (var p = c.prepareStatement("UPDATE floor_state SET revision=revision+1 WHERE station_id=? AND revision=?")) {
                    p.setString(1,station);
                    p.setLong(2,base.revision());
                    if (p.executeUpdate()!=1) throw conflict("地图版本已更新，请重新读取并核对草稿");
                }
                var layout = read(c,module,base.revision(),inventory);
                var audit = apply(c,layout,body,image);
                MaintenanceStore.append(c,trace,"操作",StationActor.current(),audit.action(),audit.target(),200);
                var saved = read(c,module,base.revision()+1,inventory);
                c.commit();
                return saved;
            } catch (RuntimeException | SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) { throw unavailable(); }
    }

    private static long id(Map<String,Object> fields, String key) {
        Object value = fields.get(key);
        if (!(value instanceof Integer || value instanceof Long) || ((Number)value).longValue()<0) throw invalid();
        return ((Number)value).longValue();
    }
    private static String name(Map<String,Object> fields) {
        if (!(fields.get("name") instanceof String value) || value.isBlank() || value.length()>64
                || value.chars().anyMatch(Character::isISOControl)) throw invalid();
        return value.strip();
    }
    private static double ratio(Object value) {
        if (!(value instanceof Number n) || !(n.doubleValue()>=0 && n.doubleValue()<=1)) throw invalid();
        return n.doubleValue();
    }
    private static void expect(Map<String,Object> fields, String... keys) {
        if (!fields.keySet().equals(Set.of(keys))) throw invalid();
    }
    private static Area area(Layout data, long id) {
        return data.areas().stream().filter(a -> a.id()==id).findFirst().orElseThrow(FloorStore::missing);
    }
    private static Plan plan(Layout data, long id) {
        return data.plans().stream().filter(p -> p.id()==id).findFirst().orElseThrow(FloorStore::missing);
    }

    private Audit apply(Connection c, Layout data, Map<String,Object> fields, Image image) throws SQLException {
        if (!(fields.get("action") instanceof String action)) throw invalid();
        long next = data.revision()+1;
        switch (action) {
            case "area" -> {
                expect(fields,"action","id","parentId","name");
                long id = id(fields,"id"), parent = id(fields,"parentId");
                String name = name(fields);
                if (id!=0) area(data,id);
                var ancestor = area(data,parent);
                while (ancestor.id()!=0) {
                    if (ancestor.id()==id) throw conflict("上级区域不能是自己或下级区域");
                    ancestor = area(data,ancestor.parentId());
                }
                if (data.areas().stream().anyMatch(a -> a.id()!=0 && a.id()!=id && a.parentId()==parent && name.equalsIgnoreCase(a.name())))
                    throw conflict("同级区域名称重复");
                if (id==0) write(c,"INSERT INTO floor_area VALUES (?,?,?,?)",station,next,parent,name);
                else write(c,"UPDATE floor_area SET parent_id=?,area_name=? WHERE station_id=? AND area_id=?",parent,name,station,id);
                return new Audit(id==0?"新增区域":"修改区域",name);
            }
            case "deleteArea" -> {
                expect(fields,"action","id");
                long id = id(fields,"id");
                if (id==0) throw invalid();
                var area = area(data,id);
                var refs = new ArrayList<String>();
                data.areas().stream().filter(a -> a.parentId()==id).forEach(a -> refs.add("子区域 "+a.name()));
                data.plans().stream().filter(p -> p.areaId()==id).forEach(p -> refs.add("图纸 "+p.name()));
                if (!refs.isEmpty()) throw conflict("区域仍有引用："+String.join("、",refs));
                write(c,"DELETE FROM floor_area WHERE station_id=? AND area_id=?",station,id);
                return new Audit("删除区域",area.name());
            }
            case "upload" -> {
                if (image==null) throw invalid();
                long id = id(fields,"id"), area = area(data,id(fields,"areaId")).id();
                String name = name(fields);
                if (data.plans().stream().anyMatch(p -> p.areaId()==area && p.id()!=id && name.equalsIgnoreCase(p.name())))
                    throw conflict("本区域已有同名图纸，请改名或选择替换");
                if (id==0) {
                    write(c,"INSERT INTO floor_plan(station_id,plan_id,area_id,plan_name,image_version,mime_type,width_px,height_px,image_data) VALUES (?,?,?,?,?,?,?,?,?)",
                            station,next,area,name,next,image.type(),image.width(),image.height(),image.data());
                } else {
                    if (plan(data,id).areaId()!=area) throw invalid();
                    write(c,"UPDATE floor_plan SET plan_name=?,image_version=?,mime_type=?,width_px=?,height_px=?,image_data=? WHERE station_id=? AND plan_id=?",
                            name,next,image.type(),image.width(),image.height(),image.data(),station,id);
                }
                return new Audit(id==0?"上传平面图":"替换平面图",name);
            }
            case "deletePlan" -> {
                expect(fields,"action","id");
                var plan = plan(data,id(fields,"id"));
                // 两个模块共用底图，删除前须同时核对整机与回路。
                var refs = rows(c,"SELECT device_id,scope_no FROM floor_mark WHERE station_id=? AND plan_id=?",
                        r -> r.getString(1)+(r.getInt(2)==0?" 整机":" 第"+r.getInt(2)+"路"),station,plan.id());
                if (!refs.isEmpty()) throw conflict("图纸仍有标点："+String.join("、",refs));
                write(c,"DELETE FROM floor_plan WHERE station_id=? AND plan_id=?",station,plan.id());
                return new Audit("删除平面图",plan.name());
            }
            case "mark","unmark" -> {
                var keys = new HashSet<>(Set.of("action","deviceId"));
                if (fields.containsKey("loopNo")) keys.add("loopNo");
                if (action.equals("mark")) keys.addAll(Set.of("planId","version","x","y"));
                if (!fields.keySet().equals(keys)) throw invalid();
                var device = data.devices().stream().filter(d -> d.id().equals(fields.get("deviceId")))
                        .findFirst().orElseThrow(FloorStore::missing);
                long scope = fields.containsKey("loopNo") ? id(fields,"loopNo") : 0;
                if (fields.containsKey("loopNo") && device.loops().stream().noneMatch(l -> l.loopNo()==scope)) throw invalid();
                boolean exists = data.marks().stream().anyMatch(m -> m.deviceId().equals(device.id()) && m.scope()==scope);
                if (exists) write(c,"DELETE FROM floor_mark WHERE station_id=? AND device_id=? AND scope_no=?",station,device.id(),scope);
                String target = device.id()+(scope==0?" 整机":" 第"+scope+"路");
                if (action.equals("unmark")) {
                    if (!exists) throw missing();
                    return new Audit("解除定位",target);
                }
                var plan = plan(data,id(fields,"planId"));
                if (plan.version()!=id(fields,"version")) throw conflict("图纸已替换，请重新定位");
                write(c,"INSERT INTO floor_mark VALUES (?,?,?,?,?,?,?)",station,device.id(),scope,plan.id(),plan.version(),
                        ratio(fields.get("x")),ratio(fields.get("y")));
                return new Audit("设备定位",target+" · 图 "+plan.id()+" v"+plan.version());
            }
            default -> throw invalid();
        }
    }
}
