package com.soothingtech.glean.view.api.dto;

import com.soothingtech.glean.plan.facade.PlanConflictView;
import com.soothingtech.glean.plan.facade.SuggestedSlotView;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 收件箱条目：任务的可展示投影，附带来源原文、发件人、地点、来源渠道、拦截原因、
 * 精确日程冲突与顺延建议（P4）以及多渠道合并来源列表（P6）。
 */
public record InboxItemView(
        UUID taskId,
        String title,
        String type,
        String status,
        double confidence,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        Map<String, Object> evidence,
        String sourceText,
        int version,
        OffsetDateTime createdAt,
        String typeLabel,
        String timePrecision,
        String degradedReason,
        String placeName,
        String placeText,
        String sender,
        String senderLabel,
        String note,
        InboxSourceView source,
        List<String> reasons,
        List<PlanConflictView> conflicts,
        List<SuggestedSlotView> suggestedSlots,
        int mergedCount,
        List<InboxMergedSourceView> mergedSources,
        String aiOptimizeStatus,
        String aiOptimizeReason,
        boolean canRestoreOriginal
) {
}
