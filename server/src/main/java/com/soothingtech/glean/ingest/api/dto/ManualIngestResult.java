package com.soothingtech.glean.ingest.api.dto;

import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestResult;

import java.util.List;
import java.util.UUID;

/**
 * 手动投递返回（兼容单条 IngestResult 全部顶层字段，并支持最多 5 张图片批量投递明细）。
 */
public record ManualIngestResult(
        UUID messageId,
        boolean deduped,
        boolean prefiltered,
        boolean accepted,
        SourceType sourceId,
        String fingerprint,
        boolean truncated,
        String attachmentKey,
        List<String> matchedKeywords,
        String reason,
        int total,
        int acceptedCount,
        int dedupedCount,
        int prefilterDroppedCount,
        List<IngestResult> items
) {
    public static ManualIngestResult single(IngestResult single) {
        return new ManualIngestResult(
                single.messageId(),
                single.deduped(),
                single.prefiltered(),
                single.accepted(),
                single.sourceId(),
                single.fingerprint(),
                single.truncated(),
                single.attachmentKey(),
                single.matchedKeywords(),
                single.reason(),
                1,
                single.accepted() ? 1 : 0,
                single.deduped() ? 1 : 0,
                (!single.deduped() && !single.prefiltered()) ? 1 : 0,
                List.of(single));
    }

    public static ManualIngestResult batch(List<IngestResult> items) {
        IngestResult primary = items.get(0);
        int accepted = (int) items.stream().filter(IngestResult::accepted).count();
        int deduped = (int) items.stream().filter(IngestResult::deduped).count();
        int dropped = (int) items.stream().filter(r -> !r.deduped() && !r.prefiltered()).count();
        return new ManualIngestResult(
                primary.messageId(),
                deduped == items.size(),
                accepted > 0 || primary.prefiltered(),
                accepted > 0,
                primary.sourceId(),
                primary.fingerprint(),
                items.stream().anyMatch(IngestResult::truncated),
                primary.attachmentKey(),
                primary.matchedKeywords(),
                primary.reason(),
                items.size(),
                accepted,
                deduped,
                dropped,
                List.copyOf(items));
    }
}
