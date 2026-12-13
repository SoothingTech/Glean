package com.soothingtech.glean.task.optimize;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
import com.soothingtech.glean.task.config.InboxOptimizeProperties;
import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.AiOptimizeStatus;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.triage.TriagePolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 三档模式联动与平衡模式触发规则纯单测：
 * - 保守模式：0 自动消耗；
 * - 平衡模式：所有即将自动入程（B1）与正式待办（PENDING_CONFIRM）均自动优化，仅跳过 CANDIDATE；
 * - 全自动模式：全量托管重算分流；
 * - 仅在用户显式手改过预览标题时跳过自动覆盖；未手改的预览仍走精修。
 */
class InboxOptimizePolicyTest {

    private final InboxOptimizeProperties optimizeProps = new InboxOptimizeProperties();
    private final TriageProperties triageProps = new TriageProperties();
    private final InboxOptimizePolicy policy = new InboxOptimizePolicy(optimizeProps, triageProps);

    @Test
    void conservativeModeNeverAutoTriggers() {
        Task task = taskWith("班长提醒：明天下午3点前把实验报告交到学习通", TaskStatus.PENDING_CONFIRM, 0.72);
        InboxOptimizePolicy.AutoTriggerPlan plan = policy.decideOnCreate(
                AutoScheduleMode.CONSERVATIVE, true, false, task, null, 0.72,
                new TriagePolicy.Decision(TaskStatus.PENDING_CONFIRM, List.of("MODE_MANUAL")),
                task.getTitle(), false);

        assertThat(plan.shouldOptimize()).isFalse();
        assertThat(plan.reason()).isEqualTo("CONSERVATIVE_ZERO_AUTO");
    }

    @Test
    void balancedModeSkipsCandidateToSaveTokens() {
        Task task = taskWith("回头有空再聊一下那个事", TaskStatus.CANDIDATE, 0.45);
        InboxOptimizePolicy.AutoTriggerPlan plan = policy.decideOnCreate(
                AutoScheduleMode.BALANCED, true, false, task, null, 0.45,
                new TriagePolicy.Decision(TaskStatus.CANDIDATE, List.of("LOW_CONFIDENCE")),
                task.getTitle(), false);

        assertThat(plan.shouldOptimize()).isFalse();
        assertThat(plan.reason()).isEqualTo("BALANCED_SKIP_CANDIDATE");
    }

    @Test
    void balancedB1UnconditionallyRefinesAllAutoConfirmItemsIncludingShortTitles() {
        assertThat(optimizeProps.getBalanced().isRefineAllAutoConfirm()).isTrue();

        // 即使是短标题，即将自动入程也无条件走 B1 精修后再入程
        Task shortTitle = taskWith("下午三点开组会", TaskStatus.CONFIRMED, 0.92);
        shortTitle.setWindowStart(OffsetDateTime.parse("2026-12-14T15:00:00+08:00"));
        shortTitle.setTimePrecision("MINUTE");

        InboxOptimizePolicy.AutoTriggerPlan shortPlan = policy.decideOnCreate(
                AutoScheduleMode.BALANCED, true, false, shortTitle, null, 0.92,
                new TriagePolicy.Decision(TaskStatus.CONFIRMED, List.of()),
                "明天下午三点开组会", false);
        assertThat(shortPlan.shouldOptimize()).isTrue();
        assertThat(shortPlan.deferAutoConfirm()).isTrue();
        assertThat(shortPlan.reason()).isEqualTo("B1_AUTO_CONFIRM_TITLE_REFINE");

        // 带前缀的长通知同样走 B1 精修
        Task verbose = taskWith("借阅到期提醒：请于明天 17:00 前到中心图书馆归还《英语六级全攻略》",
                TaskStatus.CONFIRMED, 0.95);
        verbose.setDeadline(OffsetDateTime.parse("2026-12-14T17:00:00+08:00"));
        verbose.setTimePrecision("MINUTE");

        InboxOptimizePolicy.AutoTriggerPlan longPlan = policy.decideOnCreate(
                AutoScheduleMode.BALANCED, true, false, verbose, null, 0.95,
                new TriagePolicy.Decision(TaskStatus.CONFIRMED, List.of()),
                verbose.getTitle(), false);
        assertThat(longPlan.shouldOptimize()).isTrue();
        assertThat(longPlan.deferAutoConfirm()).isTrue();
        assertThat(longPlan.reason()).isEqualTo("B1_AUTO_CONFIRM_TITLE_REFINE");
    }

    @Test
    void balancedAutoOptimizesAllPendingConfirmItemsWithoutAutoConfirm() {
        // 即使置信度已达 0.88 且要素齐全，只要因冲突等原因进入 PENDING_CONFIRM，均自动优化且留收件箱待人工确认
        Task pending = taskWith("明天下午三点在会议室开会", TaskStatus.PENDING_CONFIRM, 0.88);
        pending.setWindowStart(OffsetDateTime.parse("2026-12-14T15:00:00+08:00"));
        pending.setWindowEnd(OffsetDateTime.parse("2026-12-14T15:30:00+08:00"));
        pending.setTimePrecision("MINUTE");
        pending.setPlaceText("会议室");

        InboxOptimizePolicy.AutoTriggerPlan plan = policy.decideOnCreate(
                AutoScheduleMode.BALANCED, true, false, pending, null, 0.88,
                new TriagePolicy.Decision(TaskStatus.PENDING_CONFIRM, List.of("CONFLICT")),
                pending.getTitle(), false);

        assertThat(plan.shouldOptimize()).isTrue();
        assertThat(plan.deferAutoConfirm()).isFalse();
        assertThat(plan.aggressiveReTriage()).isFalse();
        assertThat(plan.reason()).isEqualTo("BALANCED_PENDING_CONFIRM_AUTO");
    }

    @Test
    void userEditedPreviewTitleIsPreservedWhileUneditedPreviewStillRefines() {
        Task task = taskWith("用户手改的自定义标题", TaskStatus.CONFIRMED, 0.95);
        InboxOptimizePolicy.AutoTriggerPlan edited = policy.decideOnCreate(
                AutoScheduleMode.BALANCED, true, true, task, null, 0.95,
                new TriagePolicy.Decision(TaskStatus.CONFIRMED, List.of()),
                "原文", false);
        assertThat(edited.shouldOptimize()).isFalse();
        assertThat(edited.reason()).isEqualTo("USER_EDITED_PREVIEW_TITLE");
    }

    @Test
    void aggressiveModeAlwaysTriggersFullAutoReTriage() {
        Task task = taskWith("明天下午两点半开组会", TaskStatus.CONFIRMED, 0.88);
        InboxOptimizePolicy.AutoTriggerPlan plan = policy.decideOnCreate(
                AutoScheduleMode.AGGRESSIVE, true, false, task, null, 0.88,
                new TriagePolicy.Decision(TaskStatus.CONFIRMED, List.of()),
                task.getTitle(), false);

        assertThat(plan.shouldOptimize()).isTrue();
        assertThat(plan.aggressiveReTriage()).isTrue();
    }

    @Test
    void mergeTriggerRespectsDoneIdempotencyAndBalancedPendingConfirm() {
        Task pending = taskWith("还示波器", TaskStatus.PENDING_CONFIRM, 0.75);
        assertThat(policy.shouldTriggerOnMerge(AutoScheduleMode.BALANCED, true, pending, 2, 40)).isTrue();
        assertThat(policy.shouldTriggerOnMerge(AutoScheduleMode.CONSERVATIVE, true, pending, 2, 120)).isFalse();

        Task candidate = taskWith("聊一下", TaskStatus.CANDIDATE, 0.45);
        assertThat(policy.shouldTriggerOnMerge(AutoScheduleMode.BALANCED, true, candidate, 2, 120)).isFalse();

        // 已优化 DONE 的待办绝不重复触发
        pending.setAiOptimizeStatus(AiOptimizeStatus.DONE);
        assertThat(policy.shouldTriggerOnMerge(AutoScheduleMode.BALANCED, true, pending, 2, 120)).isFalse();
        assertThat(policy.shouldTriggerOnMerge(AutoScheduleMode.AGGRESSIVE, true, pending, 2, 120)).isFalse();
    }

    private static Task taskWith(String title, TaskStatus status, double conf) {
        return new Task(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                title, TaskType.APPOINTMENT, BigDecimal.valueOf(conf), status, Map.of());
    }
}
