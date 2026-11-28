package com.soothingtech.glean.ingest.app;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.UUID;

/**
 * 写接口幂等服务（5.7.3 第 49 行：Redis 键 idem:{userId}:{key}，TTL 24h，同键不同载荷返回 E5004）。
 */
@Service
public class IngestIdempotencyService {

    private static final String PREFIX = "idem:";
    private static final Duration TTL = Duration.ofHours(24);

    private final StringRedisTemplate redis;

    public IngestIdempotencyService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void check(UUID userId, String key, String payloadFingerprint) {
        if (key == null || key.isBlank()) {
            return;
        }
        String redisKey = PREFIX + userId + ":" + key.trim();
        try {
            String existing = redis.opsForValue().get(redisKey);
            if (existing == null) {
                redis.opsForValue().set(redisKey, payloadFingerprint, TTL);
                return;
            }
            if (!existing.equals(payloadFingerprint)) {
                throw new BizException(ErrorCodes.IDEMPOTENT_CONFLICT, 409, "幂等键复用但载荷不同");
            }
        } catch (BizException e) {
            throw e;
        } catch (RuntimeException ignored) {
            // Redis 不可用时不阻断主流程
        }
    }
}
