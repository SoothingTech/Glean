package com.soothingtech.glean.task.app;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.task.api.dto.BatchOptimizeResponse;
import com.soothingtech.glean.task.api.dto.TaskDetailView;
import com.soothingtech.glean.task.api.dto.TaskOptimizeActionView;
import com.soothingtech.glean.task.config.InboxOptimizeProperties;
import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.AiOptimizeStatus;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskMergedSource;
import com.soothingtech.glean.task.domain.TaskMergedSourceRepository;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskRevision;
import com.soothingtech.glean.task.domain.TaskRevisionRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.extract.TimePrecision;
import com.soothingtech.glean.task.facade.TaskConfirmedEvent;
import com.soothingtech.glean.task.optimize.InboxOptimizeGuardrail;
import com.soothingtech.glean.task.optimize.InboxOptimizeSkill;
import com.soothingtech.glean.task.optimize.OptimizeInput;
import com.soothingtech.glean.task.optimize.TaskRawSnapshot;
import com.soothingtech.glean.task.triage.ConfidenceCalculator;
import com.soothingtech.glean.task.triage.TriagePolicy;
import com.soothingtech.glean.task.triage.TriageReasons;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

/**
 * 待办信箱 AI 优化编排服务：异步派发、每用户并发限流、CAS 防重、硬校验写回与一键还原。
 *
 * <p>核心原则：
 * <ul>
 *   <li>绝不在 HTTP 请求或数据库事务内等待外部大模型调用（短读事务 → 无事务 HTTP → 短写事务）</li>
 *   <li>{@code DONE} 状态严禁自动或批量重复触发，必须先「还原原文」回到 {@code NONE}</li>
 *   <li>调用失败/超时只更新为 {@code FAILED} 并保留规则结果；B1 / 全自动降级继续按规则完成入程</li>
 * </ul>
 */
@Service
public class InboxOptimizeService {

    private static final Logger log = LoggerFactory.getLogger(InboxOptimizeService.class);
    public static final String ACTOR_SYSTEM_AI = "system:ai-optimize";
    private static final List<AiOptimizeStatus> CLAIMABLE_STATUSES = List.of(
            AiOptimizeStatus.NONE, AiOptimizeStatus.FAILED);

    /** 优化执行后的状态流转模式 */
    public enum OptimizeMode {
        /** 人工单条/批量触发：优化完成后保持在收件箱，不擅自入程 */
        MANUAL,
        /** 平衡模式 B2–B6 自动优化：优化完成后保持在收件箱待人工确认（选项 A） */
        AUTO_INBOX_ONLY,
        /** 平衡模式 B1 自动入程标题精修：精修完成后（或失败降级时）若无冲突则自动流转 CONFIRMED */
        AUTO_DEFER_CONFIRM,
        /** 全自动模式：优化完成后按 AGGRESSIVE 重算分流（中高置信有时间无冲突自动入程） */
        AUTO_AGGRESSIVE
    }

    private final TaskRepository taskRepository;
    private final TaskMergedSourceRepository mergedSourceRepository;
    private final TaskRevisionRepository revisionRepository;
    private final MessageQueryFacade messageQueryFacade;
    private final ConsentFacade consentFacade;
    private final InboxOptimizeSkill optimizeSkill;
    private final InboxOptimizeGuardrail guardrail;
    private final TriagePolicy triagePolicy;
    private final TriageProperties triageProperties;
    private final InboxOptimizeProperties optimizeProperties;
    private final TaskQueryService taskQueryService;
    private final Executor aiOptimizeExecutor;
    private final TransactionTemplate transactionTemplate;
    private final ApplicationEventPublisher eventPublisher;

    private final Map<UUID, Semaphore> userSemaphores = new ConcurrentHashMap<>();

    public InboxOptimizeService(TaskRepository taskRepository,
                                TaskMergedSourceRepository mergedSourceRepository,
                                TaskRevisionRepository revisionRepository,
                                MessageQueryFacade messageQueryFacade,
                                ConsentFacade consentFacade,
                                InboxOptimizeSkill optimizeSkill,
                                InboxOptimizeGuardrail guardrail,
                                TriagePolicy triagePolicy,
                                TriageProperties triageProperties,
                                InboxOptimizeProperties optimizeProperties,
                                TaskQueryService taskQueryService,
                                @Qualifier("aiOptimizeExecutor") Executor aiOptimizeExecutor,
                                TransactionTemplate transactionTemplate,
                                ApplicationEventPublisher eventPublisher) {
        this.taskRepository = taskRepository;
        this.mergedSourceRepository = mergedSourceRepository;
        this.revisionRepository = revisionRepository;
        this.messageQueryFacade = messageQueryFacade;
        this.consentFacade = consentFacade;
        this.optimizeSkill = optimizeSkill;
        this.guardrail = guardrail;
        this.triagePolicy = triagePolicy;
        this.triageProperties = triageProperties;
        this.optimizeProperties = optimizeProperties;
        this.taskQueryService = taskQueryService;
        this.aiOptimizeExecutor = aiOptimizeExecutor;
        this.transactionTemplate = transactionTemplate;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 供新建/合并事务在提交后派发异步优化（调用前任务已在当前事务置为 {@code PENDING}）。
     */
    public void scheduleAfterCommit(UUID userId, UUID taskId, OptimizeMode mode, String triggerReason) {
        Runnable submit = () -> submitAsync(userId, taskId, mode, triggerReason);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit.run();
                }
            });
        } else {
            submit.run();
        }
    }

    /** 单条手动触发 AI 优化（立即秒返 PENDING，后台异步执行，不阻塞其他卡片） */
    public TaskOptimizeActionView triggerManual(UUID userId, UUID taskId, Integer expectedVersion) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        requireLlmReady(userId);

        ClaimOutcome outcome = transactionTemplate.execute(status -> {
            Task task = taskRepository.findByIdAndUserId(taskId, userId)
                    .orElseThrow(() -> new BizException(ErrorCodes.TASK_NOT_FOUND, 404, "任务不存在或无权访问"));
            if (expectedVersion != null && expectedVersion != task.getVersion()) {
                throw new BizException(ErrorCodes.VERSION_CONFLICT, 409,
                        "版本冲突：期望 " + expectedVersion + "，实际 " + task.getVersion());
            }
            if (task.getStatus().isTerminal()) {
                throw new BizException(ErrorCodes.TASK_ILLEGAL_TRANSITION, 409,
                        "当前状态（" + task.getStatus().label() + "）不支持 AI 优化");
            }
            if (task.getAiOptimizeStatus() == AiOptimizeStatus.DONE) {
                return new ClaimOutcome(false, new TaskOptimizeActionView(
                        task.getId(), AiOptimizeStatus.DONE.code(), task.getAiOptimizeReason(),
                        true, task.getVersion()));
            }
            if (task.getAiOptimizeStatus() == AiOptimizeStatus.PENDING) {
                return new ClaimOutcome(false, new TaskOptimizeActionView(
                        task.getId(), AiOptimizeStatus.PENDING.code(), null,
                        false, task.getVersion()));
            }
            int updated = taskRepository.claimForOptimize(
                    taskId, userId, AiOptimizeStatus.PENDING, CLAIMABLE_STATUSES, OffsetDateTime.now());
            if (updated == 0) {
                Task latest = taskRepository.findByIdAndUserId(taskId, userId).orElse(task);
                return new ClaimOutcome(false, new TaskOptimizeActionView(
                        latest.getId(), latest.getAiOptimizeStatus().code(), latest.getAiOptimizeReason(),
                        latest.getAiOptimizeStatus() == AiOptimizeStatus.DONE, latest.getVersion()));
            }
            return new ClaimOutcome(true, new TaskOptimizeActionView(
                    taskId, AiOptimizeStatus.PENDING.code(), null, false, task.getVersion()));
        });

        if (outcome != null && outcome.claimed()) {
            submitAsync(userId, taskId, OptimizeMode.MANUAL, "MANUAL_SINGLE");
        }
        return outcome == null
                ? new TaskOptimizeActionView(taskId, AiOptimizeStatus.PENDING.code(), null, false, 0)
                : outcome.view();
    }

    /** 批量手动触发 AI 优化（部分成功 + DONE/PENDING 自动跳过 + 后台按用户并发限流） */
    public BatchOptimizeResponse triggerBatchManual(UUID userId, List<UUID> rawTaskIds) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        requireLlmReady(userId);

        List<UUID> taskIds = distinct(rawTaskIds);
        if (taskIds.isEmpty()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "请先勾选需要优化的待办");
        }
        int limit = Math.max(1, optimizeProperties.getBatchMaxItems());
        if (taskIds.size() > limit) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "单次批量优化最多 " + limit + " 条");
        }

        List<BatchOptimizeResponse.ItemResult> results = new ArrayList<>(taskIds.size());
        List<UUID> acceptedIds = new ArrayList<>();
        int skipped = 0;
        int failed = 0;

        for (UUID taskId : taskIds) {
            BatchClaimResult item = claimSingleForBatch(userId, taskId);
            results.add(item.result());
            if (item.claimed()) {
                acceptedIds.add(taskId);
            } else if (item.skipped()) {
                skipped++;
            } else {
                failed++;
            }
        }

        for (UUID acceptedId : acceptedIds) {
            submitAsync(userId, acceptedId, OptimizeMode.MANUAL, "MANUAL_BATCH");
        }

        return new BatchOptimizeResponse(acceptedIds.size(), skipped, failed, results);
    }

    /** 一键还原原文：从 {@code raw_snapshot} 恢复规则抽取字段并重置状态为 {@code NONE} */
    @Transactional
    public TaskDetailView restoreOriginal(UUID userId, UUID taskId, Integer expectedVersion) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        Task task = taskRepository.findByIdAndUserId(taskId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.TASK_NOT_FOUND, 404, "任务不存在或无权访问"));
        if (expectedVersion != null && expectedVersion != task.getVersion()) {
            throw new BizException(ErrorCodes.VERSION_CONFLICT, 409,
                    "版本冲突：期望 " + expectedVersion + "，实际 " + task.getVersion());
        }
        if (task.getAiOptimizeStatus() == AiOptimizeStatus.PENDING) {
            throw new BizException(ErrorCodes.TASK_OPTIMIZE_IN_PROGRESS, 409, "该待办正在 AI 优化中，请稍候");
        }
        if (!task.hasRawSnapshot()) {
            throw new BizException(ErrorCodes.TASK_NO_RAW_SNAPSHOT, 409, "该待办没有可还原的原始记录");
        }

        Map<String, Object> before = revisionSnapshot(task);
        TaskRawSnapshot.restore(task);
        Task saved = taskRepository.saveAndFlush(task);
        revisionRepository.save(new TaskRevision(
                saved.getId(), saved.getVersion(), TaskRevision.ACTION_AI_RESTORED,
                before, revisionSnapshot(saved), null));
        return taskQueryService.detail(userId, taskId);
    }

    /** 同步执行核心优化逻辑（在异步工作线程中调用，或供测试直接驱动） */
    public void executeOptimizationNow(UUID userId, UUID taskId, OptimizeMode mode, String triggerReason) {
        Semaphore sem = semaphoreFor(userId);
        boolean acquired = false;
        try {
            sem.acquire();
            acquired = true;

            LoadedContext ctx = transactionTemplate.execute(s -> loadOptimizationContext(userId, taskId));
            if (ctx == null) {
                return;
            }

            // HTTP 调用完全在事务之外执行，避免长时间占用数据库连接
            InboxOptimizeSkill.OptimizeOutcome outcome = optimizeSkill.execute(ctx.input());

            transactionTemplate.executeWithoutResult(s ->
                    applyOutcome(userId, taskId, ctx, outcome, mode, triggerReason));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            markFailedSafely(userId, taskId, "优化任务被中断，已保留规则结果", mode);
        } catch (RuntimeException e) {
            log.warn("异步 AI 优化执行异常 taskId={} error={}", taskId, e.getClass().getSimpleName());
            markFailedSafely(userId, taskId, "优化过程发生异常，已保留规则结果", mode);
        } finally {
            if (acquired) {
                sem.release();
            }
        }
    }

    /** 启动与定时扫描：恢复因进程异常重启或线程池满而滞留的僵死 PENDING 任务 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        if (!optimizeProperties.isRecoveryEnabled()) {
            return;
        }
        recoverStalePending(0);
    }

    @Scheduled(fixedDelay = 120_000)
    public void recoverStalePendingScheduled() {
        if (!optimizeProperties.isRecoveryEnabled()) {
            return;
        }
        recoverStalePending(Math.max(30L, optimizeProperties.getStalePendingSeconds()));
    }

    public int recoverStalePending(long olderThanSeconds) {
        OffsetDateTime cutoff = OffsetDateTime.now().minusSeconds(Math.max(0L, olderThanSeconds));
        Integer recovered = transactionTemplate.execute(status -> {
            List<Task> stale = taskRepository.findByAiOptimizeStatusAndUpdatedAtBefore(
                    AiOptimizeStatus.PENDING, cutoff, PageRequest.of(0, 100));
            if (stale.isEmpty()) {
                return 0;
            }
            for (Task task : stale) {
                task.setAiOptimizeStatus(AiOptimizeStatus.FAILED);
                task.setAiOptimizeReason("优化中断或超时，可点击重试");
                taskRepository.save(task);
            }
            log.info("自愈僵死 PENDING 优化任务 count={}", stale.size());
            return stale.size();
        });
        return recovered == null ? 0 : recovered;
    }

    private void submitAsync(UUID userId, UUID taskId, OptimizeMode mode, String triggerReason) {
        try {
            aiOptimizeExecutor.execute(() -> executeOptimizationNow(userId, taskId, mode, triggerReason));
        } catch (RejectedExecutionException e) {
            log.warn("AI 优化线程池队列已满，降级置为 FAILED taskId={}", taskId);
            markFailedSafely(userId, taskId, "当前优化任务繁忙，请稍后重试", mode);
        }
    }

    private BatchClaimResult claimSingleForBatch(UUID userId, UUID taskId) {
        try {
            BatchClaimResult res = transactionTemplate.execute(status -> {
                Task task = taskRepository.findByIdAndUserId(taskId, userId).orElse(null);
                if (task == null) {
                    return new BatchClaimResult(false, false,
                            new BatchOptimizeResponse.ItemResult(taskId, null, false,
                                    ErrorCodes.TASK_NOT_FOUND, "任务不存在或无权访问"));
                }
                if (task.getStatus().isTerminal()) {
                    return new BatchClaimResult(false, false,
                            new BatchOptimizeResponse.ItemResult(taskId, task.getAiOptimizeStatus().code(), false,
                                    ErrorCodes.TASK_ILLEGAL_TRANSITION, "当前状态不支持 AI 优化"));
                }
                if (task.getAiOptimizeStatus() == AiOptimizeStatus.DONE) {
                    return new BatchClaimResult(false, true,
                            new BatchOptimizeResponse.ItemResult(taskId, AiOptimizeStatus.DONE.code(), true,
                                    "SKIPPED_ALREADY_DONE", "已优化，自动跳过"));
                }
                if (task.getAiOptimizeStatus() == AiOptimizeStatus.PENDING) {
                    return new BatchClaimResult(false, true,
                            new BatchOptimizeResponse.ItemResult(taskId, AiOptimizeStatus.PENDING.code(), true,
                                    "SKIPPED_IN_PROGRESS", "优化进行中，自动跳过"));
                }
                int updated = taskRepository.claimForOptimize(
                        taskId, userId, AiOptimizeStatus.PENDING, CLAIMABLE_STATUSES, OffsetDateTime.now());
                if (updated == 0) {
                    return new BatchClaimResult(false, true,
                            new BatchOptimizeResponse.ItemResult(taskId, AiOptimizeStatus.PENDING.code(), true,
                                    "SKIPPED_IN_PROGRESS", "已在优化队列中"));
                }
                return new BatchClaimResult(true, false,
                        new BatchOptimizeResponse.ItemResult(taskId, AiOptimizeStatus.PENDING.code(), true,
                                null, null));
            });
            return res != null ? res : new BatchClaimResult(false, false,
                    new BatchOptimizeResponse.ItemResult(taskId, null, false,
                            ErrorCodes.INTERNAL_ERROR, "提交失败"));
        } catch (RuntimeException e) {
            log.warn("批量 AI 优化单条受理失败 taskId={} error={}", taskId, e.getClass().getSimpleName());
            return new BatchClaimResult(false, false,
                    new BatchOptimizeResponse.ItemResult(taskId, null, false,
                            ErrorCodes.INTERNAL_ERROR, "服务内部错误，请稍后重试"));
        }
    }

    private LoadedContext loadOptimizationContext(UUID userId, UUID taskId) {
        Task task = taskRepository.findByIdAndUserId(taskId, userId).orElse(null);
        if (task == null || task.getAiOptimizeStatus() != AiOptimizeStatus.PENDING || task.getStatus().isTerminal()) {
            return null;
        }

        List<UUID> mergedMsgIds = mergedSourceRepository.findByTaskIdInOrderByMergedAtAsc(List.of(taskId))
                .stream()
                .map(TaskMergedSource::getMessageId)
                .toList();

        Set<UUID> allIds = new LinkedHashSet<>();
        if (task.getSourceMessageId() != null) {
            allIds.add(task.getSourceMessageId());
        }
        allIds.addAll(mergedMsgIds);
        Map<UUID, MessageFragment> fragments = messageQueryFacade.byIds(userId, allIds);

        MessageFragment primary = task.getSourceMessageId() == null ? null : fragments.get(task.getSourceMessageId());
        String primaryText = primary == null ? null : primary.text();
        OffsetDateTime capturedAt = primary != null && primary.capturedAt() != null
                ? Times.of(primary.capturedAt())
                : (task.getCreatedAt() != null ? Times.of(task.getCreatedAt()) : OffsetDateTime.now(Times.ZONE));

        List<OptimizeInput.SourceSnippet> snippets = new ArrayList<>();
        List<String> allSourceTexts = new ArrayList<>();
        if (primary != null) {
            snippets.add(toSnippet(primary));
            if (primary.text() != null && !primary.text().isBlank()) {
                allSourceTexts.add(primary.text());
            }
        }
        for (UUID extraId : mergedMsgIds) {
            if (Objects.equals(extraId, task.getSourceMessageId())) {
                continue;
            }
            MessageFragment frag = fragments.get(extraId);
            if (frag != null) {
                snippets.add(toSnippet(frag));
                if (frag.text() != null && !frag.text().isBlank()) {
                    allSourceTexts.add(frag.text());
                }
            }
        }

        String channelLabel = primary != null && primary.sourceId() != null ? primary.sourceId().label() : null;
        String conversation = extractConversation(primary);
        String senderDisplay = firstNonBlank(task.getSenderLabel(), primary == null ? null : primary.senderId());
        String effectivePlace = firstNonBlank(task.getPlaceText(), extractEvidencePlaceText(task.getEvidence()));

        OptimizeInput.RuleBaseline baseline = new OptimizeInput.RuleBaseline(
                task.getTitle(),
                task.getType(),
                task.getWindowStart(),
                task.getWindowEnd(),
                task.getDeadline(),
                task.getTimePrecision(),
                effectivePlace,
                task.getNote(),
                task.getConfidence() == null ? 0.0 : task.getConfidence().doubleValue());

        OptimizeInput input = new OptimizeInput(
                userId,
                OffsetDateTime.now(Times.ZONE),
                capturedAt,
                primaryText,
                snippets,
                channelLabel,
                conversation,
                senderDisplay,
                baseline);

        return new LoadedContext(input, allSourceTexts, capturedAt, task.getVersion());
    }

    private void applyOutcome(UUID userId,
                              UUID taskId,
                              LoadedContext ctx,
                              InboxOptimizeSkill.OptimizeOutcome outcome,
                              OptimizeMode mode,
                              String triggerReason) {
        Task task = taskRepository.findByIdAndUserId(taskId, userId).orElse(null);
        if (task == null || task.getAiOptimizeStatus() != AiOptimizeStatus.PENDING) {
            return;
        }
        if (task.getStatus().isTerminal()) {
            task.setAiOptimizeStatus(AiOptimizeStatus.FAILED);
            task.setAiOptimizeReason("任务状态已变更，已放弃写入");
            taskRepository.saveAndFlush(task);
            return;
        }

        // 若优化耗时期间用户手动编辑过卡片，不覆盖用户修改
        if (hasConcurrentUserEdit(taskId, ctx.snapshotVersion())) {
            task.setAiOptimizeStatus(AiOptimizeStatus.FAILED);
            task.setAiOptimizeReason("优化期间检测到手动编辑，已保留你的修改");
            taskRepository.saveAndFlush(task);
            return;
        }

        if (!outcome.ok() || outcome.draft() == null) {
            Map<String, Object> before = revisionSnapshot(task);
            task.setAiOptimizeStatus(AiOptimizeStatus.FAILED);
            task.setAiOptimizeReason(truncateReason(outcome.failureMessage(), "模型调用失败，已保留规则结果"));
            boolean transitioned = applyFallbackStatusTransition(userId, task, mode);
            Task saved = taskRepository.saveAndFlush(task);
            if (transitioned) {
                revisionRepository.save(new TaskRevision(
                        saved.getId(), saved.getVersion(), TaskRevision.ACTION_AI_OPTIMIZED,
                        before, revisionSnapshot(saved), ACTOR_SYSTEM_AI));
                if (saved.getStatus() == TaskStatus.CONFIRMED) {
                    eventPublisher.publishEvent(new TaskConfirmedEvent(userId, saved.getId()));
                }
            }
            return;
        }

        InboxOptimizeGuardrail.GuardedResult guarded = guardrail.validate(
                task, outcome.draft(), ctx.allSourceTexts(), ctx.capturedAt());

        // 仅首次优化前捕获规则快照，避免后续重试覆盖最初基线
        if (!task.hasRawSnapshot()) {
            task.setRawSnapshot(TaskRawSnapshot.capture(task));
        }

        Map<String, Object> before = revisionSnapshot(task);

        // 严格只写允许字段（绝不触碰 sourceMessageId / senderLabel / 原始消息 / 来源渠道）
        task.setTitle(guarded.title());
        task.setType(guarded.type());
        task.setWindowStart(guarded.windowStart());
        task.setWindowEnd(guarded.windowEnd());
        task.setDeadline(guarded.deadline());
        task.setTimePrecision(guarded.hasTime() ? guarded.timePrecision().code() : null);
        task.setPlaceId(guarded.placeId());
        task.setPlaceText(guarded.placeText());
        task.setNote(guarded.note());
        task.setConfidence(BigDecimal.valueOf(guarded.confidenceTotal()).setScale(2, RoundingMode.HALF_UP));
        if (guarded.title() != null && !TaskSkeletonService.FALLBACK_TITLE.equals(guarded.title())) {
            task.setDegradedReason(null);
        }

        Map<String, Object> evidence = task.getEvidence() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(task.getEvidence());
        evidence.put("confidenceTotal", guarded.confidenceTotal());
        evidence.put("confidenceParts", guarded.confidenceParts());
        evidence.put("confidencePartsUsed",
                ConfidenceCalculator.presentParts(guarded.confidenceParts(), triageProperties.getWeights()));
        evidence.put("confidenceExplain",
                ConfidenceCalculator.explain(guarded.confidenceParts(), triageProperties.getWeights()));
        evidence.put("timePrecision", guarded.hasTime() ? guarded.timePrecision().code() : null);
        if (guarded.placeText() != null || guarded.placeName() != null) {
            Map<String, Object> placeNode = new LinkedHashMap<>();
            if (guarded.placeText() != null) {
                placeNode.put("text", guarded.placeText());
            }
            if (guarded.placeName() != null) {
                placeNode.put("alignedName", guarded.placeName());
            }
            placeNode.put("source", "ai_optimize");
            evidence.put("place", placeNode);
        }

        Map<String, Object> aiTrace = new LinkedHashMap<>();
        aiTrace.put("model", outcome.model());
        aiTrace.put("promptVersion", outcome.promptVersion());
        aiTrace.put("elapsedMs", outcome.elapsedMs());
        aiTrace.put("triggerReason", triggerReason);
        aiTrace.put("guardrails", guarded.guardrailFlags());
        if (!outcome.draft().inferredFromProfile().isEmpty()) {
            aiTrace.put("inferredFromProfile", new ArrayList<>(outcome.draft().inferredFromProfile()));
        }
        evidence.put("aiOptimizeTrace", aiTrace);

        // 根据模式决定状态流转与拦截原因刷新
        applySuccessStatusTransition(userId, task, guarded, evidence, mode);
        task.setEvidence(evidence);
        task.setAiOptimizeStatus(AiOptimizeStatus.DONE);
        task.setAiOptimizeReason(guarded.optimizeReason());

        Task saved = taskRepository.saveAndFlush(task);
        String actor = mode == OptimizeMode.MANUAL ? null : ACTOR_SYSTEM_AI;
        revisionRepository.save(new TaskRevision(
                saved.getId(), saved.getVersion(), TaskRevision.ACTION_AI_OPTIMIZED,
                before, revisionSnapshot(saved), actor));
        if (saved.getStatus() == TaskStatus.CONFIRMED) {
            eventPublisher.publishEvent(new TaskConfirmedEvent(userId, saved.getId()));
        }
    }

    private void applySuccessStatusTransition(UUID userId,
                                              Task task,
                                              InboxOptimizeGuardrail.GuardedResult guarded,
                                              Map<String, Object> evidence,
                                              OptimizeMode mode) {
        boolean hasTime = guarded.hasTime();
        boolean preciseTime = hasTime && guarded.timePrecision() != TimePrecision.RANGE;
        boolean timeDefaulted = hasTime && guarded.timePrecision() == TimePrecision.DAY;
        boolean titleRecognized = guarded.title() != null && !TaskSkeletonService.FALLBACK_TITLE.equals(guarded.title());
        boolean hasConflict = hasTime && hasApproximateConflict(userId, task.getId(),
                guarded.windowStart(), guarded.windowEnd(), guarded.deadline());

        if (mode == OptimizeMode.AUTO_DEFER_CONFIRM) {
            // 平衡模式 B1：精修完标题后若仍无冲突则自动写入日程 CONFIRMED
            boolean timeReady = !triageProperties.isRequireTimeForAutoConfirm() || hasTime;
            if (task.getStatus() == TaskStatus.PENDING_CONFIRM && timeReady && !hasConflict) {
                task.changeStatus(TaskStatus.CONFIRMED);
                evidence.remove("triageReasons");
            } else {
                List<String> reasons = new ArrayList<>();
                if (hasConflict) {
                    reasons.add(TriageReasons.CONFLICT);
                }
                if (!hasTime) {
                    reasons.add(TriageReasons.TIME_MISSING);
                }
                if (!reasons.isEmpty()) {
                    evidence.put("triageReasons", reasons);
                }
            }
            return;
        }

        if (mode == OptimizeMode.AUTO_AGGRESSIVE) {
            TriagePolicy.Decision decision = triagePolicy.decide(
                    guarded.confidenceTotal(),
                    hasTime,
                    preciseTime,
                    timeDefaulted,
                    titleRecognized,
                    false,
                    hasConflict,
                    AutoScheduleMode.AGGRESSIVE);
            if (decision.status() == TaskStatus.CONFIRMED
                    && (task.getStatus() == TaskStatus.PENDING_CONFIRM || task.getStatus() == TaskStatus.CANDIDATE)) {
                task.changeStatus(TaskStatus.CONFIRMED);
                evidence.remove("triageReasons");
            } else {
                if (decision.status() == TaskStatus.PENDING_CONFIRM && task.getStatus() == TaskStatus.CANDIDATE) {
                    task.changeStatus(TaskStatus.PENDING_CONFIRM);
                }
                if (!decision.reasons().isEmpty()) {
                    evidence.put("triageReasons", decision.reasons());
                }
            }
            return;
        }

        // MANUAL 或 AUTO_INBOX_ONLY（平衡模式 B2–B6，选项 A）：保留在收件箱待人工确认，仅刷新拦截原因
        AutoScheduleMode currentMode = consentFacade.autoScheduleMode(userId);
        TriagePolicy.Decision refreshed = triagePolicy.decide(
                guarded.confidenceTotal(),
                hasTime,
                preciseTime,
                timeDefaulted,
                titleRecognized,
                false,
                hasConflict,
                currentMode == AutoScheduleMode.AGGRESSIVE ? AutoScheduleMode.BALANCED : currentMode);
        if (!refreshed.reasons().isEmpty()) {
            evidence.put("triageReasons", refreshed.reasons());
        } else {
            evidence.remove("triageReasons");
        }
    }

    /** AI 失败/超时降级时，保留规则引擎结论（B1 / 全自动模式不丢自动入程能力）；返回是否发生了状态迁移 */
    private boolean applyFallbackStatusTransition(UUID userId, Task task, OptimizeMode mode) {
        if (task.getStatus() != TaskStatus.PENDING_CONFIRM && task.getStatus() != TaskStatus.CANDIDATE) {
            return false;
        }
        boolean hasTime = task.getWindowStart() != null || task.getWindowEnd() != null || task.getDeadline() != null;
        boolean hasConflict = hasTime && hasApproximateConflict(
                userId, task.getId(), task.getWindowStart(), task.getWindowEnd(), task.getDeadline());

        if (mode == OptimizeMode.AUTO_DEFER_CONFIRM && task.getStatus() == TaskStatus.PENDING_CONFIRM && !hasConflict) {
            task.changeStatus(TaskStatus.CONFIRMED);
            return true;
        }

        if (mode == OptimizeMode.AUTO_AGGRESSIVE) {
            double conf = task.getConfidence() == null ? 0.0 : task.getConfidence().doubleValue();
            TimePrecision prec = TimePrecision.fromCode(task.getTimePrecision());
            TriagePolicy.Decision fallback = triagePolicy.decide(
                    conf,
                    hasTime,
                    hasTime && prec != TimePrecision.RANGE,
                    hasTime && prec == TimePrecision.DAY,
                    !TaskSkeletonService.FALLBACK_TITLE.equals(task.getTitle()) && task.getDegradedReason() == null,
                    false,
                    hasConflict,
                    AutoScheduleMode.AGGRESSIVE);
            if (fallback.status() == TaskStatus.CONFIRMED) {
                task.changeStatus(TaskStatus.CONFIRMED);
                return true;
            }
        }
        return false;
    }

    private void markFailedSafely(UUID userId, UUID taskId, String reason, OptimizeMode mode) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                Task task = taskRepository.findByIdAndUserId(taskId, userId).orElse(null);
                if (task == null || task.getAiOptimizeStatus() != AiOptimizeStatus.PENDING) {
                    return;
                }
                Map<String, Object> before = revisionSnapshot(task);
                task.setAiOptimizeStatus(AiOptimizeStatus.FAILED);
                task.setAiOptimizeReason(truncateReason(reason, "模型调用失败，已保留规则结果"));
                boolean transitioned = applyFallbackStatusTransition(userId, task, mode);
                Task saved = taskRepository.saveAndFlush(task);
                if (transitioned) {
                    revisionRepository.save(new TaskRevision(
                            saved.getId(), saved.getVersion(), TaskRevision.ACTION_AI_OPTIMIZED,
                            before, revisionSnapshot(saved), ACTOR_SYSTEM_AI));
                    if (saved.getStatus() == TaskStatus.CONFIRMED) {
                        eventPublisher.publishEvent(new TaskConfirmedEvent(userId, saved.getId()));
                    }
                }
            });
        } catch (RuntimeException ex) {
            log.warn("回写 AI 优化失败状态异常 taskId={} error={}", taskId, ex.getClass().getSimpleName());
        }
    }

    private boolean hasConcurrentUserEdit(UUID taskId, int snapshotVersion) {
        List<TaskRevision> latest = revisionRepository.findByTaskIdOrderByVersionDesc(
                taskId, PageRequest.of(0, 5));
        for (TaskRevision rev : latest) {
            if (rev.getVersion() > snapshotVersion && TaskRevision.ACTION_UPDATED.equals(rev.getAction())) {
                return true;
            }
        }
        return false;
    }

    private boolean hasApproximateConflict(UUID userId,
                                           UUID selfTaskId,
                                           OffsetDateTime start,
                                           OffsetDateTime end,
                                           OffsetDateTime deadline) {
        // 仅日程形态（windowStart 非空）参与时间重叠冲突判定，与 InboxProjector P4 保持一致
        if (start == null) {
            return false;
        }
        OffsetDateTime effEnd = (end != null && end.isAfter(start)) ? end : start.plusMinutes(30);
        List<Task> active = taskRepository.findByUserIdAndStatusInOrderByCreatedAtDesc(
                userId, List.of(TaskStatus.CONFIRMED, TaskStatus.SCHEDULED), PageRequest.of(0, 100));
        for (Task existing : active) {
            if (existing.getId().equals(selfTaskId) || existing.getWindowStart() == null) {
                continue;
            }
            OffsetDateTime es = existing.getWindowStart();
            OffsetDateTime ee = (existing.getWindowEnd() != null && existing.getWindowEnd().isAfter(es))
                    ? existing.getWindowEnd() : es.plusMinutes(30);
            if (start.isBefore(ee) && es.isBefore(effEnd)) {
                return true;
            }
        }
        return false;
    }

    private void requireLlmReady(UUID userId) {
        if (!optimizeSkill.isReady(userId)) {
            throw new BizException(ErrorCodes.TASK_LLM_NOT_CONFIGURED, 400,
                    "尚未启用大模型或未配置 API Key，请前往「权限控制 → 大模型管理」配置");
        }
    }

    private Semaphore semaphoreFor(UUID userId) {
        int permits = Math.max(1, optimizeProperties.getPerUserMaxConcurrency());
        return userSemaphores.computeIfAbsent(userId, k -> new Semaphore(permits));
    }

    private static OptimizeInput.SourceSnippet toSnippet(MessageFragment frag) {
        return new OptimizeInput.SourceSnippet(
                frag.sourceId() == null ? null : frag.sourceId().label(),
                extractConversation(frag),
                frag.senderId(),
                frag.text(),
                frag.capturedAt());
    }

    private static String extractConversation(MessageFragment frag) {
        if (frag == null) {
            return null;
        }
        Map<String, Object> meta = frag.metadata() == null ? Map.of() : frag.metadata();
        return firstNonBlank(
                asString(meta.get("conversationName")),
                asString(meta.get("groupName")),
                frag.conversationId(),
                asString(meta.get("appName")));
    }

    private static String extractEvidencePlaceText(Map<String, Object> evidence) {
        if (evidence == null) {
            return null;
        }
        Object place = evidence.get("place");
        if (place instanceof Map<?, ?> map) {
            return asString(map.get("text"));
        }
        return null;
    }

    private static Map<String, Object> revisionSnapshot(Task task) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("status", task.getStatus().code());
        map.put("title", task.getTitle());
        map.put("type", task.getType() == null ? null : task.getType().code());
        map.put("version", task.getVersion());
        map.put("windowStart", task.getWindowStart() == null ? null : task.getWindowStart().toString());
        map.put("windowEnd", task.getWindowEnd() == null ? null : task.getWindowEnd().toString());
        map.put("deadline", task.getDeadline() == null ? null : task.getDeadline().toString());
        map.put("placeText", task.getPlaceText());
        map.put("note", task.getNote());
        map.put("aiOptimizeStatus", task.getAiOptimizeStatus().code());
        return map;
    }

    private static List<UUID> distinct(List<UUID> ids) {
        if (ids == null) {
            return List.of();
        }
        return new ArrayList<>(new LinkedHashSet<>(ids.stream().filter(Objects::nonNull).toList()));
    }

    private static String truncateReason(String raw, String fallback) {
        String text = raw == null || raw.isBlank() ? fallback : raw.trim();
        int cp = text.codePointCount(0, text.length());
        return cp <= 200 ? text : text.substring(0, text.offsetByCodePoints(0, 200));
    }

    private static String asString(Object val) {
        if (val == null) {
            return null;
        }
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? null : s;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private record ClaimOutcome(boolean claimed, TaskOptimizeActionView view) {
    }

    private record BatchClaimResult(boolean claimed, boolean skipped, BatchOptimizeResponse.ItemResult result) {
    }

    private record LoadedContext(
            OptimizeInput input,
            List<String> allSourceTexts,
            OffsetDateTime capturedAt,
            int snapshotVersion
    ) {
    }
}
