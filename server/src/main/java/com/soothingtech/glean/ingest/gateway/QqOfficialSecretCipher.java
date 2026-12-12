package com.soothingtech.glean.ingest.gateway;

import com.soothingtech.glean.ingest.config.IngestProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * QQ 官方机器人 AppSecret 的落库加密（AES-256-GCM）。
 *
 * <p>密钥与附件加密共用 {@code glean.ingest.storage.aes-key}：SHA-256 派生 32 字节，
 * 随机 12 字节 IV 前缀拼接密文后 Base64。密文格式与附件加密不同（附件把 IV 存表），
 * 因此不能混用解码器。
 */
@Component
public class QqOfficialSecretCipher {

    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_BYTES = 32;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public QqOfficialSecretCipher(IngestProperties properties) {
        String raw = properties.getStorage().getAesKey();
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("glean.ingest.storage.aes-key 未配置，无法加密 QQ 官方 AppSecret");
        }
        this.key = new SecretKeySpec(deriveKey(raw), "AES");
    }

    public String encrypt(String plain) {
        if (plain == null) {
            throw new IllegalArgumentException("待加密内容不能为空");
        }
        try {
            byte[] iv = new byte[IV_LENGTH];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] cipherBytes = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[IV_LENGTH + cipherBytes.length];
            System.arraycopy(iv, 0, combined, 0, IV_LENGTH);
            System.arraycopy(cipherBytes, 0, combined, IV_LENGTH, cipherBytes.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("QQ 官方 AppSecret 加密失败", e);
        }
    }

    public String decrypt(String stored) {
        if (stored == null || stored.isBlank()) {
            throw new IllegalStateException("QQ 官方 AppSecret 密文为空");
        }
        try {
            byte[] combined = Base64.getDecoder().decode(stored);
            if (combined.length <= IV_LENGTH) {
                throw new IllegalStateException("QQ 官方 AppSecret 密文长度非法");
            }
            byte[] iv = new byte[IV_LENGTH];
            System.arraycopy(combined, 0, iv, 0, IV_LENGTH);
            byte[] cipherBytes = new byte[combined.length - IV_LENGTH];
            System.arraycopy(combined, IV_LENGTH, cipherBytes, 0, cipherBytes.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("QQ 官方 AppSecret 解密失败", e);
        }
    }

    /** 只暴露末四位，供界面确认 */
    public static String hint(String secret) {
        if (secret == null || secret.isBlank()) {
            return "****";
        }
        String trimmed = secret.trim();
        if (trimmed.length() <= 4) {
            return "****";
        }
        return "****" + trimmed.substring(trimmed.length() - 4);
    }

    private static byte[] deriveKey(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            byte[] keyBytes = new byte[KEY_BYTES];
            System.arraycopy(digest, 0, keyBytes, 0, KEY_BYTES);
            return keyBytes;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
