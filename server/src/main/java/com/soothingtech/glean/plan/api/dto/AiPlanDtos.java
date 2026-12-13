package com.soothingtech.glean.plan.api.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 日程安排（快速规则 / AI 智能排程 + 对话式微调 Copilot）统一前后端接口 DTO 集合。 */
public final class AiPlanDtos {

    private AiPlanDtos() {
    }

    public record PreviewRequest(
            String mode,
            String from,
            String to,
            List<UUID> excludedTaskIds,
            String instruction,
            List<UUID> mentionedTaskIds,
            List<UUID> unlockedFixedTaskIds
    ) {
        public PreviewRequest(String from, String to) {
            this(null, from, to, null, null, null, null);
        }

        public PreviewRequest(String mode, String from, String to, List<UUID> excludedTaskIds) {
            this(mode, from, to, excludedTaskIds, null, null, null);
        }

        public PreviewRequest(String mode,
                              String from,
                              String to,
                              List<UUID> excludedTaskIds,
                              String instruction,
                              List<UUID> mentionedTaskIds) {
            this(mode, from, to, excludedTaskIds, instruction, mentionedTaskIds, null);
        }
    }

    public record RefinePreviewRequest(
            String previewId,
            String instruction,
            List<UUID> lockedTaskIds,
            List<String> activeTempConstraints,
            List<UUID> mentionedTaskIds
    ) {
    }

    public record ApplyRequest(String previewId) {
    }

    public record RollbackRequest(UUID batchId) {
    }

    public record CopilotTurnView(
            String userInstruction,
            String reply,
            List<String> conflicts,
            String suggestedHabit,
            OffsetDateTime at
    ) {
        public CopilotTurnView {
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
        }
    }

    public record PoolTaskView(
            UUID taskId,
            String title,
            String taskType,
            String taskTypeLabel,
            String place,
            OffsetDateTime windowStart,
            OffsetDateTime windowEnd,
            OffsetDateTime deadline,
            int estimatedDurationMin,
            UUID currentPlanId,
            OffsetDateTime currentStart,
            OffsetDateTime currentEnd,
            String currentScheduleSource
    ) {
    }

    public record FixedEventSummaryView(
            UUID taskId,
            UUID planId,
            String title,
            String taskType,
            String taskTypeLabel,
            String place,
            OffsetDateTime start,
            OffsetDateTime end
    ) {
    }

    public record ArrangePoolResponse(
            OffsetDateTime from,
            OffsetDateTime to,
            boolean llmReady,
            List<PoolTaskView> flexibleTasks,
            List<FixedEventSummaryView> fixedEvents,
            int outOfHorizonCount,
            RollbackStatusView latestRollback
    ) {
    }

    public record UnscheduledItemView(
            UUID taskId,
            String title,
            String taskType,
            String taskTypeLabel,
            String place,
            OffsetDateTime deadline,
            String reason
    ) {
    }

    public record PreviewItemView(
            UUID taskId,
            String title,
            String taskType,
            String taskTypeLabel,
            String place,
            OffsetDateTime deadline,
            String sourceSnippet,
            UUID oldPlanId,
            OffsetDateTime oldStart,
            OffsetDateTime oldEnd,
            OffsetDateTime newStart,
            OffsetDateTime newEnd,
            String scheduleSource,
            String aiPlanReason,
            boolean changed,
            boolean newlyScheduled,
            boolean guardrailCorrected,
            List<String> matchedRules
    ) {
        public PreviewItemView {
            matchedRules = matchedRules == null ? List.of() : List.copyOf(matchedRules);
        }
    }

    public record PreviewStats(
            int totalFlexible,
            int movedCount,
            int addedCount,
            int unchangedCount,
            int correctedCount,
            int unscheduledCount,
            int excludedCount
    ) {
    }

    public record PreviewResponse(
            String previewId,
            String mode,
            String summary,
            List<String> matchedHabits,
            List<PreviewItemView> items,
            List<UnscheduledItemView> unscheduled,
            List<UUID> fixedPlanIds,
            PreviewStats stats,
            String model,
            String reply,
            List<String> tempConstraints,
            List<UUID> changedTaskIds,
            String suggestedLongTermHabit,
            List<String> conflicts,
            List<UUID> lockedTaskIds,
            List<CopilotTurnView> chatHistory
    ) {
        public PreviewResponse {
            matchedHabits = matchedHabits == null ? List.of() : List.copyOf(matchedHabits);
            items = items == null ? List.of() : List.copyOf(items);
            unscheduled = unscheduled == null ? List.of() : List.copyOf(unscheduled);
            fixedPlanIds = fixedPlanIds == null ? List.of() : List.copyOf(fixedPlanIds);
            tempConstraints = tempConstraints == null ? List.of() : List.copyOf(tempConstraints);
            changedTaskIds = changedTaskIds == null ? List.of() : List.copyOf(changedTaskIds);
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
            lockedTaskIds = lockedTaskIds == null ? List.of() : List.copyOf(lockedTaskIds);
            chatHistory = chatHistory == null ? List.of() : List.copyOf(chatHistory);
        }

        /** 兼容旧 9 参构造（无对话微调字段的规则/空预览） */
        public PreviewResponse(String previewId,
                               String mode,
                               String summary,
                               List<String> matchedHabits,
                               List<PreviewItemView> items,
                               List<UnscheduledItemView> unscheduled,
                               List<UUID> fixedPlanIds,
                               PreviewStats stats,
                               String model) {
            this(previewId, mode, summary, matchedHabits, items, unscheduled, fixedPlanIds, stats, model,
                    null, List.of(), List.of(), null, List.of(), List.of(), List.of());
        }
    }

    public record ApplyResponse(
            UUID batchId,
            String mode,
            String summary,
            int appliedCount,
            int correctedCount,
            List<PlanView> plans
    ) {
    }

    public record RollbackStatusView(
            boolean available,
            UUID batchId,
            String mode,
            String summary,
            OffsetDateTime appliedAt
    ) {
    }

    public record RollbackResponse(
            UUID batchId,
            String mode,
            int restoredCount,
            List<PlanView> plans
    ) {
    }
}
