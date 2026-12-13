package com.soothingtech.glean.task.ai;

import com.soothingtech.glean.task.extract.Draft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * AI 处理预览的短期缓存（Redis，30 分钟）。
 *
 * <p>预览接口生成 token，提交采集时由 {@code TaskSkeletonService} 取回并直接复用，
 * 避免预览和正式抽取各调用一次模型。Redis 不可用时 save 返回 null，提交侧退回原逻辑。
 */
@Component
public class AiPreviewStore {

    private static final Logger log = LoggerFactory.getLogger(AiPreviewStore.class);
    private static final String PREFIX = "glean:ai:preview:";
    private static final Duration TTL = Duration.ofMinutes(30);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public AiPreviewStore(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    /** @return previewId；Redis 不可用时返回 null */
    public String save(UUID userId, String text, Draft draft, boolean modelUsed, String promptVersion) {
        if (userId == null || draft == null) {
            return null;
        }
        String previewId = UUID.randomUUID().toString();
        CachedDraft cached = CachedDraft.from(hash(text), draft, modelUsed, promptVersion);
        try {
            redis.opsForValue().set(key(userId, previewId),
                    objectMapper.writeValueAsString(cached), TTL);
            return previewId;
        } catch (RuntimeException e) {
            log.warn("AI 预览缓存写入失败，提交时将回退到重新抽取 error={}",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /** 取回预览；文本哈希不匹配或缓存过期时返回 empty */
    public Optional<PreviewResult> get(UUID userId, String previewId, String text) {
        if (userId == null || previewId == null || previewId.isBlank()) {
            return Optional.empty();
        }
        try {
            String raw = redis.opsForValue().get(key(userId, previewId));
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            CachedDraft cached = objectMapper.readValue(raw, CachedDraft.class);
            if (cached == null || !hash(text).equals(cached.textHash())) {
                return Optional.empty();
            }
            return Optional.of(new PreviewResult(cached.toDraft(), cached.modelUsed()));
        } catch (RuntimeException e) {
            log.warn("AI 预览缓存读取失败，提交时将回退到重新抽取 error={}",
                    e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public record PreviewResult(Draft draft, boolean modelUsed) {
    }

    private static String key(UUID userId, String previewId) {
        return PREFIX + userId + ":" + previewId;
    }

    private static String hash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
