package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.common.Times;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中文时间表达式解析（#31，含 PR #57 评审返修）。
 *
 * <p><b>基准</b>一律取消息捕获时间 {@code capturedAt}，绝不用 {@code now()}。输出统一走 {@link Times#of}。
 *
 * <p>解析分三步，<b>不再「命中一个就 return」</b>（评审 B1 的根因）：
 * <ol>
 *   <li>先在整段原文收集所有<b>日</b>候选（绝对日 / 星期 / 相对日），取最先出现者；</li>
 *   <li>再收集所有<b>时刻</b>候选，取最先出现者，并用时段词消歧；</li>
 *   <li>判定列：有期限词 → {@code deadline}；否则 → 窗口 {@code [起, 起+30min]}。</li>
 * </ol>
 * 「周末」「本周内」「下周」这类<b>区间</b>只在没有更精确的日/时刻时才生效。
 *
 * <p>说不清（模糊词、非法时刻、无时间信息）→ 三列全 null、精度 UNKNOWN，绝不瞎猜。
 */
@Component
public class TimeExpressionParser {

    /** 零宽窗口的默认时长，落在排程 10–60 分钟要求内 */
    static final int DEFAULT_WINDOW_MINUTES = 30;

    // ---------- 模糊词：出现即"说不清"，优先级最高 ----------
    private static final List<String> VAGUE_WORDS = List.of(
            "尽快", "有空再说", "有空再", "看情况", "回头", "改天", "再说",
            "方便的时候", "合适的时候", "晚点", "找时间", "抽时间", "什么时候都行");

    /**
     * 强期限词（评审 B2）：单字「前」不在此列，它必须紧跟时间短语才算（见 {@link #hasDeadlineWord}）。
     */
    private static final Pattern DEADLINE_STRONG = Pattern.compile("(之前|以前|截止|截至|最迟|最晚)");

    // ---------- 相对日 ----------
    private static final Pattern RELATIVE_DAYS =
            Pattern.compile("(大后天|后天|明天|明日|今天|今日|今晚|明早|明晚|昨天|昨晚)");

    // ---------- 绝对日 ----------
    private static final Pattern FULL_DATE = Pattern.compile("(\\d{4})[-/年](\\d{1,2})[-/月](\\d{1,2})[日号]?");
    private static final Pattern MONTH_DAY = Pattern.compile("(\\d{1,2})月(\\d{1,2})[日号]");
    private static final Pattern WEEKDAY = Pattern.compile("(下下|下|本|这)?(?:周|星期|礼拜)([一二三四五六日天1-7])");

    // ---------- 区间：只在没有更精确的日/时刻时生效 ----------
    private static final Pattern WEEK_END_SCOPE = Pattern.compile("(下下周末|下周末|本周末|这周末|周末)");
    private static final Pattern WEEK_SCOPE = Pattern.compile("(本周内|这周内|下周内|下周|本周|这周)");
    private static final Pattern MONTH_END = Pattern.compile("(下个?月底|本月底|这个?月底|月底)");

    // ---------- 时刻 ----------
    private static final Pattern COLON_TIME = Pattern.compile("(\\d{1,2})[:：](\\d{2})");
    private static final Pattern PERIOD_HOUR = Pattern.compile(
            "(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|夜里|半夜|深夜)?\\s*(\\d{1,2}|[零一二三四五六七八九十两]{1,3})\\s*[点时](?:(半)|(\\d{1,2})分)?");

    private static final Map<String, Integer> CN_DIGITS = new LinkedHashMap<>();
    private static final Map<String, String> PERIODS = new LinkedHashMap<>();

    static {
        CN_DIGITS.put("零", 0);
        CN_DIGITS.put("两", 2);
        CN_DIGITS.put("一", 1);
        CN_DIGITS.put("二", 2);
        CN_DIGITS.put("三", 3);
        CN_DIGITS.put("四", 4);
        CN_DIGITS.put("五", 5);
        CN_DIGITS.put("六", 6);
        CN_DIGITS.put("七", 7);
        CN_DIGITS.put("八", 8);
        CN_DIGITS.put("九", 9);
        CN_DIGITS.put("十", 10);
        CN_DIGITS.put("十一", 11);
        CN_DIGITS.put("十二", 12);
        CN_DIGITS.put("十三", 13);
        CN_DIGITS.put("十四", 14);
        CN_DIGITS.put("十五", 15);
        CN_DIGITS.put("十六", 16);
        CN_DIGITS.put("十七", 17);
        CN_DIGITS.put("十八", 18);
        CN_DIGITS.put("十九", 19);
        CN_DIGITS.put("二十", 20);

        PERIODS.put("深夜", "night");
        PERIODS.put("半夜", "night");
        PERIODS.put("夜里", "night");
        PERIODS.put("晚上", "night");
        PERIODS.put("凌晨", "dawn");
        PERIODS.put("早上", "morning");
        PERIODS.put("早晨", "morning");
        PERIODS.put("上午", "morning");
        PERIODS.put("中午", "noon");
        PERIODS.put("下午", "afternoon");
        PERIODS.put("傍晚", "evening");
    }

    /** 解析原文中的时间；{@code capturedAt} 是唯一基准 */
    public TimeRange parse(String text, OffsetDateTime capturedAt) {
        if (text == null || text.isBlank() || capturedAt == null) {
            return TimeRange.unknown(null);
        }
        OffsetDateTime basis = Times.of(capturedAt);
        LocalDate today = basis.toLocalDate();

        String vague = firstVagueWord(text);
        if (vague != null) {
            return TimeRange.unknown(vague, spanOf(text, vague));
        }

        DateHit date = firstDate(text, today);
        Clock clock = firstClock(text, date);
        String forcedDay = forcedDay(text);

        // 没有任何日/时刻 → 看区间
        if (date == null && clock == null) {
            Scope scope = firstScope(text, today);
            if (scope == null) {
                return TimeRange.unknown(null);
            }
            return new TimeRange(scope.start(), scope.end(), scope.end(),
                    TimePrecision.RANGE, spanOf(text, scope.raw()), scope.raw());
        }

        LocalDate day = date != null ? date.date() : today;
        // 「今晚」「明晚」只有日期、没有具体时刻时，给出一个晚间窗口，而不是整天
        if (clock == null && date != null && isNightDayWord(date.raw())) {
            OffsetDateTime nightStart = Times.of(day.atTime(18, 0).atZone(Times.ZONE).toOffsetDateTime());
            OffsetDateTime nightEnd = Times.of(day.atTime(23, 0).atZone(Times.ZONE).toOffsetDateTime());
            EvidenceSpan span = spanOf(text, date.raw());
            if (hasDeadlineWord(text, date, null)) {
                return new TimeRange(null, null, nightEnd, TimePrecision.RANGE, span, date.raw());
            }
            return new TimeRange(nightStart, nightEnd, null, TimePrecision.RANGE, span, date.raw());
        }
        // 「今晚」「明晚」这类虽然命中相对日，但时刻要按夜晚语义处理
        OffsetDateTime start;
        OffsetDateTime end;
        TimePrecision precision;
        String phrase;

        if (clock != null) {
            LocalTime time = clock.time();
            // 「今晚八点」没说日期且算出来已经过去 → 顺延一天，不能给过去的时刻
            boolean past = date == null && OffsetDateTime.of(day, time, basis.getOffset()).isBefore(basis);
            LocalDate effectiveDay = past ? day.plusDays(1) : day;
            start = Times.of(LocalDateTime.of(effectiveDay, time).atZone(Times.ZONE).toOffsetDateTime());
            end = start.plusMinutes(DEFAULT_WINDOW_MINUTES);
            precision = clock.precision();
            phrase = combinePhrase(text, date, clock);
        } else {
            start = startOf(day);
            end = endOf(day);
            precision = TimePrecision.DAY;
            phrase = date.raw();
        }

        EvidenceSpan span = spanOf(text, phrase);
        if (hasDeadlineWord(text, date, clock)) {
            // 有期限词：归到 deadline（有时刻用时刻，只有日用当天末）
            OffsetDateTime deadline = clock != null ? start : end;
            return new TimeRange(null, null, deadline, precision, span, phrase);
        }
        return new TimeRange(start, end, null, precision, span, phrase);
    }

    // ------------------------------------------------------------------ 日候选
    record DateHit(LocalDate date, String raw, int index) {
    }

    static DateHit firstDate(String text, LocalDate today) {
        List<DateHit> hits = new ArrayList<>();

        Matcher full = FULL_DATE.matcher(text);
        if (full.find()) {
            try {
                LocalDate d = LocalDate.of(Integer.parseInt(full.group(1)),
                        Integer.parseInt(full.group(2)), Integer.parseInt(full.group(3)));
                hits.add(new DateHit(shiftForward(d, today), full.group(), full.start()));
            } catch (RuntimeException ignored) {
                // 非法日期忽略
            }
        }
        Matcher md = MONTH_DAY.matcher(text);
        if (md.find()) {
            try {
                LocalDate d = LocalDate.of(today.getYear(),
                        Integer.parseInt(md.group(1)), Integer.parseInt(md.group(2)));
                hits.add(new DateHit(shiftForward(d, today), md.group(), md.start()));
            } catch (RuntimeException ignored) {
                // 非法日期忽略
            }
        }
        Matcher wd = WEEKDAY.matcher(text);
        if (wd.find()) {
            int dow = weekdayOf(wd.group(2));
            if (dow > 0) {
                String modifier = wd.group(1);
                LocalDate base = "下".equals(modifier) ? today.plusWeeks(1)
                        : "下下".equals(modifier) ? today.plusWeeks(2) : today;
                LocalDate d = base.with(TemporalAdjusters.nextOrSame(DayOfWeek.of(dow)));
                hits.add(new DateHit(d, wd.group(), wd.start()));
            }
        }
        Matcher rel = RELATIVE_DAYS.matcher(text);
        if (rel.find()) {
            String raw = rel.group(1);
            LocalDate d = switch (raw) {
                case "明天", "明日", "明早", "明晚" -> today.plusDays(1);
                case "后天" -> today.plusDays(2);
                case "大后天" -> today.plusDays(3);
                case "昨天", "昨晚" -> today.minusDays(1);
                default -> today;
            };
            hits.add(new DateHit(d, raw, rel.start()));
        }
        if (hits.isEmpty()) {
            return null;
        }
        hits.sort((a, b) -> Integer.compare(a.index(), b.index()));
        return hits.get(0);
    }

    /** 只写月日且已过去 → 顺延到明年，统一规则（评审非阻塞 7） */
    private static LocalDate shiftForward(LocalDate date, LocalDate today) {
        return date.isBefore(today) ? date.plusYears(1) : date;
    }

    private static String forcedDay(String text) {
        if (text.contains("今晚") || text.contains("明晚")) {
            return "night";
        }
        return null;
    }

    private static boolean isNightDayWord(String raw) {
        return "今晚".equals(raw) || "明晚".equals(raw) || "昨晚".equals(raw);
    }

    // ------------------------------------------------------------------ 时刻候选
    record Clock(LocalTime time, TimePrecision precision, String raw, int index) {
    }

    private Clock firstClock(String text, DateHit date) {
        List<Clock> hits = new ArrayList<>();

        Matcher colon = COLON_TIME.matcher(text);
        while (colon.find()) {
            int hour = Integer.parseInt(colon.group(1));
            int minute = Integer.parseInt(colon.group(2));
            if (hour > 23 || minute > 59) {
                continue;
            }
            int normalized = applyPeriod(hour, resolvePeriod(null, text, colon.start()), text, colon.start());
            if (normalized < 0) {
                continue;
            }
            hits.add(new Clock(LocalTime.of(normalized, minute), TimePrecision.MINUTE, colon.group(), colon.start()));
        }

        Matcher ph = PERIOD_HOUR.matcher(text);
        while (ph.find()) {
            Integer hour = toHour(ph.group(2));
            if (hour == null) {
                continue;
            }
            int minute = ph.group(3) != null ? 30 : (ph.group(4) != null ? Integer.parseInt(ph.group(4)) : 0);
            String period = resolvePeriod(ph.group(1), text, ph.start());
            int normalized = applyPeriod(hour, period, text, ph.start());
            if (normalized < 0 || minute > 59) {
                // 非法时刻（如「25点」）：不产出自信结果
                continue;
            }
            TimePrecision precision = (ph.group(3) == null && ph.group(4) == null)
                    ? TimePrecision.HOUR : TimePrecision.MINUTE;
            hits.add(new Clock(LocalTime.of(normalized, minute), precision, ph.group(), ph.start()));
        }

        if (hits.isEmpty()) {
            return null;
        }
        hits.sort((a, b) -> Integer.compare(a.index(), b.index()));
        return hits.get(0);
    }

    /**
     * 时段归一：非法返回 -1。
     * <ul>
     *   <li>晚上/深夜/半夜 十二点 → 00:00；半夜/晚上 一至五点 → 01–05</li>
     *   <li>下午/傍晚 一点至十一点 → +12</li>
     *   <li>凌晨 十二点 → 00:00</li>
     * </ul>
     */
    private static int applyPeriod(int hour, String period, String text, int index) {
        if (hour < 0 || hour > 24) {
            return -1;
        }
        if (hour == 24) {
            // 「24点」等价次日零点；只在时段明确时接受
            return period == null ? -1 : 0;
        }
        if (period == null) {
            return hour;
        }
        switch (period) {
            case "dawn":
                return hour == 12 ? 0 : hour;
            case "morning":
            case "noon":
                return hour;
            case "afternoon":
            case "evening":
                return hour < 12 ? hour + 12 : hour;
            case "night":
                if (hour == 12) {
                    return 0;
                }
                if (hour >= 6 && hour < 12) {
                    return hour + 12;
                }
                return hour;
            default:
                return hour;
        }
    }

    /** 显式时段词优先；否则向前 4 字内找最近时段词 */
    private static String resolvePeriod(String explicit, String text, int index) {
        if (explicit != null) {
            return PERIODS.get(explicit);
        }
        // 「今晚八点」「明晚七点」：相对日里的"晚"本身就是夜间时段词
        int tailFrom = Math.max(0, index - 3);
        String before = text.substring(tailFrom, Math.min(text.length(), index + 1));
        if (before.contains("今晚") || before.contains("明晚") || before.contains("昨晚")) {
            return "night";
        }
        int from = Math.max(0, index - 4);
        String window = text.substring(from, Math.min(text.length(), index + 1));
        String best = null;
        int bestPos = -1;
        for (Map.Entry<String, String> e : PERIODS.entrySet()) {
            int p = window.lastIndexOf(e.getKey());
            if (p > bestPos) {
                bestPos = p;
                best = e.getValue();
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ 区间
    record Scope(OffsetDateTime start, OffsetDateTime end, String raw) {
    }

    static Scope firstScope(String text, LocalDate today) {
        Matcher we = WEEK_END_SCOPE.matcher(text);
        if (we.find()) {
            String raw = we.group(1);
            LocalDate saturday = raw.startsWith("下下")
                    ? today.plusWeeks(2).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
                    : raw.startsWith("下")
                    ? today.plusWeeks(1).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
                    : today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY));
            return new Scope(startOf(saturday), endOf(saturday.plusDays(1)), raw);
        }
        Matcher ws = WEEK_SCOPE.matcher(text);
        if (ws.find()) {
            String raw = ws.group(1);
            LocalDate start;
            LocalDate end;
            if (raw.startsWith("下周")) {
                start = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY)).plusWeeks(1);
                end = start.plusDays(6);
            } else {
                start = today;
                end = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
            }
            return new Scope(startOf(start), endOf(end), raw);
        }
        Matcher me = MONTH_END.matcher(text);
        if (me.find()) {
            String raw = me.group(1);
            LocalDate day = raw.startsWith("下")
                    ? today.plusMonths(1).withDayOfMonth(today.plusMonths(1).lengthOfMonth())
                    : today.withDayOfMonth(today.lengthOfMonth());
            return new Scope(startOf(today), endOf(day), raw);
        }
        return null;
    }

    private static OffsetDateTime startOf(LocalDate day) {
        return Times.of(day.atStartOfDay().atZone(Times.ZONE).toOffsetDateTime());
    }

    private static OffsetDateTime endOf(LocalDate day) {
        return Times.of(day.atTime(23, 59, 59).atZone(Times.ZONE).toOffsetDateTime());
    }

    // ------------------------------------------------------------------ 期限词
    /**
     * 评审 B2：单字「前」只有当它<b>紧跟时间短语</b>时才算期限词。
     * 「三点前」算、「提前」「前台」「目前」不算。
     */
    static boolean hasDeadlineWord(String text, DateHit date, Clock clock) {
        if (DEADLINE_STRONG.matcher(text).find()) {
            return true;
        }
        String anchor = clock != null ? clock.raw() : (date != null ? date.raw() : null);
        if (anchor == null || anchor.isBlank()) {
            return false;
        }
        int idx = text.indexOf(anchor);
        if (idx < 0) {
            return false;
        }
        int after = idx + anchor.length();
        int limit = Math.min(text.length(), after + 3);
        String tail = text.substring(after, limit);
        int p = tail.indexOf('前');
        if (p < 0) {
            return false;
        }
        String two = p + 2 <= tail.length() ? tail.substring(p, p + 2) : "";
        return !("前台".equals(two) || "前提".equals(two) || "前面".equals(two));
    }

    // ------------------------------------------------------------------ 工具
    private static String firstVagueWord(String text) {
        int best = Integer.MAX_VALUE;
        String hit = null;
        for (String word : VAGUE_WORDS) {
            int i = text.indexOf(word);
            if (i >= 0 && i < best) {
                best = i;
                hit = word;
            }
        }
        return hit;
    }

    /** 评审 B3：evidence 覆盖完整时间短语（日 + 时刻），而不只是日期 */
    private static String combinePhrase(String text, DateHit date, Clock clock) {
        String first = date != null ? date.raw() : clock.raw();
        String last = clock.raw();
        int from = text.indexOf(first);
        int to = text.lastIndexOf(last);
        if (from < 0 || to < 0 || to < from) {
            return last;
        }
        return text.substring(from, to + last.length());
    }

    private static int weekdayOf(String ch) {
        return switch (ch) {
            case "一", "1" -> 1;
            case "二", "2" -> 2;
            case "三", "3" -> 3;
            case "四", "4" -> 4;
            case "五", "5" -> 5;
            case "六", "6" -> 6;
            case "日", "天", "7" -> 7;
            default -> -1;
        };
    }

    private static Integer toHour(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return CN_DIGITS.get(raw);
        }
    }

    /** 把短语定位成原文码位区间；找不到返回 null */
    static EvidenceSpan spanOf(String text, String phrase) {
        if (phrase == null || phrase.isBlank()) {
            return null;
        }
        int index = text.indexOf(phrase);
        if (index < 0) {
            return null;
        }
        int start = text.codePointCount(0, index);
        int end = start + RuleExtractor.codePointLength(phrase);
        try {
            return EvidenceSpan.of(text, start, end);
        } catch (EvidenceOutOfRangeException e) {
            return null;
        }
    }
}
