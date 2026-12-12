package com.soothingtech.glean.task.app;

import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.extract.PlaceMatch;
import com.soothingtech.glean.task.extract.TimePrecision;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 多渠道合并匹配规则单测（P6 增强：中文降噪 + 核心事件/LCS 匹配 + 缺时间/地点不阻断） */
class TaskMergeServiceTest {

    private static final String MSG_1 = "明天需要交实验报告";
    private static final String MSG_2 = "班长提醒：大家记得交实验报告";
    private static final String MSG_3 = "请各位同学明晚20:00前在学习通提交操作系统实验报告";

    @Test
    void realThreeLabReportMessagesDenoiseAndMatchPairwise() {
        assertThat(TaskMergeService.extractCoreEvent(MSG_1)).isEqualTo("交实验报告");
        assertThat(TaskMergeService.extractCoreEvent(MSG_2)).isEqualTo("交实验报告");
        assertThat(TaskMergeService.extractCoreEvent(MSG_3)).isEqualTo("提交操作系统实验报告");

        double s12 = TaskMergeService.titleSimilarity(MSG_1, MSG_2);
        double s13 = TaskMergeService.titleSimilarity(MSG_1, MSG_3);
        double s23 = TaskMergeService.titleSimilarity(MSG_2, MSG_3);

        assertThat(TaskMergeService.isTitleMatch(MSG_1, MSG_2, s12)).isTrue();
        assertThat(TaskMergeService.isTitleMatch(MSG_1, MSG_3, s13)).isTrue();
        assertThat(TaskMergeService.isTitleMatch(MSG_2, MSG_3, s23)).isTrue();
    }

    @Test
    void shortAndLongChineseTitlesMatchViaOverlapCoefficient() {
        double score = TaskMergeService.titleSimilarity("交实验报告", "提交操作系统实验报告");
        assertThat(TaskMergeService.isTitleMatch("交实验报告", "提交操作系统实验报告", score)).isTrue();
    }

    @Test
    void differentSubjectsOrDifferentCourseLabReportsDoNotFalseMerge() {
        double hwScore = TaskMergeService.titleSimilarity("高数作业", "英语作业");
        assertThat(TaskMergeService.isTitleMatch("高数作业", "英语作业", hwScore)).isFalse();

        double labScore = TaskMergeService.titleSimilarity("提交操作系统实验报告", "提交计算机网络实验报告");
        assertThat(TaskMergeService.isTitleMatch("提交操作系统实验报告", "提交计算机网络实验报告", labScore)).isFalse();
    }

    @Test
    void conflictingExplicitPlacesDoNotMergeWhileMissingPlaceAllowsEnrichment() {
        Task classA = new Task(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "任胜兵：今天去科教南楼206教室上课", TaskType.APPOINTMENT,
                BigDecimal.valueOf(0.75), TaskStatus.PENDING_CONFIRM, Map.of());
        classA.setPlaceText("科教南楼206教室");

        PlaceMatch infoBuilding = new PlaceMatch(
                null, null, List.of(), 0.0, Map.of("text", "信息楼114"), PlaceMatch.MatchKind.MISS);
        Draft classB = new Draft(TaskType.APPOINTMENT, "今天去信息楼114上课", Map.of(), Map.of(),
                null, false, null, null, null, TimePrecision.DAY, null, null, infoBuilding);
        assertThat(TaskMergeService.placesCompatible(classA, classB)).isFalse();

        Task noPlace = new Task(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                MSG_1, TaskType.APPOINTMENT, BigDecimal.valueOf(0.70), TaskStatus.PENDING_CONFIRM, Map.of());
        PlaceMatch xuexitong = new PlaceMatch(
                null, null, List.of(), 0.0, Map.of("text", "学习通"), PlaceMatch.MatchKind.MISS);
        Draft withOnlinePlace = new Draft(TaskType.APPOINTMENT, MSG_3, Map.of(), Map.of(),
                null, false, null, null, OffsetDateTime.now().plusDays(1), TimePrecision.MINUTE,
                null, null, xuexitong);
        assertThat(TaskMergeService.placesCompatible(noPlace, withOnlinePlace)).isTrue();
    }

    @Test
    void missingTimeOnEitherSideDoesNotBlockMerge() {
        Task untimed = new Task(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "交实验报告", TaskType.APPOINTMENT, BigDecimal.valueOf(0.7), TaskStatus.PENDING_CONFIRM, Map.of());
        OffsetDateTime tomorrow = OffsetDateTime.now().plusDays(1);
        Draft timedDraft = new Draft(TaskType.APPOINTMENT, "提交操作系统实验报告", Map.of(), Map.of(),
                null, false, null, null, tomorrow, TimePrecision.HOUR, null, null, null);

        assertThat(TaskMergeService.timesCompatible(untimed, timedDraft)).isTrue();
    }

    @Test
    void differentDaysWhenBothTimedAreIncompatible() {
        Task day1 = new Task(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "交实验报告", TaskType.APPOINTMENT, BigDecimal.valueOf(0.7), TaskStatus.PENDING_CONFIRM, Map.of());
        day1.setDeadline(OffsetDateTime.parse("2026-12-20T18:00:00+08:00"));

        Draft day2 = new Draft(TaskType.APPOINTMENT, "交实验报告", Map.of(), Map.of(),
                null, false, null, null, OffsetDateTime.parse("2026-12-23T18:00:00+08:00"),
                TimePrecision.HOUR, null, null, null);

        assertThat(TaskMergeService.timesCompatible(day1, day2)).isFalse();
    }
}
