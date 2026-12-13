package com.soothingtech.glean.plan.ai;

import com.soothingtech.glean.plan.config.PlanProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 排程预览与 Copilot 多轮微调短期会话缓存（Redis 主存储，默认 TTL 30 分钟；Redis 不可用时降级本机内存缓存）。
 *
 * <p>除当前预览分配项 {@code items} 外，同时持久化视界范围、排除项、生效中的临时约束 {@code tempConstraints}、
 * 用户逐批锁定的 {@code lockedTaskIds} 以及最近最多 5 轮精简对话记录 {@code chatHistory}，支持同一
 * {@code previewId} 原位多轮微调并自动续期 TTL。
 */
@Component
public class AiSchedulePreviewStore {

    private static final Logger log = LoggerFactory.getLogger(AiSchedulePreviewStore.class);
    private static final String PREFIX = "glean:plan:ai-preview:";
    public static final int MAX_CHAT_HISTORY = 5;

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final PlanProperties properties;
    private final Map<String, LocalEntry> localFallback = new ConcurrentHashMap<>();

    public AiSchedulePreviewStore(StringRedisTemplate redis,
                                  ObjectMapper objectMapper,
                                  PlanProperties properties) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public String save(UUID userId, CachedPreview preview) {
        String previewId = UUID.randomUUID().toString();
        put(userId, previewId, preview);
        return previewId;
    }

    /** 原位更新已有预览会话并刷新 TTL（供多轮微调 /preview/refine 复用同一 previewId） */
    public void update(UUID userId, String previewId, CachedPreview preview) {
        if (userId == null || previewId == null || previewId.isBlank()) {
            return;
        }
        put(userId, previewId.trim(), preview);
    }

    private void put(UUID userId, String previewId, CachedPreview preview) {
        Duration ttl = Duration.ofMinutes(Math.max(5, properties.getAi().getPreviewTtlMinutes()));
        String redisKey = key(userId, previewId);
        try {
            redis.opsForValue().set(redisKey, objectMapper.writeValueAsString(preview), ttl);
            localFallback.remove(redisKey);
        } catch (RuntimeException e) {
            log.warn("写入排程预览 Redis 缓存失败，降级本机内存缓存 error={}", e.getClass().getSimpleName());
            localFallback.put(redisKey, new LocalEntry(preview, Instant.now().plus(ttl)));
        }
    }

    public Optional<CachedPreview> get(UUID userId, String previewId) {
        if (userId == null || previewId == null || previewId.isBlank()) {
            return Optional.empty();
        }
        String redisKey = key(userId, previewId.trim());
        try {
            String raw = redis.opsForValue().get(redisKey);
            if (raw != null && !raw.isBlank()) {
                return Optional.ofNullable(objectMapper.readValue(raw, CachedPreview.class));
            }
        } catch (RuntimeException e) {
            log.warn("读取排程预览 Redis 缓存失败 error={}", e.getClass().getSimpleName());
        }
        LocalEntry local = localFallback.get(redisKey);
        if (local == null) {
            return Optional.empty();
        }
        if (Instant.now().isAfter(local.expiresAt())) {
            localFallback.remove(redisKey);
            return Optional.empty();
        }
        return Optional.of(local.preview());
    }

    public void delete(UUID userId, String previewId) {
        if (userId == null || previewId == null || previewId.isBlank()) {
            return;
        }
        String redisKey = key(userId, previewId.trim());
        localFallback.remove(redisKey);
        try {
            redis.delete(redisKey);
        } catch (RuntimeException e) {
            log.debug("清理排程预览缓存失败: {}", e.getMessage());
        }
    }

    private static String key(UUID userId, String previewId) {
        return PREFIX + userId + ":" + previewId;
    }

    private record LocalEntry(CachedPreview preview, Instant expiresAt) {
    }

    public record CachedItem(
            UUID taskId,
            OffsetDateTime start,
            OffsetDateTime end,
            String scheduleSource,
            String aiPlanReason,
            List<String> matchedRules,
            boolean guardrailCorrected
    ) {
        public CachedItem {
            matchedRules = matchedRules == null ? List.of() : List.copyOf(matchedRules);
        }
    }

    public record ChatTurn(
            String userInstruction,
            String reply,
            List<String> conflicts,
            String suggestedHabit,
            OffsetDateTime at
    ) {
        public ChatTurn {
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
        }
    }

    public record CachedPreview(
            String mode,
            String summary,
            List<String> matchedHabits,
            List<CachedItem> items,
            int correctedCount,
            OffsetDateTime createdAt,
            OffsetDateTime horizonFrom,
            OffsetDateTime horizonTo,
            boolean filterByHorizon,
            List<UUID> excludedTaskIds,
            List<UUID> unlockedFixedTaskIds,
            List<UUID> fixedPlanIds,
            List<String> tempConstraints,
            List<UUID> lockedTaskIds,
            List<ChatTurn> chatHistory,
            String model
    ) {
        public CachedPreview {
            mode = (mode != null && "RULE".equalsIgnoreCase(mode.trim())) ? "RULE" : "AI";
            matchedHabits = matchedHabits == null ? List.of() : List.copyOf(matchedHabits);
            items = items == null ? List.of() : List.copyOf(items);
            excludedTaskIds = excludedTaskIds == null ? List.of() : List.copyOf(excludedTaskIds);
            unlockedFixedTaskIds = unlockedFixedTaskIds == null ? List.of() : List.copyOf(unlockedFixedTaskIds);
            fixedPlanIds = fixedPlanIds == null ? List.of() : List.copyOf(fixedPlanIds);
            tempConstraints = tempConstraints == null ? List.of() : List.copyOf(tempConstraints);
            lockedTaskIds = lockedTaskIds == null ? List.of() : List.copyOf(lockedTaskIds);
            if (chatHistory == null) {
                chatHistory = List.of();
            } else if (chatHistory.size() > MAX_CHAT_HISTORY) {
                chatHistory = List.copyOf(chatHistory.subList(chatHistory.size() - MAX_CHAT_HISTORY, chatHistory.size()));
            } else {
                chatHistory = List.copyOf(chatHistory);
            }
        }

        /** 兼容旧 6 参构造（无对话微调上下文的简单规则/AI 预览） */
        public CachedPreview(String mode,
                             String summary,
                             List<String> matchedHabits,
                             List<CachedItem> items,
                             int correctedCount,
                             OffsetDateTime createdAt) {
            this(mode, summary, matchedHabits, items, correctedCount, createdAt,
                    null, null, false, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null);
        }
    }
}
