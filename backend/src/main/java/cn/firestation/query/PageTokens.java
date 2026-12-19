package cn.firestation.query;

import cn.firestation.storage.SampleWriter.Cursor;
import cn.firestation.storage.SampleWriter.Filter;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 游标是无状态的续页位置。签名覆盖用途、筛选条件及位置，防止换设备、换时间窗
 * 或抬高首页上界。单站进程启动时生成独立密钥，重启后客户端需要重新取首页。
 * 游标不包含登录凭据，也不能替代会话。limit 仅改变每页大小，不改变结果集。
 */
final class PageTokens {
    private final SecretKey key;

    PageTokens() {
        try {
            key = KeyGenerator.getInstance("HmacSHA256").generateKey();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("无法初始化分页签名", e);
        }
    }

    private byte[] sign(String context, String position) {
        try {
            // Mac 有内部状态，不能让多个并发 HTTP 请求共用实例。
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update(context.getBytes(UTF_8));
            mac.update((byte) 0);
            return mac.doFinal(position.getBytes(UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("分页签名失败", e);
        }
    }

    String encode(String context, String position) {
        if (position == null) return null;
        return position + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sign(context, position));
    }

    String decode(String context, String token) {
        if (token == null) return "";
        int end = token.indexOf('.');
        if (end <= 0 || token.length() > 180) throw invalid();
        String position = token.substring(0, end);
        if (!MessageDigest.isEqual(encode(context, position).getBytes(UTF_8), token.getBytes(UTF_8))) throw invalid();
        return position;
    }

    // 仅序列化有界整数和规范 UUID。filter 的各字段已按台账、点表和数值范围校验。
    String history(Cursor cursor) {
        if (cursor == null) return null;
        return encode("history:" + cursor.filter(), cursor.ceiling() + "_" + cursor.receivedAt()
                + "_" + cursor.blockSeq() + "_" + cursor.sampleId());
    }

    Cursor history(Filter filter, String token) {
        if (token == null) return null;
        String[] keys = decode("history:" + filter, token).split("_");
        return new Cursor(filter, Long.parseLong(keys[0]), Long.parseLong(keys[1]), Long.parseLong(keys[2]), keys[3]);
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "游标失效或筛选条件已改变，请重新查询首页");
    }
}
