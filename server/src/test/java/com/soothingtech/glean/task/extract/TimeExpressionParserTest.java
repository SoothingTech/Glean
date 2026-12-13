package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.common.Times;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #31 时间表达式归一化单测（含 PR #57 评审返修）。
 *
 * <p>基准固定为 <b>2026-12-07（周一）09:00</b>，不依赖 now()。
 * 评审列出的每条输入都固化在本文件里，防止"测试恰好不触发那个组合"。
 */
@SpringBootTest
@ActiveProfiles("test")
class TimeExpressionParserTest {

    /** 2026-12-07 是周一 */
    private static final OffsetDateTime MONDAY = OffsetDateTime.parse("2026-12-07T09:00:00+08:00");

    @Autowired
    private TimeExpressionParser parser;

    private TimeRange p(String text) {
        return parser.parse(text, MONDAY);
    }

    private static OffsetDateTime at(String iso) {
        return OffsetDateTime.parse(iso);
    }

    @Test
    void nightWordWithoutClockUsesEveningWindow() {
        TimeRange range = p("今晚科教楼308做实验");

        assertThat(range.precision()).isEqualTo(TimePrecision.RANGE);
        assertThat(range.windowStart()).isEqualTo(at("2026-12-07T18:00:00+08:00"));
        assertThat(range.windowEnd()).isEqualTo(at("2026-12-07T23:00:00+08:00"));
    }

    // ================= B1：「下周X」不能被整周区间吞掉 =================

    @Test
    void b1NextWednesdayIsExactDayNotWholeWeek() {
        TimeRange range = p("下周三开会");

        assertThat(range.windowStart()).isEqualTo(at("2026-12-16T00:00:00+08:00"));
        assertThat(range.windowEnd()).isEqualTo(at("2026-12-16T23:59:59+08:00"));
        assertThat(range.precision()).isEqualTo(TimePrecision.DAY);
    }

    @Test
    void b1NextWednesdayWithTimeKeepsTheClock() {
        TimeRange range = p("下周三下午三点开会");

        assertThat(range.windowStart()).isEqualTo(at("2026-12-16T15:00:00+08:00"));
        assertThat(range.precision()).isIn(TimePrecision.HOUR, TimePrecision.MINUTE);
    }

    @Test
    void b1ThisFridayDeadlineIsFridayNotSunday() {
        TimeRange range = p("本周五前交");

        assertThat(range.deadline()).isNotNull();
        assertThat(range.deadline().toLocalDate()).isEqualTo(java.time.LocalDate.of(2026, 12, 11));
    }

    @Test
    void b1BareWeekdayStillWorks() {
        TimeRange range = p("周三开会");
        assertThat(range.windowStart()).isEqualTo(at("2026-12-09T00:00:00+08:00"));
    }

    // ================= B2：单字「前」不得乱当期限词 =================

    @Test
    void b2WordsContainingQianAreNotDeadlines() {
        // 含有时间短语的：时间应落在窗口列，不得被判成 deadline
        for (String text : new String[]{"目前还没想好明天几点", "去前台拿快递"}) {
            TimeRange range = p(text);
            assertThat(range.deadline()).as("「%s」不应产生 deadline", text).isNull();
        }
        // 完全没有时间信息的："提前"不是时间词，三列都应为空
        for (String text : new String[]{"提前把材料准备好", "这个前提要先确认"}) {
            TimeRange range = p(text);
            assertThat(range.deadline()).as("「%s」不应产生 deadline", text).isNull();
            assertThat(range.windowStart()).as("「%s」没有时间信息，不应有窗口", text).isNull();
            assertThat(range.precision()).isEqualTo(TimePrecision.UNKNOWN);
        }
    }

    @Test
    void b2RealDeadlineWordsStillWork() {
        assertThat(p("三点前交").deadline()).isNotNull();
        assertThat(p("明天之前交").deadline()).isNotNull();
        assertThat(p("截止下周三").deadline()).isNotNull();
        assertThat(p("最迟明晚八点").deadline()).isNotNull();
    }

    // ================= B3：evidence 覆盖完整时间短语 =================

    @Test
    void b3EvidenceCoversWholeTimePhrase() {
        String text = "明天下午三点前交班费";
        TimeRange range = p(text);

        assertThat(range.evidence()).isNotNull();
        assertThat(range.evidence().text())
                .as("证据区间必须覆盖到「三点」，让用户看得出理解了哪个时刻")
                .contains("三点")
                .contains("明天");
        assertThat(EvidenceSpan.substringByCodePoint(text, range.evidence().start(), range.evidence().end()))
                .isEqualTo(range.evidence().text());
    }

    // ================= 非阻塞 1：不能给出过去的时刻 =================

    @Test
    void nb1PastTimeRollsToNextDay() {
        // 基准 09:00，「今晚八点」是未来；换成基准 21:00 则已过，应顺延
        TimeRange future = parser.parse("今晚八点开会", MONDAY);
        assertThat(future.windowStart()).isEqualTo(at("2026-12-07T20:00:00+08:00"));

        OffsetDateTime lateEvening = OffsetDateTime.parse("2026-12-07T21:30:00+08:00");
        TimeRange rolled = parser.parse("八点开会", lateEvening);
        assertThat(rolled.windowStart().toLocalDate())
                .as("已过去的时刻要顺延到次日")
                .isEqualTo(java.time.LocalDate.of(2026, 12, 8));
    }

    // ================= 非阻塞 2：十二点 / 半夜一点 =================

    @Test
    void nb2MidnightAndAfterMidnight() {
        assertThat(p("晚上十二点").windowStart().toLocalTime()).isEqualTo(java.time.LocalTime.MIDNIGHT);
        assertThat(p("半夜一点").windowStart().toLocalTime()).isEqualTo(java.time.LocalTime.of(1, 0));
        assertThat(p("晚上八点").windowStart().toLocalTime()).isEqualTo(java.time.LocalTime.of(20, 0));
        assertThat(p("凌晨一点").windowStart().toLocalTime()).isEqualTo(java.time.LocalTime.of(1, 0));
    }

    // ================= 非阻塞 3：非法时刻不得高分 =================

    @Test
    void nb3IllegalHourIsRejectedNotTrusted() {
        TimeRange range = p("25点开会");

        assertThat(range.precision())
                .as("25 点不是合法时刻，不能「垃圾进、自信出」")
                .isNotIn(TimePrecision.MINUTE, TimePrecision.HOUR);
    }

    // ================= 非阻塞 4：中文数字补齐 =================

    @Test
    void nb4ChineseDigitsCovered() {
        assertThat(p("下午两点开会").windowStart().toLocalTime()).isEqualTo(java.time.LocalTime.of(14, 0));
        assertThat(p("十五点开会").windowStart().toLocalTime()).isEqualTo(java.time.LocalTime.of(15, 0));
        assertThat(p("下午一点半开会").windowStart().toLocalTime()).isEqualTo(java.time.LocalTime.of(13, 30));
    }

    // ================= 非阻塞 5：窗口要有合理时长 =================

    @Test
    void nb5WindowHasReasonableDuration() {
        TimeRange range = p("明天下午两点");

        assertThat(range.windowStart()).isEqualTo(at("2026-12-08T14:00:00+08:00"));
        assertThat(range.windowEnd()).isAfter(range.windowStart());
        long minutes = java.time.Duration.between(range.windowStart(), range.windowEnd()).toMinutes();
        assertThat(minutes).as("零宽窗口放不下 10–60 分钟的任务").isBetween(10L, 60L);
    }

    // ================= 非阻塞 6：「周末」 =================

    @Test
    void nb6WeekendIsSaturdayThroughSunday() {
        TimeRange range = p("周末团建");

        assertThat(range.windowStart().toLocalDate().getDayOfWeek()).isEqualTo(java.time.DayOfWeek.SATURDAY);
        assertThat(range.windowEnd().toLocalDate().getDayOfWeek()).isEqualTo(java.time.DayOfWeek.SUNDAY);
        assertThat(range.precision()).isEqualTo(TimePrecision.RANGE);
    }

    // ================= 非阻塞 7：日期顺延规则统一 =================

    @Test
    void nb7PastMonthDayShiftsToNextYearConsistently() {
        // 2026-12-07 说「12月5日」：已过的月日顺延到次年
        assertThat(p("12月5日前交材料").deadline().toLocalDate())
                .isEqualTo(java.time.LocalDate.of(2027, 12, 5));
        // 未来的月日不顺延
        assertThat(p("12月25日前交材料").deadline().toLocalDate())
                .isEqualTo(java.time.LocalDate.of(2026, 12, 25));
    }

    // ================= 原有核心行为回归 =================

    @Test
    void tomorrowThreePmDeadline() {
        TimeRange range = p("明天下午三点前交班费");

        assertThat(range.deadline()).isEqualTo(at("2026-12-08T15:00:00+08:00"));
        assertThat(range.precision()).isIn(TimePrecision.MINUTE, TimePrecision.HOUR);
    }

    @Test
    void thisWeekDeadlineIsSundayEndOfDay() {
        TimeRange range = p("本周内把材料交上去");

        assertThat(range.deadline()).isEqualTo(at("2026-12-13T23:59:59+08:00"));
        assertThat(range.precision()).isEqualTo(TimePrecision.RANGE);
    }

    @Test
    void vagueWordsProduceUnknown() {
        for (String text : new String[]{"尽快处理一下", "有空再说", "看情况吧", "回头弄"}) {
            TimeRange range = p(text);
            assertThat(range.windowStart()).as(text).isNull();
            assertThat(range.deadline()).as(text).isNull();
            assertThat(range.precision()).as(text).isEqualTo(TimePrecision.UNKNOWN);
            assertThat(range.cTime()).as(text).isLessThanOrEqualTo(0.3);
        }
    }

    @Test
    void relativeTimeIsDrivenByCapturedAtNotNow() {
        String text = "明天下午三点前交班费";
        OffsetDateTime a = parser.parse(text, MONDAY).deadline();
        OffsetDateTime b = parser.parse(text, MONDAY.plusDays(3)).deadline();

        assertThat(a).isNotNull();
        assertThat(b).isNotNull();
        assertThat(java.time.Duration.between(a, b).toDays()).isEqualTo(3);
    }

    @Test
    void colonTimeAndHalfPast() {
        assertThat(p("明天15:30面谈").windowStart()).isEqualTo(at("2026-12-08T15:30:00+08:00"));
        assertThat(p("下午三点半开会").windowStart()).isEqualTo(at("2026-12-07T15:30:00+08:00"));
    }

    @Test
    void morningTen() {
        assertThat(p("明天上午十点前签到").deadline()).isEqualTo(at("2026-12-08T10:00:00+08:00"));
    }

    @Test
    void noTimeInfoIsUnknownWithoutThrowing() {
        assertThat(p("把材料整理一下").precision()).isEqualTo(TimePrecision.UNKNOWN);
        assertThat(parser.parse(null, MONDAY).precision()).isEqualTo(TimePrecision.UNKNOWN);
        assertThat(parser.parse("明天下午三点前", null).precision()).isEqualTo(TimePrecision.UNKNOWN);
    }

    @Test
    void outputUsesShanghaiZone() {
        TimeRange range = parser.parse("明天下午三点前", OffsetDateTime.parse("2026-12-07T01:00:00Z"));
        assertThat(range.deadline().getOffset())
                .isEqualTo(Times.ZONE.getRules().getOffset(range.deadline().toInstant()));
    }

    @Test
    void evidenceSpanWithinText() {
        String text = "明天下午三点前交班费";
        TimeRange range = p(text);
        assertThat(range.evidence().end()).isLessThanOrEqualTo(RuleExtractor.codePointLength(text));
        assertThat(EvidenceSpan.substringByCodePoint(text, range.evidence().start(), range.evidence().end()))
                .isEqualTo(range.evidence().text());
    }

    @Test
    void timePrecisionContractHasThreeColumns() {
        assertThat(TimePrecision.DAY.dbValue()).isEqualTo("DAY");
        assertThat(TimePrecision.MINUTE.label()).isNotBlank();
        assertThat(TimePrecision.fromDbValue("RANGE")).isEqualTo(TimePrecision.RANGE);
    }
}
