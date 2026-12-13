package com.soothingtech.glean.plan.ai;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.app.FreeSlotCalculator;
import com.soothingtech.glean.plan.app.RuleSchedulePlanner;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.plan.domain.Plan;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.task.facade.TaskView;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 硬校验护栏（SchedulePlanGuardrail）纯单测：
 * 验证固定日程不可移动、禁止排在 DDL 之后/过去/重叠/深夜，以及局部失效走快速规则兜底与全量失效拦截。
 */
class SchedulePlanGuardrailTest {

    private final PlanProperties properties = new PlanProperties();
    private final FreeSlotCalculator calculator = new FreeSlotCalculator(properties);
    private final RuleSchedulePlanner rulePlanner = new RuleSchedulePlanner(calculator, properties);
    private final SchedulePlanGuardrail guardrail = new SchedulePlanGuardrail(calculator, rulePlanner);

    @Test
    void keepsValidAiAssignmentAndFallsBackInvalidOneToRule() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-14T08:00:00+08:00");
        OffsetDateTime horizonEnd = now.plusDays(7);

        UUID fixedTaskId = UUID.randomUUID();
        RuleSchedulePlanner.OccupiedBlock fixedClass = new RuleSchedulePlanner.OccupiedBlock(
                fixedTaskId,
                OffsetDateTime.parse("2026-12-14T14:00:00+08:00"),
                OffsetDateTime.parse("2026-12-14T15:40:00+08:00"),
                "APPOINTMENT",
                "txt:教学楼",
                true);

        TaskView validTask = flexibleTask("取中通快递", "PICKUP",
                OffsetDateTime.parse("2026-12-14T20:00:00+08:00"), "南门菜鸟驿站");
        TaskView collidingTask = flexibleTask("图书馆还书", "RETURN",
                OffsetDateTime.parse("2026-12-14T20:00:00+08:00"), "中心图书馆");

        SchedulePlanSkill.SchedulePlanDraft draft = new SchedulePlanSkill.SchedulePlanDraft(
                "AI 规划摘要",
                List.of("课后顺路处理"),
                List.of(
                        // T1 合法：16:00–16:20（不撞固定课、在 DDL 之前、有理由）
                        new SchedulePlanSkill.RawAssignment(
                                "T1", "S1",
                                OffsetDateTime.parse("2026-12-14T16:00:00+08:00"),
                                OffsetDateTime.parse("2026-12-14T16:20:00+08:00"),
                                "下午课后顺路取件并避开饭点"),
                        // T2 违例：撞上固定课 14:00–15:40
                        new SchedulePlanSkill.RawAssignment(
                                "T2", "S1",
                                OffsetDateTime.parse("2026-12-14T14:30:00+08:00"),
                                OffsetDateTime.parse("2026-12-14T14:45:00+08:00"),
                                "错误地塞进了固定课")),
                List.of(),
                "test-model",
                "schedule/v1",
                100L);

        SchedulePlanGuardrail.GuardedSchedule result = guardrail.validate(
                now,
                horizonEnd,
                List.of(fixedClass),
                Map.of("T1", validTask, "T2", collidingTask),
                List.of(validTask, collidingTask),
                draft);

        assertThat(result.allInvalid()).isFalse();
        assertThat(result.aiAcceptedCount()).isEqualTo(1);
        assertThat(result.correctedCount()).isEqualTo(1);
        assertThat(result.assignments()).hasSize(2);

        SchedulePlanGuardrail.ValidatedAssignment a1 = result.assignments().stream()
                .filter(a -> a.taskId().equals(validTask.id())).findFirst().orElseThrow();
        assertThat(a1.scheduleSource()).isEqualTo(Plan.SOURCE_AI);
        assertThat(a1.aiPlanReason()).contains("课后顺路");
        assertThat(a1.guardrailCorrected()).isFalse();

        SchedulePlanGuardrail.ValidatedAssignment a2 = result.assignments().stream()
                .filter(a -> a.taskId().equals(collidingTask.id())).findFirst().orElseThrow();
        // 触发护栏局部降级：由快速规则兜底落位，标注 RULE 且 aiPlanReason 必须为 null
        assertThat(a2.scheduleSource()).isEqualTo(Plan.SOURCE_RULE);
        assertThat(a2.aiPlanReason()).isNull();
        assertThat(a2.guardrailCorrected()).isTrue();
        // 且绝不与固定课重叠，绝不超过 DDL
        assertThat(a2.start().isBefore(fixedClass.end()) && a2.end().isAfter(fixedClass.start())).isFalse();
        assertThat(a2.end()).isBeforeOrEqualTo(collidingTask.deadline());
    }

    @Test
    void rejectsWholePlanWhenAllAssignmentsViolateHardRules() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-14T10:00:00+08:00");
        TaskView t1 = flexibleTask("交报告", "APPOINTMENT",
                OffsetDateTime.parse("2026-12-14T15:00:00+08:00"), null);

        // 排在 DDL 之后 + 排在过去
        SchedulePlanSkill.SchedulePlanDraft badDraft = new SchedulePlanSkill.SchedulePlanDraft(
                "bad",
                List.of(),
                List.of(new SchedulePlanSkill.RawAssignment(
                        "T1", "S1",
                        OffsetDateTime.parse("2026-12-14T16:00:00+08:00"),
                        OffsetDateTime.parse("2026-12-14T17:00:00+08:00"),
                        "超截止时间")),
                List.of(),
                "test-model",
                "schedule/v1",
                50L);

        SchedulePlanGuardrail.GuardedSchedule result = guardrail.validate(
                now, now.plusDays(7), List.of(), Map.of("T1", t1), List.of(t1), badDraft);

        assertThat(result.allInvalid()).isTrue();
        assertThat(result.aiAcceptedCount()).isZero();
        assertThat(result.guardrailFlags()).anyMatch(f -> f.startsWith("AFTER_DEADLINE"));
    }

    @Test
    void enforcesStrictAvoidPeriodAndDdlSafetyBufferInAiMode() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-14T08:00:00+08:00"); // 周一
        OffsetDateTime ddl = OffsetDateTime.parse("2026-12-14T20:00:00+08:00");

        SchedulePreference base = SchedulePreference.defaults(properties);
        SchedulePreference strictPref = new SchedulePreference(
                base.activeStart(), base.activeEnd(),
                false, base.weekendActiveStart(), base.weekendActiveEnd(),
                true, "12:00", "13:30",
                true, "17:30", "19:00",
                List.of(new SchedulePreference.CustomAvoidPeriod("run", "晨跑", "09:00", "10:00", List.of(1), true)),
                true, 15, 5,
                1, 2, 60, // 截止前 60 分钟安全余量
                0, base.taskDurationsMin(),
                base.farDdlThresholdHours(), base.floatingSpreadDays(),
                15, 10, 180, 5, true,
                true); // strictAvoidInAi = true

        TaskView okTask = flexibleTask("交实验报告", "APPOINTMENT", ddl, "教学楼");
        TaskView avoidViolationTask = flexibleTask("取中通快递", "PICKUP", ddl, "南门驿站");

        SchedulePlanSkill.SchedulePlanDraft draft = new SchedulePlanSkill.SchedulePlanDraft(
                "AI 规划",
                List.of("避让晨跑"),
                List.of(
                        // T1 合法：14:00–15:00
                        new SchedulePlanSkill.RawAssignment(
                                "T1", "S2",
                                OffsetDateTime.parse("2026-12-14T14:00:00+08:00"),
                                OffsetDateTime.parse("2026-12-14T15:00:00+08:00"),
                                "下午精力充沛且避开自定义晨跑"),
                        // T2 违例：撞进自定义晨跑避让段 09:00–10:00
                        new SchedulePlanSkill.RawAssignment(
                                "T2", "S1",
                                OffsetDateTime.parse("2026-12-14T09:15:00+08:00"),
                                OffsetDateTime.parse("2026-12-14T09:35:00+08:00"),
                                "早间顺路取件")),
                List.of(), "test-model", "schedule/v1", 80L);

        SchedulePlanGuardrail.GuardedSchedule result = guardrail.validate(
                now, now.plusDays(7), List.of(),
                Map.of("T1", okTask, "T2", avoidViolationTask),
                List.of(okTask, avoidViolationTask),
                draft, strictPref);

        assertThat(result.allInvalid()).isFalse();
        assertThat(result.aiAcceptedCount()).isEqualTo(1);
        assertThat(result.correctedCount()).isEqualTo(1);
        assertThat(result.guardrailFlags()).anyMatch(f -> f.startsWith("AVOID_PERIOD"));

        SchedulePlanGuardrail.ValidatedAssignment fallback = result.assignments().stream()
                .filter(a -> a.taskId().equals(avoidViolationTask.id())).findFirst().orElseThrow();
        assertThat(fallback.guardrailCorrected()).isTrue();
        assertThat(fallback.scheduleSource()).isEqualTo(Plan.SOURCE_RULE);
        assertThat(fallback.aiPlanReason()).isNull();
        // 兜底时段必须避开 09:00–10:00 晨跑，且不晚于 19:00 (20:00 - 60min 安全余量)
        assertThat(calculator.findViolatedAvoidPeriod(fallback.start(), fallback.end(), strictPref)).isNull();
        assertThat(fallback.end()).isBeforeOrEqualTo(ddl.minusMinutes(60));
    }

    @Test
    void refinePreservesOmittedPreviousPreviewAndRespectsExplicitConflictUnscheduled() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-14T08:00:00+08:00");
        OffsetDateTime ddl = OffsetDateTime.parse("2026-12-15T18:00:00+08:00");

        TaskView movedTask = flexibleTask("预约体检", "BOOKING", ddl, "校医院");
        TaskView omittedTask = flexibleTask("取京东快递", "PICKUP", ddl, "南门驿站");
        TaskView conflictedTask = flexibleTask("提交预习报告", "APPOINTMENT",
                OffsetDateTime.parse("2026-12-14T12:00:00+08:00"), null);

        // 上一轮预览中 omittedTask 已有合法 AI 排程块 15:00–15:20
        OffsetDateTime prevStart = OffsetDateTime.parse("2026-12-14T15:00:00+08:00");
        OffsetDateTime prevEnd = OffsetDateTime.parse("2026-12-14T15:20:00+08:00");
        Map<UUID, SchedulePlanGuardrail.PreviousAssignment> prevMap = Map.of(
                omittedTask.id(),
                new SchedulePlanGuardrail.PreviousAssignment(
                        omittedTask.id(), prevStart, prevEnd, Plan.SOURCE_AI, "上轮保留的顺路取件时段", List.of(), false));

        // 模拟微调响应：只输出了 movedTask 新时段，漏写了 omittedTask，并因临时要求冲突显式将 conflictedTask 放入 unscheduled
        SchedulePlanSkill.SchedulePlanDraft draft = new SchedulePlanSkill.SchedulePlanDraft(
                "微调摘要",
                "已将体检调至周二上午，预习报告因冲突暂留待定",
                List.of("冲突直白提示"),
                List.of("今天上午不排任务"),
                true,
                null,
                List.of("「提交预习报告」今天 12:00 截止，与「今天上午不排任务」冲突"),
                List.of(new SchedulePlanSkill.RawAssignment(
                        "T1", "S2",
                        OffsetDateTime.parse("2026-12-15T09:00:00+08:00"),
                        OffsetDateTime.parse("2026-12-15T09:40:00+08:00"),
                        "按要求挪至周二上午")),
                List.of(new SchedulePlanSkill.RawUnscheduled("T3", "与「今天上午不排任务」冲突")),
                "test-model", "schedule/v1", 90L);

        SchedulePlanGuardrail.GuardedSchedule result = guardrail.validate(
                now,
                now.plusDays(7),
                List.of(),
                Map.of("T1", movedTask, "T2", omittedTask, "T3", conflictedTask),
                List.of(movedTask, omittedTask, conflictedTask),
                draft,
                SchedulePreference.defaults(properties),
                SchedulePlanGuardrail.ValidateOptions.refine(prevMap));

        assertThat(result.allInvalid()).isFalse();
        assertThat(result.correctedCount()).isZero();
        // T2（未改且被弱模型漏写）必须原样保留上轮 AI 时段与理由，而非被重置为 RULE
        SchedulePlanGuardrail.ValidatedAssignment kept = result.assignments().stream()
                .filter(a -> a.taskId().equals(omittedTask.id())).findFirst().orElseThrow();
        assertThat(kept.start()).isEqualTo(prevStart);
        assertThat(kept.end()).isEqualTo(prevEnd);
        assertThat(kept.scheduleSource()).isEqualTo(Plan.SOURCE_AI);
        assertThat(kept.aiPlanReason()).isEqualTo("上轮保留的顺路取件时段");
        assertThat(kept.guardrailCorrected()).isFalse();

        // T3（冲突声明 unscheduled）必须留在 unscheduled，严禁被规则强行硬塞
        assertThat(result.assignments().stream().noneMatch(a -> a.taskId().equals(conflictedTask.id()))).isTrue();
        assertThat(result.unscheduled()).hasSize(1);
        assertThat(result.unscheduled().get(0).taskId()).isEqualTo(conflictedTask.id());
        assertThat(result.unscheduled().get(0).reason()).contains("今天上午不排任务");
    }

    @Test
    void allowsMovingTemporarilyUnlockedFixedTaskAndPreservesDurationOnFallback() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-14T08:00:00+08:00");
        SchedulePreference pref = SchedulePreference.defaults(properties);

        // 原本 14:00–15:30（90 分钟）的固定日程
        TaskView fixedMeeting = new TaskView(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "组会讨论", "APPOINTMENT", "约定",
                OffsetDateTime.parse("2026-12-14T14:00:00+08:00"),
                OffsetDateTime.parse("2026-12-14T15:30:00+08:00"),
                null, null, null, "实验楼302", null, null,
                "MINUTE", 0.92, "SCHEDULED", Map.of(), null, 1, now, now, "NONE", null, false);
        TaskView secondUnlocked = new TaskView(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "项目评审", "APPOINTMENT", "约定",
                OffsetDateTime.parse("2026-12-14T15:30:00+08:00"),
                OffsetDateTime.parse("2026-12-14T17:10:00+08:00"),
                null, null, null, "实验楼302", null, null,
                "MINUTE", 0.92, "SCHEDULED", Map.of(), null, 1, now, now, "NONE", null, false);

        SchedulePlanSkill.SchedulePlanDraft draft = new SchedulePlanSkill.SchedulePlanDraft(
                "调整解锁固定日程",
                List.of("临时解锁改期"),
                List.of(
                        // T1 挪至原固定窗口外的 09:00–10:30（合法，应直接通过）
                        new SchedulePlanSkill.RawAssignment(
                                "T1", "S1",
                                OffsetDateTime.parse("2026-12-14T09:00:00+08:00"),
                                OffsetDateTime.parse("2026-12-14T10:30:00+08:00"),
                                "按要求将已解锁的组会挪至周一上午空档"),
                        // T2 故意落进午休段 12:15–13:55（触发护栏局部规则兜底，须保留原 100 分钟时长且移出午休）
                        new SchedulePlanSkill.RawAssignment(
                                "T2", "S1",
                                OffsetDateTime.parse("2026-12-14T12:15:00+08:00"),
                                OffsetDateTime.parse("2026-12-14T13:55:00+08:00"),
                                "落入午休应被护栏拦截")),
                List.of(), "test-model", "schedule/v1", 60L);

        // 未解锁时护栏必须拒绝
        SchedulePlanGuardrail.GuardedSchedule rejected = guardrail.validate(
                now, now.plusDays(3), List.of(),
                Map.of("T1", fixedMeeting), List.of(fixedMeeting), draft, pref,
                SchedulePlanGuardrail.ValidateOptions.initial(false));
        assertThat(rejected.allInvalid()).isTrue();
        assertThat(rejected.guardrailFlags()).anyMatch(f -> f.startsWith("FIXED_IMMUTABLE"));

        // 解锁后 T1 直接放行，T2 局部规则兜底且保留原始 100 分钟时长
        SchedulePlanGuardrail.GuardedSchedule allowed = guardrail.validate(
                now, now.plusDays(3), List.of(),
                Map.of("T1", fixedMeeting, "T2", secondUnlocked),
                List.of(fixedMeeting, secondUnlocked),
                draft, pref,
                SchedulePlanGuardrail.ValidateOptions.initial(
                        false,
                        Set.of(fixedMeeting.id(), secondUnlocked.id()),
                        Map.of(fixedMeeting.id(), Duration.ofMinutes(90),
                                secondUnlocked.id(), Duration.ofMinutes(100))));

        assertThat(allowed.allInvalid()).isFalse();
        assertThat(allowed.aiAcceptedCount()).isEqualTo(1);
        assertThat(allowed.correctedCount()).isEqualTo(1);

        SchedulePlanGuardrail.ValidatedAssignment a1 = allowed.assignments().stream()
                .filter(a -> a.taskId().equals(fixedMeeting.id())).findFirst().orElseThrow();
        assertThat(a1.scheduleSource()).isEqualTo(Plan.SOURCE_AI);
        assertThat(a1.start()).isEqualTo(OffsetDateTime.parse("2026-12-14T09:00:00+08:00"));
        assertThat(a1.end()).isEqualTo(OffsetDateTime.parse("2026-12-14T10:30:00+08:00"));

        SchedulePlanGuardrail.ValidatedAssignment a2 = allowed.assignments().stream()
                .filter(a -> a.taskId().equals(secondUnlocked.id())).findFirst().orElseThrow();
        assertThat(a2.scheduleSource()).isEqualTo(Plan.SOURCE_RULE);
        assertThat(a2.guardrailCorrected()).isTrue();
        assertThat(Duration.between(a2.start(), a2.end())).isEqualTo(Duration.ofMinutes(100));
        assertThat(calculator.findViolatedAvoidPeriod(a2.start(), a2.end(), pref)).isNull();
    }

    private static TaskView flexibleTask(String title, String type, OffsetDateTime ddl, String place) {
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        return new TaskView(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                title, type, type, null, null, ddl,
                null, null, place, null, null, "HOUR", 0.90, "CONFIRMED",
                Map.of(), null, 1, now, now, "NONE", null, false);
    }
}
