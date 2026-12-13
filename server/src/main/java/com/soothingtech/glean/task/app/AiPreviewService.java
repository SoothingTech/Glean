package com.soothingtech.glean.task.app;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.task.api.dto.AiPreviewRequest;
import com.soothingtech.glean.task.api.dto.AiPreviewView;
import com.soothingtech.glean.task.ai.AiPreviewStore;
import com.soothingtech.glean.task.config.ExtractionProperties;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.extract.EvidenceSpan;
import com.soothingtech.glean.task.extract.ExtractionGateway;
import com.soothingtech.glean.task.extract.ExtractionMerger;
import com.soothingtech.glean.task.extract.ExtractionRequest;
import com.soothingtech.glean.task.extract.RuleExtractor;
import com.soothingtech.glean.task.triage.ConfidenceCalculator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 「AI 处理」：同步跑一次规则 + 大模型抽取，只返回预览，不落库。
 *
 * <p>确认后用户再点「提交采集」，由正常采集链路异步建任务。
 * 预览与正式抽取共用同一提示词、用户信息库和合并规则。
 */
@Service
public class AiPreviewService {

    private static final Logger log = LoggerFactory.getLogger(AiPreviewService.class);
    /** 与 ingest 的 TextNormalizer.MAX_TEXT_CODE_POINTS 保持一致，确保预览与提交的文本哈希一致 */
    private static final int MAX_TEXT_CODE_POINTS = 500;

    private final RuleExtractor ruleExtractor;
    private final ExtractionGateway extractionGateway;
    private final ExtractionProperties extractionProperties;
    private final AiPreviewStore previewStore;

    public AiPreviewService(RuleExtractor ruleExtractor,
                            ExtractionGateway extractionGateway,
                            ExtractionProperties extractionProperties,
                            AiPreviewStore previewStore) {
        this.ruleExtractor = ruleExtractor;
        this.extractionGateway = extractionGateway;
        this.extractionProperties = extractionProperties;
        this.previewStore = previewStore;
    }

    public AiPreviewView preview(UUID userId, AiPreviewRequest request) {
        if (request == null || request.text() == null || request.text().isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "待处理文本不能为空");
        }
        OffsetDateTime basis = request.capturedAt() == null
                ? OffsetDateTime.now(Times.ZONE)
                : Times.of(request.capturedAt());
        String text = truncateForModel(request.text().replace("\u0000", "").trim(), MAX_TEXT_CODE_POINTS);
        if (text.isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "待处理文本不能为空");
        }

        Draft rule;
        try {
            rule = ruleExtractor.extract(text, basis, userId);
        } catch (RuntimeException e) {
            log.warn("AI 预览规则抽取失败 userId={} error={}", userId, e.getClass().getSimpleName());
            rule = Draft.degraded("PREVIEW_RULE_FAILED", Map.of());
        }

        ExtractionRequest modelRequest = new ExtractionRequest(
                truncateForModel(text, extractionProperties.getMaxInputChars()), basis, userId);
        Draft merged = rule;
        boolean modelUsed = false;
        String modelError = null;
        if (extractionGateway.isEnabled(modelRequest)) {
            try {
                Optional<Draft> model = extractionGateway.extract(modelRequest);
                if (model.isPresent()) {
                    merged = ExtractionMerger.merge(rule, model.get());
                    modelUsed = true;
                } else {
                    modelError = extractionGateway.lastFailure() == null
                            ? "EMPTY_RESULT" : extractionGateway.lastFailure();
                }
            } catch (RuntimeException e) {
                // 与正式链路一致：模型失败不打断预览，退回规则结果
                modelError = "REQUEST_FAILED:" + e.getClass().getSimpleName();
                log.warn("AI 预览模型抽取失败，退回规则结果 userId={} error={}",
                        userId, e.getClass().getSimpleName());
            }
        } else {
            modelError = "NOT_CONFIGURED";
        }

        String promptVersion = extractionGateway.promptVersion(modelRequest);
        String previewId = previewStore.save(userId, text, merged, modelUsed, promptVersion);
        return toView(merged, modelUsed, modelError, promptVersion, previewId);
    }

    private static AiPreviewView toView(Draft draft, boolean modelUsed, String modelError,
                                        String promptVersion, String previewId) {
        Map<String, String> evidence = new LinkedHashMap<>();
        for (Map.Entry<String, EvidenceSpan> entry : draft.evidence().entrySet()) {
            if (entry.getValue() != null && entry.getValue().text() != null) {
                evidence.put(entry.getKey(), entry.getValue().text());
            }
        }
        String place = draft.placeName();
        if ((place == null || place.isBlank()) && draft.placeMatch() != null
                && draft.placeMatch().rawText() != null) {
            place = draft.placeMatch().rawText();
        }
        return new AiPreviewView(
                previewId,
                draft.type() == null ? null : draft.type().code(),
                draft.type() == null ? null : draft.type().label(),
                draft.title(),
                Times.of(draft.windowStart()),
                Times.of(draft.windowEnd()),
                Times.of(draft.deadline()),
                draft.timePrecision().code(),
                place,
                ConfidenceCalculator.calculate(draft.confidenceParts()),
                evidence,
                draft.degradedReason(),
                modelUsed,
                modelError,
                promptVersion);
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
}
