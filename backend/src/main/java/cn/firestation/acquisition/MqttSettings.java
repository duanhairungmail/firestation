package cn.firestation.acquisition;

import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Crypt32Util;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/** 只在安装目录内保存本站服务的设置，绝不作为接口返回值。 */
record MqttSettings(String revision, boolean enabled, String address, String username, String password) {
    @Override public String toString() { return "MqttSettings[已隐藏]"; }

    static MqttSettings initial() {
        return new MqttSettings("0", false, "", "", "");
    }

    static MqttSettings read(Path file, String station) throws IOException, GeneralSecurityException {
        if (Files.notExists(file)) return initial();
        byte[] bytes = protect(Files.readAllBytes(file), false);
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (!in.readUTF().equals(station)) throw new IOException("站号不匹配");
            return new MqttSettings(in.readUTF(), in.readBoolean(), in.readUTF(), in.readUTF(), in.readUTF());
        }
    }

    void save(Path file, String station) throws IOException, GeneralSecurityException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeUTF(station);
            out.writeUTF(revision);
            out.writeBoolean(enabled);
            out.writeUTF(address);
            out.writeUTF(username);
            out.writeUTF(password);
        }
        var pending = Files.createTempFile(file.getParent(), "mqtt-", ".tmp");
        try {
            Files.write(pending, protect(bytes.toByteArray(), true));
            if (!equals(read(pending, station))) throw new IOException("MQTT 配置校验失败");
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    // Windows 与常驻站管理器一样使用当前用户 DPAPI。麒麟使用运维独立保管的随机 256 位密钥。
    private static byte[] protect(byte[] input, boolean encrypt) throws GeneralSecurityException {
        if (Platform.isWindows()) return encrypt ? Crypt32Util.cryptProtectData(input) : Crypt32Util.cryptUnprotectData(input);
        byte[] key = Base64.getDecoder().decode(System.getenv().getOrDefault("FIRE_MQTT_STORAGE_KEY", ""));
        if (key.length != 32) throw new GeneralSecurityException("请配置 FIRE_MQTT_STORAGE_KEY");
        byte[] iv = new byte[12];
        if (encrypt) new SecureRandom().nextBytes(iv);
        else {
            if (input.length < 28) throw new GeneralSecurityException();
            System.arraycopy(input, 0, iv, 0, iv.length);
        }
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        if (!encrypt) return cipher.doFinal(input, iv.length, input.length - iv.length);
        var buffer = new ByteArrayOutputStream();
        buffer.writeBytes(iv);
        buffer.writeBytes(cipher.doFinal(input));
        return buffer.toByteArray();
    }
}
