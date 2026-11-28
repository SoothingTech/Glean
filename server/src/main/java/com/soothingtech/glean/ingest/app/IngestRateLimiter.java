package com.soothingtech.glean.ingest.app;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.ingest.config.IngestProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** 采集接口限流（5.8.1 E9003，HTTP 429） */
@Service
public class IngestRateLimiter {

    private static final String PREFIX = "ingest:rate:";

    private final StringRedisTemplate redis;
    private final IngestProperties properties;

    public IngestRateLimiter(StringRedisTemplate redis, IngestProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    public void check(UUID userId) {
        int limit = Math.max(10, properties.getRateLimitPerMinute());
        long minute = Instant.now().getEpochSecond() / 60;
        String key = PREFIX + userId + ":" + minute;
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redis.expire(key, Duration.ofMinutes(2));
            }
            if (count != null && count > limit) {
                throw new BizException(ErrorCodes.RATE_LIMITED, 429, "操作过于频繁");
            }
        } catch (BizException e) {
            throw e;
        } catch (RuntimeException ignored) {
            // Redis 故障时不误拦正常请求
        }
    }
}
