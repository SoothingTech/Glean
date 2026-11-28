package com.soothingtech.glean.ingest.storage;

import com.soothingtech.glean.ingest.config.IngestProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 本地开发与单机部署的加密附件存储实现。
 * 键格式固定为 user_id/yyyyMM/uuid.ext（5.7.3.3 第 267 行），落盘内容已是 AES-GCM 密文。
 */
@Component
public class LocalEncryptedAttachmentStorage implements AttachmentStorage {

    private static final Logger log = LoggerFactory.getLogger(LocalEncryptedAttachmentStorage.class);
    private final Path rootDir;

    public LocalEncryptedAttachmentStorage(IngestProperties properties) {
        this.rootDir = Path.of(properties.getStorage().getLocalDir()).toAbsolutePath().normalize();
    }

    @Override
    public void put(String objectKey, byte[] encryptedBytes) {
        Path target = resolveSafe(objectKey);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, encryptedBytes);
        } catch (IOException e) {
            throw new UncheckedIOException("写入加密附件失败: " + objectKey, e);
        }
    }

    @Override
    public byte[] get(String objectKey) {
        Path target = resolveSafe(objectKey);
        try {
            return Files.readAllBytes(target);
        } catch (IOException e) {
            throw new UncheckedIOException("读取加密附件失败: " + objectKey, e);
        }
    }

    @Override
    public void delete(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        Path target = resolveSafe(objectKey);
        try {
            Files.deleteIfExists(target);
        } catch (IOException e) {
            log.warn("删除加密附件失败 key={}", objectKey, e);
        }
    }

    private Path resolveSafe(String objectKey) {
        Path resolved = rootDir.resolve(objectKey + ".enc").normalize();
        if (!resolved.startsWith(rootDir)) {
            throw new IllegalArgumentException("非法附件路径: " + objectKey);
        }
        return resolved;
    }
}
