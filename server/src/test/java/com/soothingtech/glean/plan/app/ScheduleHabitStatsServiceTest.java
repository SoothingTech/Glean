package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.plan.domain.ScheduleFeedbackLog;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 习惯统计层（0 Token）纯单测：验证时段避让/偏好、类型中位时长、DDL 提前量与同地点聚集统计。 */
class ScheduleHabitStatsServiceTest {

    @Test
    void aggregatesAvoidedPreferredWindowsDurationAndDeadlineLead() {
        UUID uid = UUID.randomUUID();
        OffsetDateTime d1 = OffsetDateTime.parse("2026-12-10T00:00:00+08:00");
        OffsetDateTime d2 = OffsetDateTime.parse("2026-12-11T00:00:00+08:00");

        // 连续两次从 17:30–18:30 移出到 16:00–16:30，且两项同在「中心图书馆」
        ScheduleFeedbackLog m1 = new ScheduleFeedbackLog(
                uid, UUID.randomUUID(), UUID.randomUUID(), ScheduleFeedbackLog.ACTION_DRAG_MOVE,
                "RETURN", "还书A", "中心图书馆",
                d1.plusHours(17).plusMinutes(30), d1.plusHours(18),
                d1.plusHours(16), d1.plusHours(16).plusMinutes(15),
                30, 15, null, null, "RULE");
        ScheduleFeedbackLog m2 = new ScheduleFeedbackLog(
                uid, UUID.randomUUID(), UUID.randomUUID(), ScheduleFeedbackLog.ACTION_DRAG_MOVE,
                "RETURN", "还书B", "中心图书馆",
                d1.plusHours(17).plusMinutes(30), d1.plusHours(18),
                d1.plusHours(16).plusMinutes(20), d1.plusHours(16).plusMinutes(35),
                30, 15, null, null, "RULE");
        // 用户把取件从 10 分钟拉长为 20 分钟
        ScheduleFeedbackLog resize = new ScheduleFeedbackLog(
                uid, UUID.randomUUID(), UUID.randomUUID(), ScheduleFeedbackLog.ACTION_RESIZE_DURATION,
                "PICKUP", "取快递", "南门驿站",
                d2.plusHours(16), d2.plusHours(16).plusMinutes(10),
                d2.plusHours(16), d2.plusHours(16).plusMinutes(20),
                10, 20, null, null, "RULE");
        // 提前 24 小时完成任务
        ScheduleFeedbackLog done = new ScheduleFeedbackLog(
                uid, UUID.randomUUID(), UUID.randomUUID(), ScheduleFeedbackLog.ACTION_TASK_DONE,
                "APPOINTMENT", "交报告", null,
                d2.plusHours(10), d2.plusHours(11),
                null, null, 60, null, d2.plusDays(1).plusHours(11), 24 * 60, "AI");

        ScheduleHabitStatsService.ScheduleHabitStats stats =
                ScheduleHabitStatsService.aggregate(List.of(m1, m2, resize, done), 4, 4);

        assertThat(stats.avoidedWindows()).anyMatch(w -> w.range().equals("17:30-18:00"));
        assertThat(stats.preferredWindows()).anyMatch(w -> w.range().startsWith("16:00"));
        assertThat(stats.avgDurationByTypeMin().get("PICKUP")).isEqualTo(20);
        assertThat(stats.avgDeadlineLeadHours()).isEqualTo(24);
        assertThat(stats.clusteredPlaces()).contains("中心图书馆");
    }
}
