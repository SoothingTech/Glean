package com.soothingtech.glean.ingest.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.account.facade.UserFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.api.dto.AsrTranscribeResult;
import com.soothingtech.glean.ingest.api.dto.BatchIngestResult;
import com.soothingtech.glean.ingest.api.dto.ExternalStatusView;
import com.soothingtech.glean.ingest.api.dto.FragmentPageView;
import com.soothingtech.glean.ingest.api.dto.IngestStatsView;
import com.soothingtech.glean.ingest.api.dto.LexiconItemView;
import com.soothingtech.glean.ingest.api.dto.ManualIngestResult;
import com.soothingtech.glean.ingest.api.dto.NotificationBatchRequest;
import com.soothingtech.glean.ingest.api.dto.NotificationItemRequest;
import com.soothingtech.glean.ingest.api.dto.OcrOverrideItem;
import com.soothingtech.glean.ingest.api.dto.QqOneBotEventRequest;
import com.soothingtech.glean.ingest.api.dto.QqOfficialEventRequest;
import com.soothingtech.glean.ingest.api.dto.RetryItemView;
import com.soothingtech.glean.ingest.api.dto.SourceStatusView;
import com.soothingtech.glean.ingest.api.dto.WeChatILinkEventRequest;
import com.soothingtech.glean.ingest.domain.IngestAttachmentEntity;
import com.soothingtech.glean.ingest.domain.IngestAttachmentRepository;
import com.soothingtech.glean.ingest.domain.IngestRetryEntity;
import com.soothingtech.glean.ingest.domain.IngestRetryRepository;
import com.soothingtech.glean.ingest.domain.IngestSourceStateEntity;
import com.soothingtech.glean.ingest.domain.IngestSourceStateRepository;
import com.soothingtech.glean.ingest.domain.LexiconEntryRepository;
import com.soothingtech.glean.ingest.domain.MessageFragmentEntity;
import com.soothingtech.glean.ingest.domain.MessageFragmentRepository;
import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestResult;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.impl.MessageQueryFacadeImpl;
import com.soothingtech.glean.ingest.ocr.ChatScreenshotParser;
import com.soothingtech.glean.ingest.ocr.ExternalClient;
import com.soothingtech.glean.ingest.ocr.ScreenshotBatchOcrResponse;
import com.soothingtech.glean.ingest.ocr.ScreenshotOcrResult;
import com.soothingtech.glean.ingest.ocr.ScreenshotOcrService;
import com.soothingtech.glean.ingest.pipeline.DeduplicationService;
import com.soothingtech.glean.ingest.pipeline.IngestPipelineService;
import com.soothingtech.glean.ingest.pipeline.RulePrefilter;
import com.soothingtech.glean.ingest.pipeline.TextNormalizer;
import com.soothingtech.glean.ingest.spi.AdapterRegistry;
import com.soothingtech.glean.ingest.spi.RawPayload;
import com.soothingtech.glean.ingest.storage.AttachmentService;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 采集接入应用服务：承接 REST 与 WebSocket 入口、幂等、附件加密、重试与查询。
 */
@Service
public class IngestApplicationService {

    private static final Logger log = LoggerFactory.getLogger(IngestApplicationService.class);

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final AdapterRegistry adapterRegistry;
    private final IngestPipelineService pipeline;
    private final IngestIdempotencyService idempotency;
    private final IngestRateLimiter rateLimiter;
    private final ConsentFacade consentFacade;
    private final UserFacade userFacade;
    private final AttachmentService attachmentService;
    private final MessageFragmentRepository fragmentRepository;
    private final IngestSourceStateRepository sourceStateRepository;
    private final IngestAttachmentRepository attachmentRepository;
    private final LexiconEntryRepository lexiconRepository;
    private final IngestRetryRepository retryRepository;
    private final IngestRetryScheduler retryScheduler;
    private final DeduplicationService deduplicationService;
    private final RulePrefilter rulePrefilter;
    private final ScreenshotOcrService ocrService;
    private final ExternalClient externalClient;
    private final ObjectMapper objectMapper;
    private final com.soothingtech.glean.ingest.config.IngestProperties properties;

    public IngestApplicationService(AdapterRegistry adapterRegistry,
                                    IngestPipelineService pipeline,
                                    IngestIdempotencyService idempotency,
                                    IngestRateLimiter rateLimiter,
                                    ConsentFacade consentFacade,
                                    UserFacade userFacade,
                                    AttachmentService attachmentService,
                                    MessageFragmentRepository fragmentRepository,
                                    IngestSourceStateRepository sourceStateRepository,
                                    IngestAttachmentRepository attachmentRepository,
                                    LexiconEntryRepository lexiconRepository,
                                    IngestRetryRepository retryRepository,
                                    IngestRetryScheduler retryScheduler,
                                    DeduplicationService deduplicationService,
                                    RulePrefilter rulePrefilter,
                                    ScreenshotOcrService ocrService,
                                    ExternalClient externalClient,
                                    ObjectMapper objectMapper,
                                    com.soothingtech.glean.ingest.config.IngestProperties properties) {
        this.adapterRegistry = adapterRegistry;
        this.pipeline = pipeline;
        this.idempotency = idempotency;
        this.rateLimiter = rateLimiter;
        this.consentFacade = consentFacade;
        this.userFacade = userFacade;
        this.attachmentService = attachmentService;
        this.fragmentRepository = fragmentRepository;
        this.sourceStateRepository = sourceStateRepository;
        this.attachmentRepository = attachmentRepository;
        this.lexiconRepository = lexiconRepository;
        this.retryRepository = retryRepository;
        this.retryScheduler = retryScheduler;
        this.deduplicationService = deduplicationService;
        this.rulePrefilter = rulePrefilter;
        this.ocrService = ocrService;
        this.externalClient = externalClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public ExternalStatusView externalStatus() {
        return externalClient.status();
    }

    public ScreenshotBatchOcrResponse analyzeScreenshots(UUID userId, List<MultipartFile> files) {
        rateLimiter.check(userId);
        consentFacade.atLeast(userId, ConsentLevel.L1);
        return ocrService.analyzeBatch(files);
    }

    public AsrTranscribeResult transcribeAudio(UUID userId, MultipartFile file) {
        rateLimiter.check(userId);
        consentFacade.atLeast(userId, ConsentLevel.L1);
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "请先选择需要转写的录音文件");
        }
        attachmentService.validateAudioSize(file);
        if (!isSupportedAudioFile(file)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "仅支持 MP3 / WAV / M4A 等常见音频格式");
        }
        try {
            return externalClient.transcribeAudio(
                    file.getOriginalFilename(),
                    file.getBytes(),
                    file.getContentType());
        } catch (java.io.IOException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "读取录音文件失败：" + file.getOriginalFilename());
        }
    }

    public ManualIngestResult submitManual(UUID userId,
                                           String text,
                                           String channel,
                                           String chatType,
                                           String conversationId,
                                           String senderId,
                                           OffsetDateTime capturedAt,
                                           List<MultipartFile> files,
                                           boolean saveAttachment,
                                           String ocrOverridesJson,
                                           String aiPreviewId,
                                           Map<String, Object> aiPreviewOverride,
                                           String idempotencyKey) {
        rateLimiter.check(userId);
        consentFacade.atLeast(userId, ConsentLevel.L1);

        List<MultipartFile> nonEmptyFiles = files == null
                ? List.of()
                : files.stream().filter(f -> f != null && !f.isEmpty()).toList();
        if (nonEmptyFiles.size() > ScreenshotOcrService.MAX_IMAGES_PER_REQUEST) {
            throw new BizException(
                    ErrorCodes.BAD_REQUEST,
                    400,
                    "一次最多上传 " + ScreenshotOcrService.MAX_IMAGES_PER_REQUEST + " 张图片");
        }
        for (MultipartFile f : nonEmptyFiles) {
            attachmentService.validateSize(f);
        }

        // 注：UI 已移除「转发消息」入口，但后端仍兼容历史 channel="FORWARD" 请求值
        String safeChannel = (channel == null || channel.isBlank())
                ? (nonEmptyFiles.isEmpty() ? "TEXT" : "OCR")
                : channel.trim().toUpperCase();
        String safeText = text == null ? "" : text.trim();
        StringBuilder fileInfo = new StringBuilder();
        for (MultipartFile f : nonEmptyFiles) {
            fileInfo.append(f.getOriginalFilename()).append(':').append(f.getSize()).append(';');
        }
        String idemFp = TextNormalizer.sha256Hex(
                "MANUAL|" + safeChannel + "|" + safeText + "|" + fileInfo + "|" + (ocrOverridesJson == null ? "" : ocrOverridesJson));
        idempotency.check(userId, idempotencyKey, idemFp);

        // 1. 纯文本 / 转发 / 语音转写（无附件）
        if (nonEmptyFiles.isEmpty()) {
            if (safeText.isBlank()) {
                throw new BizException(ErrorCodes.BAD_REQUEST, 400, "请输入要识别的文本或上传截图");
            }
            IngestResult single = executeSingleManual(
                    userId, safeChannel, conversationId, senderId, safeText, null, capturedAt,
                    previewAttrs(aiPreviewId, aiPreviewOverride));
            return ManualIngestResult.single(single);
        }

        List<OcrOverrideItem> overrides = parseOverrides(ocrOverridesJson);

        // 2. 兼容单附件 + 明确提供正文且无 OCR 覆盖的非图片场景
        if (nonEmptyFiles.size() == 1 && !safeText.isBlank() && overrides.isEmpty()
                && !ScreenshotOcrService.isImageFile(nonEmptyFiles.get(0))) {
            MultipartFile file = nonEmptyFiles.get(0);
            String attachmentKey = saveAttachment ? attachmentService.storeEncrypted(userId, file).getAttachmentKey() : null;
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("channel", safeChannel);
            attrs.put("attachmentFilename", file.getOriginalFilename());
            attrs.put("attachmentPersisted", attachmentKey != null);
            putPreview(attrs, aiPreviewId, aiPreviewOverride);
            try {
                IngestResult single = executeSingleManual(
                        userId, safeChannel, conversationId, senderId, safeText, attachmentKey, capturedAt, attrs);
                return ManualIngestResult.single(single);
            } catch (RuntimeException e) {
                if (attachmentKey != null) attachmentService.deleteOrphan(attachmentKey);
                throw e;
            }
        }

        // 3. 截图识别提交：单次提交的所有图片（1—5 张）合并归属为一次提交内容，并在 L1 下默认留存原始图片
        boolean isImageOnly = safeText.isBlank();
        List<OcrOverrideItem> parsedOverrides = overrides;
        OcrOverrideItem mergedOverride = parsedOverrides.isEmpty() ? null : parsedOverrides.get(0);

        ScreenshotOcrResult merged = null;
        if (isImageOnly) {
            merged = ocrService.analyzeBatch(nonEmptyFiles).merged();
        }

        String effChatType = firstNonBlank(
                mergedOverride == null ? null : mergedOverride.chatType(),
                chatType,
                merged == null ? null : merged.chatType());
        if (effChatType == null || effChatType.isBlank()) {
            effChatType = ChatScreenshotParser.CHAT_UNKNOWN;
        }
        String explicitConversation = firstNonBlank(
                mergedOverride == null ? null : mergedOverride.conversationName(),
                conversationId);
        // “其它”不应回退到 OCR 自动识别的群名/联系人，只使用用户填写的备注
        String effConversation = explicitConversation;
        if (effConversation == null && !ChatScreenshotParser.CHAT_OTHER.equals(effChatType)) {
            effConversation = merged == null ? null : merged.conversationName();
        }
        String effSender = firstNonBlank(
                mergedOverride == null ? null : mergedOverride.sender(),
                senderId,
                merged == null ? null : merged.sender());
        String effText = firstNonBlank(
                mergedOverride == null ? null : mergedOverride.dialogueContent(),
                safeText,
                merged == null ? null : merged.dialogueContent());

        if (isImageOnly || effText == null || effText.isBlank()) {
            List<String> missing = new ArrayList<>();
            if (effText == null || effText.trim().length() < 2) {
                missing.add("对话内容");
            }
            if (ChatScreenshotParser.CHAT_UNKNOWN.equals(effChatType)) {
                missing.add("群聊/私聊类型");
            }
            if (!ChatScreenshotParser.CHAT_OTHER.equals(effChatType)
                    && (effConversation == null || effConversation.isBlank())) {
                missing.add("群聊名称或私聊对象名称");
            }
            if (effSender == null || effSender.isBlank()) {
                missing.add("发言者");
            }
            if (!missing.isEmpty()) {
                throw new BizException(
                        ErrorCodes.BAD_REQUEST,
                        400,
                        "截图合并识别信息不完整，缺少：" + String.join("、", missing)
                                + "。请上传包含完整聊天信息的截图或补充对应字段后再提交");
            }
        }

        List<String> storedKeys = new ArrayList<>();
        List<String> filenames = nonEmptyFiles.stream()
                .map(f -> f.getOriginalFilename() == null ? "screenshot.png" : f.getOriginalFilename())
                .toList();
        try {
            // L1 下只要通过截图识别上传图片，服务端默认加密留存全部 1—5 张原始图片
            boolean persistImages = "OCR".equals(safeChannel) || saveAttachment
                    || nonEmptyFiles.stream().allMatch(ScreenshotOcrService::isImageFile);
            if (persistImages) {
                for (MultipartFile file : nonEmptyFiles) {
                    storedKeys.add(attachmentService.storeEncrypted(userId, file).getAttachmentKey());
                }
            }

            String primaryAttachmentKey = storedKeys.isEmpty() ? null : storedKeys.get(0);
            String formattedConversation = formatConversationLabel(effChatType, effConversation);
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("channel", safeChannel);
            attrs.put("imageCount", nonEmptyFiles.size());
            attrs.put("attachmentFilename", filenames.get(0));
            attrs.put("attachmentFilenames", filenames);
            attrs.put("attachmentPersisted", !storedKeys.isEmpty());
            attrs.put("attachmentCount", storedKeys.size());
            if (!storedKeys.isEmpty()) {
                attrs.put("attachmentKeys", storedKeys);
            }
            attrs.put("chatType", effChatType);
            attrs.put("chatTypeLabel", ChatScreenshotParser.chatTypeLabel(effChatType));
            if (effConversation != null && !effConversation.isBlank()) {
                attrs.put("conversationName", effConversation);
            }
            attrs.put("ocrRecognized", merged != null ? merged.recognized() : !isImageOnly);
            putPreview(attrs, aiPreviewId, aiPreviewOverride);

            IngestResult single = executeSingleManual(
                    userId,
                    safeChannel,
                    formattedConversation,
                    effSender,
                    effText,
                    primaryAttachmentKey,
                    capturedAt,
                    attrs);
            return ManualIngestResult.single(single);
        } catch (RuntimeException e) {
            for (String key : storedKeys) {
                attachmentService.deleteOrphan(key);
            }
            throw e;
        }
    }

    private IngestResult executeSingleManual(UUID userId,
                                             String channel,
                                             String conversationId,
                                             String senderId,
                                             String text,
                                             String attachmentKey,
                                             OffsetDateTime capturedAt,
                                             Map<String, Object> extraAttrs) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("channel", channel);
        if (extraAttrs != null) {
            attrs.putAll(extraAttrs);
        }
        RawPayload payload = new RawPayload(
                SourceType.MANUAL,
                userId,
                channel,
                null,
                conversationId,
                senderId,
                text,
                attachmentKey,
                capturedAt,
                attrs);
        IngestedMessage parsed = adapterRegistry.require(SourceType.MANUAL).parse(payload);
        return pipeline.execute(new IngestPipelineService.IngestCommand(parsed, null, attrs));
    }

    private List<OcrOverrideItem> parseOverrides(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<OcrOverrideItem>>() {
            });
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static Map<String, Object> previewAttrs(String aiPreviewId, Map<String, Object> aiPreviewOverride) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        putPreview(attrs, aiPreviewId, aiPreviewOverride);
        return attrs;
    }

    private static void putPreview(Map<String, Object> attrs, String aiPreviewId,
                                   Map<String, Object> aiPreviewOverride) {
        if (attrs == null) {
            return;
        }
        if (aiPreviewId != null && !aiPreviewId.isBlank()) {
            attrs.put("aiPreviewId", aiPreviewId.trim());
        }
        if (aiPreviewOverride != null && !aiPreviewOverride.isEmpty()) {
            attrs.put("aiPreviewOverride", aiPreviewOverride);
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String formatConversationLabel(String chatType, String conversationName) {
        if (conversationName == null || conversationName.isBlank()) {
            return null;
        }
        if (ChatScreenshotParser.CHAT_GROUP.equals(chatType)) {
            return "[群聊] " + conversationName;
        }
        if (ChatScreenshotParser.CHAT_PRIVATE.equals(chatType)) {
            return "[私聊] " + conversationName;
        }
        return conversationName;
    }

    private record PreparedImageIngest(
            MultipartFile file,
            String text,
            String conversationId,
            String senderId,
            Map<String, Object> attrs
    ) {
    }

    public BatchIngestResult submitNotificationBatch(UUID userId,
                                                     NotificationBatchRequest request,
                                                     String idempotencyKey) {
        rateLimiter.check(userId);
        consentFacade.atLeast(userId, ConsentLevel.L3);

        List<NotificationItemRequest> items = request.items();
        StringBuilder fpBuilder = new StringBuilder("NOTIFY|");
        for (NotificationItemRequest item : items) {
            fpBuilder.append(item.appPackage()).append(':')
                    .append(item.senderId()).append(':')
                    .append(item.text()).append(';');
        }
        String key = idempotencyKey != null && !idempotencyKey.isBlank()
                ? idempotencyKey
                : request.clientRequestId();
        idempotency.check(userId, key, TextNormalizer.sha256Hex(fpBuilder.toString()));

        List<IngestResult> results = new ArrayList<>(items.size());
        int acceptedCount = 0;
        int dedupedCount = 0;
        int prefilterDroppedCount = 0;
        int scopeFilteredCount = 0;

        for (NotificationItemRequest item : items) {
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("appPackage", item.appPackage());
            if (item.appName() != null && !item.appName().isBlank()) {
                attrs.put("appName", item.appName().trim());
            }
            if (item.title() != null && !item.title().isBlank()) {
                attrs.put("title", item.title().trim());
            }

            String combinedText = buildNotificationText(item);
            RawPayload payload = new RawPayload(
                    SourceType.NOTIFY,
                    userId,
                    "ANDROID_NOTIFICATION",
                    item.notificationId(),
                    item.appPackage(),
                    item.senderId(),
                    combinedText,
                    null,
                    item.capturedAt(),
                    attrs);
            IngestedMessage parsed = adapterRegistry.require(SourceType.NOTIFY).parse(payload);
            IngestResult res = pipeline.execute(new IngestPipelineService.IngestCommand(
                    parsed, item.notificationId(), attrs));
            results.add(res);
            if (res.accepted()) {
                acceptedCount++;
            } else if (res.deduped()) {
                dedupedCount++;
            } else if ("APP_NOT_IN_WHITELIST".equals(res.reason())) {
                scopeFilteredCount++;
            } else if (!res.prefiltered()) {
                prefilterDroppedCount++;
            }
        }

        return new BatchIngestResult(
                items.size(),
                acceptedCount,
                dedupedCount,
                prefilterDroppedCount,
                scopeFilteredCount,
                results);
    }

    public IngestResult submitQqOneBot(UUID userId, QqOneBotEventRequest request) {
        if (request == null || !request.looksLikeEvent()) {
            // OneBot 客户端的 API 响应（status/retcode/message，无 post_type）不是消息，直接忽略
            log.info("忽略非 OneBot 事件载荷（可能是客户端 API 响应）userId={} echo={}",
                    userId, request == null ? null : request.echo());
            return null;
        }
        rateLimiter.check(userId);
        String msgType = request.resolvedMessageType();
        String groupId = request.resolvedGroupId();
        String sender = request.resolvedSenderId();
        String extMsgId = request.resolvedMessageId();
        String rawText = request.resolvedText();
        OffsetDateTime capturedAt = request.resolvedCapturedAt();
        String conversationId = groupId != null && !groupId.isBlank()
                ? "qq:group:" + groupId
                : "qq:private:" + (sender == null ? "unknown" : sender);

        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("messageType", msgType == null ? "group" : msgType);
        if (groupId != null && !groupId.isBlank()) {
            attrs.put("groupId", groupId);
        }
        if (request.selfId() != null && !request.selfId().isBlank()) {
            attrs.put("selfId", request.selfId());
        }

        RawPayload payload = new RawPayload(
                SourceType.QQ,
                userId,
                "ONEBOT_11",
                extMsgId,
                conversationId,
                sender,
                rawText,
                null,
                capturedAt,
                attrs);
        try {
            IngestedMessage parsed = adapterRegistry.require(SourceType.QQ).parse(payload);
            return pipeline.execute(new IngestPipelineService.IngestCommand(parsed, extMsgId, attrs));
        } catch (BizException ex) {
            if (ErrorCodes.BOT_ADAPTER_UNAVAILABLE.equals(ex.getCode())) {
                retryScheduler.enqueueFailure(userId, SourceType.QQ, payload, ex.getCode(), ex.getMessage());
            }
            throw ex;
        }
    }

    /**
     * QQ 官方机器人事件转发入口（DSH 等桥接进程 → 本服务）。
     *
     * <p>桥接进程把 Gateway/Webhook 收到的事件原样转发，这里只处理消息事件；
     * 好友增删、机器人进群等非消息事件返回 {@code null}，由调用方回 200 忽略。
     */
    public IngestResult submitQqOfficial(UUID userId, QqOfficialEventRequest request) {
        if (request == null || !request.isMessageEvent()) {
            return null;
        }
        rateLimiter.check(userId);

        String extMsgId = request.resolvedMessageId();
        String conversationId = request.resolvedConversationId();
        String sender = request.resolvedSenderId();
        String text = request.resolvedText();
        OffsetDateTime capturedAt = request.resolvedCapturedAt();

        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("channel", "QQ_OFFICIAL");
        attrs.put("eventType", request.t());
        String groupOpenid = request.resolvedGroupOpenid();
        if (groupOpenid != null && !groupOpenid.isBlank()) {
            attrs.put("groupOpenid", groupOpenid);
        }

        RawPayload payload = new RawPayload(
                SourceType.QQ_OFFICIAL,
                userId,
                "QQ_OFFICIAL",
                extMsgId,
                conversationId,
                sender,
                text,
                null,
                capturedAt,
                attrs);
        try {
            IngestedMessage parsed = adapterRegistry.require(SourceType.QQ_OFFICIAL).parse(payload);
            return pipeline.execute(new IngestPipelineService.IngestCommand(parsed, extMsgId, attrs));
        } catch (BizException ex) {
            if (ErrorCodes.BOT_ADAPTER_UNAVAILABLE.equals(ex.getCode())) {
                retryScheduler.enqueueFailure(userId, SourceType.QQ_OFFICIAL, payload, ex.getCode(), ex.getMessage());
            }
            throw ex;
        }
    }

    /** 解析转发事件归属的用户：bind-user-id 优先，其次 bind-phone */
    public UUID resolveQqOfficialUserId() {
        com.soothingtech.glean.ingest.config.IngestProperties.QqOfficial cfg = properties.getQqOfficial();
        String rawId = cfg.getBindUserId();
        if (rawId != null && !rawId.isBlank()) {
            try {
                return UUID.fromString(rawId.trim());
            } catch (IllegalArgumentException e) {
                throw new BizException(ErrorCodes.BOT_ADAPTER_UNAVAILABLE, 200,
                        "glean.ingest.qq-official.bind-user-id 不是合法 UUID");
            }
        }
        String phone = cfg.getBindPhone();
        if (phone != null && !phone.isBlank()) {
            return userFacade.findUserIdByPhone(phone)
                    .orElseThrow(() -> new BizException(ErrorCodes.BOT_ADAPTER_UNAVAILABLE, 200,
                            "QQ 官方转发绑定的手机号不存在：" + phone.trim()));
        }
        throw new BizException(ErrorCodes.BOT_ADAPTER_UNAVAILABLE, 200,
                "QQ 官方转发未绑定用户：请配置 glean.ingest.qq-official.bind-phone");
    }

    public IngestResult submitWeChatILink(UUID userId, WeChatILinkEventRequest request) {
        rateLimiter.check(userId);
        String extMsgId = request.resolvedMsgId();
        String sender = request.resolvedSenderId();
        String roomId = request.resolvedConversationId();
        String text = request.resolvedText();
        OffsetDateTime capturedAt = request.resolvedCapturedAt();
        String conversationId = roomId != null && !roomId.isBlank()
                ? roomId
                : "wx:" + (sender == null ? "unknown" : sender);

        Map<String, Object> attrs = new LinkedHashMap<>();
        if (request.msgType() != null && !request.msgType().isBlank()) {
            attrs.put("msgType", request.msgType());
        }

        RawPayload payload = new RawPayload(
                SourceType.WECHAT,
                userId,
                "WECHAT_ILINK",
                extMsgId,
                conversationId,
                sender,
                text,
                null,
                capturedAt,
                attrs);
        try {
            IngestedMessage parsed = adapterRegistry.require(SourceType.WECHAT).parse(payload);
            return pipeline.execute(new IngestPipelineService.IngestCommand(parsed, extMsgId, attrs));
        } catch (BizException ex) {
            if (ErrorCodes.BOT_ADAPTER_UNAVAILABLE.equals(ex.getCode())) {
                retryScheduler.enqueueFailure(userId, SourceType.WECHAT, payload, ex.getCode(), ex.getMessage());
            }
            throw ex;
        }
    }

    public IngestResult dispatchGeneric(UUID userId,
                                        String sourceTypeRaw,
                                        String channel,
                                        String externalMsgId,
                                        String conversationId,
                                        String senderId,
                                        String text,
                                        OffsetDateTime capturedAt,
                                        Map<String, Object> attributes,
                                        String idempotencyKey) {
        rateLimiter.check(userId);
        SourceType sourceType = SourceType.fromRaw(sourceTypeRaw);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            idempotency.check(userId, idempotencyKey,
                    TextNormalizer.sha256Hex(sourceType.code() + "|" + conversationId + "|" + senderId + "|" + text));
        }
        RawPayload payload = new RawPayload(
                sourceType,
                userId,
                channel,
                externalMsgId,
                conversationId,
                senderId,
                text,
                null,
                capturedAt,
                attributes == null ? Map.of() : attributes);
        IngestedMessage parsed = adapterRegistry.require(sourceType).parse(payload);
        return pipeline.execute(new IngestPipelineService.IngestCommand(parsed, externalMsgId, attributes));
    }

    public List<SourceStatusView> listSources(UUID userId) {
        ConsentFacade.ConsentSnapshot snapshot = consentFacade.snapshot(userId);
        ConsentLevel level = snapshot.level();
        Map<String, Object> scope = snapshot.scope() == null ? Map.of() : snapshot.scope();

        Map<SourceType, IngestSourceStateEntity> stateMap = new EnumMap<>(SourceType.class);
        for (IngestSourceStateEntity state : sourceStateRepository.findByUserId(userId)) {
            stateMap.put(state.getSourceId(), state);
        }

        int qqGroupCount = countCollection(scope.get("qqGroups"));
        int notifyAppCount = countCollection(scope.get("notifyApps"));

        List<SourceStatusView> views = new ArrayList<>();
        for (SourceType type : SourceType.values()) {
            boolean authorized = level.covers(type.requiredConsent());
            IngestSourceStateEntity state = stateMap.get(type);
            // 四个展示态：未授权 / 已停用 / 已连接 / 已启用（等待连接或消息）
            boolean enabled = state == null || state.isEnabled();
            boolean connected = state != null && state.isConnectedNow();
            // online 为兼容字段，表示「授权已开且未被人为停用」，前端切换按钮据此判断
            boolean online = authorized && enabled;
            String status;
            String message;
            if (!authorized) {
                status = "UNAUTHORIZED";
                message = "需开启 " + type.requiredConsent().name() + " 授权";
            } else if (!enabled) {
                status = "DISABLED";
                message = type.isBot()
                        ? "已停用，消息将被拒绝；可点「恢复上线」重新启用"
                        : "已停用";
            } else if (connected) {
                status = "CONNECTED";
                message = state != null && state.getStatusNote() != null && !state.getStatusNote().isBlank()
                        ? state.getStatusNote()
                        : "已连接";
            } else {
                status = "READY";
                message = state != null && state.getStatusNote() != null && !state.getStatusNote().isBlank()
                        ? state.getStatusNote()
                        : defaultReadyNote(type);
            }
            Integer whitelistCount = switch (type) {
                case QQ -> qqGroupCount;
                case NOTIFY -> notifyAppCount;
                default -> null;
            };
            long fragmentCount = fragmentRepository.countByUserIdAndSourceId(userId, type);
            views.add(new SourceStatusView(
                    type.code(),
                    type.label(),
                    type.requiredConsent().name(),
                    authorized,
                    online,
                    status,
                    message,
                    whitelistCount,
                    fragmentCount,
                    Times.of(state == null ? null : state.getLastMessageAt()),
                    Times.of(state == null ? null : state.getLastHeartbeatAt())));
        }
        return views;
    }

    @Transactional
    public SourceStatusView updateSourceStatus(UUID userId, SourceType sourceType, boolean online, String note) {
        if (online) {
            consentFacade.atLeast(userId, sourceType.requiredConsent());
        }
        IngestSourceStateEntity entity = sourceStateRepository.findByUserIdAndSourceId(userId, sourceType)
                .orElseGet(() -> new IngestSourceStateEntity(userId, sourceType, online, note));
        String effectiveNote = note != null && !note.isBlank()
                ? note.trim()
                : (online ? defaultReadyNote(sourceType) : "已停用");
        entity.setEnabled(online, effectiveNote);
        sourceStateRepository.save(entity);
        return listSources(userId).stream()
                .filter(s -> s.sourceId().equals(sourceType.code()))
                .findFirst()
                .orElseThrow();
    }

    /** 反向 WS 建立时置为已连接（不要求授权：未授权时展示仍是 UNAUTHORIZED） */
    @Transactional
    public void markSourceConnected(UUID userId, SourceType sourceType) {
        IngestSourceStateEntity entity = sourceStateRepository.findByUserIdAndSourceId(userId, sourceType)
                .orElseGet(() -> new IngestSourceStateEntity(userId, sourceType, true, "已连接"));
        entity.markConnected();
        sourceStateRepository.save(entity);
    }

    /** 最后一个会话断开时清掉连接标记 */
    @Transactional
    public void markSourceDisconnected(UUID userId, SourceType sourceType, String note) {
        sourceStateRepository.findByUserIdAndSourceId(userId, sourceType).ifPresent(entity -> {
            entity.markDisconnected(note);
            sourceStateRepository.save(entity);
        });
    }

    /** 进程重启必然断连：启动时清空所有连接标记，等客户端重连再置上 */
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void clearConnectionsOnStartup() {
        if (!properties.getBot().isResetConnectionsOnStartup()) {
            log.info("已关闭启动清理（glean.ingest.bot.reset-connections-on-startup=false），适用于多实例部署");
            return;
        }
        int cleared = sourceStateRepository.clearAllConnections(java.time.OffsetDateTime.now());
        if (cleared > 0) {
            log.info("启动清理来源连接标记 {} 条", cleared);
        }
    }

    public FragmentPageView listFragments(UUID userId,
                                          SourceType sourceId,
                                          Boolean prefiltered,
                                          String cursor,
                                          Integer limit) {
        int size = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        OffsetDateTime cursorTime = null;
        UUID cursorId = null;
        if (cursor != null && !cursor.isBlank()) {
            int sep = cursor.lastIndexOf('_');
            if (sep <= 0 || sep == cursor.length() - 1) {
                throw new BizException(ErrorCodes.BAD_REQUEST, 400, "cursor 格式应为 <ISO时间>_<UUID>");
            }
            try {
                cursorTime = OffsetDateTime.parse(cursor.substring(0, sep));
                cursorId = UUID.fromString(cursor.substring(sep + 1));
            } catch (DateTimeParseException | IllegalArgumentException e) {
                throw new BizException(ErrorCodes.BAD_REQUEST, 400, "cursor 不是合法的时间或编号");
            }
        }

        final OffsetDateTime finalCursorTime = cursorTime;
        final UUID finalCursorId = cursorId;
        Specification<MessageFragmentEntity> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("userId"), userId));
            if (sourceId != null) {
                predicates.add(cb.equal(root.get("sourceId"), sourceId));
            }
            if (prefiltered != null) {
                predicates.add(cb.equal(root.get("prefiltered"), prefiltered));
            }
            if (finalCursorTime != null && finalCursorId != null) {
                predicates.add(cb.or(
                        cb.lessThan(root.get("capturedAt"), finalCursorTime),
                        cb.and(
                                cb.equal(root.get("capturedAt"), finalCursorTime),
                                cb.lessThan(root.get("id"), finalCursorId)
                        )
                ));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };

        PageRequest pageRequest = PageRequest.of(
                0, size + 1, Sort.by(Sort.Order.desc("capturedAt"), Sort.Order.desc("id")));
        List<MessageFragmentEntity> rows = fragmentRepository.findAll(spec, pageRequest).getContent();
        boolean hasMore = rows.size() > size;
        List<MessageFragmentEntity> page = hasMore ? rows.subList(0, size) : rows;
        List<MessageFragment> items = page.stream().map(MessageQueryFacadeImpl::toDto).toList();
        String nextCursor = hasMore
                ? page.get(page.size() - 1).getCapturedAt() + "_" + page.get(page.size() - 1).getId()
                : null;
        return new FragmentPageView(items, nextCursor);
    }

    public MessageFragment getFragment(UUID userId, UUID fragmentId) {
        MessageFragmentEntity entity = fragmentRepository.findByIdAndUserId(fragmentId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.FORBIDDEN, 403, "消息片段不存在或无权访问"));
        return MessageQueryFacadeImpl.toDto(entity);
    }

    /**
     * 删除消息片段（级联删附件、释放指纹）。
     *
     * <p><b>幂等</b>：DELETE 按 REST 语义应当幂等，重复删除或删别人的片段都返回 204，
     * 不区分"不存在"与"不是你的"——既符合幂等，也避免拿删除接口做存在性探测。
     * 调用方不需要处理 404/403。
     */
    @Transactional
    public void deleteFragment(UUID userId, UUID fragmentId) {
        fragmentRepository.findByIdAndUserId(fragmentId, userId).ifPresent(entity -> {
            attachmentService.deleteForFragment(userId, fragmentId);
            deduplicationService.releaseFingerprint(userId, entity.getFingerprint());
            fragmentRepository.delete(entity);
        });
    }

    public AttachmentService.DecryptedAttachment downloadAttachment(UUID userId, UUID fragmentId) {
        return attachmentService.loadForFragment(userId, fragmentId, 0);
    }

    public AttachmentService.DecryptedAttachment downloadAttachment(UUID userId, UUID fragmentId, int index) {
        return attachmentService.loadForFragment(userId, fragmentId, index);
    }

    private static boolean isSupportedAudioFile(MultipartFile file) {
        String ct = file.getContentType();
        if (ct != null && ct.toLowerCase(java.util.Locale.ROOT).startsWith("audio/")) {
            return true;
        }
        String name = file.getOriginalFilename();
        if (name == null) return false;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".m4a")
                || lower.endsWith(".aac") || lower.endsWith(".ogg") || lower.endsWith(".flac");
    }

    public IngestStatsView stats(UUID userId) {
        long total = fragmentRepository.countByUserId(userId);
        long accepted = fragmentRepository.countByUserIdAndPrefilteredTrue(userId);
        long dropped = fragmentRepository.countByUserIdAndPrefilteredFalse(userId);
        long attachments = attachmentRepository.countByUserId(userId);
        long pendingRetries = retryRepository.countByUserIdAndStatus(userId, IngestRetryEntity.STATUS_PENDING);
        return new IngestStatsView(
                total,
                accepted,
                dropped,
                attachments,
                pendingRetries,
                rulePrefilter.isEnabled());
    }

    public List<LexiconItemView> listLexicon() {
        return lexiconRepository.findByEnabledTrueOrderByWeightDescWordAsc().stream()
                .map(e -> new LexiconItemView(
                        e.getId(),
                        e.getWord(),
                        e.getSynonyms(),
                        e.getTaskType(),
                        e.getWeight() == null ? 1.0 : e.getWeight().doubleValue()))
                .toList();
    }

    public RulePrefilter.PrefilterResult previewPrefilter(String text) {
        return rulePrefilter.evaluate(text);
    }

    public List<RetryItemView> listRetries(UUID userId) {
        return retryRepository.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, 30)).stream()
                .map(r -> new RetryItemView(
                        r.getId(),
                        r.getSourceId().code(),
                        r.getErrorCode(),
                        r.getErrorMessage(),
                        r.getRetryCount(),
                        r.getMaxRetries(),
                        r.getStatus(),
                        Times.of(r.getNextRetryAt()),
                        Times.of(r.getCreatedAt())))
                .toList();
    }

    public IngestResult retryNow(UUID userId, UUID retryId) {
        IngestRetryEntity item = retryRepository.findByIdAndUserId(retryId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.FORBIDDEN, 403, "重试记录不存在或无权访问"));
        if (!IngestRetryEntity.STATUS_PENDING.equals(item.getStatus())) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "该记录已处理完成或已达最大重试次数");
        }
        IngestResult result = retryScheduler.attemptRetry(retryId);
        if (result == null) {
            throw new BizException(ErrorCodes.BOT_ADAPTER_UNAVAILABLE, 200, "重试仍未成功，已更新退避队列");
        }
        return result;
    }

    private static String buildNotificationText(NotificationItemRequest item) {
        String title = item.title() == null ? "" : item.title().trim();
        String body = item.text() == null ? "" : item.text().trim();
        if (title.isEmpty()) {
            return body;
        }
        if (body.isEmpty() || body.contains(title)) {
            return body.isEmpty() ? title : body;
        }
        return title + "：" + body;
    }

    private static int countCollection(Object value) {
        return value instanceof Collection<?> c ? c.size() : 0;
    }

    private static String defaultReadyNote(SourceType type) {
        return switch (type) {
            case MANUAL -> "手动投递已就绪";
            case QQ -> "OneBot 适配器已就绪";
            case QQ_OFFICIAL -> "未登录：在采集页登录 QQBot 后由平台 Gateway 推送消息";
            case WECHAT -> "微信 iLink 适配器已就绪";
            case NOTIFY -> "通知上报已就绪";
        };
    }

    public static OffsetDateTime parseEpochSeconds(Long epochSeconds) {
        if (epochSeconds == null || epochSeconds <= 0) {
            return OffsetDateTime.now();
        }
        return Times.of(OffsetDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), Times.ZONE));
    }
}
