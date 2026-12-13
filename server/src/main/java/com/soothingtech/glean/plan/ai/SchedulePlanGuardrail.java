package com.soothingtech.glean.plan.ai;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.app.FreeSlotCalculator;
import com.soothingtech.glean.plan.app.RuleSchedulePlanner;
import com.soothingtech.glean.plan.domain.Plan;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.task.facade.TaskView;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * AI 智能排程硬校验护栏（SchedulePlanGuardrail）。
 *
 * <p>V18+ 与用户显性 {@link SchedulePreference} 及 Copilot 多轮对话微调完全联动：
 * <ol>
 *   <li>严禁移动或覆盖任何固定日程、用户勾选排除的已有排程，以及用户逐批锁定的预览项；</li>
 *   <li>严禁将任务排在过去时间（{@code < now - 1min}）；</li>
 *   <li>严禁晚于截止时间（{@code end > deadline - ddlSafetyBufferMinutes}）或越出任务自身时间窗；</li>
 *   <li>严禁时间块重叠（既不撞固定日程/锁定块，也不相互重叠）；</li>
 *   <li>单块时长须落在用户设定的 {@code [minBlockMinutes, maxBlockMinutes]} 内，且不侵入夜间禁区；</li>
 *   <li>当 {@code strictAvoidInAi=true} 时，严禁侵入用户启用的午休/晚饭/自定义避让时段（除非显式窄窗口穿透）；</li>
 *   <li>当 {@code maxDailyElasticMinutes > 0} 时，校验当日弹性任务总时长（含锁定/排除的弹性块）不突破单日上限；</li>
 *   <li>对话微调保稳：AI 因临时要求冲突主动声明 {@code unscheduled} 时绝不强行规则硬塞；弱模型漏写未改动项时优先保留上轮合法预览；</li>
 *   <li>局部失效降级：个别触碰护栏的非法时段由上轮合法预览或 {@link RuleSchedulePlanner} 安全兜底；全量失效则安全拦截不破坏现有日程。</li>
 * </ol>
 */
@Component
public class SchedulePlanGuardrail {

    private static final int MAX_REASON_CP = 200;

    private final FreeSlotCalculator freeSlotCalculator;
    private final RuleSchedulePlanner rulePlanner;

    public SchedulePlanGuardrail(FreeSlotCalculator freeSlotCalculator,
                                 RuleSchedulePlanner rulePlanner) {
        this.freeSlotCalculator = freeSlotCalculator;
        this.rulePlanner = rulePlanner;
    }

    /** 兼容旧 6 参签名（使用系统默认排程设定） */
    public GuardedSchedule validate(OffsetDateTime now,
                                    OffsetDateTime horizonEnd,
                                    List<RuleSchedulePlanner.OccupiedBlock> lockedFixedBlocks,
                                    Map<String, TaskView> flexibleByRef,
                                    List<TaskView> orderedFlexibleTasks,
                                    SchedulePlanSkill.SchedulePlanDraft draft) {
        return validate(now, horizonEnd, lockedFixedBlocks, flexibleByRef, orderedFlexibleTasks,
                draft, freeSlotCalculator.defaultPreference(), ValidateOptions.initial(false));
    }

    /** 兼容 V18 7 参签名（初始排程模式） */
    public GuardedSchedule validate(OffsetDateTime now,
                                    OffsetDateTime horizonEnd,
                                    List<RuleSchedulePlanner.OccupiedBlock> lockedFixedBlocks,
                                    Map<String, TaskView> flexibleByRef,
                                    List<TaskView> orderedFlexibleTasks,
                                    SchedulePlanSkill.SchedulePlanDraft draft,
                                    SchedulePreference rawPref) {
        return validate(now, horizonEnd, lockedFixedBlocks, flexibleByRef, orderedFlexibleTasks,
                draft, rawPref, ValidateOptions.initial(false));
    }

    /** 完整 8 参校验（支持对话初始生成与多轮微调保护） */
    public GuardedSchedule validate(OffsetDateTime now,
                                    OffsetDateTime horizonEnd,
                                    List<RuleSchedulePlanner.OccupiedBlock> lockedFixedBlocks,
                                    Map<String, TaskView> flexibleByRef,
                                    List<TaskView> orderedFlexibleTasks,
                                    SchedulePlanSkill.SchedulePlanDraft draft,
                                    SchedulePreference rawPref,
                                    ValidateOptions rawOptions) {
        SchedulePreference pref = rawPref == null ? freeSlotCalculator.defaultPreference() : rawPref;
        ValidateOptions options = rawOptions == null ? ValidateOptions.initial(false) : rawOptions;

        List<RuleSchedulePlanner.OccupiedBlock> occupied = new ArrayList<>(
                lockedFixedBlocks == null ? List.of() : lockedFixedBlocks);
        Set<UUID> fixedTaskIds = new LinkedHashSet<>();
        for (RuleSchedulePlanner.OccupiedBlock b : occupied) {
            if (b.taskId() != null) {
                fixedTaskIds.add(b.taskId());
            }
        }
        Map<LocalDate, Long> dailyElasticMinutes = RuleSchedulePlanner.elasticMinutesByDay(occupied);

        // 收集 AI 显式声明因冲突无法排入的任务（仅在启用 respectExplicitUnscheduled 或 draft 含 conflicts 时生效）
        boolean honorExplicitUnscheduled = options.respectExplicitUnscheduled()
                || (draft != null && draft.conflicts() != null && !draft.conflicts().isEmpty());
        Map<UUID, String> explicitUnscheduledByTaskId = new LinkedHashMap<>();
        if (honorExplicitUnscheduled && draft != null && draft.unscheduled() != null) {
            for (SchedulePlanSkill.RawUnscheduled u : draft.unscheduled()) {
                if (u == null || u.taskRef() == null) {
                    continue;
                }
                TaskView task = flexibleByRef.get(u.taskRef().trim());
                if (task != null && !fixedTaskIds.contains(task.id())) {
                    String reason = cleanReason(u.reason());
                    explicitUnscheduledByTaskId.putIfAbsent(
                            task.id(), reason != null ? reason : "与当前临时要求存在冲突，暂未排入");
                }
            }
        }

        Map<UUID, ValidatedAssignment> acceptedByTaskId = new LinkedHashMap<>();
        Set<UUID> attemptedByAi = new LinkedHashSet<>();
        List<String> flags = new ArrayList<>();
        int aiAcceptedCount = 0;

        if (draft != null && draft.assignments() != null) {
            for (SchedulePlanSkill.RawAssignment raw : draft.assignments()) {
                if (raw == null || raw.taskRef() == null) {
                    flags.add("UNKNOWN_REF");
                    continue;
                }
                TaskView task = flexibleByRef.get(raw.taskRef().trim());
                if (task == null) {
                    flags.add("UNKNOWN_TASK:" + raw.taskRef());
                    continue;
                }
                boolean unlockedFixed = options.unlockedFixedTaskIds().contains(task.id());
                if (fixedTaskIds.contains(task.id()) || (!unlockedFixed && FreeSlotCalculator.isFixedSchedule(task, pref))) {
                    flags.add("FIXED_IMMUTABLE:" + raw.taskRef());
                    continue;
                }
                attemptedByAi.add(task.id());
                if (acceptedByTaskId.containsKey(task.id())) {
                    flags.add("DUPLICATE_TASK:" + raw.taskRef());
                    continue;
                }

                String violation = checkAssignment(
                        task, raw.start(), raw.end(), now, horizonEnd, occupied, dailyElasticMinutes, pref, unlockedFixed);
                if (violation != null) {
                    flags.add(violation + ":" + raw.taskRef());
                    continue;
                }

                String reason = cleanReason(raw.aiPlanReason());
                if (reason == null) {
                    flags.add("EMPTY_REASON:" + raw.taskRef());
                    continue;
                }

                OffsetDateTime start = Times.of(raw.start()).withSecond(0).withNano(0);
                OffsetDateTime end = Times.of(raw.end()).withSecond(0).withNano(0);
                acceptedByTaskId.put(task.id(), new ValidatedAssignment(
                        task.id(), start, end, Plan.SOURCE_AI, reason, List.of(), false));
                occupied.add(new RuleSchedulePlanner.OccupiedBlock(
                        task.id(), start, end, task.type(), FreeSlotCalculator.normalizePlaceKey(task), false));
                dailyElasticMinutes.merge(start.toLocalDate(),
                        Math.max(1, Duration.between(start, end).toMinutes()), Long::sum);
                aiAcceptedCount++;
            }
        }

        // 若模型既未产出任何合法分配，也未合理声明冲突/暂不排入，则判定全量失效
        boolean hasDeclaredConflicts = draft != null && draft.conflicts() != null && !draft.conflicts().isEmpty();
        boolean intentionallyUnscheduledOnly = honorExplicitUnscheduled
                && (!explicitUnscheduledByTaskId.isEmpty() || hasDeclaredConflicts);
        if (!orderedFlexibleTasks.isEmpty() && aiAcceptedCount == 0 && !intentionallyUnscheduledOnly) {
            return new GuardedSchedule(List.of(), List.of(), 0, 0, List.copyOf(flags), true);
        }

        // 局部未覆盖项处理：1) 尊重显式冲突留白；2) 微调优先保留上轮合法预览；3) 最终按同一设定规则兜底
        int correctedCount = 0;
        List<UnscheduledTask> unscheduled = new ArrayList<>();
        for (TaskView task : orderedFlexibleTasks) {
            if (acceptedByTaskId.containsKey(task.id())) {
                continue;
            }
            if (explicitUnscheduledByTaskId.containsKey(task.id()) && !attemptedByAi.contains(task.id())) {
                unscheduled.add(new UnscheduledTask(task.id(), task.title(), explicitUnscheduledByTaskId.get(task.id())));
                flags.add("EXPLICIT_UNSCHEDULED:" + task.id());
                continue;
            }

            boolean unlockedFixed = options.unlockedFixedTaskIds().contains(task.id());

            // 微调模式下：若存在上一轮合法预览且仍通过全部硬约束，优先原样保留（防止弱模型省略未改项导致被重置为规则）
            PreviousAssignment prev = options.refineMode()
                    ? options.previousPreviewByTaskId().get(task.id())
                    : null;
            if (prev != null) {
                String prevViolation = checkAssignment(
                        task, prev.start(), prev.end(), now, horizonEnd, occupied, dailyElasticMinutes, pref, unlockedFixed);
                if (prevViolation == null) {
                    boolean wasCorrected = attemptedByAi.contains(task.id());
                    OffsetDateTime ps = Times.of(prev.start()).withSecond(0).withNano(0);
                    OffsetDateTime pe = Times.of(prev.end()).withSecond(0).withNano(0);
                    acceptedByTaskId.put(task.id(), new ValidatedAssignment(
                            task.id(),
                            ps,
                            pe,
                            Plan.normalizeSource(prev.scheduleSource()),
                            Plan.SOURCE_AI.equals(Plan.normalizeSource(prev.scheduleSource())) ? prev.aiPlanReason() : null,
                            prev.matchedRules(),
                            wasCorrected || prev.guardrailCorrected()));
                    occupied.add(new RuleSchedulePlanner.OccupiedBlock(
                            task.id(), ps, pe, task.type(), FreeSlotCalculator.normalizePlaceKey(task), false));
                    dailyElasticMinutes.merge(ps.toLocalDate(),
                            Math.max(1, Duration.between(ps, pe).toMinutes()), Long::sum);
                    if (wasCorrected) {
                        correctedCount++;
                        flags.add("PREV_PREVIEW_FALLBACK:" + task.id());
                    }
                    continue;
                }
            }

            Duration durOverride = options.durationOverrides().get(task.id());
            RuleSchedulePlanner.DetailedPlacement fallback =
                    rulePlanner.placeSingleDetailed(task, now, occupied, horizonEnd, durOverride, pref, unlockedFixed);
            if (fallback != null) {
                acceptedByTaskId.put(task.id(), new ValidatedAssignment(
                        task.id(), fallback.start(), fallback.end(), Plan.SOURCE_RULE, null,
                        fallback.matchedRules(), true));
                occupied.add(RuleSchedulePlanner.toOccupied(task, fallback.toPlacement(), false));
                dailyElasticMinutes.merge(fallback.start().toLocalDate(),
                        Math.max(1, Duration.between(fallback.start(), fallback.end()).toMinutes()), Long::sum);
                correctedCount++;
                flags.add("RULE_FALLBACK:" + task.id());
            } else {
                unscheduled.add(new UnscheduledTask(task.id(), task.title(), "当前设定与窗口内无合适空闲时段"));
            }
        }

        return new GuardedSchedule(
                new ArrayList<>(acceptedByTaskId.values()),
                unscheduled,
                aiAcceptedCount,
                correctedCount,
                List.copyOf(flags),
                false);
    }

    private String checkAssignment(TaskView task,
                                   OffsetDateTime rawStart,
                                   OffsetDateTime rawEnd,
                                   OffsetDateTime now,
                                   OffsetDateTime defaultHorizonEnd,
                                   List<RuleSchedulePlanner.OccupiedBlock> occupied,
                                   Map<LocalDate, Long> dailyElasticMinutes,
                                   SchedulePreference pref,
                                   boolean unlockedFixed) {
        if (rawStart == null || rawEnd == null) {
            return "INVALID_TIME";
        }
        OffsetDateTime start = Times.of(rawStart).withSecond(0).withNano(0);
        OffsetDateTime end = Times.of(rawEnd).withSecond(0).withNano(0);
        if (!end.isAfter(start)) {
            return "END_BEFORE_START";
        }
        Duration dur = Duration.between(start, end);
        if (dur.compareTo(pref.minBlockDuration()) < 0
                || dur.compareTo(pref.maxBlockDuration()) > 0) {
            return "DURATION_OUT_OF_RANGE";
        }
        if (start.isBefore(now.minusMinutes(1))) {
            return "IN_PAST";
        }

        // 临时解锁固定日程：放宽其原有 windowStart/windowEnd 限制，允许挪动至其他空闲时段（仍受 DDL/避让/冲突/时长约束）
        OffsetDateTime ws = (unlockedFixed || task.windowStart() == null)
                ? null : Times.of(task.windowStart()).withSecond(0).withNano(0);
        OffsetDateTime we = (unlockedFixed || task.windowEnd() == null)
                ? null : Times.of(task.windowEnd()).withSecond(0).withNano(0);
        OffsetDateTime ddl = task.deadline() == null ? null : Times.of(task.deadline()).withSecond(0).withNano(0);

        if (ddl != null && end.isAfter(ddl)) {
            return "AFTER_DEADLINE";
        }
        if (ddl != null && pref.ddlSafetyBufferMinutes() > 0) {
            OffsetDateTime safeDdl = ddl.minusMinutes(pref.ddlSafetyBufferMinutes());
            OffsetDateTime minPossibleEnd = (ws != null && ws.isAfter(now) ? ws : now).plus(dur);
            if (!safeDdl.isBefore(minPossibleEnd) && end.isAfter(safeDdl)) {
                return "DDL_SAFETY_BUFFER";
            }
        }
        if (ws != null && start.isBefore(ws)) {
            return "BEFORE_WINDOW";
        }
        if (we != null && end.isAfter(we)) {
            return "AFTER_WINDOW";
        }

        OffsetDateTime taskHorizon = RuleSchedulePlanner.computeTaskHorizon(defaultHorizonEnd, ws, we, ddl);
        if (end.isAfter(taskHorizon.plusDays(1))) {
            return "BEYOND_HORIZON";
        }

        // 严禁落入个人活跃作息窗外的深夜禁区（除非任务自身带有显式窄窗口且允许穿透）
        boolean explicitNightWindow = pref.allowExplicitWindowOverride()
                && ws != null && we != null
                && freeSlotCalculator.fallsIntoNightQuiet(ws, we, pref);
        if (!explicitNightWindow && freeSlotCalculator.fallsIntoNightQuiet(start, end, pref)) {
            return "NIGHT_QUIET";
        }

        // 当用户启用「AI 同样严格遵守避让时段」（默认开启）时，硬拦截侵入午休/晚饭/自定义避让段
        if (pref.strictAvoidInAi()) {
            boolean explicitAvoidWindow = pref.allowExplicitWindowOverride()
                    && ws != null && we != null
                    && Duration.between(ws, we).compareTo(Duration.ofHours(3)) <= 0
                    && freeSlotCalculator.findViolatedAvoidPeriod(ws, we, pref) != null;
            if (!explicitAvoidWindow && freeSlotCalculator.findViolatedAvoidPeriod(start, end, pref) != null) {
                return "AVOID_PERIOD";
            }
        }

        // 单日弹性任务负荷上限校验
        if (pref.maxDailyElasticMinutes() > 0) {
            long currentDayMin = dailyElasticMinutes.getOrDefault(start.toLocalDate(), 0L);
            long durMin = Math.max(1, dur.toMinutes());
            if (!(currentDayMin == 0 && durMin > pref.maxDailyElasticMinutes())
                    && currentDayMin + durMin > pref.maxDailyElasticMinutes()) {
                return "DAILY_ELASTIC_CAP";
            }
        }

        // 严禁与任何固定日程、已锁定预览块或已确认分配重叠
        for (RuleSchedulePlanner.OccupiedBlock block : occupied) {
            if (block.start().isBefore(end) && block.end().isAfter(start)) {
                return block.fixed() ? "OVERLAP_FIXED" : "OVERLAP_ASSIGNMENT";
            }
        }
        return null;
    }

    private static String cleanReason(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_REASON_CP) {
            return trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_REASON_CP));
        }
        return trimmed;
    }

    public record PreviousAssignment(
            UUID taskId,
            OffsetDateTime start,
            OffsetDateTime end,
            String scheduleSource,
            String aiPlanReason,
            List<String> matchedRules,
            boolean guardrailCorrected
    ) {
        public PreviousAssignment {
            matchedRules = matchedRules == null ? List.of() : List.copyOf(matchedRules);
        }
    }

    public record ValidateOptions(
            boolean refineMode,
            boolean respectExplicitUnscheduled,
            Map<UUID, PreviousAssignment> previousPreviewByTaskId,
            Set<UUID> unlockedFixedTaskIds,
            Map<UUID, Duration> durationOverrides
    ) {
        public ValidateOptions {
            previousPreviewByTaskId = previousPreviewByTaskId == null ? Map.of() : Map.copyOf(previousPreviewByTaskId);
            unlockedFixedTaskIds = unlockedFixedTaskIds == null ? Set.of() : Set.copyOf(unlockedFixedTaskIds);
            durationOverrides = durationOverrides == null ? Map.of() : Map.copyOf(durationOverrides);
        }

        public ValidateOptions(boolean refineMode,
                               boolean respectExplicitUnscheduled,
                               Map<UUID, PreviousAssignment> previousPreviewByTaskId) {
            this(refineMode, respectExplicitUnscheduled, previousPreviewByTaskId, Set.of(), Map.of());
        }

        public static ValidateOptions initial(boolean respectExplicitUnscheduled) {
            return new ValidateOptions(false, respectExplicitUnscheduled, Map.of(), Set.of(), Map.of());
        }

        public static ValidateOptions initial(boolean respectExplicitUnscheduled,
                                              Set<UUID> unlockedFixedTaskIds,
                                              Map<UUID, Duration> durationOverrides) {
            return new ValidateOptions(false, respectExplicitUnscheduled, Map.of(), unlockedFixedTaskIds, durationOverrides);
        }

        public static ValidateOptions refine(Map<UUID, PreviousAssignment> previousPreviewByTaskId) {
            return new ValidateOptions(true, true, previousPreviewByTaskId, Set.of(), Map.of());
        }

        public static ValidateOptions refine(Map<UUID, PreviousAssignment> previousPreviewByTaskId,
                                             Set<UUID> unlockedFixedTaskIds,
                                             Map<UUID, Duration> durationOverrides) {
            return new ValidateOptions(true, true, previousPreviewByTaskId, unlockedFixedTaskIds, durationOverrides);
        }
    }

    public record ValidatedAssignment(
            UUID taskId,
            OffsetDateTime start,
            OffsetDateTime end,
            String scheduleSource,
            String aiPlanReason,
            List<String> matchedRules,
            boolean guardrailCorrected
    ) {
        public ValidatedAssignment {
            matchedRules = matchedRules == null ? List.of() : List.copyOf(matchedRules);
        }
    }

    public record UnscheduledTask(UUID taskId, String title, String reason) {
    }

    public record GuardedSchedule(
            List<ValidatedAssignment> assignments,
            List<UnscheduledTask> unscheduled,
            int aiAcceptedCount,
            int correctedCount,
            List<String> guardrailFlags,
            boolean allInvalid
    ) {
    }
}
