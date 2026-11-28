package com.soothingtech.glean.ingest.storage;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.ingest.config.IngestProperties;
import com.soothingtech.glean.ingest.domain.IngestAttachmentEntity;
import com.soothingtech.glean.ingest.domain.IngestAttachmentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 附件加密存储服务（5.3.2 / 5.12.4）。
 *
 * <p>要求：
 * 1. 单文件 ≤ ingest.max_attachment_mb（默认 10 MB），超限返回 HTTP 413 + E1002；
 * 2. L1 及以上授权即可在手动/截图投递中默认留存加密图片附件；
 * 3. AES-256-GCM 按用户维度加密，记录 keyId 与 IV；
 * 4. 键格式固定为 user_id/yyyyMM/uuid.ext，支持按任务/片段级联删除与多图按索引读取。
 */
@Service
public class AttachmentService {

    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyyMM");

    private final IngestProperties properties;
    private final AttachmentStorage storage;
    private final IngestAttachmentRepository repository;
    private final SecureRandom random = new SecureRandom();

    public AttachmentService(IngestProperties properties,
                             AttachmentStorage storage,
                             IngestAttachmentRepository repository) {
        this.properties = properties;
        this.storage = storage;
        this.repository = repository;
    }

    public void validateSize(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return;
        }
        long maxBytes = Math.max(1, properties.getMaxAttachmentMb()) * 1024L * 1024L;
        if (file.getSize() > maxBytes) {
            throw new BizException(ErrorCodes.ATTACHMENT_TOO_LARGE, 413, "文件过大，请压缩后重试");
        }
    }

    @Transactional
    public IngestAttachmentEntity storeEncrypted(UUID userId, MultipartFile file) {
        validateSize(file);

        byte[] plainBytes;
        try {
            plainBytes = file.getBytes();
        } catch (IOException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "读取上传文件失败");
        }

        String ext = extractSafeExtension(file.getOriginalFilename());
        String month = OffsetDateTime.now().format(MONTH_FMT);
        String key = userId + "/" + month + "/" + UUID.randomUUID() + ext;

        byte[] iv = new byte[GCM_IV_LENGTH];
        random.nextBytes(iv);
        byte[] cipherBytes = encryptAesGcm(plainBytes, iv);
        String sha256 = sha256Hex(plainBytes);

        storage.put(key, cipherBytes);
        IngestAttachmentEntity entity = new IngestAttachmentEntity(
                userId,
                null,
                key,
                sanitizeFilename(file.getOriginalFilename()),
                file.getContentType(),
                plainBytes.length,
                properties.getStorage().getKeyId(),
                Base64.getEncoder().encodeToString(iv),
                sha256);
        return repository.save(entity);
    }

    @Transactional
    public void bindFragment(UUID userId, String attachmentKey, UUID fragmentId) {
        if (attachmentKey == null || attachmentKey.isBlank()) {
            return;
        }
        repository.findByUserIdAndAttachmentKey(userId, attachmentKey).ifPresent(entity -> {
            entity.bindFragment(fragmentId);
            repository.save(entity);
        });
    }

    public DecryptedAttachment loadForFragment(UUID userId, UUID fragmentId) {
        return loadForFragment(userId, fragmentId, 0);
    }

    public DecryptedAttachment loadForFragment(UUID userId, UUID fragmentId, int index) {
        List<IngestAttachmentEntity> entities = repository.findAllByUserIdAndFragmentIdOrderByCreatedAtAsc(userId, fragmentId);
        if (entities.isEmpty()) {
            throw new BizException(ErrorCodes.FORBIDDEN, 403, "附件不存在或无权访问");
        }
        if (index < 0 || index >= entities.size()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "附件索引超出范围");
        }
        IngestAttachmentEntity entity = entities.get(index);
        byte[] cipherBytes = storage.get(entity.getAttachmentKey());
        byte[] iv = Base64.getDecoder().decode(entity.getIvBase64());
        byte[] plainBytes = decryptAesGcm(cipherBytes, iv);
        return new DecryptedAttachment(
                entity.getOriginalFilename(),
                entity.getContentType(),
                plainBytes);
    }

    @Transactional
    public void deleteForFragment(UUID userId, UUID fragmentId) {
        var list = repository.findAllByUserIdAndFragmentIdOrderByCreatedAtAsc(userId, fragmentId);
        for (IngestAttachmentEntity entity : list) {
            storage.delete(entity.getAttachmentKey());
        }
        if (!list.isEmpty()) {
            repository.deleteAll(list);
        }
    }

    public void deleteOrphan(String attachmentKey) {
        if (attachmentKey != null && !attachmentKey.isBlank()) {
            storage.delete(attachmentKey);
        }
    }

    private byte[] encryptAesGcm(byte[] plain, byte[] iv) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, deriveAesKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            return cipher.doFinal(plain);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM 加密失败", e);
        }
    }

    private byte[] decryptAesGcm(byte[] cipherBytes, byte[] iv) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, deriveAesKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            return cipher.doFinal(cipherBytes);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM 解密失败", e);
        }
    }

    private SecretKey deriveAesKey() {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] keyBytes = sha.digest(properties.getStorage().getAesKey().getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(keyBytes, "AES");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String extractSafeExtension(String filename) {
        if (filename == null || !filename.contains(".")) {
            return ".bin";
        }
        String ext = filename.substring(filename.lastIndexOf('.')).toLowerCase(Locale.ROOT);
        if (!ext.matches("\\.[a-z0-9]{1,8}")) {
            return ".bin";
        }
        return ext;
    }

    private static String sanitizeFilename(String name) {
        if (name == null || name.isBlank()) {
            return "attachment.bin";
        }
        String clean = name.replaceAll("[\\\\/\\r\\n\\t]", "_");
        return clean.length() > 200 ? clean.substring(0, 200) : clean;
    }

    public record DecryptedAttachment(String filename, String contentType, byte[] bytes) {
    }
}
