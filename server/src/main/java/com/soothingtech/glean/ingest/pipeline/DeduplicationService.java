package com.soothingtech.glean.ingest.pipeline;

import com.soothingtech.glean.ingest.config.IngestProperties;
import com.soothingtech.glean.ingest.domain.MessageFragmentEntity;
import com.soothingtech.glean.ingest.domain.MessageFragmentRepository;
import com.soothingtech.glean.ingest.domain.SourceType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * 5 分钟时间窗指纹去重与机器人回调外部消息 ID 去重（5.7.3.3 第 215—216、266 行）。
 *
 * <p>主机制：Redis SETNX 5 分钟；库侧兜底：created_at >= now() - interval '5 min'。
 */
@Service
public class DeduplicationService {

    private static final String FP_PREFIX = "ingest:fp:";
    private static final String EXT_PREFIX = "ingest:ext:";

    private final StringRedisTemplate redis;
    private final MessageFragmentRepository fragmentRepository;
    private final IngestProperties properties;

    public DeduplicationService(StringRedisTemplate redis,
                                MessageFragmentRepository fragmentRepository,
                                IngestProperties properties) {
        this.redis = redis;
        this.fragmentRepository = fragmentRepository;
        this.properties = properties;
    }

    public Optional<MessageFragmentEntity> findExternalDuplicate(UUID userId,
                                                                 SourceType sourceId,
                                                                 String externalMsgId) {
        if (externalMsgId == null || externalMsgId.isBlank()) {
            return Optional.empty();
        }
        String key = EXT_PREFIX + userId + ":" + sourceId.code() + ":" + externalMsgId.trim();
        String cachedId = safeGet(key);
        if (cachedId != null) {
            try {
                Optional<MessageFragmentEntity> hit = fragmentRepository.findByIdAndUserId(UUID.fromString(cachedId), userId);
                if (hit.isPresent()) {
                    return hit;
                }
            } catch (IllegalArgumentException ignored) {
                // ignore malformed cached uuid
            }
        }
        Optional<MessageFragmentEntity> fromDb =
                fragmentRepository.findByUserIdAndSourceIdAndExternalMsgId(userId, sourceId, externalMsgId.trim());
        fromDb.ifPresent(f -> rememberExternalId(userId, sourceId, externalMsgId, f.getId()));
        return fromDb;
    }

    public void rememberExternalId(UUID userId, SourceType sourceId, String externalMsgId, UUID fragmentId) {
        if (externalMsgId == null || externalMsgId.isBlank() || fragmentId == null) {
            return;
        }
        String key = EXT_PREFIX + userId + ":" + sourceId.code() + ":" + externalMsgId.trim();
        safeSet(key, fragmentId.toString(), Duration.ofHours(24));
    }

    /**
     * 尝试占用 5 分钟指纹去重窗口；若已被占用返回已有片段（若有）。
     */
    public DedupDecision checkAndAcquireFingerprint(UUID userId, String fingerprint) {
        Duration window = Duration.ofMinutes(Math.max(1, properties.getDedupWindowMinutes()));
        OffsetDateTime cutoff = OffsetDateTime.now().minus(window);
        String redisKey = FP_PREFIX + userId + ":" + fingerprint;

        Boolean acquired = null;
        try {
            acquired = redis.opsForValue().setIfAbsent(redisKey, "pending", window);
        } catch (RuntimeException ignored) {
            // Redis 不可用时无缝退化到库侧时间窗查询
        }

        if (Boolean.FALSE.equals(acquired)) {
            Optional<MessageFragmentEntity> existing = fragmentRepository
                    .findFirstByUserIdAndFingerprintAndCreatedAtAfterOrderByCreatedAtDesc(userId, fingerprint, cutoff);
            return new DedupDecision(true, existing.map(MessageFragmentEntity::getId).orElse(null));
        }

        Optional<MessageFragmentEntity> dbExisting = fragmentRepository
                .findFirstByUserIdAndFingerprintAndCreatedAtAfterOrderByCreatedAtDesc(userId, fingerprint, cutoff);
        if (dbExisting.isPresent()) {
            UUID existingId = dbExisting.get().getId();
            safeSet(redisKey, existingId.toString(), window);
            return new DedupDecision(true, existingId);
        }

        return new DedupDecision(false, null);
    }

    public void bindFingerprintMessage(UUID userId, String fingerprint, UUID messageId) {
        Duration window = Duration.ofMinutes(Math.max(1, properties.getDedupWindowMinutes()));
        safeSet(FP_PREFIX + userId + ":" + fingerprint, messageId.toString(), window);
    }

    public void releaseFingerprint(UUID userId, String fingerprint) {
        if (userId == null || fingerprint == null) {
            return;
        }
        try {
            redis.delete(FP_PREFIX + userId + ":" + fingerprint);
        } catch (RuntimeException ignored) {
            // best effort
        }
    }

    private String safeGet(String key) {
        try {
            return redis.opsForValue().get(key);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void safeSet(String key, String value, Duration ttl) {
        try {
            redis.opsForValue().set(key, value, ttl);
        } catch (RuntimeException ignored) {
            // best effort
        }
    }

    public record DedupDecision(boolean duplicate, UUID existingMessageId) {
    }
}
