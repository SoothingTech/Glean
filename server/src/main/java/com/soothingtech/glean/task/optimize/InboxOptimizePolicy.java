package com.soothingtech.glean.task.optimize;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
import com.soothingtech.glean.task.config.InboxOptimizeProperties;
import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.AiOptimizeStatus;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.triage.TriagePolicy;
import org.springframework.stereotype.Component;

/**
 * 三档自动入程模式与 AI 自动优化调度策略联动。
 *
 * <ul>
 *   <li>{@link AutoScheduleMode#CONSERVATIVE}：0 自动消耗，仅走本地规则，保留手动入口</li>
 *   <li>{@link AutoScheduleMode#BALANCED}：正式待办（{@code PENDING_CONFIRM}）与所有即将自动入程事项（B1）
 *       均异步调用 AI 精修；仅对低置信/闲聊「候选（{@code CANDIDATE}）」跳过自动调用，保留手动触发入口</li>
 *   <li>{@link AutoScheduleMode#AGGRESSIVE}：全量有效消息交由 AI 优化并重算分流</li>
 * </ul>
 */
@Component
public class InboxOptimizePolicy {

    private final InboxOptimizeProperties optimizeProperties;
    private final TriageProperties triageProperties;

    public InboxOptimizePolicy(InboxOptimizeProperties optimizeProperties,
                               TriageProperties triageProperties) {
        this.optimizeProperties = optimizeProperties;
        this.triageProperties = triageProperties;
    }

    /**
     * 新建任务时判定是否需要异步触发 AI 自动优化及后续流转动作。
     *
     * @param userEditedPreviewTitle 用户是否在采集页 AI 预览框里显式手动改写过标题；
     *                               若仅点了「AI处理 → 提交采集」而未手改标题，仍应走内置精修 Skill
     */
    public AutoTriggerPlan decideOnCreate(AutoScheduleMode mode,
                                          boolean llmReady,
                                          boolean userEditedPreviewTitle,
                                          Task task,
                                          Draft draft,
                                          double ruleConfidence,
                                          TriagePolicy.Decision ruleDecision,
                                          String originText,
                                          boolean profileEnabled) {
        if (!llmReady) {
            return AutoTriggerPlan.skip("LLM_NOT_READY");
        }
        if (userEditedPreviewTitle) {
            return AutoTriggerPlan.skip("USER_EDITED_PREVIEW_TITLE");
        }
        AutoScheduleMode effective = mode == null ? AutoScheduleMode.DEFAULT : mode;
        return switch (effective) {
            case CONSERVATIVE -> AutoTriggerPlan.skip("CONSERVATIVE_ZERO_AUTO");
            case AGGRESSIVE -> new AutoTriggerPlan(true, false, true, "AGGRESSIVE_FULL_AUTO");
            case BALANCED -> decideBalanced(task, ruleDecision);
        };
    }

    /**
     * 多渠道合并挂载新消息后，判定是否触发一次异步 AI 融合优化（绝不重复触发 DONE / PENDING）。
     */
    public boolean shouldTriggerOnMerge(AutoScheduleMode mode,
                                        boolean llmReady,
                                        Task target,
                                        int mergedCount,
                                        int mergedTotalChars) {
        if (!llmReady || target == null) {
            return false;
        }
        // 已优化或正在优化中绝不重复触发
        if (target.getAiOptimizeStatus() != AiOptimizeStatus.NONE) {
            return false;
        }
        AutoScheduleMode effective = mode == null ? AutoScheduleMode.DEFAULT : mode;
        return switch (effective) {
            case CONSERVATIVE -> false;
            case AGGRESSIVE -> target.getStatus() == TaskStatus.PENDING_CONFIRM
                    || target.getStatus() == TaskStatus.CANDIDATE;
            case BALANCED -> target.getStatus() == TaskStatus.PENDING_CONFIRM;
        };
    }

    private AutoTriggerPlan decideBalanced(Task task, TriagePolicy.Decision ruleDecision) {
        TaskStatus targetStatus = ruleDecision == null ? task.getStatus() : ruleDecision.status();

        // 跳过极低置信 / 闲聊「候选」消息，避免浪费 Token（保留手动优化按钮）
        if (targetStatus == TaskStatus.CANDIDATE) {
            return AutoTriggerPlan.skip("BALANCED_SKIP_CANDIDATE");
        }

        // B1：所有即将自动入程的事项无条件先经 AI 精修标题后再写入日程
        if (targetStatus == TaskStatus.CONFIRMED) {
            if (optimizeProperties.getBalanced().isRefineAllAutoConfirm()) {
                return new AutoTriggerPlan(true, true, false, "B1_AUTO_CONFIRM_TITLE_REFINE");
            }
            return AutoTriggerPlan.skip("B1_REFINE_DISABLED");
        }

        // 所有进入 PENDING_CONFIRM 的正式待办默认全部异步触发 AI 优化，优化后仍留收件箱待人工确认
        if (targetStatus == TaskStatus.PENDING_CONFIRM) {
            return new AutoTriggerPlan(true, false, false, "BALANCED_PENDING_CONFIRM_AUTO");
        }

        return AutoTriggerPlan.skip("BALANCED_NON_INBOX_STATUS");
    }

    /**
     * 调度决策结果：
     *
     * @param shouldOptimize     是否触发异步 AI 优化
     * @param deferAutoConfirm   B1 场景：先暂存 PENDING_CONFIRM，精修标题后（或失败降级时）自动流转 CONFIRMED
     * @param aggressiveReTriage AGGRESSIVE 场景：优化完成后按全自动档重算分流（中高置信有时间无冲突自动入程）
     * @param reason             决策原因码（写入 trace 便于排查与单测断言）
     */
    public record AutoTriggerPlan(
            boolean shouldOptimize,
            boolean deferAutoConfirm,
            boolean aggressiveReTriage,
            String reason
    ) {
        public static AutoTriggerPlan skip(String reason) {
            return new AutoTriggerPlan(false, false, false, reason);
        }
    }
}
