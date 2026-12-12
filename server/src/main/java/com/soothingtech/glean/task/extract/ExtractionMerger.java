package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.task.domain.TaskType;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 规则结果与模型结果的字段级合并（#35）。
 *
 * <p>设计原则（概要设计 5.3.3）：**规则命中的字段优先，模型补齐剩余字段**。
 * 这样既保留规则的可解释性（证据区间来自原文），又用模型覆盖规则词典够不到的表述。
 */
public final class ExtractionMerger {

    private ExtractionMerger() {
    }

    public static Draft merge(Draft rule, Draft model) {
        if (model == null) {
            return rule;
        }
        if (rule == null) {
            return model;
        }

        TaskType type = rule.hasType() ? rule.type() : model.type();
        String title = rule.hasTitle() ? rule.title() : model.title();

        // 证据：先放模型，再用规则覆盖同名键 —— 规则证据一定来自原文，优先保留
        Map<String, EvidenceSpan> evidence = new LinkedHashMap<>(model.evidence());
        evidence.putAll(rule.evidence());

        Map<String, Double> parts = new LinkedHashMap<>(model.confidenceParts());
        // 规则结果优先，但 Draft.degraded 会用 0.0 表示“这个分项没产出”。
        // 若直接把 0.0 覆盖到模型结果上，模型补出的字段会被拉成 0 分，三档分流永远进不了高置信。
        rule.confidenceParts().forEach((key, value) -> {
            if (value != null && value > 0.0) {
                parts.put(key, value);
            }
        });

        boolean typeEvidenceMissing = rule.typeEvidenceMissing()
                && (type == null || !evidence.containsKey("type"));

        String degradedReason;
        if (type != null && title != null && !title.isBlank()) {
            degradedReason = null;
        } else {
            degradedReason = rule.degradedReason() != null
                    ? rule.degradedReason()
                    : model.degradedReason();
        }

        // 时间与地点同样「规则优先、模型补位」（#31 / #32）
        OffsetDateTime windowStart = rule.windowStart() != null ? rule.windowStart() : model.windowStart();
        OffsetDateTime windowEnd = rule.windowEnd() != null ? rule.windowEnd() : model.windowEnd();
        OffsetDateTime deadline = rule.deadline() != null ? rule.deadline() : model.deadline();
        TimePrecision timePrecision = rule.timePrecision() != null && !rule.timePrecision().isUnknown()
                ? rule.timePrecision()
                : model.timePrecision();
        UUID placeId = rule.placeId() != null ? rule.placeId() : model.placeId();
        String placeName = rule.placeName() != null ? rule.placeName() : model.placeName();
        // 规则未对齐到任何地点时返回 PlaceMatch.none()（非 null），不能因此把模型地点吞掉
        boolean ruleHasPlace = rule.placeMatch() != null
                && (rule.placeMatch().aligned() || rule.placeMatch().rawText() != null);
        PlaceMatch placeMatch = ruleHasPlace ? rule.placeMatch() : model.placeMatch();

        return new Draft(type, title, evidence, parts, degradedReason, typeEvidenceMissing,
                windowStart, windowEnd, deadline, timePrecision, placeId, placeName, placeMatch);
    }
}
