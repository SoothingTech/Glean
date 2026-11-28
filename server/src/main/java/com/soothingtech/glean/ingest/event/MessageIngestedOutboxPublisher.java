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

    public MessageIngestedOutboxPublisher(IngestOutboxRepository outboxRepository,
                                          StringRedisTemplate redis,
                                          PlatformTransactionManager txManager) {
        this.outboxRepository = outboxRepository;
        this.redis = redis;
        this.txTemplate = new TransactionTemplate(txManager);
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
                new IngestOutboxEntity(eventId, EVENT_TYPE, STREAM_KEY, payload));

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
