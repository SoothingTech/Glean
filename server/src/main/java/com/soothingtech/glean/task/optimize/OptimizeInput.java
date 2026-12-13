package com.soothingtech.glean.task.optimize;

import com.soothingtech.glean.task.domain.TaskType;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 传入 {@link InboxOptimizeSkill} 的完整上下文载荷（含只读来源背景、规则基线与多渠道原文）。
 */
public record OptimizeInput(
        UUID userId,
        OffsetDateTime now,
        OffsetDateTime capturedAt,
        String primarySourceText,
        List<SourceSnippet> mergedSources,
        String channelLabel,
        String conversation,
        String senderDisplay,
        RuleBaseline ruleBaseline
) {

    public OptimizeInput {
        mergedSources = mergedSources == null ? List.of() : List.copyOf(mergedSources);
    }

    /** 合并来源中的单条原始消息 */
    public record SourceSnippet(
            String channelLabel,
            String conversation,
            String sender,
            String text,
            OffsetDateTime capturedAt
    ) {
    }

    /** 规则引擎产出的当前任务字段基线 */
    public record RuleBaseline(
            String title,
            TaskType type,
            OffsetDateTime windowStart,
            OffsetDateTime windowEnd,
            OffsetDateTime deadline,
            String timePrecision,
            String placeText,
            String note,
            double confidence
    ) {
        public String taskForm() {
            if (deadline != null && windowStart == null && windowEnd == null) {
                return "DEADLINE";
            }
            if (windowStart != null || windowEnd != null) {
                return "SCHEDULE";
            }
            if (deadline != null) {
                return "DEADLINE";
            }
            return "UNSET";
        }
    }
}
