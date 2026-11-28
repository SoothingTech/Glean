package com.soothingtech.glean.ingest.facade.impl;

import com.soothingtech.glean.ingest.app.IngestIdempotencyService;
import com.soothingtech.glean.ingest.facade.IdempotencyKey;
import com.soothingtech.glean.ingest.facade.IngestFacade;
import com.soothingtech.glean.ingest.facade.IngestResult;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import com.soothingtech.glean.ingest.pipeline.IngestPipelineService;
import com.soothingtech.glean.ingest.pipeline.TextNormalizer;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class IngestFacadeImpl implements IngestFacade {

    private final IngestPipelineService pipeline;
    private final IngestIdempotencyService idempotency;

    public IngestFacadeImpl(IngestPipelineService pipeline, IngestIdempotencyService idempotency) {
        this.pipeline = pipeline;
        this.idempotency = idempotency;
    }

    @Override
    public IngestResult ingest(IngestedMessage message, IdempotencyKey key) {
        if (key != null && key.isPresent() && message != null && message.userId() != null) {
            String fp = TextNormalizer.sha256Hex(
                    (message.sourceId() == null ? "" : message.sourceId().code())
                            + "|" + (message.conversationId() == null ? "" : message.conversationId())
                            + "|" + (message.senderId() == null ? "" : message.senderId())
                            + "|" + (message.text() == null ? "" : message.text()));
            idempotency.check(message.userId(), key.value(), fp);
        }
        return pipeline.execute(new IngestPipelineService.IngestCommand(message, null, Map.of()));
    }
}
