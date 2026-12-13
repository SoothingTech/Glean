package com.soothingtech.glean.ingest.pipeline;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.llm.LlmAvailability;
import com.soothingtech.glean.ingest.domain.IngestSourceStateEntity;
import com.soothingtech.glean.ingest.domain.IngestSourceStateRepository;
import com.soothingtech.glean.ingest.domain.MessageFragmentEntity;
import com.soothingtech.glean.ingest.domain.MessageFragmentRepository;
import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.event.MessageIngestedOutboxPublisher;
import com.soothingtech.glean.ingest.facade.IngestResult;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import com.soothingtech.glean.ingest.spi.AdapterRegistry;
import com.soothingtech.glean.ingest.spi.MessageRef;
import com.soothingtech.glean.ingest.spi.MessageSourceAdapter;
import com.soothingtech.glean.ingest.storage.AttachmentService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 采集主管道（5.1.1 / 5.3.2 / 5.7.3.3）：
 * 授权校验 → 适配器状态与白名单校验 → 文本清洗截断与脱敏 → 外部消息去重 →
 * 5 分钟指纹去重 → 规则初筛（Trie + 正则）→ 落库 → 投递 MessageIngested。
 */
@Service
public class IngestPipelineService {

    private static final Logger log = LoggerFactory.getLogger(IngestPipelineService.class);

    private final AdapterRegistry adapterRegistry;
    private final ConsentFacade consentFacade;
    private final IngestSourceStateRepository sourceStateRepository;
    private final MessageFragmentRepository fragmentRepository;
    private final TextNormalizer normalizer;
    private final DeduplicationService deduplication;
    private final RulePrefilter prefilter;
    private final AttachmentService attachmentService;
    private final MessageIngestedOutboxPublisher outboxPublisher;
    private final LlmAvailability llmAvailability;
    private final MeterRegistry meterRegistry;

    public IngestPipelineService(AdapterRegistry adapterRegistry,
                                 ConsentFacade consentFacade,
                                 IngestSourceStateRepository sourceStateRepository,
                                 MessageFragmentRepository fragmentRepository,
                                 TextNormalizer normalizer,
                                 DeduplicationService deduplication,
                                 RulePrefilter prefilter,
                                 AttachmentService attachmentService,
                                 MessageIngestedOutboxPublisher outboxPublisher,
                                 LlmAvailability llmAvailability,
                                 MeterRegistry meterRegistry) {
        this.adapterRegistry = adapterRegistry;
        this.consentFacade = consentFacade;
        this.sourceStateRepository = sourceStateRepository;
        this.fragmentRepository = fragmentRepository;
        this.normalizer = normalizer;
        this.deduplication = deduplication;
        this.prefilter = prefilter;
        this.attachmentService = attachmentService;
        this.outboxPublisher = outboxPublisher;
        this.llmAvailability = llmAvailability;
        this.meterRegistry = meterRegistry;
    }

    @Transactional
    public IngestResult execute(IngestCommand command) {
        IngestedMessage message = command.message();
        if (message == null || message.userId() == null) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "缺少用户信息");
        }
        SourceType sourceId = message.sourceId();
        MessageSourceAdapter adapter = adapterRegistry.require(sourceId);
        UUID userId = message.userId();

        // 1. 分级授权校验（不足抛 E5005）
        consentFacade.atLeast(userId, sourceId.requiredConsent());

        // 2. 机器人适配器在线状态校验（离线按 5.8.1 返回 HTTP 200 + E1004）
        //    注意：这里只认「显式离线」（人工置离线/适配器断开）。心跳过期不拦消息——
        //    一条已经通过鉴权送到这里的回调，本身就是存活证明；若按心跳超时拦下，
        //    微信与 QQ-HTTP 这类没有心跳生产者的来源会在空闲 90 秒后永久 E1004，
        //    且重试走同一门禁，消息最终 DEAD。过期只影响 GET /sources 的展示判定。
        IngestSourceStateEntity sourceState = sourceStateRepository.findByUserIdAndSourceId(userId, sourceId)
                .orElse(null);
        if (sourceId.isBot() && sourceState != null && !sourceState.isEnabled()) {
            countMetric(sourceId, "bot_offline");
            throw new BizException(ErrorCodes.BOT_ADAPTER_UNAVAILABLE, 200, "机器人已离线，可手动投递");
        }

        // 3. 范围白名单校验（qqGroups / notifyApps）
        String scopeDropReason = checkScopeWhitelist(userId, sourceId, command);
        if (scopeDropReason != null) {
            countMetric(sourceId, "scope_filtered");
            return new IngestResult(
                    null, false, false, false,
                    sourceId, null, false, null, List.of(), scopeDropReason);
        }

        // 4. 机器人回调外部消息 ID 去重（OneBot message_id / iLink msgid）
        if (command.externalMsgId() != null && !command.externalMsgId().isBlank()) {
            Optional<MessageFragmentEntity> extDup = deduplication.findExternalDuplicate(
                    userId, sourceId, command.externalMsgId());
            if (extDup.isPresent()) {
                MessageFragmentEntity existing = extDup.get();
                countDuplicateMetric(sourceId);
                return new IngestResult(
                        existing.getId(), true, false, false,
                        sourceId, existing.getFingerprint(), existing.isTruncated(),
                        existing.getAttachmentKey(), List.of(), "E1003_EXTERNAL_DUPLICATE");
            }
        }

        // 5. 清洗截断（≤500 字）与发送者脱敏
        TextNormalizer.SanitizedText sanitized = normalizer.sanitizeAndTruncate(message.text());
        if (sanitized.text().isBlank() && (message.attachmentKey() == null || message.attachmentKey().isBlank())) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "消息内容不能为空");
        }
        String effectiveText = sanitized.text().isBlank() ? "[附件待办]" : sanitized.text();
        if (sanitized.truncated()) {
            log.warn("消息超过 500 字已截断 userId={} source={}", userId, sourceId);
            meterRegistry.counter("ingest.truncated", "source", sourceId.code()).increment();
        }

        String maskedSender = normalizer.maskSender(message.senderId());
        String normalizedText = normalizer.normalizeForFingerprint(effectiveText);
        String fingerprint = normalizer.fingerprintV1(sourceId, maskedSender, normalizedText);

        // 6. 5 分钟时间窗指纹去重（E1003 静默计数）
        DeduplicationService.DedupDecision dedup = deduplication.checkAndAcquireFingerprint(userId, fingerprint);
        if (dedup.duplicate()) {
            countDuplicateMetric(sourceId);
            return new IngestResult(
                    dedup.existingMessageId(), true, false, false,
                    sourceId, fingerprint, sanitized.truncated(),
                    message.attachmentKey(), List.of(), "E1003_DUPLICATE");
        }

        // 7. 规则初筛（词典 Trie + 正则）
        RulePrefilter.PrefilterResult prefilterResult = prefilter.evaluate(effectiveText);
        boolean hit = prefilterResult.hit();

        Map<String, Object> metadata = new LinkedHashMap<>();
        if (command.attributes() != null) {
            metadata.putAll(command.attributes());
        }
        metadata.put("matchedKeywords", prefilterResult.matchedKeywords());
        if (prefilterResult.suggestedType() != null) {
            metadata.put("suggestedType", prefilterResult.suggestedType());
        }

        OffsetDateTime capturedAt = message.capturedAt() == null ? OffsetDateTime.now() : message.capturedAt();
        String safeConversation = truncateLength(message.conversationId(), 64);

        MessageFragmentEntity fragment = new MessageFragmentEntity(
                UUID.randomUUID(),
                userId,
                sourceId,
                safeConversation,
                maskedSender,
                effectiveText,
                fingerprint,
                message.attachmentKey(),
                hit,
                sanitized.truncated(),
                truncateLength(command.externalMsgId(), 128),
                metadata,
                capturedAt);
        fragmentRepository.save(fragment);

        if (message.attachmentKey() != null && !message.attachmentKey().isBlank()) {
            attachmentService.bindFragment(userId, message.attachmentKey(), fragment.getId());
        }
        if (command.attributes() != null && command.attributes().get("attachmentKeys") instanceof Collection<?> keys) {
            for (Object k : keys) {
                if (k != null) {
                    attachmentService.bindFragment(userId, String.valueOf(k), fragment.getId());
                }
            }
        }

        deduplication.bindFingerprintMessage(userId, fingerprint, fragment.getId());
        if (fragment.getExternalMsgId() != null) {
            deduplication.rememberExternalId(userId, sourceId, fragment.getExternalMsgId(), fragment.getId());
        }

        IngestSourceStateEntity stateToSave = sourceState == null
                ? new IngestSourceStateEntity(userId, sourceId, true, "正常接收")
                : sourceState;
        stateToSave.touchMessage(capturedAt);
        sourceStateRepository.save(stateToSave);

        adapter.ack(new MessageRef(sourceId, userId, fragment.getExternalMsgId(), safeConversation));

        AutoScheduleMode autoMode = consentFacade.autoScheduleMode(userId);
        if (!hit && (!llmAvailability.isActive(userId) || autoMode == AutoScheduleMode.CONSERVATIVE)) {
            countMetric(sourceId, "prefilter_dropped");
            return new IngestResult(
                    fragment.getId(), false, false, false,
                    sourceId, fingerprint, sanitized.truncated(),
                    fragment.getAttachmentKey(), List.of(), "D1_PREFILTER_DROPPED");
        }

        // 8. 命中待办特征，或该用户已启用大模型（规则未命中也交给模型判断）：
        //    通过 Transactional Outbox 投递 MessageIngested
        outboxPublisher.enqueue(fragment);
        countMetric(sourceId, hit ? "accepted" : "accepted_llm");
        return new IngestResult(
                fragment.getId(), false, hit, true,
                sourceId, fingerprint, sanitized.truncated(),
                fragment.getAttachmentKey(), prefilterResult.matchedKeywords(),
                hit ? "ACCEPTED" : "ACCEPTED_LLM");
    }

    private String checkScopeWhitelist(UUID userId, SourceType sourceId, IngestCommand command) {
        if (sourceId != SourceType.QQ && sourceId != SourceType.QQ_OFFICIAL && sourceId != SourceType.NOTIFY) {
            return null;
        }
        ConsentFacade.ConsentSnapshot snapshot = consentFacade.snapshot(userId);
        Map<String, Object> scope = snapshot.scope();
        if (scope == null || scope.isEmpty()) {
            return null;
        }
        if (sourceId == SourceType.QQ) {
            Set<String> groups = asStringSet(scope.get("qqGroups"));
            String groupId = attr(command.attributes(), "groupId");
            if (!groups.isEmpty() && groupId != null && !groupId.isBlank() && !groups.contains(groupId)) {
                return "GROUP_NOT_IN_WHITELIST";
            }
        }
        if (sourceId == SourceType.QQ_OFFICIAL) {
            // 官方群用的是 group_openid，与 OneBot 的 QQ 群号不是同一 id 空间，单独放一个 scope 键
            Set<String> groups = asStringSet(scope.get("qqOfficialGroups"));
            String groupOpenid = attr(command.attributes(), "groupOpenid");
            if (!groups.isEmpty() && groupOpenid != null && !groupOpenid.isBlank()
                    && !groups.contains(groupOpenid)) {
                return "GROUP_NOT_IN_WHITELIST";
            }
        }
        if (sourceId == SourceType.NOTIFY) {
            Set<String> apps = asStringSet(scope.get("notifyApps"));
            String appPackage = attr(command.attributes(), "appPackage");
            if (!apps.isEmpty() && (appPackage == null || !apps.contains(appPackage))) {
                return "APP_NOT_IN_WHITELIST";
            }
        }
        return null;
    }

    private void countDuplicateMetric(SourceType sourceId) {
        countMetric(sourceId, "deduped");
        meterRegistry.counter("ingest.error", "code", ErrorCodes.DUPLICATE_FINGERPRINT, "source", sourceId.code())
                .increment();
    }

    private void countMetric(SourceType sourceId, String outcome) {
        meterRegistry.counter("ingest.count", "source", sourceId.code(), "outcome", outcome).increment();
    }

    private static Set<String> asStringSet(Object raw) {
        Set<String> result = new LinkedHashSet<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(String.valueOf(item).trim());
                }
            }
        }
        return result;
    }

    private static String attr(Map<String, Object> attrs, String key) {
        if (attrs == null) {
            return null;
        }
        Object v = attrs.get(key);
        return v == null ? null : String.valueOf(v).trim();
    }

    private static String truncateLength(String value, int maxLen) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    public record IngestCommand(
            IngestedMessage message,
            String externalMsgId,
            Map<String, Object> attributes
    ) {
    }
}
