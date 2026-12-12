package com.soothingtech.glean.task.ai;

import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.extract.EvidenceSpan;
import com.soothingtech.glean.task.extract.PlaceMatch;
import com.soothingtech.glean.task.extract.TimePrecision;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * AI 处理预览的可缓存快照。
 *
 * <p>只保存抽取结果，不保存原文；{@code textHash} 用于确认提交文本与预览文本一致。
 */
public record CachedDraft(
        String textHash,
        String type,
        String title,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        String timePrecision,
        UUID placeId,
        String placeName,
        String placeText,
        Map<String, Double> confidenceParts,
        Map<String, CachedEvidence> evidence,
        String degradedReason,
        boolean typeEvidenceMissing,
        boolean modelUsed,
        String promptVersion
) {

    public record CachedEvidence(int start, int end, String text) {
    }

    public static CachedDraft from(String textHash, Draft draft, boolean modelUsed, String promptVersion) {
        Map<String, CachedEvidence> cachedEvidence = new LinkedHashMap<>();
        draft.evidence().forEach((key, span) -> {
            if (span != null) {
                cachedEvidence.put(key, new CachedEvidence(span.start(), span.end(), span.text()));
            }
        });
        String placeText = draft.placeName();
        if ((placeText == null || placeText.isBlank()) && draft.placeMatch() != null) {
            placeText = draft.placeMatch().rawText();
        }
        return new CachedDraft(
                textHash,
                draft.type() == null ? null : draft.type().code(),
                draft.title(),
                draft.windowStart(),
                draft.windowEnd(),
                draft.deadline(),
                draft.timePrecision().code(),
                draft.placeId(),
                draft.placeName(),
                placeText,
                new LinkedHashMap<>(draft.confidenceParts()),
                cachedEvidence,
                draft.degradedReason(),
                draft.typeEvidenceMissing(),
                modelUsed,
                promptVersion);
    }

    public Draft toDraft() {
        Map<String, EvidenceSpan> spans = new LinkedHashMap<>();
        if (evidence != null) {
            evidence.forEach((key, value) -> {
                if (value != null) {
                    spans.put(key, new EvidenceSpan(value.start(), value.end(), value.text()));
                }
            });
        }
        TaskType taskType = TaskType.fromCode(type);
        TimePrecision precision = TimePrecision.fromCode(timePrecision);
        double placeConfidence = confidenceParts == null
                ? 0.0
                : confidenceParts.getOrDefault("c_place", 0.0);
        PlaceMatch placeMatch = placeId == null && (placeText == null || placeText.isBlank())
                ? PlaceMatch.none()
                : new PlaceMatch(
                        placeId,
                        placeName,
                        List.of(),
                        placeConfidence,
                        placeText == null || placeText.isBlank()
                                ? Map.of()
                                : Map.<String, Object>of("text", placeText),
                        placeId == null ? PlaceMatch.MatchKind.MISS : PlaceMatch.MatchKind.UNIQUE);
        return new Draft(
                taskType,
                title,
                spans,
                confidenceParts == null ? Map.of() : confidenceParts,
                degradedReason,
                typeEvidenceMissing,
                windowStart,
                windowEnd,
                deadline,
                precision,
                placeId,
                placeName,
                placeMatch);
    }
}
