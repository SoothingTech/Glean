package com.soothingtech.glean.ingest.app;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.ingest.domain.IngestRetryEntity;
import com.soothingtech.glean.ingest.domain.IngestRetryRepository;
import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestResult;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import com.soothingtech.glean.ingest.pipeline.IngestPipelineService;
import com.soothingtech.glean.ingest.spi.AdapterRegistry;
import com.soothingtech.glean.ingest.spi.RawPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 失败重试表 ingest_retry 管理与指数退避定时调度（5.3.2 第 193 行，最多 5 次，不阻塞其他消息源）。
 */
@Service
public class IngestRetryScheduler {

    private static final Logger log = LoggerFactory.getLogger(IngestRetryScheduler.class);

    private final IngestRetryRepository retryRepository;
    private final AdapterRegistry adapterRegistry;
    private final IngestPipelineService pipeline;

    public IngestRetryScheduler(IngestRetryRepository retryRepository,
                                AdapterRegistry adapterRegistry,
                                IngestPipelineService pipeline) {
        this.retryRepository = retryRepository;
        this.adapterRegistry = adapterRegistry;
        this.pipeline = pipeline;
    }

    @Transactional
    public IngestRetryEntity enqueueFailure(UUID userId,
                                            SourceType sourceId,
                                            RawPayload payload,
                                            String errorCode,
                                            String errorMessage) {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("channel", payload.channel());
        raw.put("externalMsgId", payload.externalMsgId());
        raw.put("conversationId", payload.conversationId());
        raw.put("senderId", payload.senderId());
        raw.put("text", payload.text());
        raw.put("attachmentKey", payload.attachmentKey());
        raw.put("capturedAt", payload.capturedAt() == null ? null : payload.capturedAt().toString());
        raw.put("attributes", payload.attributes() == null ? Map.of() : payload.attributes());
        return retryRepository.save(new IngestRetryEntity(userId, sourceId, raw, errorCode, errorMessage));
    }

    @Scheduled(fixedDelay = 30000)
    public void processDueRetries() {
        List<IngestRetryEntity> due = retryRepository
                .findByStatusAndNextRetryAtLessThanEqualOrderByNextRetryAtAsc(
                        IngestRetryEntity.STATUS_PENDING, OffsetDateTime.now(), PageRequest.of(0, 20));
        for (IngestRetryEntity item : due) {
            attemptRetry(item.getId());
        }
    }

    @Transactional
    public IngestResult attemptRetry(UUID retryId) {
        IngestRetryEntity item = retryRepository.findById(retryId).orElse(null);
        if (item == null || !IngestRetryEntity.STATUS_PENDING.equals(item.getStatus())) {
            return null;
        }
        try {
            RawPayload payload = rebuildPayload(item);
            IngestedMessage parsed = adapterRegistry.require(item.getSourceId()).parse(payload);
            IngestResult result = pipeline.execute(
                    new IngestPipelineService.IngestCommand(parsed, payload.externalMsgId(), payload.attributes()));
            item.markSucceeded();
            retryRepository.save(item);
            return result;
        } catch (BizException ex) {
            item.recordFailure(ex.getCode(), ex.getMessage());
            retryRepository.save(item);
            log.warn("ingest_retry 重试失败 id={} count={}/{} code={}",
                    retryId, item.getRetryCount(), item.getMaxRetries(), ex.getCode());
            return null;
        } catch (RuntimeException ex) {
            item.recordFailure("E9000", ex.getMessage());
            retryRepository.save(item);
            log.warn("ingest_retry 重试异常 id={} count={}/{}",
                    retryId, item.getRetryCount(), item.getMaxRetries(), ex);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private RawPayload rebuildPayload(IngestRetryEntity item) {
        Map<String, Object> raw = item.getRawPayload();
        OffsetDateTime capturedAt = null;
        Object rawTime = raw.get("capturedAt");
        if (rawTime != null && !String.valueOf(rawTime).isBlank()) {
            capturedAt = OffsetDateTime.parse(String.valueOf(rawTime));
        }
        Map<String, Object> attrs = raw.get("attributes") instanceof Map<?, ?> map
                ? (Map<String, Object>) map
                : Map.of();
        return new RawPayload(
                item.getSourceId(),
                item.getUserId(),
                str(raw.get("channel")),
                str(raw.get("externalMsgId")),
                str(raw.get("conversationId")),
                str(raw.get("senderId")),
                str(raw.get("text")),
                str(raw.get("attachmentKey")),
                capturedAt,
                attrs);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
