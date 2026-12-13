package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.task.facade.TaskView;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 升级版「快速规则排程」纯单测：覆盖四条核心确定性规则
 * （作息严格避让、远期 DDL 分散、同地点相邻聚合、跨块 10–15 分钟缓冲间隙）。
 */
class RuleSchedulePlannerTest {

    private final PlanProperties properties = new PlanProperties();
    private final FreeSlotCalculator calculator = new FreeSlotCalculator(properties);
    private final RuleSchedulePlanner planner = new RuleSchedulePlanner(calculator, properties);

    @Test
    void strictlyAvoidsLunchDinnerAndNightForFlexibleTasks() {
        // 设为明天 12:05（正值午休开始后），有一个近 4 小时截止的普通取件任务
        OffsetDateTime now = OffsetDateTime.parse("2026-12-14T12:05:00+08:00");
        TaskView lunchEraTask = task("取快递", "PICKUP", null, null,
                now.plusHours(5), "MINUTE", "南门驿站", null);
        // 还有一个在 17:35 之后的晚饭期间任务
        OffsetDateTime dinnerNow = OffsetDateTime.parse("2026-12-14T17:35:00+08:00");
        TaskView dinnerEraTask = task("交水电费", "PAYMENT", null, null,
                dinnerNow.plusHours(4), "MINUTE", null, null);

        RuleSchedulePlanner.Placement p1 = planner.placeSingle(lunchEraTask, now, List.of(), now.plusDays(7), null);
        assertThat(p1).isNotNull();
        // 严格避开 12:00–13:30 午休，最早落到 13:30
        assertThat(p1.start().toLocalTime()).isAfterOrEqualTo(LocalTime.of(13, 30));

        RuleSchedulePlanner.Placement p2 = planner.placeSingle(dinnerEraTask, dinnerNow, List.of(), dinnerNow.plusDays(7), null);
        assertThat(p2).isNotNull();
        // 严格避开 17:30–19:00 晚饭，最早落到 19:00
        assertThat(p2.start().toLocalTime()).isAfterOrEqualTo(LocalTime.of(19, 0));

        // 仅当任务自带显式窄窗口恰好落在午休段内时才允许放入
        OffsetDateTime explicitStart = OffsetDateTime.parse("2026-12-14T12:15:00+08:00");
        TaskView explicitLunchTask = task("食堂窗口取餐", "PICKUP", explicitStart, explicitStart.plusMinutes(30),
                null, "MINUTE", "一食堂", null);
        RuleSchedulePlanner.Placement p3 = planner.placeSingle(explicitLunchTask, now, List.of(), now.plusDays(7), null);
        assertThat(p3).isNotNull();
        assertThat(p3.start()).isEqualTo(explicitStart);
    }

    @Test
    void spreadsFarFutureDeadlineToOneOrTwoDaysBeforeDdl() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-14T09:00:00+08:00"); // 周一
        OffsetDateTime farDdl = OffsetDateTime.parse("2026-12-20T20:00:00+08:00"); // 周日（6 天后）
        TaskView farTask = task("提交实验报告", "APPOINTMENT", null, null, farDdl, "HOUR", null, null);

        Map<UUID, RuleSchedulePlanner.Placement> result = planner.planBatch(
                List.of(farTask), List.of(), now, now.plusDays(14));

        RuleSchedulePlanner.Placement placed = result.get(farTask.id());
        assertThat(placed).isNotNull();
        // 严禁硬塞进今天（12-14），应分散到截止日前 1–2 天（12-18 或 12-19）
        assertThat(placed.start().toLocalDate()).isAfterOrEqualTo(farDdl.toLocalDate().minusDays(2));
        assertThat(placed.end()).isBeforeOrEqualTo(farDdl);
    }

    @Test
    void clustersSamePlaceTasksConsecutivelyAndKeepsInterBlockBufferForDifferentPlaces() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-14T09:00:00+08:00");
        OffsetDateTime ddl = now.plusHours(10);

        TaskView lib1 = task("还高数教材", "RETURN", null, null, ddl, "HOUR", "中心图书馆", null);
        TaskView lib2 = task("借编译原理", "PICKUP", null, null, ddl.plusHours(2), "HOUR", "中心图书馆", null);
        TaskView post = task("取中通快递", "PICKUP", null, null, ddl, "HOUR", "南门菜鸟驿站", null);

        Map<UUID, RuleSchedulePlanner.Placement> result = planner.planBatch(
                List.of(lib1, post, lib2), List.of(), now, now.plusDays(7));

        RuleSchedulePlanner.Placement pLib1 = result.get(lib1.id());
        RuleSchedulePlanner.Placement pLib2 = result.get(lib2.id());
        RuleSchedulePlanner.Placement pPost = result.get(post.id());

        assertThat(pLib1).isNotNull();
        assertThat(pLib2).isNotNull();
        assertThat(pPost).isNotNull();

        // 同在「中心图书馆」的两件事安排在同一天紧密相邻（组内间隙 <= 5 分钟）
        assertThat(pLib1.start().toLocalDate()).isEqualTo(pLib2.start().toLocalDate());
        long samePlaceGap = gapMinutes(pLib1, pLib2);
        assertThat(samePlaceGap).isBetween(0L, 5L);

        // 不同地点（中心图书馆 vs 南门菜鸟驿站）之间至少保留 10–15 分钟缓冲间隙
        long diffPlaceGap1 = gapMinutes(pLib1, pPost);
        long diffPlaceGap2 = gapMinutes(pLib2, pPost);
        assertThat(Math.min(diffPlaceGap1, diffPlaceGap2)).isGreaterThanOrEqualTo(15L);
    }

    @Test
    void respectsCustomAvoidPeriodWeekendWindowDailyCapAndCustomDurations() {
        // 2026-12-19 是周六（ISO dayOfWeek = 6）
        OffsetDateTime saturdayMorning = OffsetDateTime.parse("2026-12-19T08:10:00+08:00");
        OffsetDateTime ddl = OffsetDateTime.parse("2026-12-20T21:00:00+08:00");

        SchedulePreference base = SchedulePreference.defaults(properties);
        SchedulePreference custom = new SchedulePreference(
                base.activeStart(),
                base.activeEnd(),
                true,
                "10:00",
                "21:00",
                base.avoidLunch(),
                base.lunchStart(),
                base.lunchEnd(),
                base.avoidDinner(),
                base.dinnerStart(),
                base.dinnerEnd(),
                List.of(new SchedulePreference.CustomAvoidPeriod(
                        "gym", "健身", "10:00", "11:30", List.of(6, 7), true)),
                true,
                20,
                5,
                1,
                2,
                60,
                40, // 单日弹性上限 40 分钟
                Map.of("PICKUP", 30, "PAYMENT", 20, "BOOKING", 30, "RETURN", 20, "APPOINTMENT", 60),
                base.farDdlThresholdHours(),
                base.floatingSpreadDays(),
                15,
                10,
                180,
                5,
                true,
                true);

        TaskView t1 = task("取快递包裹", "PICKUP", null, null, ddl, "HOUR", "南门驿站", null);
        TaskView t2 = task("缴校园网费", "PAYMENT", null, null, ddl.plusHours(1), "HOUR", null, null);

        RuleSchedulePlanner.BatchPlanResult detailed = planner.planBatchDetailed(
                List.of(t1, t2), List.of(), saturdayMorning, saturdayMorning.plusDays(7), custom);

        RuleSchedulePlanner.DetailedPlacement p1 = detailed.placements().get(t1.id());
        RuleSchedulePlanner.DetailedPlacement p2 = detailed.placements().get(t2.id());
        assertThat(p1).isNotNull();
        assertThat(p2).isNotNull();

        // 周六 10:00 起床 + 10:00–11:30 自定义健身避让，故首块最早落到 11:30，且 PICKUP 时长为自定义的 30 分钟
        assertThat(p1.start().toLocalDate()).isEqualTo(saturdayMorning.toLocalDate());
        assertThat(p1.start().toLocalTime()).isAfterOrEqualTo(LocalTime.of(11, 30));
        assertThat(Duration.between(p1.start(), p1.end()).toMinutes()).isEqualTo(30L);
        assertThat(p1.matchedRules()).isNotEmpty();

        // 单日弹性上限 40 分钟，30 + 20 = 50 > 40，因此第二条自动推迟到周日
        assertThat(p2.start().toLocalDate()).isEqualTo(saturdayMorning.toLocalDate().plusDays(1));
        assertThat(Duration.between(p2.start(), p2.end()).toMinutes()).isEqualTo(20L);
    }

    @Test
    void movesTemporarilyUnlockedFixedTaskWhilePreservingOriginalDuration() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-14T08:00:00+08:00");
        SchedulePreference pref = SchedulePreference.defaults(properties);

        // 原本 12:00–13:30（90 分钟）落在午休段的固定日程 + 另一条 14:00–15:30 保持锁定的固定日程
        TaskView unlockedFixed = task("项目组例会", "APPOINTMENT",
                OffsetDateTime.parse("2026-12-14T12:00:00+08:00"),
                OffsetDateTime.parse("2026-12-14T13:30:00+08:00"),
                null, "MINUTE", "教学楼204", null);
        TaskView stillLockedFixed = task("操作系统课", "APPOINTMENT",
                OffsetDateTime.parse("2026-12-14T14:00:00+08:00"),
                OffsetDateTime.parse("2026-12-14T15:30:00+08:00"),
                null, "MINUTE", "三教101", null);

        RuleSchedulePlanner.BatchPlanResult result = planner.planBatchDetailed(
                List.of(unlockedFixed, stillLockedFixed),
                List.of(),
                now,
                now.plusDays(3),
                pref,
                Set.of(unlockedFixed.id()),
                Map.of(unlockedFixed.id(), Duration.ofMinutes(90)));

        RuleSchedulePlanner.DetailedPlacement pLocked = result.placements().get(stillLockedFixed.id());
        assertThat(pLocked).isNotNull();
        assertThat(pLocked.start()).isEqualTo(OffsetDateTime.parse("2026-12-14T14:00:00+08:00"));
        assertThat(pLocked.end()).isEqualTo(OffsetDateTime.parse("2026-12-14T15:30:00+08:00"));

        RuleSchedulePlanner.DetailedPlacement pUnlocked = result.placements().get(unlockedFixed.id());
        assertThat(pUnlocked).isNotNull();
        // 原始 90 分钟时长被完整保留（而非退回 APPOINTMENT 默认 60 分钟）
        assertThat(Duration.between(pUnlocked.start(), pUnlocked.end())).isEqualTo(Duration.ofMinutes(90));
        // 已成功移出原 12:00–13:30 午休避让段，且不与仍锁定的操作系统课重叠
        assertThat(calculator.findViolatedAvoidPeriod(pUnlocked.start(), pUnlocked.end(), pref)).isNull();
        assertThat(pUnlocked.start().isBefore(pLocked.end()) && pUnlocked.end().isAfter(pLocked.start())).isFalse();
    }

    private static long gapMinutes(RuleSchedulePlanner.Placement a, RuleSchedulePlanner.Placement b) {
        if (!a.end().isAfter(b.start())) {
            return Duration.between(a.end(), b.start()).toMinutes();
        }
        return Duration.between(b.end(), a.start()).toMinutes();
    }

    private static TaskView task(String title,
                                 String type,
                                 OffsetDateTime ws,
                                 OffsetDateTime we,
                                 OffsetDateTime ddl,
                                 String prec,
                                 String placeText,
                                 UUID placeId) {
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        return new TaskView(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                title,
                type,
                type,
                ws,
                we,
                ddl,
                placeId,
                null,
                placeText,
                null,
                null,
                prec,
                0.90,
                "CONFIRMED",
                Map.of(),
                null,
                1,
                now,
                now,
                "NONE",
                null,
                false);
    }
}
