package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.task.config.ExtractionProperties;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.llm.LlmConfig;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.profile.UserProfileStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * OpenAI 兼容协议的大模型抽取网关（#35）。
 *
 * <p>只依赖 {@code POST {base-url}/chat/completions}，因此 OpenAI、DeepSeek、通义千问、
 * 智谱、Moonshot、本地 vLLM / Ollama（OpenAI 兼容模式）都能直接切换，不需要改代码。
 *
 * <p><b>降级原则</b>：网络异常、非 2xx、超时、返回不是合法 JSON、字段越界时一律返回
 * {@link Optional#empty()}，绝不抛异常。上游 {@code TaskSkeletonService} 会退回规则结果，
 * 任务不会因为模型不可用而丢失。
 *
 * <p><b>证据</b>：要求模型返回原文中的连续片段（{@code evidence}），网关在原文里定位成
 * 码位区间；定位不到就丢弃该证据，不阻断其它字段。
 */
public class OpenAiCompatibleExtractionGateway implements ExtractionGateway {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleExtractionGateway.class);

    /** {@code title varchar(60)}，与 RuleExtractor 保持一致 */
    private static final int TITLE_MAX_CODEPOINTS = 60;

    /** 推理模型会先消耗 token 输出 reasoning_content，给正文预留至少 2048 */
    private static final int MIN_OUTPUT_TOKENS = 2048;

    /** 与 LlmConfigStore 的最大值保持一致 */
    private static final int MAX_OUTPUT_TOKENS = 8192;

    private static final String DEFAULT_PROMPT_VERSION = "extract/v1";

    private static final String FALLBACK_SYSTEM_PROMPT = """
            你是待办抽取器。只输出一个 JSON 对象，不要输出 Markdown 或解释。
            JSON 字段：type、title、windowStart、windowEnd、deadline、timePrecision、place、confidence、evidence。
            type 只能是 PICKUP、PAYMENT、BOOKING、RETURN、APPOINTMENT 之一；不确定时留 null。
            title 不超过 60 个字，必须概括原文事件；不确定时留 null。
            时间字段使用带时区的 ISO-8601（例如 2026-12-12T15:00:00+08:00）；没有把握时留 null。
            timePrecision 只能是 MINUTE、HOUR、DAY、RANGE、UNKNOWN。
            confidence 是 0 到 1 的对象，键为 type、title、time、place。
            evidence 的每个值必须是原文中连续出现的片段，不能改写。
            """;

    private final ExtractionProperties properties;
    private final LlmConfigStore configStore;
    private final UserProfileStore profileStore;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String systemPrompt;
    /** 同步调用失败原因，供「AI处理」预览展示；下一次调用开始时会清空 */
    private final ThreadLocal<String> lastFailure = new ThreadLocal<>();

    public OpenAiCompatibleExtractionGateway(ExtractionProperties properties,
                                             LlmConfigStore configStore,
                                             UserProfileStore profileStore,
                                             ObjectMapper objectMapper) {
        this.properties = properties;
        this.configStore = configStore;
        this.profileStore = profileStore;
        this.objectMapper = objectMapper;
        this.systemPrompt = loadSystemPrompt(properties.getPromptVersion());
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(Math.max(500, properties.getConnectTimeoutMs())))
                .build();
    }

    @Override
    public boolean isEnabled(ExtractionRequest request) {
        return configStore.resolve(request == null ? null : request.userId()).isActive();
    }

    @Override
    public Optional<Draft> extract(ExtractionRequest request) {
        lastFailure.remove();
        if (request == null || request.text() == null || request.text().isBlank()) {
            lastFailure.set("EMPTY_TEXT");
            return Optional.empty();
        }
        LlmConfig config = configStore.resolve(request.userId());
        if (!config.isActive()) {
            lastFailure.set("NOT_CONFIGURED");
            return Optional.empty();
        }

        long startedAt = System.nanoTime();
        try {
            boolean jsonMode = config.jsonMode();
            int maxTokens = Math.max(MIN_OUTPUT_TOKENS, config.maxOutputTokens());
            HttpResponse<String> response = send(
                    buildRequestBody(request, config, jsonMode, maxTokens), config);
            // 部分 OpenAI 兼容供应商不支持 response_format：遇到 400/422 时关闭 JSON 模式再试一次
            if (!isSuccess(response) && jsonMode
                    && (response.statusCode() == 400 || response.statusCode() == 422)) {
                log.debug("大模型不支持 response_format，关闭 JSON 模式重试 model={}", config.model());
                jsonMode = false;
                response = send(buildRequestBody(request, config, false, maxTokens), config);
            }

            if (!isSuccess(response)) {
                lastFailure.set("HTTP_" + response.statusCode());
                log.warn("大模型抽取返回非 2xx，退回规则结果 status={} model={}",
                        response.statusCode(), config.model());
                return Optional.empty();
            }

            JsonNode envelope = parseEnvelope(response.body());
            if (envelope == null && jsonMode) {
                // 有些供应商在 JSON 模式下返回 200 但响应体不是标准 JSON：关闭 JSON 模式再试一次
                log.debug("大模型 JSON 模式响应无法解析，关闭 JSON 模式重试 model={}", config.model());
                response = send(buildRequestBody(request, config, false, maxTokens), config);
                if (!isSuccess(response)) {
                    lastFailure.set("HTTP_" + response.statusCode());
                    return Optional.empty();
                }
                envelope = parseEnvelope(response.body());
            }
            if (envelope == null) {
                lastFailure.set("RESPONSE_PARSE_FAILED:envelope");
                log.warn("大模型响应体不是合法 JSON 对象，退回规则结果 model={}", config.model());
                return Optional.empty();
            }

            // 推理模型可能把 max_tokens 全花在 reasoning_content 上，正文为空且 finish_reason=length；
            // 逐级扩大输出预算重试，避免把“推理被截断”误报成“返回不是合法 JSON”。
            while (isTruncated(envelope) && maxTokens < MAX_OUTPUT_TOKENS) {
                int retryTokens = Math.min(MAX_OUTPUT_TOKENS,
                        Math.max(MIN_OUTPUT_TOKENS * 2, maxTokens * 2));
                log.debug("大模型输出被截断，扩大 max_tokens 重试 model={} from={} to={}",
                        config.model(), maxTokens, retryTokens);
                response = send(buildRequestBody(request, config, jsonMode, retryTokens), config);
                if (!isSuccess(response)) {
                    lastFailure.set("HTTP_" + response.statusCode());
                    log.warn("大模型重试返回非 2xx，退回规则结果 status={} model={}",
                            response.statusCode(), config.model());
                    return Optional.empty();
                }
                envelope = parseEnvelope(response.body());
                if (envelope == null) {
                    lastFailure.set("RESPONSE_PARSE_FAILED:envelope");
                    log.warn("大模型重试响应体不是合法 JSON 对象，退回规则结果 model={}",
                            config.model());
                    return Optional.empty();
                }
                maxTokens = retryTokens;
            }
            if (isTruncated(envelope)) {
                lastFailure.set("OUTPUT_TRUNCATED");
                log.warn("大模型输出仍被截断，退回规则结果 model={} maxTokens={}",
                        config.model(), maxTokens);
                return Optional.empty();
            }

            JsonNode message = envelope.path("choices").path(0).path("message");
            String content = contentText(message.path("content"));
            if (content.isBlank()) {
                // 兼容部分推理模型：正文为空但结果在 reasoning_content
                content = contentText(message.path("reasoning_content"));
            }
            JsonNode payload = parseJsonObject(content);
            if (payload == null) {
                lastFailure.set("INVALID_JSON");
                log.warn("大模型抽取返回内容不是合法 JSON，退回规则结果 model={}", config.model());
                return Optional.empty();
            }

            Optional<Draft> draft;
            try {
                draft = toDraft(payload, request.text());
            } catch (RuntimeException e) {
                lastFailure.set("RESPONSE_PARSE_FAILED:" + e.getClass().getSimpleName());
                log.warn("大模型抽取 JSON 字段解析失败，退回规则结果 model={} error={}",
                        config.model(), e.getClass().getSimpleName());
                return Optional.empty();
            }
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            if (draft.isPresent()) {
                lastFailure.remove();
                log.debug("大模型抽取成功 model={} elapsedMs={} textLength={}",
                        config.model(), elapsedMs, request.text().length());
            } else {
                lastFailure.set("EMPTY_RESULT");
                log.debug("大模型没有产出可用字段，退回规则结果 model={} elapsedMs={}",
                        config.model(), elapsedMs);
            }
            return draft;
        } catch (java.net.http.HttpTimeoutException e) {
            lastFailure.set("TIMEOUT");
            log.warn("大模型抽取超时，退回规则结果 model={} timeoutMs={}",
                    config.model(), properties.getTimeoutMs());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lastFailure.set("INTERRUPTED");
            log.warn("大模型抽取被中断，退回规则结果 model={}", config.model());
            return Optional.empty();
        } catch (IOException e) {
            lastFailure.set("NETWORK_ERROR");
            log.warn("大模型抽取网络异常，退回规则结果 model={} error={}",
                    config.model(), e.getClass().getSimpleName());
            return Optional.empty();
        } catch (RuntimeException e) {
            lastFailure.set("RESPONSE_PARSE_FAILED:" + e.getClass().getSimpleName());
            // 绝不打印原文；只记录异常类型与模型名
            log.warn("大模型抽取响应解析失败，退回规则结果 model={} error={}",
                    config.model(), e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static boolean isSuccess(HttpResponse<String> response) {
        return response.statusCode() >= 200 && response.statusCode() < 300;
    }

    private static boolean isTruncated(JsonNode envelope) {
        return "length".equals(
                envelope.path("choices").path(0).path("finish_reason").asString(""));
    }

    private JsonNode parseEnvelope(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(body);
            return node != null && node.isObject() ? node : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public String lastFailure() {
        return lastFailure.get();
    }

    @Override
    public String promptVersion() {
        return properties.getPromptVersion() + "-stub";
    }

    @Override
    public String promptVersion(ExtractionRequest request) {
        LlmConfig config = configStore.resolve(request == null ? null : request.userId());
        return config.isActive()
                ? properties.getPromptVersion() + "@" + config.model()
                : properties.getPromptVersion() + "-stub";
    }

    private HttpResponse<String> send(String body, LlmConfig config)
            throws IOException, InterruptedException {
        return httpClient.send(buildHttpRequest(body, config),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String buildRequestBody(ExtractionRequest request,
                                    LlmConfig config,
                                    boolean jsonMode,
                                    int maxTokens) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("model", config.model());
        payload.put("temperature", config.temperature());
        payload.put("max_tokens", maxTokens);
        if (jsonMode) {
            payload.putObject("response_format").put("type", "json_object");
        }

        ArrayNode messages = payload.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);
        messages.addObject().put("role", "user").put("content", buildUserPrompt(request));
        return objectMapper.writeValueAsString(payload);
    }

    private HttpRequest buildHttpRequest(String body, LlmConfig config) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint(config)))
                .timeout(Duration.ofMillis(Math.max(1000, properties.getTimeoutMs())))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            builder.header("Authorization", "Bearer " + config.apiKey().trim());
        }
        return builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
    }

    private String endpoint(LlmConfig config) {
        String base = config.baseUrl() == null ? "" : config.baseUrl().trim();
        base = base.replaceAll("/+$", "");
        return base.endsWith("/chat/completions") ? base : base + "/chat/completions";
    }

    private String buildUserPrompt(ExtractionRequest request) {
        OffsetDateTime basis = request.capturedAt() == null
                ? OffsetDateTime.now(Times.ZONE)
                : Times.of(request.capturedAt());
        StringBuilder sb = new StringBuilder();
        sb.append("当前时间：").append(basis).append("（Asia/Shanghai）\n");
        profileStore.promptContext(request.userId()).ifPresent(profile -> sb
                .append("用户信息库（仅用于补全；不确定就不要补全，不要把这里的内容当证据）：\n")
                .append(profile));
        sb.append("待抽取文本：\n").append(request.text());
        return sb.toString();
    }

    private Optional<Draft> toDraft(JsonNode root, String sourceText) {
        TaskType type = parseType(text(root, "type"));
        String title = truncate(text(root, "title"));

        OffsetDateTime windowStart = parseTime(text(root, "windowStart"));
        OffsetDateTime windowEnd = parseTime(text(root, "windowEnd"));
        OffsetDateTime deadline = parseTime(text(root, "deadline"));
        TimePrecision precision = TimePrecision.fromCode(text(root, "timePrecision"));
        if (precision.isUnknown() && (windowStart != null || windowEnd != null || deadline != null)) {
            precision = inferPrecision(windowStart != null ? windowStart : deadline);
        }

        String placeText = firstNonBlank(text(root, "place"), text(root, "placeName"));

        JsonNode confidence = root.path("confidence");
        Double cType = confidence(confidence, "type", type == null ? null : 0.80);
        Double cTitle = confidence(confidence, "title", title == null ? null : 0.80);
        Double cTime = confidence(confidence, "time", hasAnyTime(windowStart, windowEnd, deadline) ? 0.75 : null);
        Double cPlace = confidence(confidence, "place", placeText == null ? null : 0.60);

        Map<String, EvidenceSpan> evidence = new LinkedHashMap<>();
        JsonNode ev = root.path("evidence");
        if (ev.isObject()) {
            addEvidence(evidence, "type", ev.path("type"), sourceText);
            addEvidence(evidence, "title", ev.path("title"), sourceText);
            addEvidence(evidence, "time", ev.path("time"), sourceText);
            addEvidence(evidence, "place", ev.path("place"), sourceText);
        }

        Map<String, Double> parts = new LinkedHashMap<>();
        if (type != null && cType != null) {
            parts.put("c_type", clamp(cType));
        }
        if (title != null && cTitle != null) {
            parts.put("c_title", clamp(cTitle));
        }
        if (!precision.isUnknown() && cTime != null) {
            parts.put("c_time", clamp(cTime));
        }
        if (placeText != null && cPlace != null) {
            parts.put("c_place", clamp(cPlace));
        }
        if (parts.isEmpty()) {
            return Optional.empty();
        }

        PlaceMatch placeMatch = PlaceMatch.none();
        if (placeText != null) {
            Map<String, Object> placeEvidence = new LinkedHashMap<>();
            placeEvidence.put("text", placeText);
            placeEvidence.put("source", "llm");
            placeMatch = new PlaceMatch(null, null, List.of(), clamp(cPlace == null ? 0.0 : cPlace),
                    placeEvidence, PlaceMatch.MatchKind.MISS);
        }

        return Optional.of(new Draft(type, title, evidence, parts, null, false,
                windowStart, windowEnd, deadline, precision, null, null, placeMatch));
    }

    private static TaskType parseType(String raw) {
        if (raw == null) {
            return null;
        }
        TaskType type = TaskType.fromCode(raw);
        return type != null ? type : TaskType.fromDbValue(raw);
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.path(field);
        if (node.isMissingNode() || node.isNull() || !node.isString()) {
            return null;
        }
        String value = node.asString("").trim();
        return value.isEmpty() ? null : value;
    }

    private static Double confidence(JsonNode confidence, String field, Double fallback) {
        if (confidence == null) {
            return fallback;
        }
        JsonNode node = confidence.path(field);
        if (node.isNumber()) {
            return clamp(node.asDouble());
        }
        return fallback;
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static String truncate(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        int codePoints = value.codePointCount(0, value.length());
        if (codePoints <= TITLE_MAX_CODEPOINTS) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, TITLE_MAX_CODEPOINTS));
    }

    private static OffsetDateTime parseTime(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        try {
            return Times.of(OffsetDateTime.parse(value));
        } catch (RuntimeException ignored) {
            // 继续尝试无偏移格式
        }
        try {
            return Times.of(LocalDateTime.parse(value).atZone(Times.ZONE).toOffsetDateTime());
        } catch (RuntimeException ignored) {
            // 继续尝试纯日期
        }
        try {
            return Times.of(LocalDate.parse(value).atStartOfDay(Times.ZONE).toOffsetDateTime());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean hasAnyTime(OffsetDateTime windowStart, OffsetDateTime windowEnd, OffsetDateTime deadline) {
        return windowStart != null || windowEnd != null || deadline != null;
    }

    private static TimePrecision inferPrecision(OffsetDateTime reference) {
        if (reference == null) {
            return TimePrecision.UNKNOWN;
        }
        if (reference.getHour() == 0 && reference.getMinute() == 0 && reference.getSecond() == 0) {
            return TimePrecision.DAY;
        }
        if (reference.getMinute() == 0 && reference.getSecond() == 0) {
            return TimePrecision.HOUR;
        }
        return TimePrecision.MINUTE;
    }

    private static void addEvidence(Map<String, EvidenceSpan> evidence,
                                    String field,
                                    JsonNode snippetNode,
                                    String sourceText) {
        if (snippetNode == null || snippetNode.isMissingNode() || snippetNode.isNull()
                || !snippetNode.isString()) {
            return;
        }
        String snippet = snippetNode.asString("").trim();
        if (snippet.isEmpty()) {
            return;
        }
        int charIndex = sourceText.indexOf(snippet);
        if (charIndex < 0) {
            return;
        }
        try {
            int start = sourceText.codePointCount(0, charIndex);
            int end = start + snippet.codePointCount(0, snippet.length());
            evidence.put(field, EvidenceSpan.of(sourceText, start, end));
        } catch (RuntimeException ignored) {
            // 片段定位失败只丢弃该字段证据，不影响其它字段
        }
    }

    private static String contentText(JsonNode content) {
        if (content == null || content.isMissingNode() || content.isNull()) {
            return "";
        }
        if (content.isString()) {
            return content.asString("");
        }
        if (content.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : content) {
                if (part.isString()) {
                    sb.append(part.asString(""));
                } else if (part.path("text").isString()) {
                    sb.append(part.path("text").asString(""));
                } else if (part.path("content").isString()) {
                    sb.append(part.path("content").asString(""));
                }
            }
            return sb.isEmpty() ? content.toString() : sb.toString();
        }
        if (content.path("text").isString()) {
            return content.path("text").asString("");
        }
        if (content.path("content").isString()) {
            return content.path("content").asString("");
        }
        return content.isObject() ? content.toString() : "";
    }

    private JsonNode parseJsonObject(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String cleaned = stripCodeFence(content.trim());
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(cleaned.substring(start, end + 1));
            return node != null && node.isObject() ? node : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String stripCodeFence(String content) {
        if (!content.startsWith("```")) {
            return content;
        }
        int firstNewline = content.indexOf('\n');
        int lastFence = content.lastIndexOf("```");
        if (firstNewline < 0 || lastFence <= firstNewline) {
            return content;
        }
        return content.substring(firstNewline + 1, lastFence).trim();
    }

    private static String loadSystemPrompt(String promptVersion) {
        String version = (promptVersion == null || promptVersion.isBlank())
                ? DEFAULT_PROMPT_VERSION : promptVersion.trim();
        String prompt = readResource("prompts/" + version + "-system.txt");
        if (prompt == null && !DEFAULT_PROMPT_VERSION.equals(version)) {
            prompt = readResource("prompts/" + DEFAULT_PROMPT_VERSION + "-system.txt");
        }
        return prompt != null ? prompt : FALLBACK_SYSTEM_PROMPT;
    }

    private static String readResource(String path) {
        try (InputStream in = OpenAiCompatibleExtractionGateway.class.getClassLoader()
                .getResourceAsStream(path)) {
            if (in == null) {
                return null;
            }
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            return content.isEmpty() ? null : content;
        } catch (IOException e) {
            return null;
        }
    }
}
