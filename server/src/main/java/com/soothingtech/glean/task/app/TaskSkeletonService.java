package com.soothingtech.glean.task.app;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.task.ai.AiPreviewStore;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskRevision;
import com.soothingtech.glean.task.domain.TaskRevisionRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.domain.TaskType;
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
import com.soothingtech.glean.task.triage.ConfidenceCalculator;
import com.soothingtech.glean.task.triage.TriagePolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
                               AiPreviewStore aiPreviewStore) 
{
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
        ExtractionRequest modelRequest = new ExtractionRequest(
                truncateForModel(originText, extractionProperties.getMaxInputChars()), basis, userId);
        Optional<AiPreviewStore.PreviewResult> previewDraft = previewDraft(userId, fragment.get(), originText);
        // 规则初筛未命中的消息：只有大模型启用或已有 AI 预览时才继续建任务
        if (!fragment.get().prefiltered() && previewDraft.isEmpty()
                && !extractionGateway.isEnabled(modelRequest)) {
            log.debug("规则未命中且大模型未启用，跳过建任务 messageId={}", messageId);
            return false;
        }
        ExtractionOutcome outcome = previewDraft
                .map(preview -> new ExtractionOutcome(preview.draft(), preview.modelUsed(), true))
                .orElseGet(() -> extractSafely(originText, basis, userId, messageId, fingerprintForLog));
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
        AutoScheduleMode mode = consentFacade.autoScheduleMode(userId);

        // P6：同一事件的新消息直接挂载到已有主任务下，补全缺失要素并刷新分流状态，不再新建重复任务
        if (taskMergeService.tryMerge(userId, messageId, type, title, draft, confidenceValue, mode).isPresent()) {
            return true;
        }

        java.util.Set<String> partsUsed = ConfidenceCalculator.presentParts(parts, weights);
        boolean hasTime = hasTime(draft);
        boolean preciseTime = hasTime && draft.timePrecision() != com.soothingtech.glean.task.extract.TimePrecision.RANGE;
        boolean timeDefaulted = hasTime
                && draft.timePrecision() == com.soothingtech.glean.task.extract.TimePrecision.DAY
                && draft.deadline() != null;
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
        Map<String, Object> before = initialStatus == TaskStatus.CONFIRMED
                ? Map.of("status", TaskStatus.CANDIDATE.code())
                : Map.of();
        revisionRepository.save(new TaskRevision(task.getId(), task.getVersion(), TaskRevision.ACTION_CREATED,
                before, Map.of("title", task.getTitle(), "status", task.getStatus().code()),
                "system:ingest"));
        return true;
    }

    /**
     * 抽取永不让任务丢失：识别不出、词典不可用、证据区间异常，一律降级。
     * 只有"代码自身算错"（证据越界）会被记录成 degradedReason，仍然落库。
     */
    private ExtractionOutcome extractSafely(String originText, java.time.OffsetDateTime capturedAt,
                               UUID userId, UUID messageId, String fingerprint) {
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