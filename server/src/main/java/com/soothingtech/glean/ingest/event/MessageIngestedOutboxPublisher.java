package com.soothingtech.glean.ingest.event;

import com.soothingtech.glean.ingest.domain.IngestOutboxEntity;
import com.soothingtech.glean.ingest.domain.IngestOutboxRepository;
import com.soothingtech.glean.ingest.domain.MessageFragmentEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * MessageIngested 领域事件发布器（5.4.2 / 5.7.3.3）。
 *
 * <p>采用 Transactional Outbox：业务写库同事务落库 ingest_outbox，事务提交后立即推入
 * Redis Stream（glean:events:message_ingested），失败由定时任务兜底补发。
 */
@Component
public class MessageIngestedOutboxPublisher {

    public static final String STREAM_KEY = "glean:events:message_ingested";
    public static final String EVENT_TYPE = "MessageIngested";
    private static final int MAX_ATTEMPTS = 10;

    private static final Logger log = LoggerFactory.getLogger(MessageIngestedOutboxPublisher.class);

    private final IngestOutboxRepository outboxRepository;
    private final StringRedisTemplate redis;
    private final TransactionTemplate txTemplate;
    /** 事件流 key 可配置：测试可为每个 JVM 注入独立 key，避免上下文共用同一条流（评审 P77-2） */
    private final String streamKey;
    /** 流裁剪上限（近似），0 表示不裁剪；防止 XADD 无限增长 */
    private final long streamMaxLen;

    public MessageIngestedOutboxPublisher(IngestOutboxRepository outboxRepository,
                                          StringRedisTemplate redis,
                                          PlatformTransactionManager txManager,
                                          @org.springframework.beans.factory.annotation.Value(
                                                  "${glean.events.message-ingested-key:glean:events:message_ingested}")
                                          String streamKey,
                                          @org.springframework.beans.factory.annotation.Value(
                                                  "${glean.events.stream-maxlen:100000}")
                                          long streamMaxLen) {
        this.outboxRepository = outboxRepository;
        this.redis = redis;
        this.txTemplate = new TransactionTemplate(txManager);
        this.streamKey = streamKey;
        this.streamMaxLen = streamMaxLen;
    }

    /** 当前使用的事件流 key（消费端与测试据此对齐） */
    public String streamKey() {
        return streamKey;
    }

    /** 必须在调用方事务内执行：写本地消息表并注册提交后异步投递 */
    public UUID enqueue(MessageFragmentEntity fragment) {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", eventId.toString());
        payload.put("eventType", EVENT_TYPE);
        payload.put("messageId", fragment.getId().toString());
        payload.put("userId", fragment.getUserId().toString());
        payload.put("sourceType", fragment.getSourceId().code());
        payload.put("text", fragment.getText());
        payload.put("fingerprint", fragment.getFingerprint());
        payload.put("capturedAt", fragment.getCapturedAt().toString());

        IngestOutboxEntity entry = outboxRepository.save(
                new IngestOutboxEntity(eventId, EVENT_TYPE, streamKey, payload));

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchSingle(entry.getId());
                }
            });
        } else {
            dispatchSingle(entry.getId());
        }
        return eventId;
    }

    @Scheduled(fixedDelay = 15000)
    public void relayPending() {
        List<IngestOutboxEntity> pending = outboxRepository.findByStatusOrderByCreatedAtAsc(
                IngestOutboxEntity.STATUS_PENDING, PageRequest.of(0, 50));
        for (IngestOutboxEntity entry : pending) {
            dispatchSingle(entry.getId());
        }
    }

    public void dispatchSingle(UUID outboxId) {
        txTemplate.executeWithoutResult(status -> outboxRepository.findById(outboxId).ifPresent(entry -> {
            if (!IngestOutboxEntity.STATUS_PENDING.equals(entry.getStatus())) {
                return;
            }
            try {
                Map<String, String> streamBody = new LinkedHashMap<>();
                entry.getPayload().forEach((k, v) -> streamBody.put(k, v == null ? "" : String.valueOf(v)));
                redis.opsForStream().add(StreamRecords.mapBacked(streamBody).withStreamKey(entry.getStreamKey()));
                if (streamMaxLen > 0) {
                    // 近似裁剪：流不再无限增长（评审 P77-2）。
                    // 单独 try：裁剪失败不能把「已发出」误判成「发送失败」而重复 XADD；
                    // 注意裁剪按全局最旧淘汰、与消费进度无关，maxlen 需大于峰值积压（默认 100000）
                    try {
                        redis.opsForStream().trim(entry.getStreamKey(), streamMaxLen, true);
                    } catch (RuntimeException trimError) {
                        log.debug("事件流裁剪失败（不影响发送）: {}", trimError.getMessage());
                    }
                }
                entry.markSent();
                outboxRepository.save(entry);
            } catch (RuntimeException e) {
                log.warn("MessageIngested 推入 Redis Stream 失败 outboxId={}", outboxId, e);
                entry.markRetryFailed(e.getMessage(), MAX_ATTEMPTS);
                outboxRepository.save(entry);
            }
        }));
    }
}