package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.plan.api.dto.PlanView;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.plan.domain.Plan;
import com.soothingtech.glean.plan.domain.PlanRepository;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.remind.app.ReminderService;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskStatusFacade;
import com.soothingtech.glean.task.facade.TaskView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 排程引擎服务（确定性快速规则排程 + 手动改期 + 区间查询）。
 *
 * <p>升级后：
 * <ul>
 *   <li>快速规则排程委托 {@link RuleSchedulePlanner}，严格落实作息避让（午休/晚饭/深夜）、远期 DDL 分散、
 *       同地点相邻聚合与 10–15 分钟缓冲间隙；</li>
 *   <li>规则排程与手动改期不再写入假 AI 排程说明（{@code scheduleSource = RULE / MANUAL}，{@code aiPlanReason = null}）；</li>
 *   <li>手动改期与时长拉伸静默通知习惯反馈采集器，并支持 5 秒撤销防污染；</li>
 *   <li>全量规则重排会令既有 AI 排程撤回快照失效，避免跨批次错乱恢复。</li>
 * </ul>
 */
@Service
public class PlanService {

    private static final Logger log = LoggerFactory.getLogger(PlanService.class);

    public static final String SOLVER_GREEDY = "GREEDY";
    public static final int HORIZON_DAYS = 14;
    public static final int QUERY_LIMIT = 100;
    private static final int SNIPPET_MAX_CODEPOINTS = 160;
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    private final PlanRepository planRepository;
    private final TaskQueryFacade taskQueryFacade;
    private final MessageQueryFacade messageQueryFacade;
    private final ConsentFacade consentFacade;
    private final ReminderService reminderService;
    private final TaskStatusFacade taskStatusFacade;
    private final PlanProperties planProperties;
    private final RuleSchedulePlanner rulePlanner;
    private final SchedulePreferenceService preferenceService;
    private final ObjectProvider<ScheduleFeedbackService> feedbackServiceProvider;
    private final ObjectProvider<AiScheduleSnapshotInvalidator> snapshotInvalidatorProvider;

    public PlanService(PlanRepository planRepository,
                       TaskQueryFacade taskQueryFacade,
                       MessageQueryFacade messageQueryFacade,
                       ConsentFacade consentFacade,
                       ReminderService reminderService,
                       TaskStatusFacade taskStatusFacade,
                       PlanProperties planProperties,
                       RuleSchedulePlanner rulePlanner,
                       SchedulePreferenceService preferenceService,
                       ObjectProvider<ScheduleFeedbackService> feedbackServiceProvider,
                       ObjectProvider<AiScheduleSnapshotInvalidator> snapshotInvalidatorProvider) {
        this.planRepository = planRepository;
        this.taskQueryFacade = taskQueryFacade;
        this.messageQueryFacade = messageQueryFacade;
        this.consentFacade = consentFacade;
        this.reminderService = reminderService;
        this.taskStatusFacade = taskStatusFacade;
        this.planProperties = planProperties;
        this.rulePlanner = rulePlanner;
        this.preferenceService = preferenceService;
        this.feedbackServiceProvider = feedbackServiceProvider;
        this.snapshotInvalidatorProvider = snapshotInvalidatorProvider;
    }

    /** 快速规则重排：把所有可排任务重新规划，旧方案标为被取代（不删除，保留历史） */
    @Transactional
    public List<PlanView> replan(UUID userId) {
        return replan(userId, null, null);
    }

    /** 快速规则重排（可选携带当前视图区间以扩展排程视界） */
    @Transactional
    public List<PlanView> replan(UUID userId, String fromRaw, String toRaw) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        if (fromRaw != null && !fromRaw.isBlank()) {
            parse(fromRaw, "from");
        }
        OffsetDateTime requestedTo = (toRaw != null && !toRaw.isBlank()) ? parse(toRaw, "to") : null;

        List<TaskView> candidates = new ArrayList<>();
        candidates.addAll(taskQueryFacade.query(userId, "CONFIRMED", QUERY_LIMIT));
        candidates.addAll(taskQueryFacade.query(userId, "SCHEDULED", QUERY_LIMIT));

        // 先清理终态任务留下的陈旧方案与提醒
        purgeStalePlans(userId);

        Set<UUID> candidateTaskIds = new HashSet<>();
        for (TaskView task : candidates) {
            candidateTaskIds.add(task.id());
        }

        // 忙时集合：只算「不属于本次候选任务」的当前方案，避免候选任务自己的旧方案挤走自己
        List<Plan> allCurrent = planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId);
        Set<UUID> otherTaskIds = new HashSet<>();
        for (Plan existing : allCurrent) {
            if (!candidateTaskIds.contains(existing.getTaskId())) {
                otherTaskIds.add(existing.getTaskId());
            }
        }
        SchedulePreference pref = preferenceService.loadEffective(userId);
        Map<UUID, TaskView> otherTasks = taskQueryFacade.byIds(userId, otherTaskIds);
        List<RuleSchedulePlanner.OccupiedBlock> initialBusy = new ArrayList<>();
        for (Plan existing : allCurrent) {
            if (candidateTaskIds.contains(existing.getTaskId())) {
                continue;
            }
            TaskView other = otherTasks.get(existing.getTaskId());
            initialBusy.add(new RuleSchedulePlanner.OccupiedBlock(
                    existing.getTaskId(),
                    Times.of(existing.getStartAt()),
                    Times.of(existing.getEndAt()),
                    other == null ? null : other.type(),
                    FreeSlotCalculator.normalizePlaceKey(other),
                    FreeSlotCalculator.isFixedSchedule(other, pref)));
        }

        OffsetDateTime now = OffsetDateTime.now(Times.ZONE).withSecond(0).withNano(0);
        OffsetDateTime defaultHorizonEnd = now.plusDays(HORIZON_DAYS);
        if (requestedTo != null && requestedTo.isAfter(defaultHorizonEnd)) {
            defaultHorizonEnd = requestedTo;
        }

        Map<UUID, RuleSchedulePlanner.Placement> placements =
                rulePlanner.planBatch(candidates, initialBusy, now, defaultHorizonEnd, pref);

        List<PlanView> result = new ArrayList<>();
        List<UUID> scheduledTaskIds = new ArrayList<>();
        Map<UUID, TaskView> taskById = new java.util.LinkedHashMap<>();
        for (TaskView task : candidates) {
            taskById.put(task.id(), task);
        }

        // 先把有落点的按最终开始时间顺序入库，再清理无解任务的陈旧方案
        List<Map.Entry<UUID, RuleSchedulePlanner.Placement>> orderedPlacements = placements.entrySet().stream()
                .sorted(java.util.Comparator.comparing(e -> e.getValue().start()))
                .toList();

        for (Map.Entry<UUID, RuleSchedulePlanner.Placement> entry : orderedPlacements) {
            TaskView task = taskById.get(entry.getKey());
            if (task == null) {
                continue;
            }
            RuleSchedulePlanner.Placement placement = entry.getValue();
            Optional<Plan> current = planRepository.lockCurrentByTaskId(task.id());
            int nextVersion = current.map(old -> old.getVersion() + 1).orElse(1);
            Plan plan = new Plan(
                    userId,
                    task.id(),
                    placement.start(),
                    placement.end(),
                    null,
                    SOLVER_GREEDY,
                    nextVersion,
                    Plan.SOURCE_RULE,
                    null);
            current.ifPresent(old -> {
                old.supersede(plan.getId());
                planRepository.saveAndFlush(old);
            });
            Plan saved = planRepository.saveAndFlush(plan);
            registerReminderQuietly(userId, saved, task);
            scheduledTaskIds.add(task.id());
            result.add(toView(saved, task));
        }

        for (TaskView task : candidates) {
            if (placements.containsKey(task.id())) {
                continue;
            }
            planRepository.lockCurrentByTaskId(task.id()).ifPresent(old -> {
                planRepository.delete(old);
                log.info("任务无法排入可用时段，移除旧方案 taskId={}", task.id());
            });
        }

        if (!scheduledTaskIds.isEmpty()) {
            try {
                taskStatusFacade.markScheduled(userId, scheduledTaskIds);
            } catch (RuntimeException e) {
                log.warn("把任务标为已排程失败，排程结果保留: {}", e.getMessage());
            }
        }

        // 快速规则排程后，旧的 AI 排程撤回快照失效（符合“直至下次排程前均有效”）
        AiScheduleSnapshotInvalidator invalidator = snapshotInvalidatorProvider.getIfAvailable();
        if (invalidator != null) {
            invalidator.invalidateAppliedSnapshots(userId);
        }

        return result;
    }

    /**
     * 确认入程后的即时落块：对具备明确 windowStart 的日程型事项立即落块并推进状态至 SCHEDULED。
     */
    @Transactional
    public Optional<PlanView> scheduleConfirmedTask(UUID userId, UUID taskId) {
        if (userId == null || taskId == null) {
            return Optional.empty();
        }
        TaskView task = taskQueryFacade.byId(userId, taskId).orElse(null);
        if (task == null || !isActiveScheduled(task.status()) || !isImmediateScheduleCandidate(task)) {
            return Optional.empty();
        }

        SchedulePreference pref = preferenceService.loadEffective(userId);
        List<RuleSchedulePlanner.OccupiedBlock> occupied = loadOccupiedBlocks(userId, task.id(), pref);
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE).withSecond(0).withNano(0);
        RuleSchedulePlanner.Placement placement =
                rulePlanner.placeSingle(task, now, occupied, now.plusDays(HORIZON_DAYS), null, pref);
        Optional<Plan> current = planRepository.lockCurrentByTaskId(task.id());

        if (placement == null) {
            log.info("确认入程的日程时段已占用或已过期，暂不自动生成排程块 taskId={}", task.id());
            return Optional.empty();
        }

        if (current.isPresent()) {
            Plan existing = current.get();
            if (Times.of(existing.getStartAt()).isEqual(placement.start())
                    && Times.of(existing.getEndAt()).isEqual(placement.end())) {
                if (!"SCHEDULED".equals(task.status())) {
                    try {
                        taskStatusFacade.markScheduled(userId, List.of(task.id()));
                    } catch (RuntimeException e) {
                        log.warn("把任务标为已排程失败 taskId={}: {}", task.id(), e.getMessage());
                    }
                }
                TaskView refreshed = taskQueryFacade.byId(userId, task.id()).orElse(task);
                return Optional.of(toView(existing, refreshed));
            }
        }

        int nextVersion = current.map(old -> old.getVersion() + 1).orElse(1);
        Plan next = new Plan(
                userId,
                task.id(),
                placement.start(),
                placement.end(),
                null,
                SOLVER_GREEDY,
                nextVersion,
                Plan.SOURCE_RULE,
                null);
        current.ifPresent(old -> {
            old.supersede(next.getId());
            planRepository.saveAndFlush(old);
        });
        Plan saved = planRepository.saveAndFlush(next);
        registerReminderQuietly(userId, saved, task);

        try {
            taskStatusFacade.markScheduled(userId, List.of(task.id()));
        } catch (RuntimeException e) {
            log.warn("把任务标为已排程失败，排程结果保留 taskId={}: {}", task.id(), e.getMessage());
        }
        TaskView refreshed = taskQueryFacade.byId(userId, task.id()).orElse(task);
        return Optional.of(toView(saved, refreshed));
    }

    /** 终态任务不再需要安排：删掉其当前方案，并取消待发提醒 */
    public void purgeStalePlans(UUID userId) {
        for (Plan existing : planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId)) {
            Optional<TaskView> task = taskQueryFacade.byId(userId, existing.getTaskId());
            boolean terminal = task.isEmpty()
                    || "DONE".equals(task.get().status())
                    || "CANCELLED".equals(task.get().status())
                    || "EXPIRED".equals(task.get().status());
            if (!terminal) {
                continue;
            }
            planRepository.delete(existing);
            try {
                reminderService.cancelForTask(userId, existing.getTaskId());
            } catch (RuntimeException e) {
                log.warn("取消终态任务提醒失败 taskId={}: {}", existing.getTaskId(), e.getMessage());
            }
            log.info("清理终态任务的陈旧方案 taskId={} planId={}", existing.getTaskId(), existing.getId());
        }
    }

    @Transactional(readOnly = true)
    public List<PlanView> range(UUID userId, String fromRaw, String toRaw) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        OffsetDateTime from = parse(fromRaw, "from");
        OffsetDateTime to = parse(toRaw, "to");
        if (!to.isAfter(from)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "区间需满足 to > from");
        }
        List<Plan> plans = planRepository
                .findByUserIdAndSupersededByIsNullAndStartAtLessThanAndEndAtGreaterThanOrderByStartAtAsc(
                        userId, to, from);
        return toViews(userId, plans);
    }

    /** 批量装配方案视图（过滤已非活跃任务并批量消除 1+N） */
    public List<PlanView> toViews(UUID userId, List<Plan> plans) {
        if (plans == null || plans.isEmpty()) {
            return List.of();
        }
        Set<UUID> taskIds = new HashSet<>();
        for (Plan plan : plans) {
            taskIds.add(plan.getTaskId());
        }
        Map<UUID, TaskView> taskMap = taskQueryFacade.byIds(userId, taskIds);
        Set<UUID> messageIds = new HashSet<>();
        for (TaskView task : taskMap.values()) {
            if (task.sourceMessageId() != null) {
                messageIds.add(task.sourceMessageId());
            }
        }
        Map<UUID, MessageFragment> fragmentMap = messageQueryFacade.byIds(userId, messageIds);
        List<PlanView> result = new ArrayList<>(plans.size());
        for (Plan plan : plans) {
            TaskView task = taskMap.get(plan.getTaskId());
            if (task != null && !isActiveScheduled(task.status())) {
                continue;
            }
            MessageFragment fragment = task == null || task.sourceMessageId() == null
                    ? null
                    : fragmentMap.get(task.sourceMessageId());
            result.add(toView(plan, task, snippetOf(fragment)));
        }
        return result;
    }

    /**
     * 单条重新排程：仅为指定方案寻找下一个可用空闲时段（遵循作息避让与缓冲规则），不打乱其他日程。
     */
    @Transactional
    public PlanView replanSingle(UUID userId, UUID planId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        Plan current = planRepository.findByIdAndUserIdAndSupersededByIsNull(planId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_NOT_FOUND, 404, "方案不存在或已被取代"));
        TaskView task = taskQueryFacade.byId(userId, current.getTaskId())
                .orElseThrow(() -> new BizException(ErrorCodes.TASK_NOT_FOUND, 404, "任务不存在或无权访问"));
        if (!isActiveScheduled(task.status())) {
            throw new BizException(ErrorCodes.TASK_ILLEGAL_TRANSITION, 409, "当前任务状态不支持重新排程");
        }

        Plan locked = planRepository.lockCurrentByTaskId(task.id())
                .filter(p -> p.getId().equals(current.getId()))
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_NOT_FOUND, 404, "方案已被更新，请刷新后重试"));

        SchedulePreference pref = preferenceService.loadEffective(userId);
        List<RuleSchedulePlanner.OccupiedBlock> occupied = loadOccupiedBlocks(userId, task.id(), pref);
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE).withSecond(0).withNano(0);
        Duration duration = Duration.between(Times.of(locked.getStartAt()), Times.of(locked.getEndAt()));
        if (duration.compareTo(pref.minBlockDuration()) < 0
                || duration.compareTo(pref.maxBlockDuration()) > 0) {
            duration = FreeSlotCalculator.resolveDuration(task, pref);
        }

        OffsetDateTime afterCurrent = Times.of(locked.getEndAt())
                .plusMinutes(Math.max(5, pref.interBlockBufferMinutes()));
        RuleSchedulePlanner.Placement placement = rulePlanner.placeAfterForSingleReplan(
                task, now, afterCurrent, occupied, now.plusDays(HORIZON_DAYS), duration, pref);
        if (placement == null) {
            throw new BizException(ErrorCodes.PLAN_NO_SOLUTION, 409, "排程无解：当前没有可用时段");
        }

        Plan next = new Plan(
                userId,
                task.id(),
                placement.start(),
                placement.end(),
                null,
                SOLVER_GREEDY,
                locked.getVersion() + 1,
                Plan.SOURCE_RULE,
                null);
        locked.supersede(next.getId());
        planRepository.saveAndFlush(locked);
        Plan saved = planRepository.saveAndFlush(next);
        registerReminderQuietly(userId, saved, task);
        return toView(saved, task);
    }

    /** 改期（向后兼容老签名） */
    @Transactional
    public PlanView move(UUID userId, UUID planId, Integer expectedVersion, String startRaw, String endRaw) {
        return move(userId, planId, expectedVersion, startRaw, endRaw, null);
    }

    /**
     * 改期 / 拉伸时长：把当前方案移到新时段，标记为 {@code MANUAL} 且 {@code aiPlanReason = null}，
     * 同时无感记录隐性反馈（或处理 5 秒撤销回退防污染）。
     */
    @Transactional
    public PlanView move(UUID userId,
                         UUID planId,
                         Integer expectedVersion,
                         String startRaw,
                         String endRaw,
                         String feedbackSource) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        OffsetDateTime start = parse(startRaw, "start");
        OffsetDateTime end = parse(endRaw, "end");
        if (!end.isAfter(start)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "结束时间必须晚于开始时间");
        }
        if (Duration.between(start, end).compareTo(FreeSlotCalculator.MAX_DURATION) > 0) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "单次安排不能超过 4 小时");
        }
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        if (start.isBefore(now.minusMinutes(1))) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "不能把安排改到过去");
        }
        LocalTime manualStart = planProperties.getManualStart();
        LocalTime manualEnd = planProperties.getManualEnd();
        OffsetDateTime dayStart = start.toLocalDate().atTime(manualStart).atZone(Times.ZONE).toOffsetDateTime();
        OffsetDateTime dayEnd = start.toLocalDate().atTime(manualEnd).atZone(Times.ZONE).toOffsetDateTime();
        if (start.isBefore(dayStart) || end.isAfter(dayEnd)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400,
                    "改期需在 " + HH_MM.format(manualStart) + "–" + HH_MM.format(manualEnd) + " 之间");
        }

        Plan current = planRepository.findByIdAndUserIdAndSupersededByIsNull(planId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_NOT_FOUND, 404, "方案不存在或已被取代"));
        if (expectedVersion != null && expectedVersion != current.getVersion()) {
            throw new BizException(ErrorCodes.VERSION_CONFLICT, 409,
                    "版本冲突：期望 " + expectedVersion + "，实际 " + current.getVersion());
        }

        List<Plan> allCurrent = planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId);
        Set<UUID> otherTaskIds = new HashSet<>();
        for (Plan other : allCurrent) {
            if (!other.getId().equals(current.getId()) && !other.getTaskId().equals(current.getTaskId())) {
                otherTaskIds.add(other.getTaskId());
            }
        }
        Map<UUID, TaskView> otherTasks = taskQueryFacade.byIds(userId, otherTaskIds);
        for (Plan other : allCurrent) {
            if (other.getId().equals(current.getId()) || other.getTaskId().equals(current.getTaskId())) {
                continue;
            }
            TaskView otherTask = otherTasks.get(other.getTaskId());
            if (otherTask != null && !isActiveScheduled(otherTask.status())) {
                continue;
            }
            OffsetDateTime otherStart = Times.of(other.getStartAt());
            OffsetDateTime otherEnd = Times.of(other.getEndAt());
            if (start.isBefore(otherEnd) && end.isAfter(otherStart)) {
                throw new BizException(ErrorCodes.PLAN_CONFLICT, 409,
                        "与新时段有冲突：该时段已被另一条安排占用");
            }
        }

        // 保留中性 reason 字段以兼容既有测试与 ICS，但 schedule_source 标为 MANUAL 且 ai_plan_reason=null
        Plan next = new Plan(
                userId,
                current.getTaskId(),
                start,
                end,
                "因为手动改期，所以安排在 " + start.toLocalDate() + " "
                        + start.toLocalTime().toString().substring(0, 5) + " 处理",
                current.getSolver(),
                current.getVersion() + 1,
                Plan.SOURCE_MANUAL,
                null);
        current.supersede(next.getId());
        planRepository.saveAndFlush(current);
        Plan saved = planRepository.saveAndFlush(next);
        TaskView task = taskQueryFacade.byId(userId, saved.getTaskId()).orElse(null);
        if (task != null) {
            registerReminderQuietly(userId, saved, task);
        }

        ScheduleFeedbackService feedbackService = feedbackServiceProvider.getIfAvailable();
        if (feedbackService != null) {
            feedbackService.recordMoveQuietly(userId, current, saved, task, feedbackSource);
        }

        return toView(saved, task);
    }

    public List<RuleSchedulePlanner.OccupiedBlock> loadOccupiedBlocks(UUID userId, UUID excludeTaskId) {
        return loadOccupiedBlocks(userId, excludeTaskId, preferenceService.loadEffective(userId));
    }

    public List<RuleSchedulePlanner.OccupiedBlock> loadOccupiedBlocks(UUID userId,
                                                                      UUID excludeTaskId,
                                                                      SchedulePreference pref) {
        List<Plan> allCurrent = planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId);
        Set<UUID> otherTaskIds = new HashSet<>();
        for (Plan other : allCurrent) {
            if (excludeTaskId == null || !other.getTaskId().equals(excludeTaskId)) {
                otherTaskIds.add(other.getTaskId());
            }
        }
        Map<UUID, TaskView> otherTasks = taskQueryFacade.byIds(userId, otherTaskIds);
        List<RuleSchedulePlanner.OccupiedBlock> occupied = new ArrayList<>();
        for (Plan other : allCurrent) {
            if (excludeTaskId != null && other.getTaskId().equals(excludeTaskId)) {
                continue;
            }
            TaskView otherTask = otherTasks.get(other.getTaskId());
            if (otherTask != null && !isActiveScheduled(otherTask.status())) {
                continue;
            }
            occupied.add(new RuleSchedulePlanner.OccupiedBlock(
                    other.getTaskId(),
                    Times.of(other.getStartAt()),
                    Times.of(other.getEndAt()),
                    otherTask == null ? null : otherTask.type(),
                    FreeSlotCalculator.normalizePlaceKey(otherTask),
                    FreeSlotCalculator.isFixedSchedule(otherTask, pref)));
        }
        return occupied;
    }

    public void registerReminderQuietly(UUID userId, Plan plan, TaskView task) {
        try {
            reminderService.register(userId, plan.getId(), plan.getTaskId(), plan.getStartAt());
        } catch (RuntimeException e) {
            log.warn("注册提醒失败，排程继续 planId={}: {}", plan.getId(), e.getMessage());
        }
    }

    public PlanView toView(Plan plan, TaskView task) {
        String snippet = null;
        if (task != null && task.sourceMessageId() != null) {
            snippet = snippetOf(messageQueryFacade.byId(task.sourceMessageId()).orElse(null));
        }
        return toView(plan, task, snippet);
    }

    public PlanView toView(Plan plan, TaskView task, String sourceSnippet) {
        String source = plan.getScheduleSource();
        String aiReason = Plan.SOURCE_AI.equals(source) ? plan.getAiPlanReason() : null;
        return new PlanView(
                plan.getId(),
                plan.getTaskId(),
                task == null ? null : task.title(),
                Times.of(plan.getStartAt()),
                Times.of(plan.getEndAt()),
                plan.getReason(),
                plan.getSolver(),
                plan.getVersion(),
                task == null ? null : task.type(),
                task == null ? null : task.typeLabel(),
                task == null ? null : Times.of(task.deadline()),
                FreeSlotCalculator.resolvePlace(task),
                task == null ? null : task.status(),
                task == null ? null : task.version(),
                sourceSnippet,
                source,
                aiReason,
                FreeSlotCalculator.isFixedSchedule(task));
    }

    public static boolean isActiveScheduled(String status) {
        return "CONFIRMED".equals(status) || "SCHEDULED".equals(status);
    }

    public static OffsetDateTime parse(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, field + " 不能为空");
        }
        try {
            return Times.of(OffsetDateTime.parse(raw.trim()));
        } catch (RuntimeException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, field + " 需为 ISO-8601 时间");
        }
    }

    private static String snippetOf(MessageFragment fragment) {
        if (fragment == null || fragment.text() == null) {
            return null;
        }
        String trimmed = fragment.text().trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int cpCount = trimmed.codePointCount(0, trimmed.length());
        if (cpCount <= SNIPPET_MAX_CODEPOINTS) {
            return trimmed;
        }
        int endOffset = trimmed.offsetByCodePoints(0, SNIPPET_MAX_CODEPOINTS);
        return trimmed.substring(0, endOffset);
    }

    private static boolean isImmediateScheduleCandidate(TaskView task) {
        if (task.windowStart() == null) {
            return false;
        }
        String prec = task.timePrecision();
        return !"RANGE".equals(prec) && !"DAY".equals(prec);
    }
}
