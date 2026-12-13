package com.soothingtech.glean.ingest.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.ingest.config.IngestProperties;
import com.soothingtech.glean.ingest.api.dto.AsrTranscribeResult;
import com.soothingtech.glean.ingest.api.dto.BatchIngestResult;
import com.soothingtech.glean.ingest.api.dto.ExternalStatusView;
import com.soothingtech.glean.ingest.api.dto.FragmentPageView;
import com.soothingtech.glean.ingest.api.dto.GenericDispatchRequest;
import com.soothingtech.glean.ingest.api.dto.IngestStatsView;
import com.soothingtech.glean.ingest.api.dto.LexiconItemView;
import com.soothingtech.glean.ingest.api.dto.ManualIngestRequest;
import com.soothingtech.glean.ingest.api.dto.ManualIngestResult;
import com.soothingtech.glean.ingest.api.dto.NotificationBatchRequest;
import com.soothingtech.glean.ingest.api.dto.PrefilterPreviewRequest;
import com.soothingtech.glean.ingest.api.dto.QqOfficialLoginRequest;
import com.soothingtech.glean.ingest.api.dto.QqOfficialLoginView;
import com.soothingtech.glean.ingest.api.dto.QqOneBotEventRequest;
import com.soothingtech.glean.ingest.api.dto.QqOfficialEventRequest;
import com.soothingtech.glean.ingest.api.dto.RetryItemView;
import com.soothingtech.glean.ingest.api.dto.SourceStatusView;
import com.soothingtech.glean.ingest.api.dto.UpdateSourceStatusRequest;
import com.soothingtech.glean.ingest.api.dto.WeChatILinkEventRequest;
import com.soothingtech.glean.ingest.app.IngestApplicationService;
import com.soothingtech.glean.ingest.app.QqOfficialLoginService;
import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestResult;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.ocr.ScreenshotBatchOcrResponse;
import com.soothingtech.glean.ingest.pipeline.RulePrefilter;
import com.soothingtech.glean.ingest.storage.AttachmentService;
import jakarta.validation.Valid;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 采集接入 REST 控制器（5.7.3.3）：
 * /manual、/notification、/bot/qq、/bot/wechat、/sources，及溯源查询与加密附件访问。
 */
@RestController
@RequestMapping("/api/v1/ingest")
public class IngestController {

    /** 机器人回调共享密钥请求头；仅当配置 glean.ingest.bot.webhook-secret 非空时校验 */
    private static final String BOT_SECRET_HEADER = "X-Glean-Bot-Secret";

    private final IngestApplicationService service;
    private final IngestProperties properties;
    private final QqOfficialLoginService qqOfficialLoginService;
    private final ObjectMapper objectMapper;

    public IngestController(IngestApplicationService service,
                            IngestProperties properties,
                            QqOfficialLoginService qqOfficialLoginService,
                            ObjectMapper objectMapper) {
        this.service = service;
        this.properties = properties;
        this.qqOfficialLoginService = qqOfficialLoginService;
        this.objectMapper = objectMapper;
    }

    private void verifyBotSecret(String provided) {
        String expected = properties.getBot().getWebhookSecret();
        if (expected == null || expected.isBlank()) {
            return;
        }
        byte[] want = expected.getBytes(StandardCharsets.UTF_8);
        byte[] got = provided == null ? new byte[0] : provided.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(want, got)) {
            // 用「无权限」而非 E5001：后者在前端会触发刷新令牌→登出，语义不符
            throw new BizException(ErrorCodes.FORBIDDEN, 403, "回调密钥不正确");
        }
    }

    /** 上传图片后立即识别内容并归属合并（对话内容、发言者、群聊/私聊与名称），最多 5 张，每张 ≤ 10 MB */
    @PostMapping(value = "/ocr/analyze", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<ScreenshotBatchOcrResponse> analyzeScreenshots(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestPart(value = "files", required = false) List<MultipartFile> files,
            @RequestPart(value = "file", required = false) MultipartFile singleFile) {
        List<MultipartFile> all = collectFiles(files, singleFile);
        return ApiResponse.ok(service.analyzeScreenshots(principal.userId(), all));
    }

    /** 上传 MP3/WAV/M4A 录音并由本地 SenseVoice 服务转写为文本（≤ 20 MB，L1 可用） */
    @PostMapping(value = "/asr/transcribe", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<AsrTranscribeResult> transcribeAudio(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestPart(value = "file", required = false) MultipartFile file) {
        return ApiResponse.ok(service.transcribeAudio(principal.userId(), file));
    }

    /** 手动投递（JSON：文本 / 语音转写文本；保留历史 FORWARD 字段值兼容） */
    @PostMapping(value = "/manual", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<ManualIngestResult> manualJson(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody ManualIngestRequest request) {
        String key = resolveKey(idempotencyKey, request.clientRequestId());
        return ApiResponse.ok(service.submitManual(
                principal.userId(),
                request.text(),
                request.channel(),
                null,
                request.conversationId(),
                request.senderId(),
                request.capturedAt(),
                List.of(),
                false,
                null,
                request.aiPreviewId(),
                request.aiPreviewOverride(),
                key));
    }

    /** 手动投递（multipart：支持 1–5 张截图自动 OCR 识别，并在 L1 下默认加密留存原始图片） */
    @PostMapping(value = "/manual", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<ManualIngestResult> manualMultipart(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestParam(value = "text", required = false) String text,
            @RequestParam(value = "channel", required = false, defaultValue = "OCR") String channel,
            @RequestParam(value = "chatType", required = false) String chatType,
            @RequestParam(value = "conversationId", required = false) String conversationId,
            @RequestParam(value = "senderId", required = false) String senderId,
            @RequestParam(value = "capturedAt", required = false) OffsetDateTime capturedAt,
            @RequestParam(value = "saveAttachment", required = false, defaultValue = "false") boolean saveAttachment,
            @RequestParam(value = "ocrOverrides", required = false) String ocrOverrides,
            @RequestParam(value = "aiPreviewId", required = false) String aiPreviewId,
            @RequestParam(value = "aiPreviewOverride", required = false) String aiPreviewOverrideJson,
            @RequestParam(value = "clientRequestId", required = false) String clientRequestId,
            @RequestPart(value = "files", required = false) List<MultipartFile> files,
            @RequestPart(value = "file", required = false) MultipartFile file) {
        String key = resolveKey(idempotencyKey, clientRequestId);
        List<MultipartFile> all = collectFiles(files, file);
        return ApiResponse.ok(service.submitManual(
                principal.userId(),
                text,
                channel,
                chatType,
                conversationId,
                senderId,
                capturedAt,
                all,
                saveAttachment,
                ocrOverrides,
                aiPreviewId,
                parseOverride(aiPreviewOverrideJson),
                key));
    }

    private Map<String, Object> parseOverride(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (RuntimeException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "aiPreviewOverride 不是合法的 JSON 对象");
        }
    }

    private static List<MultipartFile> collectFiles(List<MultipartFile> files, MultipartFile single) {
        List<MultipartFile> all = new ArrayList<>();
        if (files != null) {
            all.addAll(files);
        }
        if (single != null && !single.isEmpty()) {
            all.add(single);
        }
        return all;
    }

    /** 端侧通知批量上报（≤50 条/批，需 L3 授权） */
    @PostMapping("/notification")
    public ApiResponse<BatchIngestResult> notificationBatch(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody NotificationBatchRequest request) {
        return ApiResponse.ok(service.submitNotificationBatch(principal.userId(), request, idempotencyKey));
    }

    /** QQ OneBot 11 HTTP 回调入口（需 L2 授权） */
    @PostMapping("/bot/qq")
    public ApiResponse<IngestResult> qqOneBot(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = BOT_SECRET_HEADER, required = false) String botSecret,
            @RequestBody QqOneBotEventRequest request) {
        verifyBotSecret(botSecret);
        return ApiResponse.ok(service.submitQqOneBot(principal.userId(), request));
    }

    /**
     * QQ 官方机器人事件转发入口（DSH 等桥接进程推送；需 L2 授权）。
     *
     * <p>与 /bot/qq 不同，这里没有用户 JWT：归属用户由服务端配置
     * {@code glean.ingest.qq-official.bind-phone / bind-user-id} 决定，
     * 请求鉴权用共享密钥请求头 X-Glean-Bot-Secret。
     */
    @PostMapping("/bot/qq-official")
    public ApiResponse<IngestResult> qqOfficial(
            @RequestHeader(value = BOT_SECRET_HEADER, required = false) String botSecret,
            @RequestHeader(value = "X-Bot-Appid", required = false) String botAppId,
            @RequestBody QqOfficialEventRequest request) {
        verifyBotSecret(botSecret);
        if (!properties.getQqOfficial().isEnabled()) {
            throw new BizException(ErrorCodes.BOT_ADAPTER_UNAVAILABLE, 200, "QQ 官方转发入口未启用");
        }
        if (properties.getQqOfficial().isVerifyAppId()) {
            String expected = properties.getQqOfficial().getAppId();
            if (expected != null && !expected.isBlank()
                    && !expected.trim().equals(botAppId == null ? null : botAppId.trim())) {
                throw new BizException(ErrorCodes.FORBIDDEN, 403, "机器人 AppID 不匹配");
            }
        }
        return ApiResponse.ok(service.submitQqOfficial(service.resolveQqOfficialUserId(), request));
    }

    /** QQ 官方机器人登录状态（采集页 QQBot 状态卡） */
    @GetMapping("/qq-official")
    public ApiResponse<QqOfficialLoginView> qqOfficialLoginStatus(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(qqOfficialLoginService.status(principal.userId()));
    }

    /**
     * QQ 官方机器人登录：保存 AppID/AppSecret（加密落库）并用其直连平台 Gateway。
     *
     * <p>需 L2 授权；AppSecret 只进不出，响应里只有末四位。
     */
    @PostMapping("/qq-official/login")
    public ApiResponse<QqOfficialLoginView> qqOfficialLogin(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody QqOfficialLoginRequest request) {
        return ApiResponse.ok(qqOfficialLoginService.login(principal.userId(), request));
    }

    /** QQ 官方机器人退出登录：删除凭据并断开 Gateway */
    @PostMapping("/qq-official/logout")
    public ApiResponse<QqOfficialLoginView> qqOfficialLogout(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(qqOfficialLoginService.logout(principal.userId()));
    }

    /** QQ 官方机器人手动重连：沿用已保存凭据或环境变量凭据 */
    @PostMapping("/qq-official/reconnect")
    public ApiResponse<QqOfficialLoginView> qqOfficialReconnect(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(qqOfficialLoginService.reconnect(principal.userId()));
    }

    /** 微信 iLink / ClawBot 回调入口（需 L2 授权） */
    @PostMapping("/bot/wechat")
    public ApiResponse<IngestResult> weChatILink(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = BOT_SECRET_HEADER, required = false) String botSecret,
            @RequestBody WeChatILinkEventRequest request) {
        verifyBotSecret(botSecret);
        return ApiResponse.ok(service.submitWeChatILink(principal.userId(), request));
    }

    /** 通用消息源分发入口（用于未知来源返回 E1001 校验与 SPI 扩展） */
    @PostMapping("/dispatch")
    public ApiResponse<IngestResult> dispatch(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody GenericDispatchRequest request) {
        String key = resolveKey(idempotencyKey, request.clientRequestId());
        return ApiResponse.ok(service.dispatchGeneric(
                principal.userId(),
                request.sourceType(),
                request.channel(),
                request.externalMsgId(),
                request.conversationId(),
                request.senderId(),
                request.text(),
                request.capturedAt(),
                request.attributes(),
                key));
    }

    /** 外部推理服务（OCR/ASR）健康状态，供采集页提示“未启动/无法连接/模型未就绪” */
    @GetMapping("/external/status")
    public ApiResponse<ExternalStatusView> externalStatus() {
        return ApiResponse.ok(service.externalStatus());
    }

    /** 适配器在线状态（5.7.3.3 新增） */
    @GetMapping("/sources")
    public ApiResponse<List<SourceStatusView>> sources(@AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(service.listSources(principal.userId()));
    }

    /** 切换/上报适配器在线状态（支持断开机器人后返回 E1004 验证） */
    @PutMapping("/sources/{sourceId}/status")
    public ApiResponse<SourceStatusView> updateSourceStatus(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("sourceId") String sourceId,
            @RequestBody UpdateSourceStatusRequest request) {
        SourceType parsed = SourceType.fromRaw(sourceId);
        return ApiResponse.ok(service.updateSourceStatus(
                principal.userId(), parsed, request.online(), request.note()));
    }

    /** 已采集消息片段列表（游标分页） */
    @GetMapping("/fragments")
    public ApiResponse<FragmentPageView> fragments(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "sourceId", required = false) String sourceId,
            @RequestParam(value = "prefiltered", required = false) Boolean prefiltered,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        SourceType parsedSource = (sourceId == null || sourceId.isBlank()) ? null : SourceType.fromRaw(sourceId);
        return ApiResponse.ok(service.listFragments(principal.userId(), parsedSource, prefiltered, cursor, limit));
    }

    @GetMapping("/fragments/{id}")
    public ApiResponse<MessageFragment> fragmentDetail(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id) {
        return ApiResponse.ok(service.getFragment(principal.userId(), id));
    }

    /** 删除消息片段（级联删除加密附件，5.6.3 / 5.12.4） */
    @DeleteMapping("/fragments/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteFragment(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id) {
        service.deleteFragment(principal.userId(), id);
    }

    /** 下载解密后的附件（仅本人可访问；多图片段可通过 index 参数读取第 N 张，默认 0） */
    @GetMapping("/attachments/{fragmentId}")
    public ResponseEntity<byte[]> attachment(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("fragmentId") UUID fragmentId,
            @RequestParam(value = "index", required = false, defaultValue = "0") int index) {
        AttachmentService.DecryptedAttachment data = service.downloadAttachment(principal.userId(), fragmentId, index);
        MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
        if (data.contentType() != null && !data.contentType().isBlank()) {
            try {
                mediaType = MediaType.parseMediaType(data.contentType());
            } catch (IllegalArgumentException ignored) {
                // fallback to octet-stream
            }
        }
        ContentDisposition disposition = ContentDisposition.inline()
                .filename(data.filename(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .body(data.bytes());
    }

    @GetMapping("/stats")
    public ApiResponse<IngestStatsView> stats(@AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(service.stats(principal.userId()));
    }

    @GetMapping("/lexicon")
    public ApiResponse<List<LexiconItemView>> lexicon() {
        return ApiResponse.ok(service.listLexicon());
    }

    @PostMapping("/prefilter/preview")
    public ApiResponse<RulePrefilter.PrefilterResult> previewPrefilter(
            @RequestBody PrefilterPreviewRequest request) {
        return ApiResponse.ok(service.previewPrefilter(request == null ? "" : request.text()));
    }

    @GetMapping("/retries")
    public ApiResponse<List<RetryItemView>> retries(@AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(service.listRetries(principal.userId()));
    }

    @PostMapping("/retries/{id}/retry")
    public ApiResponse<IngestResult> retryNow(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id) {
        return ApiResponse.ok(service.retryNow(principal.userId(), id));
    }

    private static String resolveKey(String headerKey, String bodyKey) {
        if (headerKey != null && !headerKey.isBlank()) {
            return headerKey.trim();
        }
        if (bodyKey != null && !bodyKey.isBlank()) {
            return bodyKey.trim();
        }
        return null;
    }
}
