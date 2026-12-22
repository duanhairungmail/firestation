package cn.firestation.storage;

import cn.firestation.station.StationCatalog;
import cn.firestation.storage.OperationStore.Signal;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;

import static cn.firestation.storage.NetworkStore.rows;
import static cn.firestation.storage.NetworkStore.write;
import static org.springframework.http.HttpStatus.*;

/** 站内配置。写入由 StationRuntime 串行化，规则绑定的设备、回路及信号类型不可原地更换。 */
@Component
public final class AlarmConfigStore {
    public record References(long revision, List<Integer> levels, long updatedAt) {}
    public record Template(String id, String module, String type, String content, long revision, long updatedAt) {}
    public record Rule(String id, String deviceId, String module, String type, int loopNo, int threshold,
                       String templateId, long templateRevision, boolean sound, boolean enabled, long revision, long updatedAt) {}
    public record Policy(String ruleId, String templateId, String version, int threshold, String content, boolean sound) {}
    private final SampleStore store;
    private final Set<String> modules;

    public AlarmConfigStore(SampleStore store, StationCatalog catalog) {
        this.store = store;
        modules = Set.copyOf(catalog.modules());
    }

    private interface Work<T> { T run(Connection c) throws SQLException; }

    private <T> T tx(Work<T> work) {
        try (var c = store.operationsConnection()) {
            c.setAutoCommit(false);
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (RuntimeException | SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "告警配置不可用，请检查 08-alarm-config.sql 和数据库权限");
        }
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(CONFLICT, reason);
    }
    private static void check(long actual, long expected) {
        if (actual != expected) throw conflict("配置已被修改，请重新读取后核对");
    }

    private static References references(Connection c) throws SQLException {
        var data = rows(c, "SELECT * FROM alarm_reference WHERE config_id=1", r -> {
            String text = r.getString("level_values");
            return new References(r.getLong("revision"), text == null ? List.of() :
                    Arrays.stream(text.split(",")).map(Integer::valueOf).toList(), r.getLong("updated_at"));
        });
        if (data.isEmpty()) throw new SQLException("参考值未初始化");
        return data.getFirst();
    }

    public References references() { return tx(AlarmConfigStore::references); }

    public References saveLevels(long revision, List<Integer> levels) {
        return tx(c -> {
            check(references(c).revision, revision);
            // 保持示警至火警 2 的绑定顺序，不能排序或把有效零值当作未设置。
            String text = levels.isEmpty() ? null : levels.stream().map(String::valueOf).collect(Collectors.joining(","));
            write(c, "UPDATE alarm_reference SET level_values=?,revision=revision+1,updated_at=? WHERE config_id=1 AND revision=?",
                    text, System.currentTimeMillis(), revision);
            return references(c);
        });
    }

    private static final String RULES = """
            SELECT r.*,t.revision AS template_revision,t.content FROM alarm_rule r
            LEFT JOIN alarm_template t ON t.template_id=r.template_id AND t.removed=0 WHERE r.removed=0
            """;

    private static Rule rule(ResultSet r) throws SQLException {
        return new Rule(r.getString("rule_id"), r.getString("device_id"), r.getString("module"),
                r.getString("signal_type"), r.getInt("loop_no"), r.getInt("threshold"),
                r.getString("template_id"), r.getLong("template_revision"), r.getBoolean("sound_enabled"),
                r.getBoolean("enabled"), r.getLong("revision"), r.getLong("updated_at"));
    }

    private static Template template(ResultSet r) throws SQLException {
        return new Template(r.getString("template_id"), r.getString("module"), r.getString("signal_type"),
                r.getString("content"), r.getLong("revision"), r.getLong("updated_at"));
    }

    public List<Rule> rules(String module, String device, String type) {
        return tx(c -> rows(c, RULES + " ORDER BY r.device_id,r.loop_no,r.signal_type", AlarmConfigStore::rule)
                .stream().filter(r -> modules.contains(r.module) && (module == null || module.equals(r.module))
                        && (device == null || device.equals(r.deviceId)) && (type == null || type.equals(r.type))).toList());
    }

    public List<Template> templates(String module, String type) {
        return tx(c -> rows(c, "SELECT * FROM alarm_template WHERE removed=0 ORDER BY updated_at DESC", AlarmConfigStore::template)
                .stream().filter(t -> modules.contains(t.module) && (module == null || module.equals(t.module))
                        && (type == null || type.equals(t.type))).toList());
    }

    private <T> T find(List<T> list) {
        if (list.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "告警配置不存在");
        return list.getFirst();
    }

    private Template template(Connection c, String id) throws SQLException {
        var t = find(rows(c, "SELECT * FROM alarm_template WHERE template_id=? AND removed=0", AlarmConfigStore::template, id));
        if (!modules.contains(t.module)) throw new ResponseStatusException(NOT_FOUND);
        return t;
    }

    private Rule rule(Connection c, String id) throws SQLException {
        var r = find(rows(c, RULES + " AND r.rule_id=?", AlarmConfigStore::rule, id));
        if (!modules.contains(r.module)) throw new ResponseStatusException(NOT_FOUND);
        return r;
    }

    public Rule rule(String id) { return tx(c -> rule(c, id)); }
    public Template template(String id) { return tx(c -> template(c, id)); }

    public Template save(Template t) {
        return tx(c -> {
            long now = System.currentTimeMillis();
            if (t.revision == 0) {
                write(c, "INSERT INTO alarm_template(template_id,module,signal_type,content,revision,updated_at) VALUES(?,?,?,?,1,?)",
                        t.id, t.module, t.type, t.content, now);
            } else {
                Template old = template(c, t.id);
                check(old.revision, t.revision);
                if (!old.module.equals(t.module) || !old.type.equals(t.type)) throw conflict("模板类型不可更换");
                write(c, "UPDATE alarm_template SET content=?,revision=revision+1,updated_at=? WHERE template_id=? AND revision=?",
                        t.content, now, t.id, t.revision);
            }
            return template(c, t.id);
        });
    }

    private String binding(Connection c, Rule r) throws SQLException {
        if (r.templateId == null) return "";
        var t = template(c, r.templateId);
        if (!t.module.equals(r.module) || !t.type.equals(r.type)) throw conflict("模板与模块或信号类型不匹配");
        check(t.revision, r.templateRevision);
        return t.content;
    }

    public Rule save(Rule r) {
        return tx(c -> {
            binding(c, r);
            long now = System.currentTimeMillis();
            if (r.revision == 0) {
                if (!rows(c, RULES + " AND r.device_id=? AND r.loop_no=? AND r.signal_type=?", AlarmConfigStore::rule,
                        r.deviceId, r.loopNo, r.type).isEmpty()) throw conflict("该设备范围已有同类型规则，请编辑已有规则");
                write(c, """
                        INSERT INTO alarm_rule(rule_id,device_id,module,signal_type,loop_no,threshold,template_id,
                          sound_enabled,enabled,revision,updated_at) VALUES(?,?,?,?,?,?,?,?,?,1,?)
                        """, r.id, r.deviceId, r.module, r.type, r.loopNo, r.threshold, r.templateId,
                        r.sound ? 1 : 0, r.enabled ? 1 : 0, now);
            } else {
                Rule old = rule(c, r.id);
                check(old.revision, r.revision);
                if (!old.deviceId.equals(r.deviceId) || !old.module.equals(r.module) ||
                        !old.type.equals(r.type) || old.loopNo != r.loopNo) throw conflict("不能更换规则作用对象");
                write(c, """
                        UPDATE alarm_rule SET threshold=?,template_id=?,sound_enabled=?,enabled=?,revision=revision+1,
                          updated_at=? WHERE rule_id=? AND revision=?
                        """, r.threshold, r.templateId, r.sound ? 1 : 0, r.enabled ? 1 : 0, now, r.id, r.revision);
            }
            return rule(c, r.id);
        });
    }

    public void remove(boolean isRule, String id, long revision) {
        tx(c -> {
            if (isRule) {
                Rule old = rule(c, id);
                check(old.revision, revision);
                if (old.enabled) throw conflict("请先停用规则");
            } else {
                check(template(c, id).revision, revision);
                if (!rows(c, "SELECT 1 FROM alarm_rule WHERE template_id=? AND removed=0 LIMIT 1",
                        r -> true, id).isEmpty()) throw conflict("模板仍有关联规则，请先解除关联");
            }
            String key = isRule ? "rule_id" : "template_id";
            if (!rows(c, "SELECT 1 FROM alarm_snapshot WHERE " + key + "=? LIMIT 1", r -> true, id).isEmpty())
                throw conflict("历史事件已引用，需保留该配置");
            String table = isRule ? "alarm_rule" : "alarm_template";
            write(c, "UPDATE " + table + " SET removed=1,revision=revision+1,updated_at=? WHERE " + key + "=? AND revision=?",
                    System.currentTimeMillis(), id, revision);
            return null;
        });
    }

    // 判定只读取协议解码后的信号，文本没有执行能力。低于门槛仍保留原始设备告警。
    private static Policy evaluate(Rule r, String content, Signal signal, long versionNumber) {
        if (!r.enabled) return new Policy(null, null, "SIM-OPS-1", 1, "", true);
        boolean level = r.type.equals("SMOKE_LEVEL");
        int value = level ? Integer.parseInt(signal.type().substring(12)) : 1;
        boolean match = value >= r.threshold;
        String version = "SIM-OPS-1/R" + versionNumber + "/T" + r.templateRevision;
        String text = !match || content == null ? "" : content.replace("{设备}", r.deviceId)
                .replace("{范围}", r.loopNo == 0 ? "整机" : r.loopNo + " 路")
                .replace("{信号}", signal.type()).replace("{级别}", Integer.toString(value));
        return new Policy(r.id, r.templateId, version, r.threshold, text, match && r.sound);
    }

    public Policy preview(Rule draft, Signal sample) {
        return tx(c -> evaluate(draft, binding(c, draft), sample, draft.revision+1));
    }

    static Policy policy(Connection c, String device, Signal signal) throws SQLException {
        String type = signal.type().startsWith("SMOKE_LEVEL_") ? "SMOKE_LEVEL" : signal.type();
        var list = rows(c, RULES + " AND r.enabled=1 AND r.device_id=? AND r.signal_type=? AND r.loop_no=?",
                rs -> evaluate(rule(rs), rs.getString("content"), signal, rs.getLong("revision")), device, type, signal.loop());
        return list.isEmpty() ? null : list.getFirst();
    }
}
