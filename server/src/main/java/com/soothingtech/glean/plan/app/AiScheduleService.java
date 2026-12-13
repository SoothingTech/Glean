package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.plan.ai.AiSchedulePreviewStore;
import com.soothingtech.glean.plan.ai.SchedulePlanGuardrail;
import com.soothingtech.glean.plan.ai.SchedulePlanSkill;
import com.soothingtech.glean.plan.api.dto.AiPlanDtos;
import com.soothingtech.glean.plan.api.dto.PlanView;
import com.soothingtech.glean.plan.domain.Plan;
import com.soothingtech.glean.plan.domain.PlanRepository;
import com.soothingtech.glean.plan.domain.ScheduleBatchSnapshot;
import com.soothingtech.glean.plan.domain.ScheduleBatchSnapshotRepository;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.remind.app.ReminderService;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskStatusFacade;
import com.soothingtech.glean.task.facade.TaskView;
import com.soothingtech.glean.task.facade.UserProfileFacade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 日程安排统一编排服务（快速规则排程 + AI 智能排程 + 对话式微调 Copilot）：
 * 待排池查询 → Diff 预览（不落库，Redis 会话暂存）→ 可选多轮对话微调（逐批锁定/临时约束/@引用）→ 事务应用与快照留痕 → 一键撤回还原。
 *
 * <p>核心工程纪律：
 * <ul>
 *   <li>快速规则排程（{@code mode=RULE}）完全独立于大模型，0 Token 毫秒级生成 Diff 预览、应用与撤回；</li>
 *   <li>AI 预览与微调严格遵守「短读事务 → 无事务 LLM HTTP → 硬校验护栏 → Redis 暂存」，绝不在数据库事务内等待模型响应；</li>
 *   <li>固定日程、用户勾选排除的任务以及多轮微调中逐批锁定的任务，在排程与护栏层均绝对不可移动或碰撞。</li>
 * </ul>
 */
@Service
public class AiScheduleService implements AiScheduleSnapshotInvalidator {

    private static final Logger log = LoggerFactory.getLogger(AiScheduleService.class);
    private static final int AI_MAX_HORIZON_DAYS = 14;
    private static final int MAX_REQUESTED_HORIZON_DAYS = 30;
    private static final int MAX_FLEXIBLE_TASKS_FOR_LLM = 40;
    private static final int SNIPPET_MAX_CODEPOINTS = 160;
    private static final int MAX_INSTRUCTION_CP = 600;
    private static final int MAX_TEMP_CONSTRAINTS = 8;
    private static final int MAX_TEMP_CONSTRAINT_CP = 28;

    private final PlanRepository planRepository;
    private final ScheduleBatchSnapshotRepository snapshotRepository;
    private final TaskQueryFacade taskQueryFacade;
    private final TaskStatusFacade taskStatusFacade;
    private final MessageQueryFacade messageQueryFacade;
    private final ConsentFacade consentFacade;
    private final UserProfileFacade userProfileFacade;
    private final ReminderService reminderService;
    private final FreeSlotCalculator freeSlotCalculator;
    private final RuleSchedulePlanner rulePlanner;
    private final SchedulePreferenceService preferenceService;
    private final ScheduleHabitStatsService habitStatsService;
    private final SchedulePlanSkill schedulePlanSkill;
    private final SchedulePlanGuardrail guardrail;
    private final AiSchedulePreviewStore previewStore;
    private final PlanService planService;
    private final TransactionTemplate transactionTemplate;

    public AiScheduleService(PlanRepository planRepository,
                             ScheduleBatchSnapshotRepository snapshotRepository,
                             TaskQueryFacade taskQueryFacade,
                             TaskStatusFacade taskStatusFacade,
                             MessageQueryFacade messageQueryFacade,
                             ConsentFacade consentFacade,
                             UserProfileFacade userProfileFacade,
                             ReminderService reminderService,
                             FreeSlotCalculator freeSlotCalculator,
                             RuleSchedulePlanner rulePlanner,
                             SchedulePreferenceService preferenceService,
                             ScheduleHabitStatsService habitStatsService,
                             SchedulePlanSkill schedulePlanSkill,
                             SchedulePlanGuardrail guardrail,
                             AiSchedulePreviewStore previewStore,
                             PlanService planService,
                             TransactionTemplate transactionTemplate) {
        this.planRepository = planRepository;
        this.snapshotRepository = snapshotRepository;
        this.taskQueryFacade = taskQueryFacade;
        this.taskStatusFacade = taskStatusFacade;
        this.messageQueryFacade = messageQueryFacade;
        this.consentFacade = consentFacade;
        this.userProfileFacade = userProfileFacade;
        this.reminderService = reminderService;
        this.freeSlotCalculator = freeSlotCalculator;
        this.rulePlanner = rulePlanner;
        this.preferenceService = preferenceService;
        this.habitStatsService = habitStatsService;
        this.schedulePlanSkill = schedulePlanSkill;
        this.guardrail = guardrail;
        this.previewStore = previewStore;
        this.planService = planService;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 查询「日程安排」工作台待排池：视界内的弹性待办、已锁定固定日程、视界外任务计数、大模型就绪状态与最近可撤回批次。
     * 无论是否配置大模型均可正常访问。
     */
    @Transactional(readOnly = true)
    public AiPlanDtos.ArrangePoolResponse arrangePool(UUID userId, String fromRaw, String toRaw) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        HorizonWindow window = resolveHorizon(fromRaw, toRaw);
        PreviewSnapshot ctx = loadPreviewContext(userId, window, Set.of(), Set.of(), false, false, null);

        List<AiPlanDtos.PoolTaskView> flexibleViews = new ArrayList<>();
        for (TaskView task : ctx.flexibleTasks()) {
            Plan cur = ctx.currentPlanByTaskId().get(task.id());
            int estMin = (int) Math.max(5, FreeSlotCalculator.resolveDuration(task, ctx.preference()).toMinutes());
            flexibleViews.add(new AiPlanDtos.PoolTaskView(
                    task.id(),
                    task.title(),
                    task.type(),
                    task.typeLabel(),
                    FreeSlotCalculator.resolvePlace(task),
                    task.windowStart() == null ? null : Times.of(task.windowStart()),
                    task.windowEnd() == null ? null : Times.of(task.windowEnd()),
                    task.deadline() == null ? null : Times.of(task.deadline()),
                    estMin,
                    cur == null ? null : cur.getId(),
                    cur == null ? null : Times.of(cur.getStartAt()),
                    cur == null ? null : Times.of(cur.getEndAt()),
                    cur == null ? null : cur.getScheduleSource()));
        }

        List<AiPlanDtos.FixedEventSummaryView> fixedViews = new ArrayList<>(ctx.fixedEvents());
        fixedViews.sort(Comparator.comparing(AiPlanDtos.FixedEventSummaryView::start));

        return new AiPlanDtos.ArrangePoolResponse(
                window.displayFrom(),
                window.horizonEnd(),
                schedulePlanSkill.isReady(userId),
                flexibleViews,
                fixedViews,
                ctx.outOfHorizonCount(),
                latestRollbackInternal(userId));
    }

    /** 兼容旧 3 参签名（/ai-preview）：默认走 AI 智能排程预览 */
    public AiPlanDtos.PreviewResponse preview(UUID userId, String fromRaw, String toRaw) {
        return preview(userId, ScheduleBatchSnapshot.MODE_AI, fromRaw, toRaw, List.of(), null, List.of(), List.of());
    }

    /** 兼容 5 参签名 */
    public AiPlanDtos.PreviewResponse preview(UUID userId,
                                              String modeRaw,
                                              String fromRaw,
                                              String toRaw,
                                              List<UUID> excludedTaskIds) {
        return preview(userId, modeRaw, fromRaw, toRaw, excludedTaskIds, null, List.of(), List.of());
    }

    /** 兼容 7 参签名 */
    public AiPlanDtos.PreviewResponse preview(UUID userId,
                                              String modeRaw,
                                              String fromRaw,
                                              String toRaw,
                                              List<UUID> excludedTaskIds,
                                              String instructionRaw,
                                              List<UUID> mentionedTaskIds) {
        return preview(userId, modeRaw, fromRaw, toRaw, excludedTaskIds, instructionRaw, mentionedTaskIds, List.of());
    }

    /**
     * 统一排程 Diff 预览（不写数据库，草案暂存 Redis 30 分钟）：
     * <ul>
     *   <li>{@code mode=RULE}：纯本地确定性规则引擎（0 Token，绝不检查或调用大模型，忽略对话字段）；</li>
     *   <li>{@code mode=AI}：支持可选生成前自然语言诉求 {@code instruction} 与 {@code mentionedTaskIds}，
     *       短读事务 → 无事务 LLM HTTP → 硬校验护栏 → Redis 会话暂存；</li>
     *   <li>支持 {@code unlockedFixedTaskIds}：将用户临时解锁的固定日程转为弹性待办（保留原时长，放宽原固定时间窗限制）。</li>
     * </ul>
     */
    public AiPlanDtos.PreviewResponse preview(UUID userId,
                                              String modeRaw,
                                              String fromRaw,
                                              String toRaw,
                                              List<UUID> excludedTaskIds,
                                              String instructionRaw,
                                              List<UUID> mentionedTaskIds,
                                              List<UUID> unlockedFixedTaskIds) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        String mode = normalizeMode(modeRaw);
        boolean aiMode = ScheduleBatchSnapshot.MODE_AI.equals(mode);

        if (aiMode && !schedulePlanSkill.isReady(userId)) {
            throw new BizException(ErrorCodes.TASK_LLM_NOT_CONFIGURED, 400,
                    "尚未启用大模型或未配置 API Key，请前往「权限控制 → 大模型管理」配置");
        }

        HorizonWindow window = resolveHorizon(fromRaw, toRaw);
        Set<UUID> excludedSet = new LinkedHashSet<>();
        if (excludedTaskIds != null) {
            excludedTaskIds.stream().filter(Objects::nonNull).forEach(excludedSet::add);
        }
        Set<UUID> unlockedFixedSet = new LinkedHashSet<>();
        if (unlockedFixedTaskIds != null) {
            unlockedFixedTaskIds.stream().filter(Objects::nonNull).forEach(unlockedFixedSet::add);
        }

        String rawInstruction = aiMode ? cleanInstruction(instructionRaw) : null;
        List<UUID> cleanMentionIds = (aiMode && mentionedTaskIds != null)
                ? mentionedTaskIds.stream().filter(Objects::nonNull).distinct().toList()
                : List.of();
        CopilotContext copilotCtx = aiMode
                ? new CopilotContext(false, rawInstruction, List.of(), cleanMentionIds, Map.of(), List.of())
                : null;

        // 1. 短读事务加载上下文
        PreviewSnapshot ctx = transactionTemplate.execute(
                s -> loadPreviewContext(userId, window, excludedSet, unlockedFixedSet, aiMode, true, copilotCtx));
        if (ctx == null || ctx.flexibleTasks().isEmpty()) {
            List<UUID> fixedIds = ctx == null ? List.of() : ctx.fixedPlanIds();
            int excludedCount = ctx == null ? 0 : ctx.excludedCount();
            String emptySummary = excludedCount > 0
                    ? "当前选中的待排弹性待办已全部排除，未生成变更"
                    : "当前时间范围内暂无需要安排的弹性待办，所有固定日程保持原位";
            List<String> capsules = aiMode || ctx == null ? List.of() : buildRuleCapsules(ctx.preference());
            return new AiPlanDtos.PreviewResponse(
                    null,
                    mode,
                    emptySummary,
                    capsules,
                    List.of(),
                    List.of(),
                    fixedIds,
                    new AiPlanDtos.PreviewStats(0, 0, 0, 0, 0, 0, excludedCount),
                    null);
        }

        if (!aiMode) {
            return previewByRule(userId, window, excludedSet, unlockedFixedSet, ctx);
        }
        return previewByAi(userId, window, excludedSet, unlockedFixedSet, rawInstruction, ctx);
    }

    /**
     * AI 智能排程多轮对话微调（不写数据库，原位更新同一 Redis 预览会话并续期 TTL）：
     * 支持逐批锁定（{@code lockedTaskIds} 并入不可移动固定块）、显性临时约束列表（{@code activeTempConstraints}）
     * 与精确 {@code mentionedTaskIds}，每轮 100% 经过 {@link SchedulePlanGuardrail} 硬护栏校验。
     */
    public AiPlanDtos.PreviewResponse refine(UUID userId, AiPlanDtos.RefinePreviewRequest request) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        if (request == null || request.previewId() == null || request.previewId().isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "previewId 不能为空");
        }
        if (!schedulePlanSkill.isReady(userId)) {
            throw new BizException(ErrorCodes.TASK_LLM_NOT_CONFIGURED, 400,
                    "尚未启用大模型或未配置 API Key，请前往「权限控制 → 大模型管理」配置");
        }

        String previewId = request.previewId().trim();
        AiSchedulePreviewStore.CachedPreview prev = previewStore.get(userId, previewId)
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_PREVIEW_EXPIRED, 409,
                        "排程预览会话已过期或不存在，请重新生成方案"));
        if (!ScheduleBatchSnapshot.MODE_AI.equals(prev.mode())) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "仅 AI 智能排程预览支持对话微调");
        }

        String rawInstruction = cleanInstruction(request.instruction());
        List<String> activeTempConstraints = request.activeTempConstraints() != null
                ? cleanTempConstraints(request.activeTempConstraints())
                : prev.tempConstraints();
        boolean constraintsChanged = !activeTempConstraints.equals(prev.tempConstraints());
        if (rawInstruction == null && !constraintsChanged) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "请输入微调要求或更新临时约束后再发送");
        }

        String effectivePromptInstruction = rawInstruction != null
                ? rawInstruction
                : "用户已更新生效的临时要求列表，请严格按当前 active_temp_constraints 重新调整未锁定任务";
        String displayUserTurn = rawInstruction != null ? rawInstruction : "按更新后的临时要求重排";

        Map<UUID, AiSchedulePreviewStore.CachedItem> prevByTaskId = new LinkedHashMap<>();
        for (AiSchedulePreviewStore.CachedItem item : prev.items()) {
            prevByTaskId.put(item.taskId(), item);
        }

        // 仅锁定在上一轮预览中实际存在落点的任务
        Map<UUID, AiSchedulePreviewStore.CachedItem> lockedPreviewByTaskId = new LinkedHashMap<>();
        if (request.lockedTaskIds() != null) {
            for (UUID lid : request.lockedTaskIds()) {
                if (lid != null && prevByTaskId.containsKey(lid)) {
                    lockedPreviewByTaskId.put(lid, prevByTaskId.get(lid));
                }
            }
        }
        List<UUID> lockedTaskIds = new ArrayList<>(lockedPreviewByTaskId.keySet());

        List<UUID> cleanMentionIds = request.mentionedTaskIds() != null
                ? request.mentionedTaskIds().stream().filter(Objects::nonNull).distinct().toList()
                : List.of();

        HorizonWindow window = restoreHorizonFromSession(prev);
        Set<UUID> excludedSet = new LinkedHashSet<>(prev.excludedTaskIds());
        Set<UUID> unlockedFixedSet = new LinkedHashSet<>(prev.unlockedFixedTaskIds());

        List<SchedulePlanSkill.ChatTurnContext> recentDialogue = prev.chatHistory().stream()
                .map(t -> new SchedulePlanSkill.ChatTurnContext(t.userInstruction(), t.reply()))
                .toList();

        CopilotContext copilotCtx = new CopilotContext(
                true,
                effectivePromptInstruction,
                activeTempConstraints,
                cleanMentionIds,
                lockedPreviewByTaskId,
                recentDialogue);

        // 1. 短读事务加载最新任务/偏好/固定日程 + 切分锁定块后的最新空闲槽（注入上轮预览时段为 current_plan，并复用临时解锁固定日程集合）
        PreviewSnapshot ctx = transactionTemplate.execute(
                s -> loadPreviewContext(userId, window, excludedSet, unlockedFixedSet, true, true, copilotCtx, prevByTaskId));
        if (ctx == null) {
            throw new BizException(ErrorCodes.PLAN_AI_FAILED, 502, "加载排程上下文失败，请重试");
        }

        // 全部弹性任务均已被用户锁定：不消耗 Token，直接友善提示并更新锁定/约束状态
        if (ctx.flexibleTasks().isEmpty()) {
            String reply = lockedTaskIds.isEmpty()
                    ? "当前时间范围内暂无可调整的弹性待办。"
                    : "当前预览中的所有弹性待办均已锁定，请先取消部分任务的锁定后再进行微调。";
            List<AiSchedulePreviewStore.ChatTurn> nextHistory = appendChatTurn(
                    prev.chatHistory(), displayUserTurn, reply, List.of(), null);
            List<AiSchedulePreviewStore.CachedItem> keptLocked = collectActiveLockedItems(lockedPreviewByTaskId, ctx.taskById());
            AiSchedulePreviewStore.CachedPreview updatedCache = new AiSchedulePreviewStore.CachedPreview(
                    ScheduleBatchSnapshot.MODE_AI,
                    prev.summary(),
                    prev.matchedHabits(),
                    keptLocked,
                    prev.correctedCount(),
                    OffsetDateTime.now(Times.ZONE),
                    window.displayFrom(),
                    window.horizonEnd(),
                    window.filterByHorizon(),
                    new ArrayList<>(excludedSet),
                    new ArrayList<>(unlockedFixedSet),
                    ctx.fixedPlanIds(),
                    activeTempConstraints,
                    lockedTaskIds,
                    nextHistory,
                    prev.model());
            previewStore.update(userId, previewId, updatedCache);
            return buildPreviewResponse(
                    previewId,
                    ScheduleBatchSnapshot.MODE_AI,
                    prev.summary(),
                    reply,
                    prev.matchedHabits(),
                    activeTempConstraints,
                    null,
                    List.of(),
                    keptLocked,
                    List.of(),
                    List.of(),
                    lockedTaskIds,
                    nextHistory,
                    ctx,
                    prev.correctedCount(),
                    prev.model());
        }

        // 2. 事务外调用 SchedulePlanSkill
        SchedulePlanSkill.SchedulePlanOutcome outcome = schedulePlanSkill.execute(ctx.skillInput());
        if (!outcome.ok() || outcome.draft() == null) {
            throw new BizException(ErrorCodes.PLAN_AI_FAILED, 502,
                    outcome.errorMessage() != null ? outcome.errorMessage() : "AI 微调暂不可用，已保留当前预览方案");
        }
        SchedulePlanSkill.SchedulePlanDraft draft = outcome.draft();

        // 3. 硬校验护栏（带上一轮预览保底，尊重冲突留白，绝不覆盖锁定块/固定日程）
        Map<UUID, SchedulePlanGuardrail.PreviousAssignment> prevGuardMap = new LinkedHashMap<>();
        for (TaskView t : ctx.flexibleTasks()) {
            AiSchedulePreviewStore.CachedItem ci = prevByTaskId.get(t.id());
            if (ci != null) {
                prevGuardMap.put(t.id(), new SchedulePlanGuardrail.PreviousAssignment(
                        ci.taskId(), ci.start(), ci.end(), ci.scheduleSource(),
                        ci.aiPlanReason(), ci.matchedRules(), ci.guardrailCorrected()));
            }
        }
        SchedulePlanGuardrail.GuardedSchedule guarded = guardrail.validate(
                ctx.effectiveStart(),
                ctx.horizonEnd(),
                ctx.lockedFixedBlocks(),
                ctx.flexibleByRef(),
                ctx.flexibleTasks(),
                draft,
                ctx.preference(),
                SchedulePlanGuardrail.ValidateOptions.refine(
                        prevGuardMap, ctx.unlockedFixedTaskIds(), ctx.unlockedDurationByTaskId()));

        // 若本轮微调触发全量失效：不清空原方案，安全回滚到上一轮预览并直白向用户说明冲突原因
        if (guarded.allInvalid()) {
            List<String> conflicts = !draft.conflicts().isEmpty()
                    ? draft.conflicts()
                    : List.of("本轮微调方案未通过安全校验（与固定日程、锁定项、截止时间或避让设定冲突），已保留上一轮方案不变");
            String reply = (draft.reply() != null && !draft.reply().isBlank() && !draft.conflicts().isEmpty())
                    ? draft.reply()
                    : "无法按本轮要求安全调整（触碰截止时间、避让设定或锁定冲突），已完整保留上一轮方案，请放宽或调整要求后重试。";
            List<AiSchedulePreviewStore.ChatTurn> nextHistory = appendChatTurn(
                    prev.chatHistory(), displayUserTurn, reply, conflicts, draft.suggestedHabit());
            List<AiSchedulePreviewStore.CachedItem> keptItems = prev.items().stream()
                    .filter(i -> ctx.taskById().containsKey(i.taskId()))
                    .toList();
            AiSchedulePreviewStore.CachedPreview updatedCache = new AiSchedulePreviewStore.CachedPreview(
                    ScheduleBatchSnapshot.MODE_AI,
                    prev.summary(),
                    prev.matchedHabits(),
                    keptItems,
                    prev.correctedCount(),
                    OffsetDateTime.now(Times.ZONE),
                    window.displayFrom(),
                    window.horizonEnd(),
                    window.filterByHorizon(),
                    new ArrayList<>(excludedSet),
                    new ArrayList<>(unlockedFixedSet),
                    ctx.fixedPlanIds(),
                    activeTempConstraints,
                    lockedTaskIds,
                    nextHistory,
                    outcome.model() != null ? outcome.model() : prev.model());
            previewStore.update(userId, previewId, updatedCache);
            return buildPreviewResponse(
                    previewId,
                    ScheduleBatchSnapshot.MODE_AI,
                    prev.summary(),
                    reply,
                    prev.matchedHabits(),
                    activeTempConstraints,
                    draft.suggestedHabit(),
                    conflicts,
                    keptItems,
                    List.of(),
                    List.of(),
                    lockedTaskIds,
                    nextHistory,
                    ctx,
                    prev.correctedCount(),
                    updatedCache.model());
        }

        // 4. 合并「已锁定原样项」+「本轮通过护栏的解锁项」
        List<AiSchedulePreviewStore.CachedItem> mergedItems = new ArrayList<>(
                collectActiveLockedItems(lockedPreviewByTaskId, ctx.taskById()));
        Set<UUID> mergedTaskIds = new HashSet<>();
        for (AiSchedulePreviewStore.CachedItem locked : mergedItems) {
            mergedTaskIds.add(locked.taskId());
        }
        for (SchedulePlanGuardrail.ValidatedAssignment a : guarded.assignments()) {
            if (!mergedTaskIds.add(a.taskId())) {
                continue;
            }
            mergedItems.add(new AiSchedulePreviewStore.CachedItem(
                    a.taskId(), a.start(), a.end(), a.scheduleSource(), a.aiPlanReason(),
                    a.matchedRules(), a.guardrailCorrected()));
        }

        // 5. 计算本轮相对上一轮预览发生变动的 changedTaskIds（用于前端高亮本轮调整行）
        Set<UUID> changedSet = new LinkedHashSet<>();
        for (AiSchedulePreviewStore.CachedItem cur : mergedItems) {
            AiSchedulePreviewStore.CachedItem before = prevByTaskId.get(cur.taskId());
            if (before == null
                    || !Times.of(before.start()).isEqual(Times.of(cur.start()))
                    || !Times.of(before.end()).isEqual(Times.of(cur.end()))) {
                changedSet.add(cur.taskId());
            }
        }
        for (SchedulePlanGuardrail.UnscheduledTask u : guarded.unscheduled()) {
            if (prevByTaskId.containsKey(u.taskId())) {
                changedSet.add(u.taskId());
            }
        }
        List<UUID> changedTaskIds = new ArrayList<>(changedSet);

        List<String> nextTempConstraints = draft.tempConstraintsProvided()
                ? draft.tempConstraints()
                : activeTempConstraints;
        String summary = (draft.summary() != null && !draft.summary().isBlank())
                ? draft.summary()
                : prev.summary();
        String reply = (draft.reply() != null && !draft.reply().isBlank())
                ? draft.reply()
                : (changedTaskIds.isEmpty()
                        ? "本轮微调未改动已有落点，当前方案保持不变。"
                        : "已按你的要求微调了 " + changedTaskIds.size() + " 项日程安排。");
        List<String> matchedHabits = !draft.matchedHabits().isEmpty()
                ? draft.matchedHabits()
                : prev.matchedHabits();

        List<AiSchedulePreviewStore.ChatTurn> nextHistory = appendChatTurn(
                prev.chatHistory(), displayUserTurn, reply, draft.conflicts(), draft.suggestedHabit());

        List<AiPlanDtos.UnscheduledItemView> unscheduledViews = toUnscheduledViews(guarded.unscheduled(), ctx.taskById());

        AiSchedulePreviewStore.CachedPreview updatedCache = new AiSchedulePreviewStore.CachedPreview(
                ScheduleBatchSnapshot.MODE_AI,
                summary,
                matchedHabits,
                mergedItems,
                guarded.correctedCount(),
                OffsetDateTime.now(Times.ZONE),
                window.displayFrom(),
                window.horizonEnd(),
                window.filterByHorizon(),
                new ArrayList<>(excludedSet),
                new ArrayList<>(unlockedFixedSet),
                ctx.fixedPlanIds(),
                nextTempConstraints,
                lockedTaskIds,
                nextHistory,
                outcome.model() != null ? outcome.model() : prev.model());
        previewStore.update(userId, previewId, updatedCache);

        return buildPreviewResponse(
                previewId,
                ScheduleBatchSnapshot.MODE_AI,
                summary,
                reply,
                matchedHabits,
                nextTempConstraints,
                draft.suggestedHabit(),
                draft.conflicts(),
                mergedItems,
                unscheduledViews,
                changedTaskIds,
                lockedTaskIds,
                nextHistory,
                ctx,
                guarded.correctedCount(),
                updatedCache.model());
    }

    private AiPlanDtos.PreviewResponse previewByRule(UUID userId,
                                                     HorizonWindow window,
                                                     Set<UUID> excludedSet,
                                                     Set<UUID> unlockedFixedSet,
                                                     PreviewSnapshot ctx) {
        RuleSchedulePlanner.BatchPlanResult result = rulePlanner.planBatchDetailed(
                ctx.flexibleTasks(),
                ctx.lockedFixedBlocks(),
                ctx.effectiveStart(),
                ctx.horizonEnd(),
                ctx.preference(),
                ctx.unlockedFixedTaskIds(),
                ctx.unlockedDurationByTaskId());

        List<AiSchedulePreviewStore.CachedItem> cachedItems = new ArrayList<>();
        for (TaskView task : ctx.flexibleTasks()) {
            RuleSchedulePlanner.DetailedPlacement dp = result.placements().get(task.id());
            if (dp == null) {
                continue;
            }
            cachedItems.add(new AiSchedulePreviewStore.CachedItem(
                    task.id(), dp.start(), dp.end(), Plan.SOURCE_RULE, null, dp.matchedRules(), false));
        }

        List<AiPlanDtos.UnscheduledItemView> unscheduledViews = new ArrayList<>();
        for (Map.Entry<UUID, String> entry : result.unscheduledReasons().entrySet()) {
            TaskView task = ctx.taskById().get(entry.getKey());
            if (task == null) {
                continue;
            }
            unscheduledViews.add(new AiPlanDtos.UnscheduledItemView(
                    task.id(),
                    task.title(),
                    task.type(),
                    task.typeLabel(),
                    FreeSlotCalculator.resolvePlace(task),
                    task.deadline() == null ? null : Times.of(task.deadline()),
                    entry.getValue()));
        }

        BuiltDiff diff = buildDiffViews(cachedItems, ctx);
        List<String> capsules = buildRuleCapsules(ctx.preference());
        String summary = buildRuleSummary(diff.addedCount(), diff.movedCount(), diff.unchangedCount(), unscheduledViews.size());

        String previewId = null;
        if (!cachedItems.isEmpty()) {
            previewId = previewStore.save(userId, new AiSchedulePreviewStore.CachedPreview(
                    ScheduleBatchSnapshot.MODE_RULE,
                    summary,
                    capsules,
                    cachedItems,
                    0,
                    OffsetDateTime.now(Times.ZONE),
                    window.displayFrom(),
                    window.horizonEnd(),
                    window.filterByHorizon(),
                    new ArrayList<>(excludedSet),
                    new ArrayList<>(unlockedFixedSet),
                    ctx.fixedPlanIds(),
                    List.of(),
                    List.of(),
                    List.of(),
                    null));
        }

        AiPlanDtos.PreviewStats stats = new AiPlanDtos.PreviewStats(
                ctx.flexibleTasks().size(),
                diff.movedCount(),
                diff.addedCount(),
                diff.unchangedCount(),
                0,
                unscheduledViews.size(),
                ctx.excludedCount());

        return new AiPlanDtos.PreviewResponse(
                previewId,
                ScheduleBatchSnapshot.MODE_RULE,
                summary,
                capsules,
                diff.itemViews(),
                unscheduledViews,
                ctx.fixedPlanIds(),
                stats,
                null);
    }

    private AiPlanDtos.PreviewResponse previewByAi(UUID userId,
                                                   HorizonWindow window,
                                                   Set<UUID> excludedSet,
                                                   Set<UUID> unlockedFixedSet,
                                                   String rawInstruction,
                                                   PreviewSnapshot ctx) {
        // 2. 事务外调用 SchedulePlanSkill
        SchedulePlanSkill.SchedulePlanOutcome outcome = schedulePlanSkill.execute(ctx.skillInput());
        if (!outcome.ok() || outcome.draft() == null) {
            throw new BizException(ErrorCodes.PLAN_AI_FAILED, 502,
                    outcome.errorMessage() != null ? outcome.errorMessage() : "AI 智能排程暂不可用，已保持现有日程不变");
        }
        SchedulePlanSkill.SchedulePlanDraft draft = outcome.draft();

        // 3. 硬校验护栏（严禁移动未解锁固定日程 / 越过 DDL / 重叠 / 过去时间 / 违背用户避让设定；尊重带指令冲突留白）
        boolean hasInstruction = rawInstruction != null && !rawInstruction.isBlank();
        SchedulePlanGuardrail.GuardedSchedule guarded = guardrail.validate(
                ctx.effectiveStart(),
                ctx.horizonEnd(),
                ctx.lockedFixedBlocks(),
                ctx.flexibleByRef(),
                ctx.flexibleTasks(),
                draft,
                ctx.preference(),
                SchedulePlanGuardrail.ValidateOptions.initial(
                        hasInstruction, ctx.unlockedFixedTaskIds(), ctx.unlockedDurationByTaskId()));
        if (guarded.allInvalid()) {
            throw new BizException(ErrorCodes.PLAN_AI_FAILED, 502,
                    "AI 返回的方案未通过安全校验（冲突、超截止时间或违反避让设定），已保持现有日程不变");
        }

        // 4. 组装对比视图并缓存会话至 Redis
        List<AiSchedulePreviewStore.CachedItem> cachedItems = new ArrayList<>();
        for (SchedulePlanGuardrail.ValidatedAssignment a : guarded.assignments()) {
            if (!ctx.taskById().containsKey(a.taskId())) {
                continue;
            }
            cachedItems.add(new AiSchedulePreviewStore.CachedItem(
                    a.taskId(), a.start(), a.end(), a.scheduleSource(), a.aiPlanReason(),
                    a.matchedRules(), a.guardrailCorrected()));
        }

        List<AiPlanDtos.UnscheduledItemView> unscheduledViews = toUnscheduledViews(guarded.unscheduled(), ctx.taskById());

        String summary = draft.summary();
        if (summary == null || summary.isBlank()) {
            summary = "已为 " + cachedItems.size() + " 项弹性任务生成智能排程方案";
        }
        String reply = (draft.reply() != null && !draft.reply().isBlank()) ? draft.reply() : summary;
        List<String> matchedHabits = draft.matchedHabits();
        List<String> tempConstraints = draft.tempConstraints();
        List<AiSchedulePreviewStore.ChatTurn> chatHistory = hasInstruction
                ? appendChatTurn(List.of(), rawInstruction, reply, draft.conflicts(), draft.suggestedHabit())
                : List.of();

        String previewId = null;
        if (!cachedItems.isEmpty() || !draft.conflicts().isEmpty()) {
            previewId = previewStore.save(userId, new AiSchedulePreviewStore.CachedPreview(
                    ScheduleBatchSnapshot.MODE_AI,
                    summary,
                    matchedHabits,
                    cachedItems,
                    guarded.correctedCount(),
                    OffsetDateTime.now(Times.ZONE),
                    window.displayFrom(),
                    window.horizonEnd(),
                    window.filterByHorizon(),
                    new ArrayList<>(excludedSet),
                    new ArrayList<>(unlockedFixedSet),
                    ctx.fixedPlanIds(),
                    tempConstraints,
                    List.of(),
                    chatHistory,
                    outcome.model()));
        }

        return buildPreviewResponse(
                previewId,
                ScheduleBatchSnapshot.MODE_AI,
                summary,
                reply,
                matchedHabits,
                tempConstraints,
                draft.suggestedHabit(),
                draft.conflicts(),
                cachedItems,
                unscheduledViews,
                List.of(),
                List.of(),
                chatHistory,
                ctx,
                guarded.correctedCount(),
                outcome.model());
    }

    private AiPlanDtos.PreviewResponse buildPreviewResponse(String previewId,
                                                            String mode,
                                                            String summary,
                                                            String reply,
                                                            List<String> matchedHabits,
                                                            List<String> tempConstraints,
                                                            String suggestedLongTermHabit,
                                                            List<String> conflicts,
                                                            List<AiSchedulePreviewStore.CachedItem> cachedItems,
                                                            List<AiPlanDtos.UnscheduledItemView> unscheduledViews,
                                                            List<UUID> changedTaskIds,
                                                            List<UUID> lockedTaskIds,
                                                            List<AiSchedulePreviewStore.ChatTurn> chatHistory,
                                                            PreviewSnapshot ctx,
                                                            int correctedCount,
                                                            String model) {
        BuiltDiff diff = buildDiffViews(cachedItems, ctx);
        int totalFlexible = cachedItems.size() + unscheduledViews.size();
        AiPlanDtos.PreviewStats stats = new AiPlanDtos.PreviewStats(
                totalFlexible,
                diff.movedCount(),
                diff.addedCount(),
                diff.unchangedCount(),
                correctedCount,
                unscheduledViews.size(),
                ctx.excludedCount());

        List<AiPlanDtos.CopilotTurnView> turnViews = chatHistory.stream()
                .map(t -> new AiPlanDtos.CopilotTurnView(
                        t.userInstruction(), t.reply(), t.conflicts(), t.suggestedHabit(), t.at()))
                .toList();

        return new AiPlanDtos.PreviewResponse(
                previewId,
                mode,
                summary,
                matchedHabits,
                diff.itemViews(),
                unscheduledViews,
                ctx.fixedPlanIds(),
                stats,
                model,
                reply,
                tempConstraints,
                changedTaskIds,
                suggestedLongTermHabit,
                conflicts,
                lockedTaskIds,
                turnViews);
    }

    private BuiltDiff buildDiffViews(List<AiSchedulePreviewStore.CachedItem> cachedItems, PreviewSnapshot ctx) {
        List<AiPlanDtos.PreviewItemView> itemViews = new ArrayList<>();
        int movedCount = 0;
        int addedCount = 0;
        int unchangedCount = 0;

        for (AiSchedulePreviewStore.CachedItem item : cachedItems) {
            TaskView task = ctx.taskById().get(item.taskId());
            if (task == null) {
                continue;
            }
            Plan currentPlan = ctx.currentPlanByTaskId().get(item.taskId());
            OffsetDateTime oldStart = currentPlan == null ? null : Times.of(currentPlan.getStartAt());
            OffsetDateTime oldEnd = currentPlan == null ? null : Times.of(currentPlan.getEndAt());
            OffsetDateTime newStart = Times.of(item.start());
            OffsetDateTime newEnd = Times.of(item.end());
            boolean newlyScheduled = currentPlan == null;
            boolean changed = newlyScheduled
                    || !oldStart.isEqual(newStart)
                    || !oldEnd.isEqual(newEnd);

            if (newlyScheduled) {
                addedCount++;
            } else if (changed) {
                movedCount++;
            } else {
                unchangedCount++;
            }

            itemViews.add(new AiPlanDtos.PreviewItemView(
                    item.taskId(),
                    task.title(),
                    task.type(),
                    task.typeLabel(),
                    FreeSlotCalculator.resolvePlace(task),
                    task.deadline() == null ? null : Times.of(task.deadline()),
                    ctx.snippetByTaskId().get(item.taskId()),
                    currentPlan == null ? null : currentPlan.getId(),
                    oldStart,
                    oldEnd,
                    newStart,
                    newEnd,
                    item.scheduleSource(),
                    item.aiPlanReason(),
                    changed,
                    newlyScheduled,
                    item.guardrailCorrected(),
                    item.matchedRules()));
        }

        itemViews.sort(Comparator.comparing(AiPlanDtos.PreviewItemView::newStart));
        return new BuiltDiff(itemViews, movedCount, addedCount, unchangedCount);
    }

    private static List<AiPlanDtos.UnscheduledItemView> toUnscheduledViews(
            List<SchedulePlanGuardrail.UnscheduledTask> list,
            Map<UUID, TaskView> taskById) {
        List<AiPlanDtos.UnscheduledItemView> views = new ArrayList<>();
        if (list == null) {
            return views;
        }
        for (SchedulePlanGuardrail.UnscheduledTask u : list) {
            TaskView task = taskById.get(u.taskId());
            views.add(new AiPlanDtos.UnscheduledItemView(
                    u.taskId(),
                    task != null ? task.title() : u.title(),
                    task == null ? null : task.type(),
                    task == null ? null : task.typeLabel(),
                    task == null ? null : FreeSlotCalculator.resolvePlace(task),
                    task == null || task.deadline() == null ? null : Times.of(task.deadline()),
                    u.reason()));
        }
        return views;
    }

    /**
     * 事务应用排程方案（规则/AI 通用）：先保存受影响块的旧状态快照到 {@code schedule_batch_snapshot}，再提交新排程并重注册提醒。
     */
    @Transactional
    public AiPlanDtos.ApplyResponse apply(UUID userId, String previewId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        if (previewId == null || previewId.isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "previewId 不能为空");
        }
        AiSchedulePreviewStore.CachedPreview cached = previewStore.get(userId, previewId)
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_PREVIEW_EXPIRED, 409,
                        "排程预览已过期或不存在，请重新生成"));

        planService.purgeStalePlans(userId);
        SchedulePreference pref = preferenceService.loadEffective(userId);

        List<AiSchedulePreviewStore.CachedItem> items = cached.items() == null ? List.of() : cached.items();
        if (items.isEmpty()) {
            previewStore.delete(userId, previewId);
            return new AiPlanDtos.ApplyResponse(null, cached.mode(), cached.summary(), 0, 0, List.of());
        }

        Set<UUID> affectedTaskIds = new HashSet<>();
        for (AiSchedulePreviewStore.CachedItem item : items) {
            affectedTaskIds.add(item.taskId());
        }
        Map<UUID, TaskView> taskMap = taskQueryFacade.byIds(userId, affectedTaskIds);

        // 收集所有「不在本次更新集合内」的当前活跃方案作为不可侵犯忙时（包含固定日程与被排除的弹性任务）
        List<Plan> allCurrent = planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId);
        Set<UUID> untouchedTaskIds = new HashSet<>();
        for (Plan p : allCurrent) {
            if (!affectedTaskIds.contains(p.getTaskId())) {
                untouchedTaskIds.add(p.getTaskId());
            }
        }
        Map<UUID, TaskView> untouchedTasks = taskQueryFacade.byIds(userId, untouchedTaskIds);
        List<FreeSlotCalculator.TimeInterval> lockedIntervals = new ArrayList<>();
        for (Plan p : allCurrent) {
            if (affectedTaskIds.contains(p.getTaskId())) {
                continue;
            }
            TaskView tv = untouchedTasks.get(p.getTaskId());
            if (tv != null && !PlanService.isActiveScheduled(tv.status())) {
                continue;
            }
            lockedIntervals.add(new FreeSlotCalculator.TimeInterval(Times.of(p.getStartAt()), Times.of(p.getEndAt())));
        }

        // 使历史未撤回的批次快照失效
        invalidateAppliedSnapshots(userId);

        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        List<Map<String, Object>> snapshotItems = new ArrayList<>();
        List<PlanView> appliedViews = new ArrayList<>();
        List<UUID> scheduledTaskIds = new ArrayList<>();
        List<FreeSlotCalculator.TimeInterval> committedIntervals = new ArrayList<>(lockedIntervals);

        Set<UUID> unlockedFixedSet = cached.unlockedFixedTaskIds() == null
                ? Set.of()
                : new HashSet<>(cached.unlockedFixedTaskIds());

        for (AiSchedulePreviewStore.CachedItem item : items) {
            TaskView task = taskMap.get(item.taskId());
            if (task == null || !PlanService.isActiveScheduled(task.status())
                    || (FreeSlotCalculator.isFixedSchedule(task, pref) && !unlockedFixedSet.contains(task.id()))) {
                continue;
            }
            OffsetDateTime start = Times.of(item.start()).withSecond(0).withNano(0);
            OffsetDateTime end = Times.of(item.end()).withSecond(0).withNano(0);
            if (!end.isAfter(start) || start.isBefore(now.minusMinutes(1))) {
                continue;
            }
            if (task.deadline() != null && end.isAfter(Times.of(task.deadline()))) {
                continue;
            }
            boolean conflict = committedIntervals.stream().anyMatch(iv -> iv.overlaps(start, end));
            if (conflict) {
                throw new BizException(ErrorCodes.PLAN_CONFLICT, 409,
                        "预览期间日程发生变化，与「" + task.title() + "」新时段冲突，请重新生成预览");
            }

            Optional<Plan> currentOpt = planRepository.lockCurrentByTaskId(task.id());
            Map<String, Object> snap = new LinkedHashMap<>();
            snap.put("taskId", task.id().toString());
            snap.put("prevTaskStatus", task.status());
            if (currentOpt.isPresent()) {
                Plan old = currentOpt.get();
                snap.put("hadPlan", true);
                snap.put("prevPlanId", old.getId().toString());
                snap.put("prevStart", Times.of(old.getStartAt()).toString());
                snap.put("prevEnd", Times.of(old.getEndAt()).toString());
                snap.put("prevReason", old.getReason());
                snap.put("prevSolver", old.getSolver());
                snap.put("prevScheduleSource", old.getScheduleSource());
                snap.put("prevAiPlanReason", old.getAiPlanReason());
            } else {
                snap.put("hadPlan", false);
            }

            int nextVersion = currentOpt.map(old -> old.getVersion() + 1).orElse(1);
            String source = Plan.normalizeSource(item.scheduleSource());
            String aiReason = Plan.SOURCE_AI.equals(source) ? item.aiPlanReason() : null;
            Plan next = new Plan(
                    userId,
                    task.id(),
                    start,
                    end,
                    aiReason,
                    PlanService.SOLVER_GREEDY,
                    nextVersion,
                    source,
                    aiReason);
            currentOpt.ifPresent(old -> {
                old.supersede(next.getId());
                planRepository.saveAndFlush(old);
            });
            Plan saved = planRepository.saveAndFlush(next);
            snap.put("appliedPlanId", saved.getId().toString());
            snapshotItems.add(snap);

            planService.registerReminderQuietly(userId, saved, task);
            committedIntervals.add(new FreeSlotCalculator.TimeInterval(start, end));
            scheduledTaskIds.add(task.id());
            appliedViews.add(planService.toView(saved, task));
        }

        if (!scheduledTaskIds.isEmpty()) {
            try {
                taskStatusFacade.markScheduled(userId, scheduledTaskIds);
            } catch (RuntimeException e) {
                log.warn("应用排程后标记任务已排程失败: {}", e.getMessage());
            }
        }

        UUID batchId = null;
        if (!snapshotItems.isEmpty()) {
            ScheduleBatchSnapshot snapshot = snapshotRepository.saveAndFlush(new ScheduleBatchSnapshot(
                    userId,
                    cached.mode(),
                    cached.summary(),
                    cached.matchedHabits(),
                    snapshotItems));
            batchId = snapshot.getId();
        }
        previewStore.delete(userId, previewId);

        return new AiPlanDtos.ApplyResponse(
                batchId,
                cached.mode(),
                cached.summary(),
                appliedViews.size(),
                cached.correctedCount(),
                appliedViews);
    }

    /** 查询当前是否存在可撤回的排程批次（规则/AI 通用） */
    @Transactional(readOnly = true)
    public AiPlanDtos.RollbackStatusView latestRollback(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        return latestRollbackInternal(userId);
    }

    private AiPlanDtos.RollbackStatusView latestRollbackInternal(UUID userId) {
        Optional<ScheduleBatchSnapshot> opt = snapshotRepository
                .findFirstByUserIdAndStatusOrderByCreatedAtDesc(userId, ScheduleBatchSnapshot.STATUS_APPLIED);
        if (opt.isEmpty()) {
            return new AiPlanDtos.RollbackStatusView(false, null, null, null, null);
        }
        ScheduleBatchSnapshot snap = opt.get();
        return new AiPlanDtos.RollbackStatusView(
                true,
                snap.getId(),
                snap.getMode(),
                snap.getSummary(),
                Times.of(snap.getCreatedAt()));
    }

    /** 一键撤回上次排程（规则/AI 通用），完整恢复至应用前的状态 */
    @Transactional
    public AiPlanDtos.RollbackResponse rollback(UUID userId, UUID batchId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        ScheduleBatchSnapshot snapshot = (batchId != null
                ? snapshotRepository.findByIdAndUserId(batchId, userId)
                : snapshotRepository.findFirstByUserIdAndStatusOrderByCreatedAtDesc(
                        userId, ScheduleBatchSnapshot.STATUS_APPLIED))
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_ROLLBACK_UNAVAILABLE, 409,
                        "没有可撤回的排程记录"));

        if (!ScheduleBatchSnapshot.STATUS_APPLIED.equals(snapshot.getStatus())) {
            throw new BizException(ErrorCodes.PLAN_ROLLBACK_UNAVAILABLE, 409,
                    "该排程已被撤回或被后续排程覆盖");
        }

        List<Map<String, Object>> items = snapshot.getSnapshotItems() == null ? List.of() : snapshot.getSnapshotItems();
        List<PlanView> restoredViews = new ArrayList<>();
        List<UUID> restoreConfirmedTaskIds = new ArrayList<>();
        int restoredCount = 0;

        for (Map<String, Object> item : items) {
            UUID taskId = parseUuid(item.get("taskId"));
            if (taskId == null) {
                continue;
            }
            TaskView task = taskQueryFacade.byId(userId, taskId).orElse(null);
            // 若任务已被用户标为完成/取消/退回收件箱，绝不复活
            if (task == null || !PlanService.isActiveScheduled(task.status())) {
                continue;
            }
            boolean hadPlan = Boolean.TRUE.equals(item.get("hadPlan"));
            Optional<Plan> currentOpt = planRepository.lockCurrentByTaskId(taskId);

            if (hadPlan) {
                OffsetDateTime prevStart = parseIso(item.get("prevStart"));
                OffsetDateTime prevEnd = parseIso(item.get("prevEnd"));
                if (prevStart == null || prevEnd == null || !prevEnd.isAfter(prevStart)) {
                    continue;
                }
                String prevReason = asString(item.get("prevReason"));
                String prevSolver = asString(item.get("prevSolver"));
                String prevSource = asString(item.get("prevScheduleSource"));
                String prevAiReason = asString(item.get("prevAiPlanReason"));
                int nextVersion = currentOpt.map(c -> c.getVersion() + 1).orElse(1);

                Plan restored = new Plan(
                        userId,
                        taskId,
                        prevStart,
                        prevEnd,
                        prevReason,
                        prevSolver == null ? PlanService.SOLVER_GREEDY : prevSolver,
                        nextVersion,
                        prevSource == null ? Plan.SOURCE_RULE : prevSource,
                        prevAiReason);
                currentOpt.ifPresent(old -> {
                    old.supersede(restored.getId());
                    planRepository.saveAndFlush(old);
                });
                Plan saved = planRepository.saveAndFlush(restored);
                planService.registerReminderQuietly(userId, saved, task);
                restoredViews.add(planService.toView(saved, task));
                restoredCount++;
            } else {
                // 应用前该任务还没有排程块（如纯截止 CONFIRMED 任务）→ 撤回时移除新增块并退回 CONFIRMED
                try {
                    reminderService.cancelForTask(userId, taskId);
                } catch (RuntimeException e) {
                    log.warn("撤回排程取消提醒失败 taskId={}: {}", taskId, e.getMessage());
                }
                currentOpt.ifPresent(planRepository::delete);
                if ("CONFIRMED".equals(asString(item.get("prevTaskStatus")))) {
                    restoreConfirmedTaskIds.add(taskId);
                }
                restoredCount++;
            }
        }

        if (!restoreConfirmedTaskIds.isEmpty()) {
            try {
                taskStatusFacade.restoreConfirmed(userId, restoreConfirmedTaskIds);
            } catch (RuntimeException e) {
                log.warn("撤回排程恢复 CONFIRMED 状态失败: {}", e.getMessage());
            }
        }

        snapshot.markRolledBack();
        snapshotRepository.saveAndFlush(snapshot);

        return new AiPlanDtos.RollbackResponse(snapshot.getId(), snapshot.getMode(), restoredCount, restoredViews);
    }

    @Override
    @Transactional
    public void invalidateAppliedSnapshots(UUID userId) {
        List<ScheduleBatchSnapshot> applied = snapshotRepository
                .findByUserIdAndStatus(userId, ScheduleBatchSnapshot.STATUS_APPLIED);
        if (applied.isEmpty()) {
            return;
        }
        for (ScheduleBatchSnapshot snap : applied) {
            snap.markSuperseded();
        }
        snapshotRepository.saveAll(applied);
    }

    private HorizonWindow resolveHorizon(String fromRaw, String toRaw) {
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE).withSecond(0).withNano(0);
        OffsetDateTime requestedFrom = (fromRaw != null && !fromRaw.isBlank()) ? PlanService.parse(fromRaw, "from") : null;
        OffsetDateTime requestedTo = (toRaw != null && !toRaw.isBlank()) ? PlanService.parse(toRaw, "to") : null;

        OffsetDateTime effectiveStart = (requestedFrom != null && requestedFrom.isAfter(now)) ? requestedFrom : now;
        OffsetDateTime displayFrom = requestedFrom != null ? requestedFrom : now;

        OffsetDateTime horizonEnd;
        boolean filterByHorizon;
        if (requestedTo != null) {
            if (!requestedTo.isAfter(effectiveStart)) {
                throw new BizException(ErrorCodes.BAD_REQUEST, 400, "排程结束时间须晚于当前或开始时间");
            }
            OffsetDateTime maxAllowed = now.plusDays(MAX_REQUESTED_HORIZON_DAYS);
            horizonEnd = requestedTo.isAfter(maxAllowed) ? maxAllowed : requestedTo;
            filterByHorizon = true;
        } else {
            horizonEnd = effectiveStart.plusDays(AI_MAX_HORIZON_DAYS);
            filterByHorizon = false;
        }
        return new HorizonWindow(now, displayFrom, effectiveStart, horizonEnd, filterByHorizon);
    }

    private HorizonWindow restoreHorizonFromSession(AiSchedulePreviewStore.CachedPreview prev) {
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE).withSecond(0).withNano(0);
        OffsetDateTime displayFrom = prev.horizonFrom() != null ? Times.of(prev.horizonFrom()) : now;
        OffsetDateTime effectiveStart = displayFrom.isAfter(now) ? displayFrom : now;
        OffsetDateTime horizonEnd = prev.horizonTo() != null
                ? Times.of(prev.horizonTo())
                : effectiveStart.plusDays(AI_MAX_HORIZON_DAYS);
        if (!horizonEnd.isAfter(effectiveStart)) {
            horizonEnd = effectiveStart.plusDays(1);
        }
        return new HorizonWindow(now, displayFrom, effectiveStart, horizonEnd, prev.filterByHorizon());
    }

    private PreviewSnapshot loadPreviewContext(UUID userId,
                                               HorizonWindow window,
                                               Set<UUID> excludedTaskIds,
                                               Set<UUID> unlockedFixedTaskIds,
                                               boolean buildAiSkillInput,
                                               boolean loadSnippets,
                                               CopilotContext copilot) {
        SchedulePreference pref = preferenceService.loadEffective(userId);
        OffsetDateTime now = window.now();
        OffsetDateTime effectiveStart = window.effectiveStart();
        OffsetDateTime horizonEnd = window.horizonEnd();

        List<TaskView> activeTasks = new ArrayList<>();
        activeTasks.addAll(taskQueryFacade.query(userId, "CONFIRMED", PlanService.QUERY_LIMIT));
        activeTasks.addAll(taskQueryFacade.query(userId, "SCHEDULED", PlanService.QUERY_LIMIT));

        Map<UUID, TaskView> taskById = new LinkedHashMap<>();
        for (TaskView t : activeTasks) {
            taskById.put(t.id(), t);
        }

        List<Plan> currentPlans = planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId);
        Map<UUID, Plan> currentPlanByTaskId = new HashMap<>();
        for (Plan p : currentPlans) {
            currentPlanByTaskId.put(p.getTaskId(), p);
        }

        Map<UUID, String> snippetByTaskId = new HashMap<>();
        if (loadSnippets) {
            Set<UUID> messageIds = new HashSet<>();
            for (TaskView t : activeTasks) {
                if (t.sourceMessageId() != null) {
                    messageIds.add(t.sourceMessageId());
                }
            }
            Map<UUID, MessageFragment> fragmentMap = messageQueryFacade.byIds(userId, messageIds);
            for (TaskView t : activeTasks) {
                if (t.sourceMessageId() != null) {
                    MessageFragment frag = fragmentMap.get(t.sourceMessageId());
                    if (frag != null && frag.text() != null && !frag.text().isBlank()) {
                        String trimmed = frag.text().trim();
                        snippetByTaskId.put(t.id(),
                                trimmed.codePointCount(0, trimmed.length()) <= SNIPPET_MAX_CODEPOINTS
                                        ? trimmed
                                        : trimmed.substring(0, trimmed.offsetByCodePoints(0, SNIPPET_MAX_CODEPOINTS)));
                    }
                }
            }
        }

        Map<UUID, AiSchedulePreviewStore.CachedItem> lockedPreviewByTaskId =
                copilot == null ? Map.of() : copilot.lockedPreviewByTaskId();

        List<RuleSchedulePlanner.OccupiedBlock> lockedFixedBlocks = new ArrayList<>();
        List<FreeSlotCalculator.TimeInterval> lockedIntervals = new ArrayList<>();
        List<SchedulePlanSkill.FixedEventContext> fixedEventContexts = new ArrayList<>();
        List<AiPlanDtos.FixedEventSummaryView> fixedEventSummaries = new ArrayList<>();
        List<UUID> fixedPlanIds = new ArrayList<>();
        List<TaskView> flexibleTasks = new ArrayList<>();
        Set<UUID> effectiveUnlockedFixedIds = new LinkedHashSet<>();
        Map<UUID, Duration> unlockedDurationByTaskId = new LinkedHashMap<>();
        Map<UUID, FreeSlotCalculator.TimeInterval> unlockedOriginalSlotByTaskId = new LinkedHashMap<>();
        int excludedCount = 0;
        int outOfHorizonCount = 0;

        for (TaskView task : activeTasks) {
            Plan existing = currentPlanByTaskId.get(task.id());
            boolean isSystemFixed = FreeSlotCalculator.isFixedSchedule(task, pref);
            boolean temporarilyUnlocked = isSystemFixed
                    && unlockedFixedTaskIds != null
                    && unlockedFixedTaskIds.contains(task.id());

            if (isSystemFixed && !temporarilyUnlocked) {
                OffsetDateTime fs = existing != null
                        ? Times.of(existing.getStartAt())
                        : Times.of(task.windowStart()).withSecond(0).withNano(0);
                OffsetDateTime fe = existing != null
                        ? Times.of(existing.getEndAt())
                        : (task.windowEnd() != null && task.windowEnd().isAfter(task.windowStart())
                                ? Times.of(task.windowEnd()).withSecond(0).withNano(0)
                                : fs.plus(FreeSlotCalculator.resolveDuration(task, pref)));
                if (fe.isAfter(now)) {
                    lockedFixedBlocks.add(new RuleSchedulePlanner.OccupiedBlock(
                            task.id(), fs, fe, task.type(), FreeSlotCalculator.normalizePlaceKey(task), true));
                    lockedIntervals.add(new FreeSlotCalculator.TimeInterval(fs, fe));
                    if (existing != null) {
                        fixedPlanIds.add(existing.getId());
                    }
                    if (fe.isAfter(effectiveStart) && !fs.isAfter(horizonEnd)) {
                        fixedEventContexts.add(new SchedulePlanSkill.FixedEventContext(
                                task.id(), existing == null ? null : existing.getId(),
                                task.title(), FreeSlotCalculator.resolvePlace(task), fs, fe, false));
                        fixedEventSummaries.add(new AiPlanDtos.FixedEventSummaryView(
                                task.id(),
                                existing == null ? null : existing.getId(),
                                task.title(),
                                task.type(),
                                task.typeLabel(),
                                FreeSlotCalculator.resolvePlace(task),
                                fs,
                                fe));
                    }
                }
            } else if (temporarilyUnlocked) {
                // 用户手动临时解锁固定日程：保留其原始时长，在本次排程与护栏校验中放宽原固定 windowStart/windowEnd 限制
                OffsetDateTime fs = existing != null
                        ? Times.of(existing.getStartAt())
                        : Times.of(task.windowStart()).withSecond(0).withNano(0);
                OffsetDateTime fe = existing != null
                        ? Times.of(existing.getEndAt())
                        : (task.windowEnd() != null && task.windowEnd().isAfter(task.windowStart())
                                ? Times.of(task.windowEnd()).withSecond(0).withNano(0)
                                : fs.plus(FreeSlotCalculator.resolveDuration(task, pref)));
                if (!fe.isAfter(now)) {
                    continue;
                }
                if (task.deadline() != null && !Times.of(task.deadline()).isAfter(now)) {
                    continue;
                }
                if (window.filterByHorizon() && !(fe.isAfter(effectiveStart) && !fs.isAfter(horizonEnd))) {
                    outOfHorizonCount++;
                    lockedFixedBlocks.add(new RuleSchedulePlanner.OccupiedBlock(
                            task.id(), fs, fe, task.type(), FreeSlotCalculator.normalizePlaceKey(task), true));
                    lockedIntervals.add(new FreeSlotCalculator.TimeInterval(fs, fe));
                    if (existing != null) {
                        fixedPlanIds.add(existing.getId());
                    }
                    continue;
                }
                if (excludedTaskIds != null && excludedTaskIds.contains(task.id())) {
                    excludedCount++;
                    lockedFixedBlocks.add(new RuleSchedulePlanner.OccupiedBlock(
                            task.id(), fs, fe, task.type(), FreeSlotCalculator.normalizePlaceKey(task), true));
                    lockedIntervals.add(new FreeSlotCalculator.TimeInterval(fs, fe));
                    if (existing != null) {
                        fixedPlanIds.add(existing.getId());
                    }
                    continue;
                }
                AiSchedulePreviewStore.CachedItem lockedPreview = lockedPreviewByTaskId.get(task.id());
                if (lockedPreview != null) {
                    OffsetDateTime ls = Times.of(lockedPreview.start());
                    OffsetDateTime le = Times.of(lockedPreview.end());
                    if (le.isAfter(now)) {
                        lockedFixedBlocks.add(new RuleSchedulePlanner.OccupiedBlock(
                                task.id(), ls, le, task.type(), FreeSlotCalculator.normalizePlaceKey(task), false));
                        lockedIntervals.add(new FreeSlotCalculator.TimeInterval(ls, le));
                        fixedEventContexts.add(new SchedulePlanSkill.FixedEventContext(
                                task.id(),
                                existing == null ? null : existing.getId(),
                                task.title(),
                                FreeSlotCalculator.resolvePlace(task),
                                ls,
                                le,
                                true));
                    }
                    continue;
                }

                Duration origDur = Duration.between(fs, fe);
                if (origDur.compareTo(pref.minBlockDuration()) < 0) {
                    origDur = FreeSlotCalculator.resolveDuration(task, pref);
                }
                if (origDur.compareTo(pref.minBlockDuration()) < 0) {
                    origDur = pref.minBlockDuration();
                } else if (origDur.compareTo(pref.maxBlockDuration()) > 0) {
                    origDur = pref.maxBlockDuration();
                }
                effectiveUnlockedFixedIds.add(task.id());
                unlockedDurationByTaskId.put(task.id(), origDur);
                unlockedOriginalSlotByTaskId.put(task.id(), new FreeSlotCalculator.TimeInterval(fs, fe));
                flexibleTasks.add(task);
            } else {
                // 过滤掉窗口或截止已过期的弹性任务
                if (task.windowStart() != null && task.windowEnd() != null && !Times.of(task.windowEnd()).isAfter(now)) {
                    continue;
                }
                if (task.windowStart() == null && task.deadline() != null && !Times.of(task.deadline()).isAfter(now)) {
                    continue;
                }
                // 视界外过滤（仅当调用方显式指定了时间范围时生效）
                if (window.filterByHorizon() && !isWithinHorizon(task, existing, effectiveStart, horizonEnd, pref)) {
                    outOfHorizonCount++;
                    lockExistingElasticPlan(task, existing, now, lockedFixedBlocks, lockedIntervals, fixedPlanIds);
                    continue;
                }
                // 用户勾选排除的弹性任务：不参与本次重排，且锁定其现有时段避免冲突
                if (excludedTaskIds != null && excludedTaskIds.contains(task.id())) {
                    excludedCount++;
                    lockExistingElasticPlan(task, existing, now, lockedFixedBlocks, lockedIntervals, fixedPlanIds);
                    continue;
                }
                // 多轮微调中被用户「📌 锁定」的弹性任务：并入不可移动块 + fixed_events(locked_by_user=true)，且计入单日弹性负荷
                AiSchedulePreviewStore.CachedItem lockedPreview = lockedPreviewByTaskId.get(task.id());
                if (lockedPreview != null) {
                    OffsetDateTime ls = Times.of(lockedPreview.start());
                    OffsetDateTime le = Times.of(lockedPreview.end());
                    if (le.isAfter(now)) {
                        lockedFixedBlocks.add(new RuleSchedulePlanner.OccupiedBlock(
                                task.id(), ls, le, task.type(), FreeSlotCalculator.normalizePlaceKey(task), false));
                        lockedIntervals.add(new FreeSlotCalculator.TimeInterval(ls, le));
                        fixedEventContexts.add(new SchedulePlanSkill.FixedEventContext(
                                task.id(),
                                existing == null ? null : existing.getId(),
                                task.title(),
                                FreeSlotCalculator.resolvePlace(task),
                                ls,
                                le,
                                true));
                    }
                    continue;
                }
                flexibleTasks.add(task);
            }
        }

        // 锁定不在候选列表里的任何其他有效方案（避免碰撞）
        for (Plan p : currentPlans) {
            if (taskById.containsKey(p.getTaskId())) {
                continue;
            }
            OffsetDateTime ps = Times.of(p.getStartAt());
            OffsetDateTime pe = Times.of(p.getEndAt());
            if (pe.isAfter(now)) {
                lockedFixedBlocks.add(new RuleSchedulePlanner.OccupiedBlock(
                        p.getTaskId(), ps, pe, null, null, true));
                lockedIntervals.add(new FreeSlotCalculator.TimeInterval(ps, pe));
                fixedPlanIds.add(p.getId());
            }
        }

        // 弹性任务按紧迫 DDL 排序
        flexibleTasks.sort(Comparator
                .comparing((TaskView t) -> t.deadline() != null ? Times.of(t.deadline())
                        : (t.windowEnd() != null ? Times.of(t.windowEnd()) : horizonEnd))
                .thenComparing(TaskView::createdAt, Comparator.nullsLast(Comparator.naturalOrder())));

        if (buildAiSkillInput && flexibleTasks.size() > MAX_FLEXIBLE_TASKS_FOR_LLM) {
            flexibleTasks = new ArrayList<>(flexibleTasks.subList(0, MAX_FLEXIBLE_TASKS_FOR_LLM));
        }

        Map<String, TaskView> flexibleByRef = new LinkedHashMap<>();
        SchedulePlanSkill.SchedulePlanInput skillInput = null;

        if (buildAiSkillInput && !flexibleTasks.isEmpty()) {
            // 计算覆盖待排任务的有效日期范围，且严格受用户设定避让段约束
            LocalDate fromDay = effectiveStart.toLocalDate();
            LocalDate maxNeededDay = fromDay.plusDays(6);
            for (TaskView t : flexibleTasks) {
                if (t.deadline() != null) {
                    LocalDate d = Times.of(t.deadline()).toLocalDate();
                    if (d.isAfter(maxNeededDay)) {
                        maxNeededDay = d;
                    }
                }
                if (t.windowEnd() != null) {
                    LocalDate d = Times.of(t.windowEnd()).toLocalDate();
                    if (d.isAfter(maxNeededDay)) {
                        maxNeededDay = d;
                    }
                }
            }
            LocalDate horizonMaxDay = horizonEnd.toLocalDate();
            LocalDate slotToDay = maxNeededDay.isAfter(horizonMaxDay) ? horizonMaxDay : maxNeededDay;

            List<FreeSlotCalculator.FreeSlot> freeSlots = freeSlotCalculator.computeFreeSlots(
                    effectiveStart, fromDay, slotToDay, lockedIntervals, pref.strictAvoidInAi(), pref);

            List<SchedulePlanSkill.FlexibleTaskContext> flexibleContexts = new ArrayList<>();
            Map<UUID, String> refByFlexibleTaskId = new HashMap<>();
            int idx = 1;
            for (TaskView t : flexibleTasks) {
                String ref = "T" + (idx++);
                flexibleByRef.put(ref, t);
                refByFlexibleTaskId.put(t.id(), ref);

                boolean isUnlockedFixed = effectiveUnlockedFixedIds.contains(t.id());
                OffsetDateTime curStart = null;
                OffsetDateTime curEnd = null;
                String curSource = null;
                Plan dbPlan = currentPlanByTaskId.get(t.id());
                if (dbPlan != null) {
                    curStart = Times.of(dbPlan.getStartAt());
                    curEnd = Times.of(dbPlan.getEndAt());
                    curSource = dbPlan.getScheduleSource();
                } else if (isUnlockedFixed) {
                    FreeSlotCalculator.TimeInterval origSlot = unlockedOriginalSlotByTaskId.get(t.id());
                    if (origSlot != null) {
                        curStart = origSlot.start();
                        curEnd = origSlot.end();
                        curSource = "FIXED_UNLOCKED";
                    }
                }

                Duration effectiveDur = isUnlockedFixed
                        ? unlockedDurationByTaskId.getOrDefault(t.id(), FreeSlotCalculator.resolveDuration(t, pref))
                        : FreeSlotCalculator.resolveDuration(t, pref);

                flexibleContexts.add(new SchedulePlanSkill.FlexibleTaskContext(
                        ref,
                        t.id(),
                        t.title(),
                        t.type(),
                        FreeSlotCalculator.resolvePlace(t),
                        isUnlockedFixed ? null : t.windowStart(),
                        isUnlockedFixed ? null : t.windowEnd(),
                        t.deadline(),
                        (int) effectiveDur.toMinutes(),
                        curStart,
                        curEnd,
                        curSource,
                        isUnlockedFixed));
            }

            // 若处于微调模式且有上一轮预览缓存，用上一轮实时预览时段覆盖 unlocked 任务的 current_plan
            if (copilot != null && copilot.refineMode() && copilot.allPreviousItemsByTaskId() != null) {
                List<SchedulePlanSkill.FlexibleTaskContext> patched = new ArrayList<>(flexibleContexts.size());
                for (SchedulePlanSkill.FlexibleTaskContext fc : flexibleContexts) {
                    AiSchedulePreviewStore.CachedItem prevItem = copilot.allPreviousItemsByTaskId().get(fc.taskId());
                    if (prevItem != null) {
                        patched.add(new SchedulePlanSkill.FlexibleTaskContext(
                                fc.taskRef(), fc.taskId(), fc.title(), fc.type(), fc.place(),
                                fc.windowStart(), fc.windowEnd(), fc.deadline(), fc.defaultDurationMin(),
                                Times.of(prevItem.start()), Times.of(prevItem.end()), prevItem.scheduleSource(),
                                fc.unlockedFromFixed()));
                    } else {
                        patched.add(fc);
                    }
                }
                flexibleContexts = patched;
            }

            // 解析 @引用 任务为精准 task_ref，并在指令文本中行内标注 @[标题](T#)
            MentionResolution mentionRes = resolveMentions(
                    copilot == null ? null : copilot.userInstruction(),
                    copilot == null ? List.of() : copilot.mentionedTaskIds(),
                    refByFlexibleTaskId,
                    taskById,
                    fixedEventContexts);

            ScheduleHabitStatsService.ScheduleHabitStats stats = habitStatsService.compute(userId);
            UserProfileFacade.ScheduleProfileSnapshot profile = userProfileFacade.readForScheduling(userId);
            List<String> learnedHabits = !profile.userDisabled()
                    ? profile.scheduleHabits().stream().map(UserProfileFacade.HabitItem::content).toList()
                    : List.of();
            List<String> generalContext = profile.enabled()
                    ? profile.generalContext().stream()
                            .filter(i -> "SCHEDULE".equals(i.category())
                                    || "PLACE".equals(i.category())
                                    || "PREFERENCE".equals(i.category()))
                            .map(i -> "[" + i.category() + "] " + i.content())
                            .limit(10)
                            .toList()
                    : List.of();

            skillInput = new SchedulePlanSkill.SchedulePlanInput(
                    userId,
                    effectiveStart,
                    effectiveStart,
                    FreeSlotCalculator.atLocalTime(slotToDay, pref.activeEndFor(slotToDay)),
                    stats,
                    learnedHabits,
                    generalContext,
                    fixedEventContexts,
                    freeSlots,
                    flexibleContexts,
                    pref,
                    copilot != null && copilot.refineMode(),
                    mentionRes.annotatedInstruction(),
                    copilot == null ? List.of() : copilot.activeTempConstraints(),
                    mentionRes.mentionedContexts(),
                    copilot == null ? List.of() : copilot.recentDialogue());
        }

        return new PreviewSnapshot(
                now,
                effectiveStart,
                horizonEnd,
                pref,
                skillInput,
                lockedFixedBlocks,
                fixedPlanIds,
                fixedEventSummaries,
                flexibleTasks,
                flexibleByRef,
                taskById,
                currentPlanByTaskId,
                snippetByTaskId,
                excludedCount,
                outOfHorizonCount,
                effectiveUnlockedFixedIds,
                unlockedDurationByTaskId);
    }

    /** 专供 refine 传入全量上一轮预览项的重载 */
    private PreviewSnapshot loadPreviewContext(UUID userId,
                                               HorizonWindow window,
                                               Set<UUID> excludedTaskIds,
                                               Set<UUID> unlockedFixedTaskIds,
                                               boolean buildAiSkillInput,
                                               boolean loadSnippets,
                                               CopilotContext copilot,
                                               Map<UUID, AiSchedulePreviewStore.CachedItem> allPrevByTaskId) {
        CopilotContext enriched = copilot == null ? null : copilot.withAllPreviousItems(allPrevByTaskId);
        return loadPreviewContext(userId, window, excludedTaskIds, unlockedFixedTaskIds, buildAiSkillInput, loadSnippets, enriched);
    }

    private static MentionResolution resolveMentions(String rawInstruction,
                                                     List<UUID> mentionedTaskIds,
                                                     Map<UUID, String> refByFlexibleTaskId,
                                                     Map<UUID, TaskView> taskById,
                                                     List<SchedulePlanSkill.FixedEventContext> fixedEventContexts) {
        if (mentionedTaskIds == null || mentionedTaskIds.isEmpty()) {
            return new MentionResolution(rawInstruction, List.of());
        }
        Map<UUID, SchedulePlanSkill.FixedEventContext> fixedByTaskId = new HashMap<>();
        for (SchedulePlanSkill.FixedEventContext fe : fixedEventContexts) {
            if (fe.taskId() != null) {
                fixedByTaskId.putIfAbsent(fe.taskId(), fe);
            }
        }

        String annotated = rawInstruction;
        List<SchedulePlanSkill.MentionedTaskContext> list = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (UUID id : mentionedTaskIds) {
            if (id == null || !seen.add(id)) {
                continue;
            }
            String ref = refByFlexibleTaskId.get(id);
            if (ref != null) {
                TaskView task = taskById.get(id);
                String title = task != null ? task.title() : ref;
                list.add(new SchedulePlanSkill.MentionedTaskContext(ref, title, "FLEXIBLE", null, null));
                if (annotated != null && title != null && !title.isBlank()) {
                    String marker = "@[" + title + "]";
                    if (annotated.contains(marker) && !annotated.contains(marker + "(" + ref + ")")) {
                        annotated = annotated.replace(marker, marker + "(" + ref + ")");
                    }
                }
                continue;
            }
            SchedulePlanSkill.FixedEventContext fe = fixedByTaskId.get(id);
            if (fe != null) {
                list.add(new SchedulePlanSkill.MentionedTaskContext(
                        null,
                        fe.title(),
                        fe.lockedByUser() ? "LOCKED_PREVIEW" : "FIXED_EVENT",
                        fe.start(),
                        fe.end()));
            }
        }
        return new MentionResolution(annotated, list);
    }

    private static List<AiSchedulePreviewStore.CachedItem> collectActiveLockedItems(
            Map<UUID, AiSchedulePreviewStore.CachedItem> lockedPreviewByTaskId,
            Map<UUID, TaskView> taskById) {
        List<AiSchedulePreviewStore.CachedItem> list = new ArrayList<>();
        for (Map.Entry<UUID, AiSchedulePreviewStore.CachedItem> e : lockedPreviewByTaskId.entrySet()) {
            if (taskById.containsKey(e.getKey())) {
                list.add(e.getValue());
            }
        }
        return list;
    }

    private static List<AiSchedulePreviewStore.ChatTurn> appendChatTurn(
            List<AiSchedulePreviewStore.ChatTurn> prev,
            String userInstruction,
            String reply,
            List<String> conflicts,
            String suggestedHabit) {
        List<AiSchedulePreviewStore.ChatTurn> next = new ArrayList<>(prev == null ? List.of() : prev);
        next.add(new AiSchedulePreviewStore.ChatTurn(
                userInstruction,
                reply,
                conflicts == null ? List.of() : conflicts,
                suggestedHabit,
                OffsetDateTime.now(Times.ZONE)));
        if (next.size() > AiSchedulePreviewStore.MAX_CHAT_HISTORY) {
            return new ArrayList<>(next.subList(next.size() - AiSchedulePreviewStore.MAX_CHAT_HISTORY, next.size()));
        }
        return next;
    }

    private static String cleanInstruction(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_INSTRUCTION_CP) {
            return trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_INSTRUCTION_CP));
        }
        return trimmed;
    }

    private static List<String> cleanTempConstraints(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String item : raw) {
            if (unique.size() >= MAX_TEMP_CONSTRAINTS) {
                break;
            }
            if (item == null) {
                continue;
            }
            String trimmed = item.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.codePointCount(0, trimmed.length()) > MAX_TEMP_CONSTRAINT_CP) {
                trimmed = trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_TEMP_CONSTRAINT_CP));
            }
            unique.add(trimmed);
        }
        return new ArrayList<>(unique);
    }

    private static void lockExistingElasticPlan(TaskView task,
                                                Plan existing,
                                                OffsetDateTime now,
                                                List<RuleSchedulePlanner.OccupiedBlock> lockedFixedBlocks,
                                                List<FreeSlotCalculator.TimeInterval> lockedIntervals,
                                                List<UUID> fixedPlanIds) {
        if (existing == null) {
            return;
        }
        OffsetDateTime ps = Times.of(existing.getStartAt());
        OffsetDateTime pe = Times.of(existing.getEndAt());
        if (pe.isAfter(now)) {
            // fixed=false 既可保护不被碰撞/覆盖，又能计入当日弹性任务负荷上限
            lockedFixedBlocks.add(new RuleSchedulePlanner.OccupiedBlock(
                    task.id(), ps, pe, task.type(), FreeSlotCalculator.normalizePlaceKey(task), false));
            lockedIntervals.add(new FreeSlotCalculator.TimeInterval(ps, pe));
            fixedPlanIds.add(existing.getId());
        }
    }

    private static boolean isWithinHorizon(TaskView task,
                                           Plan existing,
                                           OffsetDateTime effectiveStart,
                                           OffsetDateTime horizonEnd,
                                           SchedulePreference pref) {
        if (existing != null) {
            OffsetDateTime es = Times.of(existing.getStartAt());
            OffsetDateTime ee = Times.of(existing.getEndAt());
            if (ee.isAfter(effectiveStart) && !es.isAfter(horizonEnd)) {
                return true;
            }
        }
        if (task.windowStart() != null) {
            return !Times.of(task.windowStart()).isAfter(horizonEnd);
        }
        if (task.deadline() != null) {
            OffsetDateTime ddl = Times.of(task.deadline());
            if (!ddl.isAfter(horizonEnd)) {
                return true;
            }
            int leadMax = Math.max(1, pref.ddlLeadDaysMax());
            return !ddl.minusDays(leadMax).isAfter(horizonEnd);
        }
        return true;
    }

    private static String normalizeMode(String modeRaw) {
        if (modeRaw == null || modeRaw.isBlank()) {
            return ScheduleBatchSnapshot.MODE_RULE;
        }
        String trimmed = modeRaw.trim().toUpperCase();
        if (ScheduleBatchSnapshot.MODE_RULE.equals(trimmed) || ScheduleBatchSnapshot.MODE_AI.equals(trimmed)) {
            return trimmed;
        }
        throw new BizException(ErrorCodes.BAD_REQUEST, 400, "不支持的排程模式：" + modeRaw + "（仅支持 RULE 或 AI）");
    }

    private static List<String> buildRuleCapsules(SchedulePreference pref) {
        if (pref == null) {
            return List.of();
        }
        List<String> pills = new ArrayList<>();
        pills.add("作息 " + pref.activeStart() + "–" + pref.activeEnd());
        List<String> avoids = new ArrayList<>();
        if (pref.avoidLunch()) {
            avoids.add("午休");
        }
        if (pref.avoidDinner()) {
            avoids.add("晚饭");
        }
        long customEnabled = pref.customAvoidPeriods().stream()
                .filter(SchedulePreference.CustomAvoidPeriod::enabled).count();
        if (customEnabled > 0) {
            avoids.add("自定义×" + customEnabled);
        }
        if (!avoids.isEmpty()) {
            pills.add("避让" + String.join("/", avoids));
        }
        if (pref.preferSamePlaceClustering()) {
            pills.add("同地点顺路打包");
        }
        if (pref.maxDailyElasticMinutes() > 0) {
            pills.add("单日弹性 ≤" + pref.maxDailyElasticMinutes() + "分");
        }
        return pills.size() > 4 ? pills.subList(0, 4) : pills;
    }

    private static String buildRuleSummary(int addedCount, int movedCount, int unchangedCount, int unscheduledCount) {
        StringBuilder sb = new StringBuilder("快速规则排程：");
        List<String> parts = new ArrayList<>();
        if (addedCount > 0) {
            parts.add("新排 " + addedCount + " 项");
        }
        if (movedCount > 0) {
            parts.add("调整 " + movedCount + " 项");
        }
        if (unchangedCount > 0) {
            parts.add(unchangedCount + " 项保持原时段");
        }
        if (unscheduledCount > 0) {
            parts.add(unscheduledCount + " 项暂无法排入");
        }
        if (parts.isEmpty()) {
            return "当前时间范围内暂无可排入的弹性待办";
        }
        sb.append(String.join("，", parts));
        return sb.toString();
    }

    private static UUID parseUuid(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return UUID.fromString(String.valueOf(raw).trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static OffsetDateTime parseIso(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Times.of(OffsetDateTime.parse(String.valueOf(raw).trim()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String asString(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = String.valueOf(raw).trim();
        return s.isEmpty() || "null".equalsIgnoreCase(s) ? null : s;
    }

    private record HorizonWindow(
            OffsetDateTime now,
            OffsetDateTime displayFrom,
            OffsetDateTime effectiveStart,
            OffsetDateTime horizonEnd,
            boolean filterByHorizon
    ) {
    }

    private record CopilotContext(
            boolean refineMode,
            String userInstruction,
            List<String> activeTempConstraints,
            List<UUID> mentionedTaskIds,
            Map<UUID, AiSchedulePreviewStore.CachedItem> lockedPreviewByTaskId,
            List<SchedulePlanSkill.ChatTurnContext> recentDialogue,
            Map<UUID, AiSchedulePreviewStore.CachedItem> allPreviousItemsByTaskId
    ) {
        CopilotContext(boolean refineMode,
                       String userInstruction,
                       List<String> activeTempConstraints,
                       List<UUID> mentionedTaskIds,
                       Map<UUID, AiSchedulePreviewStore.CachedItem> lockedPreviewByTaskId,
                       List<SchedulePlanSkill.ChatTurnContext> recentDialogue) {
            this(refineMode, userInstruction, activeTempConstraints, mentionedTaskIds,
                    lockedPreviewByTaskId, recentDialogue, Map.of());
        }

        CopilotContext withAllPreviousItems(Map<UUID, AiSchedulePreviewStore.CachedItem> prev) {
            return new CopilotContext(refineMode, userInstruction, activeTempConstraints, mentionedTaskIds,
                    lockedPreviewByTaskId, recentDialogue, prev == null ? Map.of() : prev);
        }
    }

    private record MentionResolution(
            String annotatedInstruction,
            List<SchedulePlanSkill.MentionedTaskContext> mentionedContexts
    ) {
    }

    private record BuiltDiff(
            List<AiPlanDtos.PreviewItemView> itemViews,
            int movedCount,
            int addedCount,
            int unchangedCount
    ) {
    }

    private record PreviewSnapshot(
            OffsetDateTime now,
            OffsetDateTime effectiveStart,
            OffsetDateTime horizonEnd,
            SchedulePreference preference,
            SchedulePlanSkill.SchedulePlanInput skillInput,
            List<RuleSchedulePlanner.OccupiedBlock> lockedFixedBlocks,
            List<UUID> fixedPlanIds,
            List<AiPlanDtos.FixedEventSummaryView> fixedEvents,
            List<TaskView> flexibleTasks,
            Map<String, TaskView> flexibleByRef,
            Map<UUID, TaskView> taskById,
            Map<UUID, Plan> currentPlanByTaskId,
            Map<UUID, String> snippetByTaskId,
            int excludedCount,
            int outOfHorizonCount,
            Set<UUID> unlockedFixedTaskIds,
            Map<UUID, Duration> unlockedDurationByTaskId
    ) {
    }
}
