package com.soothingtech.glean.plan.domain;

import com.soothingtech.glean.plan.config.PlanProperties;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户显性排程设定（单一配置源 / Single Source of Truth）：
 * 同时驱动「快速规则排程」、空闲槽计算、「AI 智能排程 Prompt」以及「SchedulePlanGuardrail 硬校验护栏」。
 */
public record SchedulePreference(
        // 基础设定：每日作息与周末作息
        String activeStart,
        String activeEnd,
        boolean weekendCustomEnabled,
        String weekendActiveStart,
        String weekendActiveEnd,

        // 基础设定：午休/晚饭与自定义避让时段
        boolean avoidLunch,
        String lunchStart,
        String lunchEnd,
        boolean avoidDinner,
        String dinnerStart,
        String dinnerEnd,
        List<CustomAvoidPeriod> customAvoidPeriods,

        // 基础设定：同地点聚合与缓冲间隙
        boolean preferSamePlaceClustering,
        int interBlockBufferMinutes,
        int samePlaceBufferMinutes,

        // 基础设定：DDL 分散与截止安全余量
        int ddlLeadDaysMin,
        int ddlLeadDaysMax,
        int ddlSafetyBufferMinutes,

        // 高级规则：单日弹性负荷上限、各类默认耗时、远期/浮动策略、对齐与护栏边界
        int maxDailyElasticMinutes,
        Map<String, Integer> taskDurationsMin,
        int farDdlThresholdHours,
        int floatingSpreadDays,
        int slotAlignMinutes,
        int minBlockMinutes,
        int maxBlockMinutes,
        int minFallbackBufferMinutes,
        boolean allowExplicitWindowOverride,
        boolean strictAvoidInAi
) {

    public static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
    public static final List<String> KNOWN_TASK_TYPES = List.of(
            "PICKUP", "PAYMENT", "BOOKING", "RETURN", "APPOINTMENT");
    public static final int MAX_CUSTOM_AVOID_PERIODS = 10;

    public SchedulePreference {
        customAvoidPeriods = customAvoidPeriods == null ? List.of() : List.copyOf(customAvoidPeriods);
        taskDurationsMin = taskDurationsMin == null
                ? defaultTaskDurations()
                : Collections.unmodifiableMap(new LinkedHashMap<>(taskDurationsMin));
    }

    /** 构造与全局 PlanProperties 对齐的系统默认设定，确保既有行为零漂移 */
    public static SchedulePreference defaults(PlanProperties props) {
        LocalTime aStart = props == null ? LocalTime.of(8, 0) : props.getActiveStart();
        LocalTime aEnd = props == null ? LocalTime.of(22, 0) : props.getActiveEnd();
        LocalTime lStart = props == null ? LocalTime.of(12, 0) : props.getLunchStart();
        LocalTime lEnd = props == null ? LocalTime.of(13, 30) : props.getLunchEnd();
        LocalTime dStart = props == null ? LocalTime.of(17, 30) : props.getDinnerStart();
        LocalTime dEnd = props == null ? LocalTime.of(19, 0) : props.getDinnerEnd();
        int interBuf = props == null ? 15 : props.getInterBlockBufferMinutes();
        int sameBuf = props == null ? 5 : props.getSamePlaceBufferMinutes();
        return new SchedulePreference(
                HH_MM.format(aStart),
                HH_MM.format(aEnd),
                false,
                "09:30",
                HH_MM.format(aEnd),
                true,
                HH_MM.format(lStart),
                HH_MM.format(lEnd),
                true,
                HH_MM.format(dStart),
                HH_MM.format(dEnd),
                List.of(),
                true,
                interBuf,
                sameBuf,
                1,
                2,
                0,
                0,
                defaultTaskDurations(),
                48,
                3,
                15,
                5,
                240,
                Math.min(10, interBuf),
                true,
                true
        );
    }

    public static Map<String, Integer> defaultTaskDurations() {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put("PICKUP", 10);
        map.put("PAYMENT", 5);
        map.put("BOOKING", 30);
        map.put("RETURN", 10);
        map.put("APPOINTMENT", 60);
        return Collections.unmodifiableMap(map);
    }

    public LocalTime activeStartFor(LocalDate day) {
        if (weekendCustomEnabled && isWeekend(day)) {
            return parseTimeOr(weekendActiveStart, LocalTime.of(9, 30));
        }
        return parseTimeOr(activeStart, LocalTime.of(8, 0));
    }

    public LocalTime activeEndFor(LocalDate day) {
        if (weekendCustomEnabled && isWeekend(day)) {
            return parseTimeOr(weekendActiveEnd, LocalTime.of(22, 0));
        }
        return parseTimeOr(activeEnd, LocalTime.of(22, 0));
    }

    public LocalTime lunchStartTime() {
        return parseTimeOr(lunchStart, LocalTime.of(12, 0));
    }

    public LocalTime lunchEndTime() {
        return parseTimeOr(lunchEnd, LocalTime.of(13, 30));
    }

    public LocalTime dinnerStartTime() {
        return parseTimeOr(dinnerStart, LocalTime.of(17, 30));
    }

    public LocalTime dinnerEndTime() {
        return parseTimeOr(dinnerEnd, LocalTime.of(19, 0));
    }

    public Duration minBlockDuration() {
        return Duration.ofMinutes(Math.max(5, Math.min(60, minBlockMinutes)));
    }

    public Duration maxBlockDuration() {
        return Duration.ofMinutes(Math.max(minBlockMinutes, Math.min(240, maxBlockMinutes)));
    }

    public Duration durationForType(String typeCode) {
        int fallback = switch (typeCode == null ? "" : typeCode) {
            case "PAYMENT" -> 5;
            case "BOOKING" -> 30;
            case "APPOINTMENT" -> 60;
            case "PICKUP", "RETURN" -> 10;
            default -> 15;
        };
        int minutes = (typeCode != null && taskDurationsMin.containsKey(typeCode))
                ? taskDurationsMin.get(typeCode)
                : fallback;
        int clamped = Math.max(minBlockMinutes, Math.min(maxBlockMinutes, minutes));
        return Duration.ofMinutes(clamped);
    }

    /** 列出指定日期生效的全部避让时段（午休 + 晚饭 + 匹配星期的自定义避让段） */
    public List<NamedTimeRange> activeAvoidPeriodsFor(LocalDate day) {
        List<NamedTimeRange> result = new ArrayList<>();
        if (avoidLunch) {
            LocalTime ls = lunchStartTime();
            LocalTime le = lunchEndTime();
            if (le.isAfter(ls)) {
                result.add(new NamedTimeRange("午休", ls, le));
            }
        }
        if (avoidDinner) {
            LocalTime ds = dinnerStartTime();
            LocalTime de = dinnerEndTime();
            if (de.isAfter(ds)) {
                result.add(new NamedTimeRange("晚饭", ds, de));
            }
        }
        int dow = day.getDayOfWeek().getValue(); // 1..7
        for (CustomAvoidPeriod custom : customAvoidPeriods) {
            if (custom == null || !custom.enabled()) {
                continue;
            }
            if (!custom.appliesToDayOfWeek(dow)) {
                continue;
            }
            LocalTime cs = parseTimeOr(custom.start(), null);
            LocalTime ce = parseTimeOr(custom.end(), null);
            if (cs != null && ce != null && ce.isAfter(cs)) {
                String label = (custom.label() == null || custom.label().isBlank()) ? "自定义避让" : custom.label().trim();
                result.add(new NamedTimeRange(label, cs, ce));
            }
        }
        return result;
    }

    /** 是否启用了任意避让段（午休 / 晚饭 / 自定义） */
    public boolean hasAnyAvoidPeriod() {
        if (avoidLunch || avoidDinner) {
            return true;
        }
        return customAvoidPeriods.stream().anyMatch(c -> c != null && c.enabled());
    }

    public static boolean isWeekend(LocalDate day) {
        if (day == null) {
            return false;
        }
        DayOfWeek dow = day.getDayOfWeek();
        return dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY;
    }

    public static LocalTime parseTimeOr(String raw, LocalTime fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return LocalTime.parse(raw.trim(), HH_MM);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    public record NamedTimeRange(String label, LocalTime start, LocalTime end) {
    }

    public record CustomAvoidPeriod(
            String id,
            String label,
            String start,
            String end,
            List<Integer> daysOfWeek,
            boolean enabled
    ) {
        public CustomAvoidPeriod {
            daysOfWeek = daysOfWeek == null ? List.of() : List.copyOf(daysOfWeek);
        }

        public boolean appliesToDayOfWeek(int isoDayOfWeek) {
            return daysOfWeek.isEmpty() || daysOfWeek.contains(isoDayOfWeek);
        }
    }
}
