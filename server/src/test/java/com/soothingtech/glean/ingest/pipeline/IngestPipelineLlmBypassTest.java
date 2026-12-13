package com.soothingtech.glean.ingest.pipeline;

import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.llm.LlmAvailability;
import com.soothingtech.glean.ingest.domain.IngestSourceStateRepository;
import com.soothingtech.glean.ingest.domain.MessageFragmentRepository;
import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.event.MessageIngestedOutboxPublisher;
import com.soothingtech.glean.ingest.facade.IngestResult;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import com.soothingtech.glean.ingest.spi.AdapterRegistry;
import com.soothingtech.glean.ingest.spi.MessageSourceAdapter;
import com.soothingtech.glean.ingest.storage.AttachmentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 规则未命中时：大模型启用则继续投递事件，未启用则保持原来的丢弃行为。
 */
class IngestPipelineLlmBypassTest {

    @Test
    void nonHitIsQueuedWhenLlmIsActive() {
        LlmAvailability llm = mock(LlmAvailability.class);
        UUID userId = UUID.randomUUID();
        when(llm.isActive(userId)).thenReturn(true);
        Fixture fixture = fixture(llm, userId);

        IngestResult result = fixture.service.execute(fixture.command);

        assertThat(result.prefiltered()).isFalse();
        assertThat(result.accepted()).isTrue();
        assertThat(result.reason()).isEqualTo("ACCEPTED_LLM");
        verify(fixture.outbox).enqueue(any());
    }

    @Test
    void nonHitIsDroppedWhenLlmIsInactive() {
        LlmAvailability llm = mock(LlmAvailability.class);
        UUID userId = UUID.randomUUID();
        when(llm.isActive(userId)).thenReturn(false);
        Fixture fixture = fixture(llm, userId);

        IngestResult result = fixture.service.execute(fixture.command);

        assertThat(result.prefiltered()).isFalse();
        assertThat(result.accepted()).isFalse();
        assertThat(result.reason()).isEqualTo("D1_PREFILTER_DROPPED");
        verify(fixture.outbox, never()).enqueue(any());
    }

    private static Fixture fixture(LlmAvailability llm, UUID userId) {
        AdapterRegistry adapters = mock(AdapterRegistry.class);
        ConsentFacade consent = mock(ConsentFacade.class);
        IngestSourceStateRepository sourceStates = mock(IngestSourceStateRepository.class);
        MessageFragmentRepository fragments = mock(MessageFragmentRepository.class);
        DeduplicationService deduplication = mock(DeduplicationService.class);
        RulePrefilter prefilter = mock(RulePrefilter.class);
        AttachmentService attachments = mock(AttachmentService.class);
        MessageIngestedOutboxPublisher outbox = mock(MessageIngestedOutboxPublisher.class);
        MessageSourceAdapter adapter = mock(MessageSourceAdapter.class);

        when(adapters.require(SourceType.MANUAL)).thenReturn(adapter);
        when(consent.atLeast(any(), any())).thenReturn(true);
        when(sourceStates.findByUserIdAndSourceId(any(), any())).thenReturn(Optional.empty());
        when(deduplication.checkAndAcquireFingerprint(any(), anyString()))
                .thenReturn(new DeduplicationService.DedupDecision(false, null));
        when(prefilter.evaluate(anyString()))
                .thenReturn(new RulePrefilter.PrefilterResult(false, java.util.List.of(), null, 0.0));

        IngestPipelineService service = new IngestPipelineService(
                adapters, consent, sourceStates, fragments, new TextNormalizer(),
                deduplication, prefilter, attachments, outbox, llm, new SimpleMeterRegistry());

        IngestedMessage message = new IngestedMessage(
                userId, SourceType.MANUAL, "conv", "sender",
                "今天天气不错", null, OffsetDateTime.now());
        return new Fixture(service, new IngestPipelineService.IngestCommand(message, null, Map.of()), outbox);
    }

    private record Fixture(IngestPipelineService service,
                           IngestPipelineService.IngestCommand command,
                           MessageIngestedOutboxPublisher outbox) {
    }
}
