package com.soothingtech.glean.ingest.event;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.event.ConsentEventPublisher;
import com.soothingtech.glean.ingest.domain.IngestConsentWatermarkEntity;
import com.soothingtech.glean.ingest.domain.IngestConsentWatermarkRepository;
import com.soothingtech.glean.ingest.domain.IngestSourceStateEntity;
import com.soothingtech.glean.ingest.domain.IngestSourceStateRepository;
import com.soothingtech.glean.ingest.domain.SourceType;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 订阅 ConsentChanged 领域事件（5.7.3.2 / 5.7.3.3）：
 *
 * <p>1. 按 eventId 做幂等去重；
 * 2. 以 changedAt 为撤回水位，丢弃迟到的旧事件；
 * 3. 授权降级时立即断开对应机器人/通知适配器、清空群白名单与通知应用白名单缓存。
 */
@Component
public class ConsentChangedConsumer {

    public static final String GROUP_NAME = "glean-ingest-group";
    private static final String CONSUMER_NAME = "ingest-worker-1";
    private static final String EVT_IDEM_PREFIX = "ingest:evt:consent:";

    private static final Logger log = LoggerFactory.getLogger(ConsentChangedConsumer.class);

    private final StringRedisTemplate redis;
    private final IngestConsentWatermarkRepository watermarkRepository;
    private final IngestSourceStateRepository sourceStateRepository;
    private final ObjectMapper objectMapper;

    public ConsentChangedConsumer(StringRedisTemplate redis,
                                  IngestConsentWatermarkRepository watermarkRepository,
                                  IngestSourceStateRepository sourceStateRepository,
                                  ObjectMapper objectMapper) {
        this.redis = redis;
        this.watermarkRepository = watermarkRepository;
        this.sourceStateRepository = sourceStateRepository;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void ensureConsumerGroup() {
        try {
            // 若 stream 尚不存在，先尝试用 MKSTREAM 创建消费组（通过 XGROUP CREATE ... 0-0 MKSTREAM）
            redis.opsForStream().createGroup(
                    ConsentEventPublisher.STREAM_KEY, ReadOffset.from("0-0"), GROUP_NAME);
        } catch (RuntimeException e) {
            // 常见原因：消费组已存在（BUSYGROUP）或 stream 暂未创建；忽略并在消费时再兜底
            log.debug("初始化 Redis Stream 消费组状态: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 2000)
    public void pollStream() {
        try {
            List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                    Consumer.from(GROUP_NAME, CONSUMER_NAME),
                    StreamReadOptions.empty().count(20),
                    StreamOffset.create(ConsentEventPublisher.STREAM_KEY, ReadOffset.lastConsumed()));
            if (records == null || records.isEmpty()) {
                return;
            }
            for (MapRecord<String, Object, Object> record : records) {
                try {
                    handleRecord(record.getValue());
                    redis.opsForStream().acknowledge(ConsentEventPublisher.STREAM_KEY, GROUP_NAME, record.getId());
                } catch (RuntimeException ex) {
                    log.warn("处理 ConsentChanged 事件失败 recordId={}", record.getId(), ex);
                }
            }
        } catch (RuntimeException e) {
            // 如果 stream 刚由 account 创建而消费组尚未建好，补建一次
            if (e.getMessage() != null && e.getMessage().contains("NOGROUP")) {
                ensureConsumerGroup();
            }
        }
    }

    void handleRecord(Map<Object, Object> raw) {
        String eventId = str(raw.get("eventId"));
        String userIdRaw = str(raw.get("userId"));
        String toLevelRaw = str(raw.get("toLevel"));
        String scopeJson = str(raw.get("scope"));
        String changedAtRaw = str(raw.get("changedAt"));
        if (userIdRaw == null || toLevelRaw == null || changedAtRaw == null) {
            return;
        }
        UUID userId = UUID.fromString(userIdRaw);
        ConsentLevel toLevel = ConsentLevel.parse(toLevelRaw);
        OffsetDateTime changedAt = OffsetDateTime.parse(changedAtRaw);
        Map<String, Object> scope = parseScope(scopeJson);
        applyConsentChange(eventId, userId, toLevel, scope, changedAt);
    }

    @Transactional
    public boolean applyConsentChange(String eventId,
                                      UUID userId,
                                      ConsentLevel toLevel,
                                      Map<String, Object> scope,
                                      OffsetDateTime changedAt) {
        if (eventId != null && !eventId.isBlank()) {
            try {
                Boolean fresh = redis.opsForValue().setIfAbsent(EVT_IDEM_PREFIX + eventId, "1", Duration.ofHours(24));
                if (Boolean.FALSE.equals(fresh)) {
                    return false;
                }
            } catch (RuntimeException ignored) {
                // Redis 不可用时继续依赖 changedAt 水位兜底
            }
        }

        Map<String, Object> effectiveScope = sanitizeScopeForLevel(toLevel, scope);
        IngestConsentWatermarkEntity watermark = watermarkRepository.findById(userId).orElse(null);
        if (watermark == null) {
            watermarkRepository.save(new IngestConsentWatermarkEntity(userId, toLevel, effectiveScope, changedAt));
        } else {
            boolean accepted = watermark.acceptIfNewer(toLevel, effectiveScope, changedAt);
            if (!accepted) {
                log.debug("丢弃迟到的 ConsentChanged 事件 userId={} changedAt={} watermark={}",
                        userId, changedAt, watermark.getChangedAt());
                return false;
            }
            watermarkRepository.save(watermark);
        }

        syncAdapterStatesOnConsentChange(userId, toLevel);
        return true;
    }

    private void syncAdapterStatesOnConsentChange(UUID userId, ConsentLevel toLevel) {
        if (!toLevel.covers(ConsentLevel.L1)) {
            setState(userId, SourceType.MANUAL, false, "授权已关闭（L0）");
        } else {
            setState(userId, SourceType.MANUAL, true, "手动投递已就绪");
        }

        if (!toLevel.covers(ConsentLevel.L2)) {
            setState(userId, SourceType.QQ, false, "L2 授权已撤回，适配器已断开");
            setState(userId, SourceType.WECHAT, false, "L2 授权已撤回，适配器已断开");
        } else {
            ensureOnlineIfMissingOrRevoked(userId, SourceType.QQ, "OneBot 适配器已就绪");
            ensureOnlineIfMissingOrRevoked(userId, SourceType.WECHAT, "微信 iLink 适配器已就绪");
        }

        if (!toLevel.covers(ConsentLevel.L3)) {
            setState(userId, SourceType.NOTIFY, false, "L3 授权已撤回，通知感知已停止");
        } else {
            setState(userId, SourceType.NOTIFY, true, "通知上报已就绪");
        }
    }

    private void setState(UUID userId, SourceType sourceId, boolean online, String note) {
        IngestSourceStateEntity state = sourceStateRepository.findByUserIdAndSourceId(userId, sourceId)
                .orElseGet(() -> new IngestSourceStateEntity(userId, sourceId, online, note));
        state.setEnabled(online, note);
        sourceStateRepository.save(state);
    }

    private void ensureOnlineIfMissingOrRevoked(UUID userId, SourceType sourceId, String note) {
        IngestSourceStateEntity existing = sourceStateRepository.findByUserIdAndSourceId(userId, sourceId).orElse(null);
        if (existing == null) {
            sourceStateRepository.save(new IngestSourceStateEntity(userId, sourceId, true, note));
        } else if (!existing.isEnabled() && existing.getStatusNote() != null
                && existing.getStatusNote().contains("撤回")) {
            // 只恢复「因撤回而停用」的来源，绝不覆盖用户手动停用
            existing.setEnabled(true, note);
            sourceStateRepository.save(existing);
        }
    }

    private Map<String, Object> sanitizeScopeForLevel(ConsentLevel level, Map<String, Object> scope) {
        Map<String, Object> result = scope == null ? new LinkedHashMap<>() : new LinkedHashMap<>(scope);
        // 5.7.3.3：L2 撤回时清空群白名单；L3 撤回时清空通知应用白名单
        if (!level.covers(ConsentLevel.L2)) {
            result.put("qqGroups", List.of());
        }
        if (!level.covers(ConsentLevel.L3)) {
            result.put("notifyApps", List.of());
        }
        return result;
    }

    private Map<String, Object> parseScope(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
