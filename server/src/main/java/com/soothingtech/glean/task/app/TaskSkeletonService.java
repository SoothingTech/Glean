package com.soothingtech.glean.task.app;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.task.ai.AiPreviewStore;
import com.soothingtech.glean.task.domain.AiOptimizeStatus;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskMergedSource;
import com.soothingtech.glean.task.domain.TaskMergedSourceRepository;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskRevision;
import com.soothingtech.glean.task.domain.TaskRevisionRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.facade.TaskConfirmedEvent;
import com.soothingtech.glean.task.config.ExtractionProperties;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.extract.ExtractionGateway;
import com.soothingtech.glean.task.extract.ExtractionRequest;
import com.soothingtech.glean.task.extract.ExtractionMerger;
import com.soothingtech.glean.task.extract.EvidenceOutOfRangeException;
import com.soothingtech.glean.task.extract.EvidenceSpan;
import com.soothingtech.glean.task.extract.PlaceMatch;
import com.soothingtech.glean.task.extract.RuleExtractor;
import com.soothingtech.glean.task.extract.TimePrecision;
import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.optimize.InboxOptimizePolicy;
import com.soothingtech.glean.task.optimize.InboxOptimizeSkill;
import com.soothingtech.glean.task.profile.UserProfileStore;
import com.soothingtech.glean.task.triage.ConfidenceCalculator;
import com.soothingtech.glean.task.triage.TriagePolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 把一条消息片段搬成一条任务，并在 #30 起接入 {@link RuleExtractor} 做规则抽取。
 *
 * <p>抽取拿得到什么就落什么：类型、标题、证据区间来自抽取结果；
 * 时间与地点仍为空（#31/#32 之前不解析）；置信度与初始状态由
 * {@code ConfidenceCalculator} + {@code TriagePolicy} 按字段级加权算出（#33）。
 *
 * <p>表结构层面 {@code task.type} 与 {@code task.title} 都是 NOT NULL（V5__task.sql），
 * 因此"抽取未命中"不能字面留空落库，而是落一个<b>显式标记</b>：
 * {@code type = 约定}、{@code title = 待识别任务}，同时在 {@code evidence} 里写
 * {@code degraded = true} 与 {@code degradedReason}，供 #33 分流与前端区分"猜的"和"没猜出来的"。
 *
 * <p>任何抽取异常都只降级、不抛出——任务绝不能因为识别失败而丢失。
 * 溯源只走 {@link MessageQueryFacade}，不直接查 message_fragment 表。
 */
@Service
public class TaskSkeletonService {


    /** 抽取未命中时的占位标题：title 列 NOT NULL，用固定文案 + evidence.degraded 区分"猜的"与"没猜出来的" */
    static final String FALLBACK_TITLE = "待识别任务";

    private static final Logger log = LoggerFactory.getLogger(TaskSkeletonService.class);

    private final TaskRepository taskRepository;
    private final TaskRevisionRepository revisionRepository;
    private final MessageQueryFacade messageQueryFacade;
    private final ConsentFacade consentFacade;
    private final RuleExtractor ruleExtractor;
  
 /** #35：模型抽取网关（未接入实际模型时是桩实现，永远返回 empty） */
    private final ExtractionGateway extractionGateway;
    private final ExtractionProperties extractionProperties;

    /** #33：字段级加权置信度与三档分流 */
    private final TriagePolicy triagePolicy;
    private final TriageProperties triageProperties;
    /** P6：多渠道重复消息合并挂载 */
    private final TaskMergeService taskMergeService;
    /** AI 处理预览缓存：提交时优先复用，避免二次调用模型 */
    private final AiPreviewStore aiPreviewStore;
    /** 三档模式联动与异步待办优化调度 */
    private final InboxOptimizePolicy optimizePolicy;
    private final InboxOptimizeSkill optimizeSkill;
    private final InboxOptimizeService optimizeService;
    private final TaskMergedSourceRepository mergedSourceRepository;
    private final UserProfileStore userProfileStore;
    private final ApplicationEventPublisher eventPublisher;

    public TaskSkeletonService(TaskRepository taskRepository,
                               TaskRevisionRepository revisionRepository,
                               MessageQueryFacade messageQueryFacade,
                               ConsentFacade consentFacade,
                               RuleExtractor ruleExtractor,
                               ExtractionGateway extractionGateway,
                               ExtractionProperties extractionProperties,
                               TriagePolicy triagePolicy,
                               TriageProperties triageProperties,
                               TaskMergeService taskMergeService,
                               AiPreviewStore aiPreviewStore,
                               InboxOptimizePolicy optimizePolicy,
                               InboxOptimizeSkill optimizeSkill,
                               InboxOptimizeService optimizeService,
                               TaskMergedSourceRepository mergedSourceRepository,
                               UserProfileStore userProfileStore,
                               ApplicationEventPublisher eventPublisher) {
        this.taskRepository = taskRepository;
        this.revisionRepository = revisionRepository;
        this.messageQueryFacade = messageQueryFacade;
        this.consentFacade = consentFacade;
        this.ruleExtractor = ruleExtractor;
        this.extractionGateway = extractionGateway;
        this.extractionProperties = extractionProperties;
        this.triagePolicy = triagePolicy;
        this.triageProperties = triageProperties;
        this.taskMergeService = taskMergeService;
        this.aiPreviewStore = aiPreviewStore;
        this.optimizePolicy = optimizePolicy;
        this.optimizeSkill = optimizeSkill;
        this.optimizeService = optimizeService;
        this.mergedSourceRepository = mergedSourceRepository;
        this.userProfileStore = userProfileStore;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 由事件载荷建任务骨架。
     *
     * @return true 表示本次新建了任务；重复片段或片段已不可见返回 false（幂等，不报错）
     */
    @Transactional
    public boolean createSkeleton(UUID userId,
                                  UUID messageId,
                                  String sourceType,
                                  String text,
                                  String fingerprint,
                                  java.time.OffsetDateTime capturedAt) {
        if (!consentFacade.atLeast(userId, ConsentLevel.L1)) {
            // 授权已撤回：不建任务，也不让事件无限重试
            log.info("授权不足，跳过建任务 userId={} messageId={}", userId, messageId);
            return false;
        }
        if (taskRepository.findBySourceMessageId(messageId).isPresent()
                || taskMergeService.alreadyMerged(messageId)) {
            return false;
        }
        Optional<MessageFragment> fragment = messageQueryFacade.byId(messageId);
        if (fragment.isEmpty() || !userId.equals(fragment.get().userId())) {
            log.warn("消息片段不存在或不属于该用户，跳过 messageId={}", messageId);
            return false;
        }

        String originText = fragment.get().text() == null ? text : fragment.get().text();
        // B4：日志禁止出现原文；排障只靠 messageId + fingerprint
        String fingerprintForLog = fingerprint != null ? fingerprint : fragment.get().fingerprint();
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("sourceType", sourceType != null ? sourceType : sourceOf(fragment.get()));
        evidence.put("fingerprint", fingerprint != null ? fingerprint : fragment.get().fingerprint());

        // 时间以消息捕获时间为基准，而不是 now()：补投的旧消息也要算对（#31）
        java.time.OffsetDateTime basis = fragment.get().capturedAt() != null
                ? fragment.get().capturedAt() : capturedAt;
        AutoScheduleMode mode = consentFacade.autoScheduleMode(userId);
        boolean llmReady = optimizeSkill.isReady(userId);
        ExtractionRequest modelRequest = new ExtractionRequest(
                truncateForModel(originText, extractionProperties.getMaxInputChars()), basis, userId);
        Optional<AiPreviewStore.PreviewResult> previewDraft = previewDraft(userId, fragment.get(), originText);
        // 规则初筛未命中的消息：
        // - 有人工「AI处理」预览时直接放行复用；
        // - 仅全自动模式（AGGRESSIVE）且模型启用时由模型兜底判断是否为有效待办；
        // - 保守模式（0自动消耗）与平衡模式（跳过低置信/闲聊）直接跳过，避免浪费 Token。
        if (!fragment.get().prefiltered() && previewDraft.isEmpty()
                && (mode != AutoScheduleMode.AGGRESSIVE || !extractionGateway.isEnabled(modelRequest))) {
            log.debug("规则未命中且当前模式不自动调模型，跳过建任务 messageId={} mode={}", messageId, mode);
            return false;
        }
        boolean allowSyncModelForNonHit = !fragment.get().prefiltered() && mode == AutoScheduleMode.AGGRESSIVE;
        ExtractionOutcome outcome = previewDraft
                .map(preview -> new ExtractionOutcome(preview.draft(), preview.modelUsed(), true))
                .orElseGet(() -> extractSafely(originText, basis, userId, messageId, fingerprintForLog,
                        allowSyncModelForNonHit));
        Map<String, Object> override = previewOverride(fragment.get());
        Draft draft = applyOverride(outcome.draft(), override);
        // 规则未命中时，只有模型/预览/人工修改真的产出了可用任务字段才落库
        if (!fragment.get().prefiltered() && !hasUsefulDraft(draft)) {
            log.debug("规则未命中且没有可用抽取结果，跳过建任务 messageId={}", messageId);
            return false;
        }
        mergeEvidence(evidence, draft);
        // #35：提示词版本与是否用到模型随证据落库，便于换词后回归对比
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("rule", "rule/v1");
        trace.put("prompt", extractionGateway.promptVersion(
                new ExtractionRequest(truncateForModel(originText, extractionProperties.getMaxInputChars()),
                        basis, userId)));
        trace.put("modelUsed", outcome.modelUsed());
        trace.put("previewUsed", outcome.previewUsed());
        trace.put("overrideUsed", !override.isEmpty());
        evidence.put("extractTrace", trace);
        TaskType type = draft.hasType() ? draft.type() : TaskType.APPOINTMENT;
        String title = draft.hasTitle() ? draft.title() : FALLBACK_TITLE;

        // #33：把 #31 的时间解析精度也计入 c_time，再按权重表归一化。
        // MINUTE/HOUR/DAY 是「说得清」的确定值，RANGE 只能框范围，UNKNOWN 视为没有时间分项
        java.util.Map<String, Double> weights = triageProperties.getWeights();
        java.util.Map<String, Double> parts = new java.util.LinkedHashMap<>(draft.confidenceParts());
        // #32 起 extractor 总会写 c_place（未命中写 0）。「没提到地点」不等于「地点判不准」：
        // 前者不应拉低总分，否则每条没提地点的任务都会被稀释（0.96 → 0.72）。
        // 判据：值为 0 且没有对齐出 placeId → 视为缺失分项，交给归一化跳过。
        Double placePart = parts.get("c_place");
        if (placePart != null && placePart == 0.0 && draft.placeId() == null) {
            parts.remove("c_place");
        }
        Double timeConfidence = confidenceForPrecision(draft.timePrecision());
        if (timeConfidence != null) {
            parts.put("c_time", timeConfidence);
        }
        double confidenceValue = ConfidenceCalculator.calculate(parts, weights);

        // P6：同一事件的新消息直接挂载到已有主任务下，补全缺失要素并刷新分流状态，不再新建重复任务
        Optional<Task> mergedTask = taskMergeService.tryMerge(
                userId, messageId, type, title, draft, confidenceValue, mode);
        if (mergedTask.isPresent()) {
            Task merged = mergedTask.get();
            maybeScheduleMergeOptimize(userId, merged, mode, llmReady);
            if (merged.getStatus() == TaskStatus.CONFIRMED && merged.getAiOptimizeStatus() != AiOptimizeStatus.PENDING) {
                eventPublisher.publishEvent(new TaskConfirmedEvent(userId, merged.getId()));
            }
            return true;
        }

        java.util.Set<String> partsUsed = ConfidenceCalculator.presentParts(parts, weights);
        boolean hasTime = hasTime(draft);
        boolean preciseTime = hasTime && draft.timePrecision() != com.soothingtech.glean.task.extract.TimePrecision.RANGE;
        // 仅识别到日期（DAY，无论是默认补成全天窗 00:00–23:59 还是默认截止 23:59）都缺少具体时刻，平衡模式下进收件箱核对
        boolean timeDefaulted = hasTime
                && draft.timePrecision() == com.soothingtech.glean.task.extract.TimePrecision.DAY;
        boolean titleRecognized = draft.hasTitle() && !draft.degraded();
        boolean placeAmbiguous = draft.placeId() == null
                && draft.placeMatch() != null
                && draft.placeMatch().candidates().size() > 1;
        boolean hasConflict = hasTime
                && mode != AutoScheduleMode.CONSERVATIVE
                && hasApproximateTimeConflict(userId, draft);

        TriagePolicy.Decision decision = triagePolicy.decide(
                confidenceValue,
                hasTime,
                preciseTime,
                timeDefaulted,
                titleRecognized,
                placeAmbiguous,
                hasConflict,
                mode);
        TaskStatus initialStatus = decision.status();
        BigDecimal confidence = BigDecimal.valueOf(confidenceValue).setScale(2, java.math.RoundingMode.HALF_UP);
        evidence.put("confidenceTotal", confidenceValue);
        evidence.put("confidencePartsUsed", partsUsed);
        evidence.put("confidenceExplain", ConfidenceCalculator.explain(parts, weights));
        evidence.put("autoScheduleMode", mode.name());
        if (!decision.reasons().isEmpty()) {
            evidence.put("triageReasons", decision.reasons());
        }

        Task task = new Task(UUID.randomUUID(), userId, messageId,
                title, type, confidence, initialStatus, evidence);
        // B3：降级原因必须落到 task.degraded_reason 列，列表/详情才看得到
        task.setDegradedReason(draft.degradedReason());
        task.setWindowStart(draft.windowStart());
        task.setWindowEnd(draft.windowEnd());
        task.setDeadline(draft.deadline());
        // 没有时间 → 列写 null（表示"没有时间"），而不是 UNKNOWN 这种伪值（评审非阻塞 8）
        task.setTimePrecision(hasTime(draft) ? draft.timePrecision().code() : null);
        // 地点：唯一命中 POI 写 place_id；未命中词典但规则抽取到校园实体地点/线上平台时写入 place_text
        task.setPlaceId(draft.placeId());
        if (draft.placeId() == null && draft.placeMatch() != null && draft.placeMatch().rawText() != null) {
            String rawPlace = draft.placeMatch().rawText();
            task.setPlaceText(rawPlace.length() <= 120 ? rawPlace : rawPlace.substring(0, 120));
        }

        // 三档模式联动：判定是否异步触发 InboxOptimizeSkill
        // 仅当用户在采集页 AI 预览框里显式手动改写过标题时跳过自动覆盖；
        // 若只是经「AI处理 → 提交采集」提交未手改的规则长标题，仍须触发精修 Skill（修复 B1 被 PREVIEW_REUSED 旁路）
        boolean userEditedPreviewTitle = outcome.previewUsed()
                && override.containsKey("title")
                && !java.util.Objects.equals(textValue(override.get("title")), outcome.draft().title());
        boolean profileEnabled = userProfileStore.read(userId).enabled();
        InboxOptimizePolicy.AutoTriggerPlan optimizePlan = optimizePolicy.decideOnCreate(
                mode, llmReady, userEditedPreviewTitle, task, draft, confidenceValue, decision,
                originText, profileEnabled);
        trace.put("autoOptimizePlan", optimizePlan.reason());
        if (optimizePlan.shouldOptimize()) {
            task.setAiOptimizeStatus(AiOptimizeStatus.PENDING);
            // B1（平衡模式待入程标题精修）或全自动模式：先暂存 PENDING_CONFIRM，精修完成后再自动入程，
            // 保证日程表写入的一定是精炼标题且不阻塞消费主流程
            if ((optimizePlan.deferAutoConfirm() || optimizePlan.aggressiveReTriage())
                    && task.getStatus() == TaskStatus.CONFIRMED) {
                task.restoreStatus(TaskStatus.PENDING_CONFIRM);
            }
        }

        try {
            taskRepository.saveAndFlush(task);
        } catch (DataIntegrityViolationException e) {
            // 并发重复投递：唯一索引 uq_task_fragment 已拦下。
            // 绝不能在当前事务里 return false —— 事务已被标记 rollback-only。
            // 抛出让事务回滚，由上层 MessageIngestedConsumer 当作"重复，忽略"。
            log.debug("唯一索引拦下重复任务 messageId={}，回滚交上层忽略", messageId);
            throw new DuplicateTaskException(String.valueOf(messageId), e);
        }
        // 自动入库（CONFIRMED）的任务必须能一键撤销：把 before 写成 CANDIDATE，
        // /tasks/{id}/undo 才能据此回滚（否则 CREATED 的 before 是空 Map，撤销会 409）
        Map<String, Object> before = task.getStatus() == TaskStatus.CONFIRMED
                ? Map.of("status", TaskStatus.CANDIDATE.code())
                : Map.of();
        revisionRepository.save(new TaskRevision(task.getId(), task.getVersion(), TaskRevision.ACTION_CREATED,
                before, Map.of("title", task.getTitle(), "status", task.getStatus().code()),
                "system:ingest"));

        if (optimizePlan.shouldOptimize()) {
            InboxOptimizeService.OptimizeMode optMode = optimizePlan.deferAutoConfirm()
                    ? InboxOptimizeService.OptimizeMode.AUTO_DEFER_CONFIRM
                    : (optimizePlan.aggressiveReTriage()
                            ? InboxOptimizeService.OptimizeMode.AUTO_AGGRESSIVE
                            : InboxOptimizeService.OptimizeMode.AUTO_INBOX_ONLY);
            optimizeService.scheduleAfterCommit(userId, task.getId(), optMode, optimizePlan.reason());
        } else if (task.getStatus() == TaskStatus.CONFIRMED) {
            eventPublisher.publishEvent(new TaskConfirmedEvent(userId, task.getId()));
        }
        return true;
    }

    /**
     * 抽取永不让任务丢失：识别不出、词典不可用、证据区间异常，一律降级。
     * 正常规则命中路径只跑本地规则引擎（不阻塞主消费线程），AI 精修交由三档策略异步调度；
     * 仅在全自动模式处理规则初筛未命中消息时，同步调用一次模型判别是否为有效待办。
     */
    private ExtractionOutcome extractSafely(String originText, java.time.OffsetDateTime capturedAt,
                               UUID userId, UUID messageId, String fingerprint,
                               boolean allowSyncModel) {
        Draft rule;
        try {
            rule = ruleExtractor.extract(originText, capturedAt, userId);
        } catch (EvidenceOutOfRangeException e) {
            // B4：只记 messageId + fingerprint，绝不出现原文或原文片段
            log.warn("抽取证据区间越界，降级落库 messageId={} fingerprint={}", messageId, fingerprint, e);
            return new ExtractionOutcome(Draft.degraded("EVIDENCE_OUT_OF_RANGE", Map.of()), false, false);
        } catch (RuntimeException e) {
            log.warn("抽取失败，降级落库 messageId={} fingerprint={}", messageId, fingerprint, e);
            return new ExtractionOutcome(Draft.degraded("EXTRACT_FAILED", Map.of()), false, false);
        }

        if (!allowSyncModel) {
            return new ExtractionOutcome(rule, false, false);
        }

        ExtractionRequest modelRequest = new ExtractionRequest(
                truncateForModel(originText, extractionProperties.getMaxInputChars()),
                capturedAt, userId);
        if (!extractionGateway.isEnabled(modelRequest)) {
            return new ExtractionOutcome(rule, false, false);
        }
        try {
            java.util.Optional<Draft> model = extractionGateway.extract(modelRequest);
            if (model.isEmpty()) {
                return new ExtractionOutcome(rule, false, false);
            }
            return new ExtractionOutcome(ExtractionMerger.merge(rule, model.get()), true, false);
        } catch (RuntimeException e) {
            // 模型不可用不能让任务丢失：退回规则结果
            log.warn("模型抽取失败，退回规则结果 messageId={} fingerprint={}", messageId, fingerprint, e);
            return new ExtractionOutcome(rule, false, false);
        }
    }

    /** 多渠道合并挂载新消息后，若满足 B6（合并长文本）或全自动模式且尚未优化，异步触发融合精修 */
    private void maybeScheduleMergeOptimize(UUID userId, Task target, AutoScheduleMode mode, boolean llmReady) {
        if (!llmReady || mode == AutoScheduleMode.CONSERVATIVE
                || target.getAiOptimizeStatus() != AiOptimizeStatus.NONE) {
            return;
        }
        List<UUID> extraIds = mergedSourceRepository.findByTaskIdInOrderByMergedAtAsc(List.of(target.getId()))
                .stream()
                .map(TaskMergedSource::getMessageId)
                .toList();
        java.util.Set<UUID> allIds = new java.util.LinkedHashSet<>();
        if (target.getSourceMessageId() != null) {
            allIds.add(target.getSourceMessageId());
        }
        allIds.addAll(extraIds);
        Map<UUID, MessageFragment> frags = messageQueryFacade.byIds(userId, allIds);
        int totalChars = 0;
        for (MessageFragment frag : frags.values()) {
            if (frag != null && frag.text() != null) {
                totalChars += frag.text().codePointCount(0, frag.text().length());
            }
        }
        int mergedCount = Math.max(1, allIds.size());
        if (optimizePolicy.shouldTriggerOnMerge(mode, llmReady, target, mergedCount, totalChars)) {
            target.setAiOptimizeStatus(AiOptimizeStatus.PENDING);
            taskRepository.saveAndFlush(target);
            InboxOptimizeService.OptimizeMode optMode = mode == AutoScheduleMode.AGGRESSIVE
                    ? InboxOptimizeService.OptimizeMode.AUTO_AGGRESSIVE
                    : InboxOptimizeService.OptimizeMode.AUTO_INBOX_ONLY;
            optimizeService.scheduleAfterCommit(userId, target.getId(), optMode, "B6_MERGED_LONG_TEXT");
        }
    }

    /** 规则未命中的消息是否已经产出足以建任务的内容 */
    private static boolean hasUsefulDraft(Draft draft) {
        return draft != null && (draft.hasType() || draft.hasTitle() || draft.hasTime()
                || draft.placeId() != null
                || (draft.placeMatch() != null && draft.placeMatch().rawText() != null));
    }

    /** 用户在「AI处理结果」里手工修改的字段；存在时覆盖预览/模型/规则结果 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> previewOverride(MessageFragment fragment) {
        if (fragment.metadata() == null) {
            return Map.of();
        }
        Object raw = fragment.metadata().get("aiPreviewOverride");
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> override = new LinkedHashMap<>();
        ((Map<Object, Object>) map).forEach((key, value) -> {
            if (key != null) {
                override.put(String.valueOf(key), value);
            }
        });
        return override;
    }

    private static Draft applyOverride(Draft draft, Map<String, Object> override) {
        if (override == null || override.isEmpty()) {
            return draft;
        }
        String title = override.containsKey("title") ? textValue(override.get("title")) : draft.title();
        TaskType type = draft.type();
        if (override.containsKey("type")) {
            String raw = textValue(override.get("type"));
            TaskType parsed = TaskType.fromCode(raw);
            if (parsed == null) {
                parsed = TaskType.fromDbValue(raw);
            }
            type = parsed;
        }
        OffsetDateTime windowStart = override.containsKey("windowStart")
                ? parseTime(override.get("windowStart")) : draft.windowStart();
        OffsetDateTime windowEnd = override.containsKey("windowEnd")
                ? parseTime(override.get("windowEnd")) : draft.windowEnd();
        OffsetDateTime deadline = override.containsKey("deadline")
                ? parseTime(override.get("deadline")) : draft.deadline();
        TimePrecision precision = override.containsKey("timePrecision")
                ? TimePrecision.fromCode(textValue(override.get("timePrecision")))
                : draft.timePrecision();

        UUID placeId = draft.placeId();
        String placeName = draft.placeName();
        PlaceMatch placeMatch = draft.placeMatch();
        if (override.containsKey("place")) {
            String placeText = textValue(override.get("place"));
            placeId = null;
            placeName = null;
            if (placeText == null) {
                placeMatch = PlaceMatch.none();
            } else {
                double confidence = draft.confidenceParts().getOrDefault("c_place", 0.0);
                placeMatch = new PlaceMatch(null, null, List.of(), confidence,
                        Map.<String, Object>of("text", placeText), PlaceMatch.MatchKind.MISS);
            }
        }

        String degradedReason = type != null && title != null && !title.isBlank()
                ? null : draft.degradedReason();
        return new Draft(type, title, draft.evidence(), draft.confidenceParts(), degradedReason,
                draft.typeEvidenceMissing(), windowStart, windowEnd, deadline, precision,
                placeId, placeName, placeMatch);
    }

    private static String textValue(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static OffsetDateTime parseTime(Object value) {
        String raw = textValue(value);
        if (raw == null) {
            return null;
        }
        try {
            return com.soothingtech.glean.common.Times.of(OffsetDateTime.parse(raw));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 提交时取回「AI处理」缓存；文本不一致或过期时返回 empty，走原来的抽取逻辑 */
    private Optional<AiPreviewStore.PreviewResult> previewDraft(UUID userId, MessageFragment fragment, String text) {
        if (fragment.metadata() == null) {
            return Optional.empty();
        }
        Object raw = fragment.metadata().get("aiPreviewId");
        if (raw == null || String.valueOf(raw).isBlank()) {
            return Optional.empty();
        }
        return aiPreviewStore.get(userId, String.valueOf(raw).trim(), text);
    }

    private static String truncateForModel(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        int codePoints = text.codePointCount(0, text.length());
        if (codePoints <= maxChars) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, Math.max(1, maxChars)));
    }

    /** 抽取结果 + 是否用到模型 + 是否复用了 AI 处理预览 */
    private record ExtractionOutcome(Draft draft, boolean modelUsed, boolean previewUsed) {
    }

    /** 把抽取结果写进 task.evidence（jsonb）：字段级区间 + 降级标记 + 分项置信度 */
    private static void mergeEvidence(Map<String, Object> evidence, Draft draft) {
        Map<String, Object> spans = new LinkedHashMap<>();
        draft.evidence().forEach((field, span) -> spans.put(field, toJson(span)));
        evidence.put("evidence", spans);
        evidence.put("confidenceParts", draft.confidenceParts());
        evidence.put("degraded", draft.degraded());
        evidence.put("timePrecision", hasTime(draft) ? draft.timePrecision().code() : null);
        if (draft.placeMatch() != null && !draft.placeMatch().evidence().isEmpty()) {
            evidence.put("place", draft.placeMatch().evidence());
        }
        if (draft.degraded()) {
            evidence.put("degradedReason", draft.degradedReason());
        }
    }

    /** 是否真的解析出了时间：三列任一非空且精度不是 UNKNOWN */
    /**
     * 时间精度 → 分项置信度（#33 与 #31 的接缝）。
     * RANGE 只能框出范围，给 0.6；UNKNOWN 不参与（返回 null，走缺失分项归一化）。
     */
    private static Double confidenceForPrecision(com.soothingtech.glean.task.extract.TimePrecision precision) {
        if (precision == null) {
            return null;
        }
        return switch (precision) {
            case MINUTE -> 1.0;
            case HOUR -> 0.9;
            case DAY -> 0.8;
            case RANGE -> 0.6;
            case UNKNOWN -> null;
        };
    }

    private static boolean hasTime(Draft draft) {
        if (draft == null || draft.timePrecision() == null || draft.timePrecision().isUnknown()) {
            return false;
        }
        return draft.windowStart() != null || draft.windowEnd() != null || draft.deadline() != null;
    }

    private static Map<String, Object> toJson(EvidenceSpan span) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("span", java.util.List.of(span.start(), span.end()));
        node.put("text", span.text());
        return node;
    }


    private static String sourceOf(MessageFragment fragment) {
        return fragment.sourceId() == null ? null : fragment.sourceId().code();
    }

    /**
     * 近似冲突判断（仅在 task 模块内比对同用户已确认/已排程任务的时间窗，不依赖 plan 模块）。
     */
    private boolean hasApproximateTimeConflict(UUID userId, Draft draft) {
        java.time.OffsetDateTime[] target = effectiveInterval(
                draft.windowStart(), draft.windowEnd(), draft.deadline());
        if (target == null) {
            return false;
        }
        java.util.List<Task> active = taskRepository.findByUserIdAndStatusInOrderByCreatedAtDesc(
                userId,
                java.util.List.of(TaskStatus.CONFIRMED, TaskStatus.SCHEDULED),
                org.springframework.data.domain.PageRequest.of(0, 100));
        for (Task existing : active) {
            java.time.OffsetDateTime[] span = effectiveInterval(
                    existing.getWindowStart(), existing.getWindowEnd(), existing.getDeadline());
            if (span != null && target[0].isBefore(span[1]) && span[0].isBefore(target[1])) {
                return true;
            }
        }
        return false;
    }

    private static java.time.OffsetDateTime[] effectiveInterval(java.time.OffsetDateTime start,
                                                                 java.time.OffsetDateTime end,
                                                                 java.time.OffsetDateTime deadline) {
        if (start != null && end != null && end.isAfter(start)) {
            return new java.time.OffsetDateTime[]{start, end};
        }
        if (start != null) {
            return new java.time.OffsetDateTime[]{start, start.plusMinutes(30)};
        }
        if (deadline != null) {
            return new java.time.OffsetDateTime[]{deadline.minusMinutes(30), deadline};
        }
        return null;
    }

}