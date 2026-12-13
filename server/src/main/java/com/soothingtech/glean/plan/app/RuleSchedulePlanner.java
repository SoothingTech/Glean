package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.task.facade.TaskView;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 升级版「快速规则排程」确定性求解器（无 AI 时的 0 Token 保底与工作台核心引擎）。
 *
 * <p>V18 起所有规则完全由用户显性 {@link SchedulePreference} 驱动（单一配置源）：
 * <ul>
 *   <li>作息活跃窗、周末独立作息、午休/晚饭/自定义避让段，以及显式窄窗口穿透开关；</li>
 *   <li>远期 DDL 阈值、DDL 提前分散区间、截止前安全余量与无 DDL 分散天数；</li>
 *   <li>同地点连续顺路打包开关、跨地点/同地点缓冲间隙与窄窗退避缓冲；</li>
 *   <li>单日弹性任务负荷上限、各类默认耗时、对齐步长与单块时长边界；</li>
 *   <li>输出透明的命中规则标签 {@code matchedRules} 供「日程安排」Diff 预览展示（落库仍保持 {@code ai_plan_reason = NULL}）。</li>
 * </ul>
 */
@Component
public class RuleSchedulePlanner {

    private final FreeSlotCalculator freeSlotCalculator;
    private final PlanProperties properties;

    public RuleSchedulePlanner(FreeSlotCalculator freeSlotCalculator, PlanProperties properties) {
        this.freeSlotCalculator = freeSlotCalculator;
        this.properties = properties;
    }

    /** 兼容旧签名：使用系统默认设定批量规划 */
    public Map<UUID, Placement> planBatch(List<TaskView> candidates,
                                          List<OccupiedBlock> initialBusy,
                                          OffsetDateTime now,
                                          OffsetDateTime defaultHorizonEnd) {
        return planBatch(candidates, initialBusy, now, defaultHorizonEnd, defaultPreference());
    }

    /** 按用户显性设定批量规划（返回简明 Placement 映射） */
    public Map<UUID, Placement> planBatch(List<TaskView> candidates,
                                          List<OccupiedBlock> initialBusy,
                                          OffsetDateTime now,
                                          OffsetDateTime defaultHorizonEnd,
                                          SchedulePreference pref) {
        BatchPlanResult detailed = planBatchDetailed(candidates, initialBusy, now, defaultHorizonEnd, pref);
        Map<UUID, Placement> simple = new LinkedHashMap<>();
        detailed.placements().forEach((id, dp) -> simple.put(id, new Placement(dp.start(), dp.end())));
        return simple;
    }

    /**
     * 完整批量规划：返回每条任务的落点 + 命中的显性规则标签 + 未排入原因，供工作台规则 Diff 预览与落库复用。
     */
    public BatchPlanResult planBatchDetailed(List<TaskView> candidates,
                                             List<OccupiedBlock> initialBusy,
                                             OffsetDateTime now,
                                             OffsetDateTime defaultHorizonEnd,
                                             SchedulePreference rawPref) {
        return planBatchDetailed(candidates, initialBusy, now, defaultHorizonEnd, rawPref, Set.of(), Map.of());
    }

    /**
     * 完整批量规划（支持临时解锁固定日程 {@code unlockedFixedTaskIds} 与其原始时长保留 {@code durationOverrides}）。
     */
    public BatchPlanResult planBatchDetailed(List<TaskView> candidates,
                                             List<OccupiedBlock> initialBusy,
                                             OffsetDateTime now,
                                             OffsetDateTime defaultHorizonEnd,
                                             SchedulePreference rawPref,
                                             Set<UUID> unlockedFixedTaskIds,
                                             Map<UUID, Duration> durationOverrides) {
        SchedulePreference pref = rawPref == null ? defaultPreference() : rawPref;
        Set<UUID> unlocked = unlockedFixedTaskIds == null ? Set.of() : unlockedFixedTaskIds;
        Map<UUID, Duration> durations = durationOverrides == null ? Map.of() : durationOverrides;
        List<OccupiedBlock> occupied = new ArrayList<>(initialBusy == null ? List.of() : initialBusy);
        Map<UUID, DetailedPlacement> placements = new LinkedHashMap<>();
        Map<UUID, String> unscheduledReasons = new LinkedHashMap<>();
        if (candidates == null || candidates.isEmpty()) {
            return new BatchPlanResult(placements, unscheduledReasons);
        }

        List<TaskView> fixedTasks = new ArrayList<>();
        List<TaskView> boundedTasks = new ArrayList<>();
        List<TaskView> flexibleTasks = new ArrayList<>();

        for (TaskView task : candidates) {
            boolean isUnlockedFixed = unlocked.contains(task.id());
            if (!isUnlockedFixed && FreeSlotCalculator.isFixedSchedule(task, pref)) {
                fixedTasks.add(task);
            } else if (!isUnlockedFixed && task.windowStart() != null && task.windowEnd() != null
                    && task.windowEnd().isAfter(task.windowStart())) {
                boundedTasks.add(task);
            } else {
                flexibleTasks.add(task);
            }
        }

        Comparator<TaskView> anchorOrder = Comparator
                .comparing(RuleSchedulePlanner::effectiveAnchorTime, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(TaskView::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(TaskView::id);

        fixedTasks.sort(anchorOrder);
        boundedTasks.sort(anchorOrder);
        if (pref.preferSamePlaceClustering()) {
            sortFlexibleByPlaceAndUrgency(flexibleTasks);
        } else {
            flexibleTasks.sort(anchorOrder);
        }

        // 1. 固定日程优先原位锁定
        for (TaskView task : fixedTasks) {
            SingleResult r = placeSingleInternal(task, now, occupied, defaultHorizonEnd, durations.get(task.id()), pref, false);
            if (r.placement() != null) {
                placements.put(task.id(), r.placement());
                occupied.add(toOccupied(task, r.placement().toPlacement(), true));
            } else {
                unscheduledReasons.put(task.id(), r.unscheduledReason());
            }
        }

        // 2. 有界弹性窗口次之
        for (TaskView task : boundedTasks) {
            SingleResult r = placeSingleInternal(task, now, occupied, defaultHorizonEnd, durations.get(task.id()), pref, false);
            if (r.placement() != null) {
                placements.put(task.id(), r.placement());
                occupied.add(toOccupied(task, r.placement().toPlacement(), false));
            } else {
                unscheduledReasons.put(task.id(), r.unscheduledReason());
            }
        }

        // 3. 弹性任务（含用户临时解锁为弹性的固定日程，按用户设定执行地点聚合、DDL 分散与每日负荷上限）
        for (TaskView task : flexibleTasks) {
            boolean isUnlockedFixed = unlocked.contains(task.id());
            SingleResult r = placeSingleInternal(
                    task, now, occupied, defaultHorizonEnd, durations.get(task.id()), pref, isUnlockedFixed);
            if (r.placement() != null) {
                placements.put(task.id(), r.placement());
                occupied.add(toOccupied(task, r.placement().toPlacement(), false));
            } else {
                unscheduledReasons.put(task.id(), r.unscheduledReason());
            }
        }

        return new BatchPlanResult(placements, unscheduledReasons);
    }

    /** 兼容旧签名：使用默认设定求解单条任务 */
    public Placement placeSingle(TaskView task,
                                 OffsetDateTime now,
                                 List<OccupiedBlock> occupied,
                                 OffsetDateTime defaultHorizonEnd,
                                 Duration durationOverride) {
        return placeSingle(task, now, occupied, defaultHorizonEnd, durationOverride, defaultPreference());
    }

    /** 按用户设定求解单条任务 */
    public Placement placeSingle(TaskView task,
                                 OffsetDateTime now,
                                 List<OccupiedBlock> occupied,
                                 OffsetDateTime defaultHorizonEnd,
                                 Duration durationOverride,
                                 SchedulePreference pref) {
        DetailedPlacement dp = placeSingleDetailed(task, now, occupied, defaultHorizonEnd, durationOverride, pref);
        return dp == null ? null : dp.toPlacement();
    }

    public DetailedPlacement placeSingleDetailed(TaskView task,
                                                 OffsetDateTime now,
                                                 List<OccupiedBlock> occupied,
                                                 OffsetDateTime defaultHorizonEnd,
                                                 Duration durationOverride,
                                                 SchedulePreference rawPref) {
        return placeSingleDetailed(task, now, occupied, defaultHorizonEnd, durationOverride, rawPref, false);
    }

    public DetailedPlacement placeSingleDetailed(TaskView task,
                                                 OffsetDateTime now,
                                                 List<OccupiedBlock> occupied,
                                                 OffsetDateTime defaultHorizonEnd,
                                                 Duration durationOverride,
                                                 SchedulePreference rawPref,
                                                 boolean unlockedFixed) {
        SchedulePreference pref = rawPref == null ? defaultPreference() : rawPref;
        return placeSingleInternal(task, now, occupied, defaultHorizonEnd, durationOverride, pref, unlockedFixed).placement();
    }

    /** 兼容旧签名：单条重排 */
    public Placement placeAfterForSingleReplan(TaskView task,
                                               OffsetDateTime now,
                                               OffsetDateTime afterExclusive,
                                               List<OccupiedBlock> occupied,
                                               OffsetDateTime defaultHorizonEnd,
                                               Duration duration) {
        return placeAfterForSingleReplan(task, now, afterExclusive, occupied, defaultHorizonEnd, duration, defaultPreference());
    }

    /** 单条重排专用：按用户设定在 afterExclusive 之后寻找下一个合法避让时段，无解则回退全窗口 */
    public Placement placeAfterForSingleReplan(TaskView task,
                                               OffsetDateTime now,
                                               OffsetDateTime afterExclusive,
                                               List<OccupiedBlock> occupied,
                                               OffsetDateTime defaultHorizonEnd,
                                               Duration duration,
                                               SchedulePreference rawPref) {
        SchedulePreference pref = rawPref == null ? defaultPreference() : rawPref;
        OffsetDateTime ws = task.windowStart() == null
                ? null : Times.of(task.windowStart()).withSecond(0).withNano(0);
        OffsetDateTime we = task.windowEnd() == null
                ? null : Times.of(task.windowEnd()).withSecond(0).withNano(0);
        OffsetDateTime ddl = task.deadline() == null
                ? null : Times.of(task.deadline()).withSecond(0).withNano(0);
        OffsetDateTime baseEarliest = (ws != null && ws.isAfter(now)) ? ws : now;
        OffsetDateTime effDdl = effectiveDeadline(baseEarliest, ddl, duration, pref);
        OffsetDateTime latest = we != null ? we : effDdl;
        OffsetDateTime horizonEnd = computeTaskHorizon(defaultHorizonEnd, ws, we, ddl);
        OffsetDateTime effectiveLatest = latest != null ? latest : horizonEnd;
        OffsetDateTime preferredEarliest = afterExclusive.isAfter(baseEarliest) ? afterExclusive : baseEarliest;

        String placeKey = FreeSlotCalculator.normalizePlaceKey(task);
        String taskType = task.type();
        Map<LocalDate, Long> loadByDay = elasticMinutesByDay(occupied);

        for (int bufferMin : bufferFallbacks(pref)) {
            Placement next = findInDateRange(preferredEarliest, effectiveLatest, duration, occupied,
                    placeKey, taskType, preferredEarliest.toLocalDate(), effectiveLatest.toLocalDate(),
                    bufferMin, pref, loadByDay, true);
            if (next != null) {
                return next;
            }
        }
        if (ws != null && we != null && pref.allowExplicitWindowOverride()) {
            OffsetDateTime explicit = placeInExplicitWindow(preferredEarliest, we, duration, occupied, placeKey, taskType, pref);
            if (explicit != null) {
                return new Placement(explicit, explicit.plus(duration));
            }
        }
        return placeSingle(task, now, occupied, defaultHorizonEnd, duration, pref);
    }

    private SingleResult placeSingleInternal(TaskView task,
                                             OffsetDateTime now,
                                             List<OccupiedBlock> occupied,
                                             OffsetDateTime defaultHorizonEnd,
                                             Duration durationOverride,
                                             SchedulePreference pref,
                                             boolean unlockedFixed) {
        OffsetDateTime origWs = task.windowStart() == null
                ? null : Times.of(task.windowStart()).withSecond(0).withNano(0);
        OffsetDateTime origWe = task.windowEnd() == null
                ? null : Times.of(task.windowEnd()).withSecond(0).withNano(0);
        // 临时解锁固定日程：放宽原固定 windowStart/windowEnd 限制，允许挪动至其他空闲时段，同时保留原始时长
        OffsetDateTime ws = unlockedFixed ? null : origWs;
        OffsetDateTime we = unlockedFixed ? null : origWe;
        OffsetDateTime ddl = task.deadline() == null
                ? null : Times.of(task.deadline()).withSecond(0).withNano(0);

        if (ws != null && we != null && !we.isAfter(now)) {
            return SingleResult.fail("任务时间窗口已过期");
        }
        if (ws == null && ddl != null && !ddl.isAfter(now)) {
            return SingleResult.fail("任务截止时间已过期");
        }

        Duration minDur = pref.minBlockDuration();
        Duration maxDur = pref.maxBlockDuration();
        Duration duration;
        if (durationOverride != null) {
            duration = durationOverride;
        } else if (unlockedFixed && origWs != null && origWe != null && origWe.isAfter(origWs)) {
            duration = Duration.between(origWs, origWe);
        } else {
            duration = FreeSlotCalculator.resolveDuration(task, pref);
        }
        if (duration.compareTo(minDur) < 0) {
            duration = minDur;
        } else if (duration.compareTo(maxDur) > 0) {
            duration = maxDur;
        }

        OffsetDateTime horizonEnd = computeTaskHorizon(defaultHorizonEnd, ws, we, ddl);
        String placeKey = FreeSlotCalculator.normalizePlaceKey(task);
        String taskType = task.type();
        Map<LocalDate, Long> loadByDay = elasticMinutesByDay(occupied);

        // A. 固定日程（精确起止/开始时刻，严禁移走）
        if (!unlockedFixed && FreeSlotCalculator.isFixedSchedule(task, pref) && ws != null) {
            OffsetDateTime effEnd = (we != null && we.isAfter(ws)) ? we : ws.plus(duration);
            if (!effEnd.isAfter(now)) {
                return SingleResult.fail("固定日程已结束");
            }
            OffsetDateTime exactStart = ws.isBefore(now) ? now : ws;
            Duration remainingSpan = Duration.between(exactStart, effEnd);
            if (remainingSpan.compareTo(minDur) < 0) {
                return SingleResult.fail("固定日程剩余时长不足");
            }
            if (!hasDirectOverlap(exactStart, effEnd, occupied)) {
                return SingleResult.ok(new DetailedPlacement(exactStart, effEnd, List.of("锁定固定日程")));
            }
            Duration fallback = pref.durationForType(task.type());
            if (fallback.compareTo(remainingSpan) < 0) {
                OffsetDateTime sub = placeInExplicitWindow(exactStart, effEnd, fallback, occupied, placeKey, taskType, pref);
                if (sub != null) {
                    return SingleResult.ok(new DetailedPlacement(sub, sub.plus(fallback), List.of("固定窗口内避让冲突")));
                }
            }
            return SingleResult.fail("固定时段与已有安排直接冲突");
        }

        // B. 有界弹性窗口任务（ws != null && we != null）
        if (ws != null && we != null && we.isAfter(ws)) {
            OffsetDateTime earliest = ws.isAfter(now) ? ws : now;
            if (Duration.between(earliest, we).compareTo(duration) < 0) {
                return SingleResult.fail("任务时间窗口剩余时长不足");
            }
            if (pref.preferSamePlaceClustering()) {
                Placement samePlace = tryPlaceNearSamePlace(earliest, we, duration, occupied, placeKey, taskType, pref, loadByDay);
                if (samePlace != null) {
                    return SingleResult.ok(new DetailedPlacement(samePlace.start(), samePlace.end(),
                            buildRuleTags(pref, true, false, false, false, false)));
                }
            }
            for (int bufferMin : bufferFallbacks(pref)) {
                Placement regular = findInDateRange(earliest, we, duration, occupied, placeKey, taskType,
                        earliest.toLocalDate(), we.toLocalDate(), bufferMin, pref, loadByDay, true);
                if (regular != null) {
                    return SingleResult.ok(new DetailedPlacement(regular.start(), regular.end(),
                            buildRuleTags(pref, false, false, false, false, bufferMin > 0)));
                }
            }
            // 若因每日负荷上限排不下但任务窗口受限，再放宽负荷上限试一次常规段
            if (pref.maxDailyElasticMinutes() > 0) {
                for (int bufferMin : bufferFallbacks(pref)) {
                    Placement overflow = findInDateRange(earliest, we, duration, occupied, placeKey, taskType,
                            earliest.toLocalDate(), we.toLocalDate(), bufferMin, pref, loadByDay, false);
                    if (overflow != null) {
                        return SingleResult.ok(new DetailedPlacement(overflow.start(), overflow.end(),
                                buildRuleTags(pref, false, false, false, false, bufferMin > 0)));
                    }
                }
            }
            if (pref.allowExplicitWindowOverride()) {
                OffsetDateTime explicit = placeInExplicitWindow(earliest, we, duration, occupied, placeKey, taskType, pref);
                if (explicit != null) {
                    return SingleResult.ok(new DetailedPlacement(explicit, explicit.plus(duration),
                            List.of("显式窄窗口内落位")));
                }
            }
            return SingleResult.fail("任务限定窗口内无可用空闲时段");
        }

        // C. 纯截止任务或无时间浮动任务（严格遵守个人作息窗 + 避让段）
        OffsetDateTime earliest = (ws != null && ws.isAfter(now)) ? ws : now;
        boolean appliedSafetyBuffer = false;
        OffsetDateTime effDdl = ddl;
        if (ddl != null && pref.ddlSafetyBufferMinutes() > 0) {
            OffsetDateTime buffered = ddl.minusMinutes(pref.ddlSafetyBufferMinutes());
            if (!buffered.isBefore(earliest.plus(duration))) {
                effDdl = buffered;
                appliedSafetyBuffer = true;
            }
        }
        OffsetDateTime latest = effDdl != null ? effDdl : horizonEnd;
        if (!latest.isAfter(earliest)) {
            return SingleResult.fail("截止时间前剩余窗口不足");
        }

        LocalDate maxDay = latest.toLocalDate();
        if (maxDay.isAfter(horizonEnd.toLocalDate())) {
            maxDay = horizonEnd.toLocalDate();
        }

        boolean isFarDdl = ddl != null && ChronoUnit.HOURS.between(earliest, ddl) > pref.farDdlThresholdHours();
        List<LocalDate> orderedDays = buildPreferredDays(earliest, effDdl, maxDay, occupied, placeKey, pref);

        // 先尝试在优选日期内贴靠同地点已有块相邻排布
        if (pref.preferSamePlaceClustering() && placeKey != null) {
            Placement clustered = tryClusterOnDays(orderedDays, earliest, latest, duration, occupied,
                    placeKey, taskType, pref, loadByDay, true);
            if (clustered != null) {
                return SingleResult.ok(new DetailedPlacement(clustered.start(), clustered.end(),
                        buildRuleTags(pref, true, isFarDdl, appliedSafetyBuffer, false, false)));
            }
        }

        // 按优选日期顺序寻找满足缓冲间隙与单日负荷上限的空闲时段
        boolean hitDailyCap = false;
        for (int bufferMin : bufferFallbacks(pref)) {
            for (LocalDate day : orderedDays) {
                if (exceedsDailyCap(day, duration, loadByDay, pref)) {
                    hitDailyCap = true;
                    continue;
                }
                Placement onDay = findOnSingleDay(day, earliest, latest, duration, occupied,
                        placeKey, taskType, bufferMin, pref);
                if (onDay != null) {
                    return SingleResult.ok(new DetailedPlacement(onDay.start(), onDay.end(),
                            buildRuleTags(pref, false, isFarDdl, appliedSafetyBuffer,
                                    pref.maxDailyElasticMinutes() > 0, bufferMin > 0)));
                }
            }
        }

        // 若启用了安全余量导致塞不下，最后一次回退至原始 deadline 重试，避免漏排临近死线任务
        if (appliedSafetyBuffer && ddl != null) {
            for (int bufferMin : bufferFallbacks(pref)) {
                for (LocalDate day : orderedDays) {
                    if (exceedsDailyCap(day, duration, loadByDay, pref)) {
                        hitDailyCap = true;
                        continue;
                    }
                    Placement onDay = findOnSingleDay(day, earliest, ddl, duration, occupied,
                            placeKey, taskType, bufferMin, pref);
                    if (onDay != null) {
                        return SingleResult.ok(new DetailedPlacement(onDay.start(), onDay.end(),
                                buildRuleTags(pref, false, isFarDdl, false,
                                        pref.maxDailyElasticMinutes() > 0, bufferMin > 0)));
                    }
                }
            }
        }

        if (hitDailyCap && pref.maxDailyElasticMinutes() > 0) {
            return SingleResult.fail("目标窗口内每日弹性负荷已达上限（" + pref.maxDailyElasticMinutes() + " 分钟）");
        }
        return SingleResult.fail("目标时间范围内无合适空闲时段");
    }

    private List<String> buildRuleTags(SchedulePreference pref,
                                       boolean clustered,
                                       boolean farDdlSpread,
                                       boolean ddlSafetyBuffer,
                                       boolean dailyCapApplied,
                                       boolean hasInterBuffer) {
        Set<String> tags = new LinkedHashSet<>();
        if (clustered) {
            tags.add("同地点顺路打包");
        }
        if (farDdlSpread) {
            String range = pref.ddlLeadDaysMin() == pref.ddlLeadDaysMax()
                    ? String.valueOf(pref.ddlLeadDaysMin())
                    : pref.ddlLeadDaysMin() + "–" + pref.ddlLeadDaysMax();
            tags.add("DDL 前 " + range + " 天分散");
        }
        if (ddlSafetyBuffer && pref.ddlSafetyBufferMinutes() > 0) {
            tags.add("预留 " + pref.ddlSafetyBufferMinutes() + "m 截止余量");
        }
        if (pref.hasAnyAvoidPeriod()) {
            tags.add("遵守作息与避让段");
        }
        if (dailyCapApplied) {
            tags.add("单日负荷 ≤" + pref.maxDailyElasticMinutes() + "m");
        }
        if (hasInterBuffer && pref.interBlockBufferMinutes() > 0 && tags.size() < 3) {
            tags.add("跨块缓冲 " + pref.interBlockBufferMinutes() + "m");
        }
        List<String> list = new ArrayList<>(tags);
        return list.size() > 3 ? list.subList(0, 3) : list;
    }

    private void sortFlexibleByPlaceAndUrgency(List<TaskView> tasks) {
        if (tasks.size() <= 1) {
            return;
        }
        Map<String, OffsetDateTime> placeMinAnchor = new HashMap<>();
        Map<String, Integer> placeCount = new HashMap<>();
        for (TaskView t : tasks) {
            String pk = FreeSlotCalculator.normalizePlaceKey(t);
            if (pk == null) {
                continue;
            }
            placeCount.merge(pk, 1, Integer::sum);
            OffsetDateTime anchor = effectiveAnchorTime(t);
            if (anchor != null) {
                placeMinAnchor.merge(pk, anchor, (a, b) -> a.isBefore(b) ? a : b);
            }
        }
        tasks.sort((a, b) -> {
            String pa = FreeSlotCalculator.normalizePlaceKey(a);
            String pb = FreeSlotCalculator.normalizePlaceKey(b);
            OffsetDateTime ga = pa != null && placeCount.getOrDefault(pa, 0) > 1
                    ? placeMinAnchor.getOrDefault(pa, effectiveAnchorTime(a))
                    : effectiveAnchorTime(a);
            OffsetDateTime gb = pb != null && placeCount.getOrDefault(pb, 0) > 1
                    ? placeMinAnchor.getOrDefault(pb, effectiveAnchorTime(b))
                    : effectiveAnchorTime(b);
            int cmp = Comparator.nullsLast(Comparator.<OffsetDateTime>naturalOrder()).compare(ga, gb);
            if (cmp != 0) {
                return cmp;
            }
            if (Objects.equals(pa, pb)) {
                int inner = Comparator.nullsLast(Comparator.<OffsetDateTime>naturalOrder())
                        .compare(effectiveAnchorTime(a), effectiveAnchorTime(b));
                return inner != 0 ? inner : a.id().compareTo(b.id());
            }
            if (pa != null && pb != null) {
                return pa.compareTo(pb);
            }
            return a.id().compareTo(b.id());
        });
    }

    private List<LocalDate> buildPreferredDays(OffsetDateTime earliest,
                                               OffsetDateTime ddl,
                                               LocalDate maxDay,
                                               List<OccupiedBlock> occupied,
                                               String placeKey,
                                               SchedulePreference pref) {
        LocalDate startDay = earliest.toLocalDate();
        if (maxDay.isBefore(startDay)) {
            return List.of();
        }
        Map<LocalDate, Long> loadByDay = elasticMinutesByDay(occupied);

        // 无 DDL 浮动任务：在设定分散天数内按负载从轻到重分散，再向后延展
        if (ddl == null) {
            int spread = Math.max(1, pref.floatingSpreadDays());
            List<LocalDate> near = new ArrayList<>();
            LocalDate nearEnd = startDay.plusDays(spread - 1L);
            if (nearEnd.isAfter(maxDay)) {
                nearEnd = maxDay;
            }
            for (LocalDate d = startDay; !d.isAfter(nearEnd); d = d.plusDays(1)) {
                near.add(d);
            }
            near.sort(Comparator.comparingLong((LocalDate d) -> loadByDay.getOrDefault(d, 0L))
                    .thenComparing(Comparator.naturalOrder()));
            List<LocalDate> all = new ArrayList<>(near);
            for (LocalDate d = nearEnd.plusDays(1); !d.isAfter(maxDay); d = d.plusDays(1)) {
                all.add(d);
            }
            return all;
        }

        long hoursUntilDdl = ChronoUnit.HOURS.between(earliest, ddl);
        if (hoursUntilDdl <= pref.farDdlThresholdHours()) {
            List<LocalDate> asc = new ArrayList<>();
            for (LocalDate d = startDay; !d.isAfter(maxDay); d = d.plusDays(1)) {
                asc.add(d);
            }
            return asc;
        }

        // 远期 DDL：核心优先带为 [ddlDay - ddlLeadDaysMax, ddlDay - ddlLeadDaysMin]
        LocalDate ddlDay = ddl.toLocalDate();
        LocalDate prefStart = ddlDay.minusDays(pref.ddlLeadDaysMax());
        if (prefStart.isBefore(startDay)) {
            prefStart = startDay;
        }
        LocalDate prefEnd = ddlDay.minusDays(pref.ddlLeadDaysMin());
        if (prefEnd.isBefore(startDay)) {
            prefEnd = startDay;
        }
        if (prefEnd.isAfter(maxDay)) {
            prefEnd = maxDay;
        }

        List<LocalDate> primary = new ArrayList<>();
        for (LocalDate d = prefStart; !d.isAfter(prefEnd); d = d.plusDays(1)) {
            primary.add(d);
        }

        List<LocalDate> samePlaceDays = new ArrayList<>();
        if (pref.preferSamePlaceClustering() && placeKey != null) {
            LocalDate clusterFloor = ddlDay.minusDays(pref.ddlLeadDaysMax() + 1L);
            if (clusterFloor.isBefore(startDay)) {
                clusterFloor = startDay;
            }
            for (OccupiedBlock b : occupied) {
                if (!placeKey.equals(b.placeKey())) {
                    continue;
                }
                LocalDate bd = b.start().toLocalDate();
                if (!bd.isBefore(clusterFloor) && !bd.isAfter(maxDay) && !samePlaceDays.contains(bd)) {
                    samePlaceDays.add(bd);
                }
            }
            samePlaceDays.sort(Comparator.naturalOrder());
        }

        primary.sort(Comparator.comparingLong((LocalDate d) -> loadByDay.getOrDefault(d, 0L))
                .thenComparing(Comparator.naturalOrder()));

        List<LocalDate> result = new ArrayList<>();
        for (LocalDate d : samePlaceDays) {
            if (!result.contains(d)) {
                result.add(d);
            }
        }
        for (LocalDate d : primary) {
            if (!result.contains(d)) {
                result.add(d);
            }
        }
        if (!ddlDay.isAfter(maxDay) && !ddlDay.isBefore(startDay) && !result.contains(ddlDay)) {
            result.add(ddlDay);
        }
        for (LocalDate d = prefStart.minusDays(1); !d.isBefore(startDay); d = d.minusDays(1)) {
            if (!result.contains(d)) {
                result.add(d);
            }
        }
        return result;
    }

    private Placement tryClusterOnDays(List<LocalDate> days,
                                       OffsetDateTime earliest,
                                       OffsetDateTime latest,
                                       Duration duration,
                                       List<OccupiedBlock> occupied,
                                       String placeKey,
                                       String taskType,
                                       SchedulePreference pref,
                                       Map<LocalDate, Long> loadByDay,
                                       boolean enforceDailyCap) {
        int sameGap = Math.max(0, pref.samePlaceBufferMinutes());
        int interBuf = Math.max(0, pref.interBlockBufferMinutes());
        for (LocalDate day : days) {
            if (enforceDailyCap && exceedsDailyCap(day, duration, loadByDay, pref)) {
                continue;
            }
            List<OccupiedBlock> sameDaySamePlace = occupied.stream()
                    .filter(b -> placeKey.equals(b.placeKey()) && b.start().toLocalDate().equals(day))
                    .sorted(Comparator.comparing(OccupiedBlock::start))
                    .toList();
            if (sameDaySamePlace.isEmpty()) {
                continue;
            }
            List<FreeSlotCalculator.TimeInterval> bands = freeSlotCalculator.buildDailyActiveBands(day, true, pref);
            for (OccupiedBlock anchor : sameDaySamePlace) {
                OffsetDateTime afterStart = FreeSlotCalculator.alignTo5Min(anchor.end().plusMinutes(sameGap));
                OffsetDateTime afterEnd = afterStart.plus(duration);
                if (fitsBandsAndConstraints(afterStart, afterEnd, earliest, latest, bands, occupied, placeKey, taskType, interBuf, pref)) {
                    return new Placement(afterStart, afterEnd);
                }
                OffsetDateTime beforeEnd = anchor.start().minusMinutes(sameGap);
                OffsetDateTime beforeStart = floorTo5Min(beforeEnd.minus(duration));
                OffsetDateTime adjBeforeEnd = beforeStart.plus(duration);
                if (fitsBandsAndConstraints(beforeStart, adjBeforeEnd, earliest, latest, bands, occupied, placeKey, taskType, interBuf, pref)) {
                    return new Placement(beforeStart, adjBeforeEnd);
                }
            }
        }
        return null;
    }

    private Placement tryPlaceNearSamePlace(OffsetDateTime earliest,
                                            OffsetDateTime latest,
                                            Duration duration,
                                            List<OccupiedBlock> occupied,
                                            String placeKey,
                                            String taskType,
                                            SchedulePreference pref,
                                            Map<LocalDate, Long> loadByDay) {
        if (placeKey == null) {
            return null;
        }
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate d = earliest.toLocalDate(); !d.isAfter(latest.toLocalDate()); d = d.plusDays(1)) {
            days.add(d);
        }
        return tryClusterOnDays(days, earliest, latest, duration, occupied, placeKey, taskType, pref, loadByDay, true);
    }

    private Placement findInDateRange(OffsetDateTime earliest,
                                      OffsetDateTime latest,
                                      Duration duration,
                                      List<OccupiedBlock> occupied,
                                      String placeKey,
                                      String taskType,
                                      LocalDate fromDay,
                                      LocalDate toDay,
                                      int interBufferMin,
                                      SchedulePreference pref,
                                      Map<LocalDate, Long> loadByDay,
                                      boolean enforceDailyCap) {
        for (LocalDate day = fromDay; !day.isAfter(toDay); day = day.plusDays(1)) {
            if (enforceDailyCap && exceedsDailyCap(day, duration, loadByDay, pref)) {
                continue;
            }
            Placement found = findOnSingleDay(day, earliest, latest, duration, occupied, placeKey, taskType, interBufferMin, pref);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private Placement findOnSingleDay(LocalDate day,
                                      OffsetDateTime earliest,
                                      OffsetDateTime latest,
                                      Duration duration,
                                      List<OccupiedBlock> occupied,
                                      String placeKey,
                                      String taskType,
                                      int interBufferMin,
                                      SchedulePreference pref) {
        List<FreeSlotCalculator.TimeInterval> bands = freeSlotCalculator.buildDailyActiveBands(day, true, pref);
        int alignStep = pref.slotAlignMinutes();
        for (FreeSlotCalculator.TimeInterval band : bands) {
            OffsetDateTime bandStart = band.start().isBefore(earliest) ? earliest : band.start();
            OffsetDateTime bandEnd = (latest != null && latest.isBefore(band.end())) ? latest : band.end();
            if (!bandEnd.isAfter(bandStart)) {
                continue;
            }
            OffsetDateTime candidate = FreeSlotCalculator.alignToStep(bandStart, alignStep);
            if (candidate.isBefore(bandStart) || candidate.plus(duration).isAfter(bandEnd)) {
                candidate = FreeSlotCalculator.alignTo5Min(bandStart);
            }
            for (int guard = 0; guard < 180; guard++) {
                OffsetDateTime end = candidate.plus(duration);
                if (end.isAfter(bandEnd)) {
                    break;
                }
                OccupiedBlock blocker = findFirstBlocker(candidate, end, occupied, placeKey, taskType, interBufferMin, pref);
                if (blocker == null) {
                    return new Placement(candidate, end);
                }
                int reqGap = requiredGapMinutes(placeKey, taskType, blocker, interBufferMin, pref);
                OffsetDateTime nextCandidate = FreeSlotCalculator.alignTo5Min(blocker.end().plusMinutes(reqGap));
                if (!nextCandidate.isAfter(candidate)) {
                    nextCandidate = candidate.plusMinutes(5);
                }
                candidate = nextCandidate;
            }
        }
        return null;
    }

    private boolean fitsBandsAndConstraints(OffsetDateTime start,
                                            OffsetDateTime end,
                                            OffsetDateTime earliest,
                                            OffsetDateTime latest,
                                            List<FreeSlotCalculator.TimeInterval> bands,
                                            List<OccupiedBlock> occupied,
                                            String placeKey,
                                            String taskType,
                                            int interBufferMin,
                                            SchedulePreference pref) {
        if (start.isBefore(earliest) || (latest != null && end.isAfter(latest))) {
            return false;
        }
        boolean inBand = false;
        for (FreeSlotCalculator.TimeInterval band : bands) {
            if (!start.isBefore(band.start()) && !end.isAfter(band.end())) {
                inBand = true;
                break;
            }
        }
        if (!inBand) {
            return false;
        }
        return findFirstBlocker(start, end, occupied, placeKey, taskType, interBufferMin, pref) == null;
    }

    private OffsetDateTime placeInExplicitWindow(OffsetDateTime earliest,
                                                 OffsetDateTime latest,
                                                 Duration duration,
                                                 List<OccupiedBlock> occupied,
                                                 String placeKey,
                                                 String taskType,
                                                 SchedulePreference pref) {
        OffsetDateTime candidate = earliest.withSecond(0).withNano(0);
        int bufferMin = Math.min(pref.minFallbackBufferMinutes(), pref.interBlockBufferMinutes());
        for (int guard = 0; guard < 200; guard++) {
            OffsetDateTime end = candidate.plus(duration);
            if (end.isAfter(latest)) {
                return null;
            }
            OccupiedBlock blocker = findFirstBlocker(candidate, end, occupied, placeKey, taskType, bufferMin, pref);
            if (blocker == null) {
                return candidate;
            }
            int reqGap = requiredGapMinutes(placeKey, taskType, blocker, bufferMin, pref);
            OffsetDateTime next = blocker.end().plusMinutes(reqGap).withSecond(0).withNano(0);
            candidate = next.isAfter(candidate) ? next : candidate.plusMinutes(5);
        }
        candidate = earliest.withSecond(0).withNano(0);
        for (int guard = 0; guard < 200; guard++) {
            OffsetDateTime end = candidate.plus(duration);
            if (end.isAfter(latest)) {
                return null;
            }
            OccupiedBlock overlap = findFirstDirectOverlap(candidate, end, occupied);
            if (overlap == null) {
                return candidate;
            }
            candidate = overlap.end().plusMinutes(5).withSecond(0).withNano(0);
        }
        return null;
    }

    private OccupiedBlock findFirstBlocker(OffsetDateTime start,
                                           OffsetDateTime end,
                                           List<OccupiedBlock> occupied,
                                           String placeKey,
                                           String taskType,
                                           int interBufferMin,
                                           SchedulePreference pref) {
        for (OccupiedBlock block : occupied) {
            int gap = requiredGapMinutes(placeKey, taskType, block, interBufferMin, pref);
            OffsetDateTime paddedStart = block.start().minusMinutes(gap);
            OffsetDateTime paddedEnd = block.end().plusMinutes(gap);
            if (start.isBefore(paddedEnd) && end.isAfter(paddedStart)) {
                return block;
            }
        }
        return null;
    }

    private int requiredGapMinutes(String placeKey,
                                   String taskType,
                                   OccupiedBlock other,
                                   int interBufferMin,
                                   SchedulePreference pref) {
        if (pref.preferSamePlaceClustering() && placeKey != null && placeKey.equals(other.placeKey())) {
            return Math.max(0, pref.samePlaceBufferMinutes());
        }
        return Math.max(0, interBufferMin);
    }

    private int[] bufferFallbacks(SchedulePreference pref) {
        int primary = Math.max(0, pref.interBlockBufferMinutes());
        int fallback = Math.max(0, Math.min(primary, pref.minFallbackBufferMinutes()));
        if (primary > fallback) {
            return new int[]{primary, fallback};
        }
        return new int[]{primary};
    }

    private static boolean exceedsDailyCap(LocalDate day,
                                           Duration taskDuration,
                                           Map<LocalDate, Long> loadByDay,
                                           SchedulePreference pref) {
        int cap = pref.maxDailyElasticMinutes();
        if (cap <= 0) {
            return false;
        }
        long current = loadByDay.getOrDefault(day, 0L);
        long needed = Math.max(1, taskDuration.toMinutes());
        // 单任务本身时长超过上限时允许单独放入空日，避免永远无解
        if (current == 0 && needed > cap) {
            return false;
        }
        return current + needed > cap;
    }

    private static OffsetDateTime effectiveDeadline(OffsetDateTime earliest,
                                                    OffsetDateTime ddl,
                                                    Duration duration,
                                                    SchedulePreference pref) {
        if (ddl == null || pref.ddlSafetyBufferMinutes() <= 0) {
            return ddl;
        }
        OffsetDateTime buffered = ddl.minusMinutes(pref.ddlSafetyBufferMinutes());
        return buffered.isBefore(earliest.plus(duration)) ? ddl : buffered;
    }

    private SchedulePreference defaultPreference() {
        return SchedulePreference.defaults(properties);
    }

    private static boolean hasDirectOverlap(OffsetDateTime start, OffsetDateTime end, List<OccupiedBlock> occupied) {
        return findFirstDirectOverlap(start, end, occupied) != null;
    }

    private static OccupiedBlock findFirstDirectOverlap(OffsetDateTime start, OffsetDateTime end, List<OccupiedBlock> occupied) {
        for (OccupiedBlock block : occupied) {
            if (block.start().isBefore(end) && block.end().isAfter(start)) {
                return block;
            }
        }
        return null;
    }

    public static Map<LocalDate, Long> elasticMinutesByDay(List<OccupiedBlock> occupied) {
        Map<LocalDate, Long> map = new HashMap<>();
        if (occupied == null) {
            return map;
        }
        for (OccupiedBlock b : occupied) {
            if (b.fixed()) {
                continue;
            }
            long mins = Math.max(1, Duration.between(b.start(), b.end()).toMinutes());
            map.merge(b.start().toLocalDate(), mins, Long::sum);
        }
        return map;
    }

    private static OffsetDateTime floorTo5Min(OffsetDateTime time) {
        OffsetDateTime t = Times.of(time).withSecond(0).withNano(0);
        int rem = t.getMinute() % 5;
        return t.minusMinutes(rem);
    }

    public static OffsetDateTime computeTaskHorizon(OffsetDateTime baseHorizon,
                                                    OffsetDateTime ws,
                                                    OffsetDateTime we,
                                                    OffsetDateTime ddl) {
        OffsetDateTime h = baseHorizon;
        if (we != null && we.plusDays(1).isAfter(h)) {
            h = we.plusDays(1);
        }
        if (ws != null && ws.plusDays(2).isAfter(h)) {
            h = ws.plusDays(2);
        }
        if (ddl != null && ddl.plusDays(1).isAfter(h)) {
            h = ddl.plusDays(1);
        }
        return h;
    }

    private static OffsetDateTime effectiveAnchorTime(TaskView task) {
        if (task.windowEnd() != null) {
            return Times.of(task.windowEnd());
        }
        if (task.windowStart() != null) {
            return Times.of(task.windowStart());
        }
        return Times.of(task.deadline());
    }

    public static OccupiedBlock toOccupied(TaskView task, Placement placement, boolean fixed) {
        return new OccupiedBlock(
                task.id(),
                placement.start(),
                placement.end(),
                task.type(),
                FreeSlotCalculator.normalizePlaceKey(task),
                fixed);
    }

    private record SingleResult(DetailedPlacement placement, String unscheduledReason) {
        static SingleResult ok(DetailedPlacement p) {
            return new SingleResult(p, null);
        }

        static SingleResult fail(String reason) {
            return new SingleResult(null, reason);
        }
    }

    public record Placement(OffsetDateTime start, OffsetDateTime end) {
    }

    public record DetailedPlacement(OffsetDateTime start, OffsetDateTime end, List<String> matchedRules) {
        public DetailedPlacement {
            matchedRules = matchedRules == null ? List.of() : List.copyOf(matchedRules);
        }

        public Placement toPlacement() {
            return new Placement(start, end);
        }
    }

    public record BatchPlanResult(
            Map<UUID, DetailedPlacement> placements,
            Map<UUID, String> unscheduledReasons
    ) {
    }

    public record OccupiedBlock(
            UUID taskId,
            OffsetDateTime start,
            OffsetDateTime end,
            String taskType,
            String placeKey,
            boolean fixed
    ) {
    }
}
