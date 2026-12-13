package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.task.facade.TaskView;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 确定性层核心：固定/弹性任务判定、时间归一化与未来窗口可用空闲时间段（Free Slots）计算。
 *
 * <p>V18 起统一接收用户显性 {@link SchedulePreference}（作息窗、周末独立作息、午休/晚饭与自定义避让段、
 * 分类默认耗时与块时长边界），作为规则排程、AI 上下文与硬校验护栏的单一事实源。
 */
@Component
public class FreeSlotCalculator {

    public static final Duration MIN_DURATION = Duration.ofMinutes(5);
    public static final Duration MAX_DURATION = Duration.ofHours(4);

    private final PlanProperties properties;

    public FreeSlotCalculator(PlanProperties properties) {
        this.properties = properties;
    }

    public SchedulePreference defaultPreference() {
        return SchedulePreference.defaults(properties);
    }

    /** 判定任务是否属于不可移动的固定日程（兼容旧签名，使用默认分类时长） */
    public static boolean isFixedSchedule(TaskView task) {
        return isFixedSchedule(task, null);
    }

    /**
     * 判定任务是否属于不可移动的固定日程（课程、考试、固定时段会议等）：
     * 具备精确开始时刻（非 RANGE / DAY），且需求时长 >= 显式窗口跨度（或未指定宽窗口终点）。
     */
    public static boolean isFixedSchedule(TaskView task, SchedulePreference pref) {
        if (task == null || task.windowStart() == null) {
            return false;
        }
        String prec = task.timePrecision();
        if ("RANGE".equals(prec) || "DAY".equals(prec)) {
            return false;
        }
        OffsetDateTime ws = Times.of(task.windowStart()).withSecond(0).withNano(0);
        OffsetDateTime we = task.windowEnd() == null ? null : Times.of(task.windowEnd()).withSecond(0).withNano(0);
        if (we == null || !we.isAfter(ws)) {
            return true;
        }
        Duration span = Duration.between(ws, we);
        Duration required = resolveDuration(task, pref);
        Duration maxAllowed = pref == null ? MAX_DURATION : pref.maxBlockDuration();
        return required.compareTo(span) >= 0 && span.compareTo(maxAllowed) <= 0;
    }

    /** 解析任务默认排程所需时长（使用系统默认分类时长） */
    public static Duration resolveDuration(TaskView task) {
        return resolveDuration(task, null);
    }

    /**
     * 结合用户显性 {@link SchedulePreference} 解析任务所需时长：
     * 1. 带明确 [windowStart, windowEnd] 且跨度 <= 分类默认时长时取窗口跨度；
     * 2. 约定/预约类具象日程在 <= maxBlockDuration 内保留完整跨度；
     * 3. 其余弹性事项沿用用户设定的分类默认时长。
     */
    public static Duration resolveDuration(TaskView task, SchedulePreference pref) {
        Duration minDur = pref == null ? MIN_DURATION : pref.minBlockDuration();
        Duration maxDur = pref == null ? MAX_DURATION : pref.maxBlockDuration();
        Duration defaultDuration = pref == null
                ? durationOf(task == null ? null : task.type())
                : pref.durationForType(task == null ? null : task.type());
        if (task == null || task.windowStart() == null || task.windowEnd() == null) {
            return defaultDuration;
        }
        OffsetDateTime ws = Times.of(task.windowStart()).withSecond(0).withNano(0);
        OffsetDateTime we = Times.of(task.windowEnd()).withSecond(0).withNano(0);
        if (!we.isAfter(ws)) {
            return defaultDuration;
        }
        Duration span = Duration.between(ws, we);
        if (span.compareTo(minDur) < 0) {
            return minDur;
        }
        if (span.compareTo(defaultDuration) <= 0) {
            return span;
        }
        String prec = task.timePrecision();
        boolean concreteEvent = task.deadline() == null
                && !"RANGE".equals(prec)
                && !"DAY".equals(prec)
                && ("APPOINTMENT".equals(task.type()) || "BOOKING".equals(task.type()));
        if (concreteEvent && span.compareTo(maxDur) <= 0) {
            return span;
        }
        return defaultDuration;
    }

    public static Duration durationOf(String typeCode) {
        if (typeCode == null) {
            return Duration.ofMinutes(15);
        }
        return switch (typeCode) {
            case "PAYMENT" -> Duration.ofMinutes(5);
            case "BOOKING" -> Duration.ofMinutes(30);
            case "APPOINTMENT" -> Duration.ofMinutes(60);
            default -> Duration.ofMinutes(10); // PICKUP / RETURN / 未知
        };
    }

    /** 提取展示用地点文本 */
    public static String resolvePlace(TaskView task) {
        if (task == null) {
            return null;
        }
        if (task.placeText() != null && !task.placeText().isBlank()) {
            return task.placeText().trim();
        }
        if (task.placeName() != null && !task.placeName().isBlank()) {
            return task.placeName().trim();
        }
        if (task.evidence() != null) {
            Object placeObj = task.evidence().get("place");
            if (placeObj instanceof Map<?, ?> placeMap) {
                Object text = placeMap.get("text");
                if (text != null && !String.valueOf(text).isBlank()) {
                    return String.valueOf(text).trim();
                }
            }
        }
        return null;
    }

    /** 归一化地点分组键（同 POI 或同规范化地名视为同地点） */
    public static String normalizePlaceKey(TaskView task) {
        if (task == null) {
            return null;
        }
        if (task.placeId() != null) {
            return "poi:" + task.placeId();
        }
        String raw = resolvePlace(task);
        if (raw == null) {
            return null;
        }
        String norm = raw.replaceAll("[\\s·•,，。；;()（）【】\\[\\]-]+", "").toLowerCase(Locale.ROOT);
        return norm.length() >= 2 ? "txt:" + norm : null;
    }

    /** 计算空闲槽（兼容旧签名，使用默认设定） */
    public List<FreeSlot> computeFreeSlots(OffsetDateTime now,
                                           LocalDate fromDay,
                                           LocalDate toDay,
                                           List<TimeInterval> lockedBusy,
                                           boolean avoidPeriods) {
        return computeFreeSlots(now, fromDay, toDay, lockedBusy, avoidPeriods, defaultPreference());
    }

    /**
     * 按用户 {@link SchedulePreference} 计算 [fromDay, toDay] 内的可用空闲时间段（扣除所有固定忙时与可选避让时段）。
     */
    public List<FreeSlot> computeFreeSlots(OffsetDateTime now,
                                           LocalDate fromDay,
                                           LocalDate toDay,
                                           List<TimeInterval> lockedBusy,
                                           boolean avoidPeriods,
                                           SchedulePreference pref) {
        SchedulePreference eff = pref == null ? defaultPreference() : pref;
        OffsetDateTime earliest = alignTo5Min(Times.of(now));
        List<TimeInterval> mergedBusy = mergeIntervals(lockedBusy);
        List<FreeSlot> slots = new ArrayList<>();
        int index = 1;
        long minBlockMin = eff.minBlockDuration().toMinutes();

        for (LocalDate day = fromDay; !day.isAfter(toDay); day = day.plusDays(1)) {
            List<TimeInterval> dayBands = buildDailyActiveBands(day, avoidPeriods, eff);
            for (TimeInterval band : dayBands) {
                OffsetDateTime bandStart = band.start().isBefore(earliest) ? earliest : band.start();
                if (!band.end().isAfter(bandStart)) {
                    continue;
                }
                List<TimeInterval> freePieces = subtractBusy(bandStart, band.end(), mergedBusy);
                for (TimeInterval piece : freePieces) {
                    long mins = Duration.between(piece.start(), piece.end()).toMinutes();
                    if (mins < minBlockMin) {
                        continue;
                    }
                    boolean containsLunch = eff.avoidLunch()
                            && overlapsLocalRange(day, piece, eff.lunchStartTime(), eff.lunchEndTime());
                    boolean containsDinner = eff.avoidDinner()
                            && overlapsLocalRange(day, piece, eff.dinnerStartTime(), eff.dinnerEndTime());
                    slots.add(new FreeSlot(
                            "S" + (index++),
                            day,
                            piece.start(),
                            piece.end(),
                            (int) mins,
                            containsLunch,
                            containsDinner));
                }
            }
        }
        return slots;
    }

    /** 构造单日基础活跃区间（兼容旧签名） */
    public List<TimeInterval> buildDailyActiveBands(LocalDate day, boolean avoidPeriods) {
        return buildDailyActiveBands(day, avoidPeriods, defaultPreference());
    }

    /** 构造单日基础活跃区间（支持周末独立作息 + 午休/晚饭/自定义避让段切片） */
    public List<TimeInterval> buildDailyActiveBands(LocalDate day,
                                                    boolean avoidPeriods,
                                                    SchedulePreference pref) {
        SchedulePreference eff = pref == null ? defaultPreference() : pref;
        OffsetDateTime activeStart = atLocalTime(day, eff.activeStartFor(day));
        OffsetDateTime activeEnd = atLocalTime(day, eff.activeEndFor(day));
        if (!activeEnd.isAfter(activeStart)) {
            return List.of();
        }
        if (!avoidPeriods) {
            return List.of(new TimeInterval(activeStart, activeEnd));
        }
        List<SchedulePreference.NamedTimeRange> namedBreaks = eff.activeAvoidPeriodsFor(day);
        if (namedBreaks.isEmpty()) {
            return List.of(new TimeInterval(activeStart, activeEnd));
        }
        List<TimeInterval> breaks = new ArrayList<>(namedBreaks.size());
        for (SchedulePreference.NamedTimeRange nr : namedBreaks) {
            OffsetDateTime bs = atLocalTime(day, nr.start());
            OffsetDateTime be = atLocalTime(day, nr.end());
            if (be.isAfter(bs)) {
                breaks.add(new TimeInterval(bs, be));
            }
        }
        return subtractBusy(activeStart, activeEnd, mergeIntervals(breaks));
    }

    /** 判断某区间是否落入深夜禁区（兼容旧签名） */
    public boolean fallsIntoNightQuiet(OffsetDateTime start, OffsetDateTime end) {
        return fallsIntoNightQuiet(start, end, defaultPreference());
    }

    /** 判断某区间是否越出当日可排活跃窗（含周末独立作息） */
    public boolean fallsIntoNightQuiet(OffsetDateTime start, OffsetDateTime end, SchedulePreference pref) {
        if (start == null || end == null || !end.isAfter(start)) {
            return true;
        }
        SchedulePreference eff = pref == null ? defaultPreference() : pref;
        OffsetDateTime s = Times.of(start);
        OffsetDateTime e = Times.of(end);
        LocalDate day = s.toLocalDate();
        LocalTime dayStart = eff.activeStartFor(day);
        LocalTime dayEnd = eff.activeEndFor(day);
        if (!day.equals(e.toLocalDate())) {
            return !(e.toLocalTime().equals(LocalTime.MIDNIGHT)
                    && e.toLocalDate().equals(day.plusDays(1))
                    && dayEnd.equals(LocalTime.MAX));
        }
        LocalTime st = s.toLocalTime();
        LocalTime et = e.toLocalTime();
        return st.isBefore(dayStart) || et.isAfter(dayEnd);
    }

    /**
     * 检查目标时段是否侵入用户当前启用的午休/晚饭/自定义避让段；
     * 命中时返回避让段名称（如「午休」「晚饭」「健身」），否则返回 {@code null}。
     */
    public String findViolatedAvoidPeriod(OffsetDateTime start, OffsetDateTime end, SchedulePreference pref) {
        if (start == null || end == null || !end.isAfter(start)) {
            return null;
        }
        SchedulePreference eff = pref == null ? defaultPreference() : pref;
        OffsetDateTime s = Times.of(start);
        OffsetDateTime e = Times.of(end);
        LocalDate startDay = s.toLocalDate();
        LocalDate endDay = e.toLocalDate();
        for (LocalDate day = startDay; !day.isAfter(endDay); day = day.plusDays(1)) {
            for (SchedulePreference.NamedTimeRange nr : eff.activeAvoidPeriodsFor(day)) {
                OffsetDateTime bs = atLocalTime(day, nr.start());
                OffsetDateTime be = atLocalTime(day, nr.end());
                if (s.isBefore(be) && e.isAfter(bs)) {
                    return nr.label();
                }
            }
        }
        return null;
    }

    public static OffsetDateTime atLocalTime(LocalDate day, LocalTime time) {
        return Times.of(day.atTime(time).atZone(Times.ZONE).toOffsetDateTime());
    }

    public static OffsetDateTime alignToStep(OffsetDateTime time, int stepMinutes) {
        int step = stepMinutes <= 5 ? 5 : 15;
        OffsetDateTime t = Times.of(time).withSecond(0).withNano(0);
        int minute = t.getMinute();
        int add = (step - minute % step) % step;
        return t.plusMinutes(add);
    }

    public static OffsetDateTime alignTo15Min(OffsetDateTime time) {
        return alignToStep(time, 15);
    }

    public static OffsetDateTime alignTo5Min(OffsetDateTime time) {
        return alignToStep(time, 5);
    }

    public static List<TimeInterval> mergeIntervals(List<TimeInterval> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<TimeInterval> sorted = raw.stream()
                .filter(i -> i != null && i.start() != null && i.end() != null && i.end().isAfter(i.start()))
                .sorted(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end))
                .toList();
        if (sorted.isEmpty()) {
            return List.of();
        }
        List<TimeInterval> merged = new ArrayList<>();
        TimeInterval cur = sorted.get(0);
        for (int i = 1; i < sorted.size(); i++) {
            TimeInterval next = sorted.get(i);
            if (!next.start().isAfter(cur.end())) {
                OffsetDateTime end = next.end().isAfter(cur.end()) ? next.end() : cur.end();
                cur = new TimeInterval(cur.start(), end);
            } else {
                merged.add(cur);
                cur = next;
            }
        }
        merged.add(cur);
        return merged;
    }

    private static List<TimeInterval> subtractBusy(OffsetDateTime start,
                                                   OffsetDateTime end,
                                                   List<TimeInterval> mergedBusy) {
        List<TimeInterval> out = new ArrayList<>();
        OffsetDateTime cursor = start;
        for (TimeInterval b : mergedBusy) {
            if (!b.end().isAfter(cursor)) {
                continue;
            }
            if (!b.start().isBefore(end)) {
                break;
            }
            if (b.start().isAfter(cursor)) {
                out.add(new TimeInterval(cursor, b.start()));
            }
            if (b.end().isAfter(cursor)) {
                cursor = b.end();
            }
            if (!cursor.isBefore(end)) {
                break;
            }
        }
        if (cursor.isBefore(end)) {
            out.add(new TimeInterval(cursor, end));
        }
        return out;
    }

    private static boolean overlapsLocalRange(LocalDate day, TimeInterval interval, LocalTime from, LocalTime to) {
        if (from == null || to == null || !to.isAfter(from)) {
            return false;
        }
        OffsetDateTime rs = atLocalTime(day, from);
        OffsetDateTime re = atLocalTime(day, to);
        return interval.start().isBefore(re) && interval.end().isAfter(rs);
    }

    public record TimeInterval(OffsetDateTime start, OffsetDateTime end) {
        public boolean overlaps(OffsetDateTime otherStart, OffsetDateTime otherEnd) {
            return start.isBefore(otherEnd) && end.isAfter(otherStart);
        }
    }

    public record FreeSlot(
            String slotRef,
            LocalDate date,
            OffsetDateTime start,
            OffsetDateTime end,
            int durationMinutes,
            boolean containsLunch,
            boolean containsDinner
    ) {
        public boolean contains(OffsetDateTime targetStart, OffsetDateTime targetEnd) {
            return !targetStart.isBefore(start) && !targetEnd.isAfter(end);
        }
    }
}
