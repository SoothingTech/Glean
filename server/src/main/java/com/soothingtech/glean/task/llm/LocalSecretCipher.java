package com.soothingtech.glean.task.llm;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 本机 API Key 的 AES-256-GCM 加密。
 *
 * <p>密钥文件与配置文件同目录（默认 {@code data/llm/.secret.key}），首次使用时随机生成。
 * 它不进入数据库、不进入 Git（{@code server/data/} 已在 .gitignore），也不通过接口返回。
 */
final class LocalSecretCipher {

    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_BYTES = 32;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    LocalSecretCipher(Path keyFile) {
        this.key = new SecretKeySpec(loadOrCreateKey(keyFile), "AES");
    }

    String encrypt(String plain) {
        if (plain == null) {
            return "";
        }
        try {
            byte[] iv = new byte[IV_LENGTH];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[IV_LENGTH + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, IV_LENGTH);
            System.arraycopy(encrypted, 0, combined, IV_LENGTH, encrypted.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("本机 API Key 加密失败", e);
        }
    }

    String decrypt(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(stored);
            if (combined.length <= IV_LENGTH) {
                return null;
            }
            byte[] iv = new byte[IV_LENGTH];
            System.arraycopy(combined, 0, iv, 0, IV_LENGTH);
            byte[] encrypted = new byte[combined.length - IV_LENGTH];
            System.arraycopy(combined, IV_LENGTH, encrypted, 0, encrypted.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 密钥文件被替换/损坏时不要把老密文当成有效 Key
            return null;
        }
    }

    private static byte[] loadOrCreateKey(Path keyFile) {
        try {
            if (Files.exists(keyFile)) {
                return normalizeKey(Files.readAllBytes(keyFile));
            }
            Files.createDirectories(keyFile.getParent());
            byte[] generated = new byte[KEY_BYTES];
            new SecureRandom().nextBytes(generated);
            try {
                Files.write(keyFile, generated, StandardOpenOption.CREATE_NEW);
                restrictPermissions(keyFile);
            } catch (FileAlreadyExistsException ignored) {
                return normalizeKey(Files.readAllBytes(keyFile));
            }
            return generated;
        } catch (IOException e) {
            throw new IllegalStateException("无法读写本机 Key 文件: " + keyFile, e);
        }
    }

    /** 文件长度不足 32 字节时用 SHA-256 派生，兼容手工写入的短密钥 */
    private static byte[] normalizeKey(byte[] raw) {
        if (raw != null && raw.length >= KEY_BYTES) {
            byte[] key = new byte[KEY_BYTES];
            System.arraycopy(raw, 0, key, 0, KEY_BYTES);
            return key;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw == null ? new byte[0] : raw);
            byte[] key = new byte[KEY_BYTES];
            System.arraycopy(digest, 0, key, 0, KEY_BYTES);
            return key;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static void restrictPermissions(Path keyFile) {
        try {
            Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 没有 POSIX 权限，退化为下面的隐藏属性
        }
        try {
            Files.setAttribute(keyFile, "dos:hidden", true);
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 Windows 或文件系统不支持时忽略
        }
    }
}
