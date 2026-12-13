package com.soothingtech.glean.task.optimize;

import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.TimePrecision;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 后端硬校验护栏纯单测：凭证防丢失、字段级只增不减、格式红线、信息库置信度封顶与只读边界。
 */
class InboxOptimizeGuardrailTest {

    private static final OffsetDateTime BASIS = OffsetDateTime.parse("2026-12-13T15:00:00+08:00");
    private final InboxOptimizeGuardrail guardrail = new InboxOptimizeGuardrail(null, new TriageProperties());

    @Test
    void appendsLostPickupCodeAndMeetingIdToNote() {
        Task task = baseTask("【菜鸟驿站】取快递", TaskType.PICKUP);
        String source = "【菜鸟驿站】中通快递已到南门菜鸟驿站，取件码 5-2-4088；顺便明晚会议号 834-920-115，入会密码 2026";
        OptimizeDraft aiDroppedCreds = new OptimizeDraft(
                "取中通快递",
                OptimizeDraft.TaskForm.DEADLINE,
                TaskType.PICKUP,
                null,
                null,
                OffsetDateTime.parse("2026-12-14T20:00:00+08:00"),
                TimePrecision.MINUTE,
                "南门菜鸟驿站",
                "尽快领取，逾期退回",
                0.92,
                Map.of("c_type", 0.95, "c_title", 0.95, "c_time", 0.95, "c_place", 0.90),
                Set.of(),
                "精简快递标题",
                "test-model",
                "optimize/v1",
                120);

        InboxOptimizeGuardrail.GuardedResult res = guardrail.validate(task, aiDroppedCreds, List.of(source), BASIS);

        assertThat(res.guardrailFlags()).contains("CREDENTIAL_APPENDED");
        assertThat(res.note()).contains("5-2-4088");
        assertThat(res.note()).contains("834-920-115");
        assertThat(res.note()).contains("2026");
    }

    @Test
    void protectsValidRuleTimeAndPlaceWhenAiReturnsNullOrBogusValues() {
        Task task = baseTask("明晚20:00前交实验报告", TaskType.APPOINTMENT);
        OffsetDateTime ruleDeadline = OffsetDateTime.parse("2026-12-14T20:00:00+08:00");
        task.setDeadline(ruleDeadline);
        task.setTimePrecision("MINUTE");
        task.setPlaceText("超星学习通");
        task.setNote("原备注：附 PDF");

        // AI 返回非法年份（2021）且清空地点与备注
        OptimizeDraft bogusAi = new OptimizeDraft(
                "提交实验报告",
                OptimizeDraft.TaskForm.DEADLINE,
                TaskType.APPOINTMENT,
                null,
                null,
                OffsetDateTime.parse("2021-01-01T10:00:00+08:00"),
                TimePrecision.MINUTE,
                null,
                null,
                0.88,
                Map.of("c_type", 0.9, "c_title", 0.9),
                Set.of(),
                "优化标题",
                "test-model",
                "optimize/v1",
                90);

        InboxOptimizeGuardrail.GuardedResult res = guardrail.validate(
                task, bogusAi, List.of("明晚20:00前在超星学习通交实验报告"), BASIS);

        assertThat(res.deadline()).isEqualTo(ruleDeadline);
        assertThat(res.timePrecision()).isEqualTo(TimePrecision.MINUTE);
        assertThat(res.placeText()).isEqualTo("超星学习通");
        assertThat(res.note()).isEqualTo("原备注：附 PDF");
        assertThat(res.guardrailFlags()).contains("TIME_INVALID_PROTECTED", "PLACE_PROTECTED", "NOTE_PROTECTED");
    }

    @Test
    void enforcesTitleCategoryRedlinesAndProfileConfidenceCap() {
        Task task = baseTask("去校医院复查", TaskType.BOOKING);
        String overLongTitle = "这是一个超过六十个字符限制的极长且冗长啰嗦而且完全不符合标题规范的输出标题用于验证后端红线自动回退到规则标题的能力测试文本";

        OptimizeDraft badFormat = new OptimizeDraft(
                overLongTitle,
                OptimizeDraft.TaskForm.UNSET,
                null, // 分类越界/缺失
                null,
                null,
                null,
                TimePrecision.UNKNOWN,
                "南校区校医院二楼",
                null,
                0.90,
                Map.of("c_type", 0.90, "c_title", 0.90, "c_place", 0.95),
                Set.of("place"),
                null,
                "test-model",
                "optimize/v1",
                80);

        InboxOptimizeGuardrail.GuardedResult res = guardrail.validate(
                task, badFormat, List.of("回头去校医院复查"), BASIS);

        assertThat(res.title()).isEqualTo("去校医院复查");
        assertThat(res.type()).isEqualTo(TaskType.BOOKING);
        assertThat(res.confidenceParts().get("c_place")).isLessThanOrEqualTo(0.60);
        assertThat(res.optimizeReason()).isNotBlank();
        assertThat(res.guardrailFlags()).contains("TITLE_FALLBACK", "CATEGORY_FALLBACK", "PROFILE_CONFIDENCE_CAPPED");
    }

    @Test
    void enforcesScheduleAndDeadlineMutualExclusivity() {
        Task task = baseTask("下午两点半开组会", TaskType.APPOINTMENT);
        OffsetDateTime start = OffsetDateTime.parse("2026-12-14T14:30:00+08:00");
        // 模型误同时填了 windowStart 和 deadline，且漏填 windowEnd
        OptimizeDraft mixed = new OptimizeDraft(
                "参加项目组会",
                OptimizeDraft.TaskForm.SCHEDULE,
                TaskType.APPOINTMENT,
                start,
                null,
                OffsetDateTime.parse("2026-12-14T18:00:00+08:00"),
                TimePrecision.MINUTE,
                "会议室302",
                null,
                0.95,
                Map.of("c_type", 0.95, "c_title", 0.95, "c_time", 0.95, "c_place", 0.90),
                Set.of(),
                "精修会议标题",
                "test-model",
                "optimize/v1",
                100);

        InboxOptimizeGuardrail.GuardedResult res = guardrail.validate(
                task, mixed, List.of("明天下午两点半会议室302开组会"), BASIS);

        assertThat(res.windowStart()).isEqualTo(start);
        assertThat(res.windowEnd()).isEqualTo(start.plusMinutes(30));
        assertThat(res.deadline()).isNull();
    }

    private static Task baseTask(String title, TaskType type) {
        return new Task(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                title, type, BigDecimal.valueOf(0.75), TaskStatus.PENDING_CONFIRM, Map.of());
    }
}
