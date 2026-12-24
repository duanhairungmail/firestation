package cn.firestation.storage;

import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.*;

import static cn.firestation.storage.NetworkStore.*;
import static org.springframework.http.HttpStatus.*;

/** 单站单进程。账号资料与凭据分开返回，修改账号的事务同时登记操作人。 */
@Component
public final class AccountStore {
    public record User(String account, String name, String role, String revision) {}
    public static final User ROOT = new User("admin","系统管理员","admin","builtin");
    private final SampleStore db;
    private final SecureRandom random = new SecureRandom();
    private final HexFormat hex = HexFormat.of();

    // 同一版本的会话共用一张许可。改密、换角色或删除后，下一次请求必须重新认证。
    public static final class Identity {
        private final User user;
        private volatile boolean revoked;
        public Identity(User user) { this.user = user; }
        public User user() { return user; }
        public boolean valid() { return !revoked; }
    }
    private final Map<String,Identity> active = new HashMap<>();

    public AccountStore(SampleStore db) { this.db = db; }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE,"用户数据不可用，请检查站库 12-users.sql 及授权");
    }
    private static ResponseStatusException conflict() {
        return new ResponseStatusException(CONFLICT,"账号已存在或资料已变化，请刷新用户列表后重试");
    }
    private static byte[] derive(String password, byte[] salt) {
        var spec = new PBEKeySpec(password.toCharArray(),salt,600_000,256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("站端口令验证不可用",e);
        } finally { spec.clearPassword(); }
    }
    public List<User> users() {
        try (var c = db.operationsConnection()) {
            var result = new ArrayList<User>();
            result.add(ROOT);
            result.addAll(rows(c,"SELECT account,display_name,role_code,revision FROM station_user ORDER BY account",
                    r -> new User(r.getString(1),r.getString(2),r.getString(3),r.getString(4))));
            return result;
        } catch (SQLException e) { throw unavailable(); }
    }

    public synchronized Identity authenticate(String account, String password) {
        record Credential(User user, byte[] salt, byte[] verifier) {}
        try (var c = db.operationsConnection()) {
            var entries = rows(c,"SELECT * FROM station_user WHERE account=?",r -> new Credential(
                    new User(r.getString("account"),r.getString("display_name"),r.getString("role_code"),r.getString("revision")),
                    hex.parseHex(r.getString("salt_hex")),hex.parseHex(r.getString("verifier"))), account);
            var entry = entries.isEmpty() ? null : entries.getFirst();
            var actual = derive(password,entry == null ? new byte[16] : entry.salt());
            if (entry == null || !MessageDigest.isEqual(entry.verifier(),actual)) return null;
            return active.compute(account,(key,old) -> {
                if (old != null && old.user.equals(entry.user())) return old;
                if (old != null) old.revoked = true;
                return new Identity(entry.user());
            });
        } catch (SQLException | IllegalArgumentException e) { throw unavailable(); }
    }

    public synchronized User change(String actor, String trace, String account, String name, String role,
                                    String password, String revision, boolean delete) {
        boolean create = revision == null;
        if (account == null || !account.matches("[a-z][a-z0-9_-]{0,15}") || "admin".equals(account) || account.equals(actor))
            throw new ResponseStatusException(BAD_REQUEST,"登录名须为小写字母开头的 1～16 位字母、数字、下划线或短横线，禁止修改内置账号或本人");
        if (!delete && (name == null || name.isBlank() || name.length()>48 || name.chars().anyMatch(Character::isISOControl)
                || role == null || !Set.of("admin","oper","audit").contains(role)))
            throw new ResponseStatusException(BAD_REQUEST,"请填写姓名并选择角色");
        if (!delete && (create || password != null) && (password == null || password.isBlank() || password.length()<10 || password.length()>128))
            throw new ResponseStatusException(BAD_REQUEST,"口令须为 10～128 个字符");
        if (delete && create) throw conflict();
        var next = new User(account,delete ? "" : name.strip(),role,UUID.randomUUID().toString());
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        String verifier = password == null ? null : hex.formatHex(derive(password,salt));
        try (var c = db.operationsConnection()) {
            c.setAutoCommit(false);
            try {
                if (!create && rows(c,"SELECT revision FROM station_user WHERE account=? AND revision=? FOR UPDATE",
                        r -> r.getString(1),account,revision).isEmpty()) throw conflict();
                if (delete) write(c,"DELETE FROM station_user WHERE account=? AND revision=?",account,revision);
                else if (create) write(c,"INSERT INTO station_user VALUES (?,?,?,?,?,?)",
                        account,next.name(),role,hex.formatHex(salt),verifier,next.revision());
                else if (password == null) write(c,"UPDATE station_user SET display_name=?,role_code=?,revision=? WHERE account=? AND revision=?",
                        next.name(),role,next.revision(),account,revision);
                else write(c,"UPDATE station_user SET display_name=?,role_code=?,revision=?,salt_hex=?,verifier=? WHERE account=? AND revision=?",
                        next.name(),role,next.revision(),hex.formatHex(salt),verifier,account,revision);
                MaintenanceStore.append(c,trace,"操作",actor,delete?"删除用户":create?"新增用户":password!=null?"修改用户及口令":"修改用户",
                        delete?account:account+" · "+role,200);
                c.commit();
                var old = active.remove(account);
                if (old != null) old.revoked = true;
                return next;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            if (e.getErrorCode()==1062 || "23505".equals(e.getSQLState())) throw conflict();
            throw unavailable();
        }
    }
}
