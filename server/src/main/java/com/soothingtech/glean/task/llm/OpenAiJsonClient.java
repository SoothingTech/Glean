package com.soothingtech.glean.task.llm;

import com.soothingtech.glean.task.config.ExtractionProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OpenAI 兼容协议的结构化 JSON 调用客户端（供 InboxOptimizeSkill 等内置技能复用）。
 *
 * <p>内建容错：
 * <ul>
 *   <li>尊重 {@code LlmConfig.jsonMode()}；供应商不支持 {@code response_format}（400/422 或异常响应体）时自动关闭重试</li>
 *   <li>兼容推理模型（{@code reasoning_content} 回退与 {@code finish_reason=length} 自动扩大 {@code max_tokens}）</li>
 *   <li>四级 JSON 提取：纯 JSON → Markdown 代码块（```json ... ```）→ 括号平衡扫描（忽略引号内大括号）</li>
 *   <li>不抛未受检异常，不在日志中记录 API Key 或原文</li>
 * </ul>
 */
@Component
public class OpenAiJsonClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiJsonClient.class);

    private static final int MIN_OUTPUT_TOKENS = 2048;
    private static final int MAX_OUTPUT_TOKENS = 8192;

    /** 匹配任意位置出现的 Markdown 代码块（可带 json/JSON 语言标识） */
    private static final Pattern CODE_FENCE_PATTERN =
            Pattern.compile("```(?:[jJ][sS][oO][nN])?\\s*([\\s\\S]*?)\\s*```");

    private final ExtractionProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public OpenAiJsonClient(ExtractionProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(Math.max(500, properties.getConnectTimeoutMs())))
                .build();
    }

    /** 使用抽取模块配置的单次超时（每次 HTTP 请求独立计时，不限制内部重试总时长） */
    public CompletionResult chatJson(LlmConfig config, String systemPrompt, String userPrompt) {
        long perRequestTimeoutMs = Math.max(1000, properties.getTimeoutMs());
        return chatJson(config, systemPrompt, userPrompt, perRequestTimeoutMs, Long.MAX_VALUE);
    }

    /**
     * 使用显式总时长预算的结构化调用（AI 排程等长输出场景）。
     *
     * <p>{@code totalTimeoutMs} 是本次调用（含 JSON 模式回退、截断扩写等内部重试）的<b>总预算</b>：
     * 单次 HTTP 请求最多用满预算，重试只能用剩余时间，预算耗尽即返回 {@code TIMEOUT}。
     * 这样前端只需按「总预算 + 少量余量」设置超时，不会被内部重试放大成数倍等待。
     */
    public CompletionResult chatJson(LlmConfig config, String systemPrompt, String userPrompt, long totalTimeoutMs) {
        long budgetMs = Math.max(1000, totalTimeoutMs);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        return chatJson(config, systemPrompt, userPrompt, budgetMs, deadlineNanos);
    }

    private CompletionResult chatJson(LlmConfig config,
                                      String systemPrompt,
                                      String userPrompt,
                                      long perRequestTimeoutMs,
                                      long deadlineNanos) {
        if (config == null || !config.isReadyForOptimize()) {
            return CompletionResult.failure("NOT_CONFIGURED", "尚未启用大模型或未配置有效 API Key", 0,
                    config == null ? null : config.model());
        }
        long startedAt = System.nanoTime();
        try {
            boolean jsonMode = config.jsonMode();
            int maxTokens = Math.max(MIN_OUTPUT_TOKENS, config.maxOutputTokens());
            HttpResponse<String> response = send(
                    buildRequestBody(config, systemPrompt, userPrompt, jsonMode, maxTokens),
                    config, perRequestTimeoutMs, deadlineNanos);

            // 部分供应商不支持 response_format：400/422 时关闭 JSON 模式重试一次
            if (!isSuccess(response) && jsonMode
                    && (response.statusCode() == 400 || response.statusCode() == 422)) {
                log.debug("供应商不支持 response_format，关闭 JSON 模式重试 model={}", config.model());
                jsonMode = false;
                response = send(buildRequestBody(config, systemPrompt, userPrompt, false, maxTokens),
                        config, perRequestTimeoutMs, deadlineNanos);
            }

            if (!isSuccess(response)) {
                return CompletionResult.failure("HTTP_" + response.statusCode(),
                        httpErrorMessage(response.statusCode()), elapsedMs(startedAt), config.model());
            }

            JsonNode envelope = parseEnvelope(response.body());
            if (envelope == null && jsonMode) {
                log.debug("JSON 模式响应体异常，关闭 JSON 模式重试 model={}", config.model());
                jsonMode = false;
                response = send(buildRequestBody(config, systemPrompt, userPrompt, false, maxTokens),
                        config, perRequestTimeoutMs, deadlineNanos);
                if (!isSuccess(response)) {
                    return CompletionResult.failure("HTTP_" + response.statusCode(),
                            httpErrorMessage(response.statusCode()), elapsedMs(startedAt), config.model());
                }
                envelope = parseEnvelope(response.body());
            }
            if (envelope == null) {
                return CompletionResult.failure("ENVELOPE_PARSE_FAILED", "模型响应格式异常，已保留规则结果",
                        elapsedMs(startedAt), config.model());
            }

            while (isTruncated(envelope) && maxTokens < MAX_OUTPUT_TOKENS) {
                int retryTokens = Math.min(MAX_OUTPUT_TOKENS, Math.max(MIN_OUTPUT_TOKENS * 2, maxTokens * 2));
                log.debug("模型输出被截断，扩大 max_tokens 重试 model={} from={} to={}",
                        config.model(), maxTokens, retryTokens);
                response = send(buildRequestBody(config, systemPrompt, userPrompt, jsonMode, retryTokens),
                        config, perRequestTimeoutMs, deadlineNanos);
                if (!isSuccess(response)) {
                    return CompletionResult.failure("HTTP_" + response.statusCode(),
                            httpErrorMessage(response.statusCode()), elapsedMs(startedAt), config.model());
                }
                envelope = parseEnvelope(response.body());
                if (envelope == null) {
                    return CompletionResult.failure("ENVELOPE_PARSE_FAILED", "模型响应格式异常，已保留规则结果",
                            elapsedMs(startedAt), config.model());
                }
                maxTokens = retryTokens;
            }
            if (isTruncated(envelope)) {
                return CompletionResult.failure("OUTPUT_TRUNCATED", "模型输出超长被截断，已保留规则结果",
                        elapsedMs(startedAt), config.model());
            }

            JsonNode message = envelope.path("choices").path(0).path("message");
            String content = contentText(message.path("content"));
            JsonNode parsed = extractJsonObject(content, objectMapper);
            if (parsed == null) {
                // 推理模型正文为空或未含 JSON 时回退检查 reasoning_content
                String reasoning = contentText(message.path("reasoning_content"));
                parsed = extractJsonObject(reasoning, objectMapper);
            }
            if (parsed == null) {
                return CompletionResult.failure("INVALID_JSON", "模型返回内容无法解析为 JSON，已保留规则结果",
                        elapsedMs(startedAt), config.model());
            }

            return CompletionResult.success(parsed, elapsedMs(startedAt), config.model());
        } catch (HttpTimeoutException e) {
            log.warn("大模型调用超时 model={} timeoutMs={}", config.model(), perRequestTimeoutMs);
            return CompletionResult.failure("TIMEOUT", "模型调用超时，已保留规则结果",
                    elapsedMs(startedAt), config.model());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CompletionResult.failure("INTERRUPTED", "模型调用被中断，已保留规则结果",
                    elapsedMs(startedAt), config.model());
        } catch (IOException e) {
            log.warn("大模型优化网络异常 model={} error={}", config.model(), e.getClass().getSimpleName());
            return CompletionResult.failure("NETWORK_ERROR", "模型网络连接失败，已保留规则结果",
                    elapsedMs(startedAt), config.model());
        } catch (RuntimeException e) {
            log.warn("大模型优化异常 model={} error={}", config.model(), e.getClass().getSimpleName());
            return CompletionResult.failure("CLIENT_ERROR", "模型调用异常，已保留规则结果",
                    elapsedMs(startedAt), config.model());
        }
    }

    /**
     * 四级容错 JSON 对象提取：
     * 1) 直接解析整段文本；
     * 2) 正则提取 Markdown 代码块（支持前后杂文本与多个代码块）；
     * 3) 按引号与大括号深度扫描提取首个完整平衡 JSON 对象。
     */
    public static JsonNode extractJsonObject(String raw, ObjectMapper mapper) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();

        // 1. 直接尝试解析纯 JSON
        if (trimmed.startsWith("{")) {
            JsonNode direct = tryParseObject(trimmed, mapper);
            if (direct != null) {
                return direct;
            }
        }

        // 2. 提取 Markdown 代码块
        Matcher fence = CODE_FENCE_PATTERN.matcher(trimmed);
        while (fence.find()) {
            String block = fence.group(1);
            if (block == null || block.isBlank()) {
                continue;
            }
            JsonNode parsed = tryParseObject(block.trim(), mapper);
            if (parsed != null) {
                return parsed;
            }
            JsonNode scanned = scanBalancedObject(block, mapper);
            if (scanned != null) {
                return scanned;
            }
        }

        // 3. 平衡括号扫描（兼容前言/结语含非 JSON 文本或大括号的场景）
        return scanBalancedObject(trimmed, mapper);
    }

    private static JsonNode scanBalancedObject(String text, ObjectMapper mapper) {
        int len = text.length();
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) != '{') {
                continue;
            }
            int depth = 0;
            boolean inString = false;
            boolean escaped = false;
            for (int j = i; j < len; j++) {
                char c = text.charAt(j);
                if (inString) {
                    if (escaped) {
                        escaped = false;
                    } else if (c == '\\') {
                        escaped = true;
                    } else if (c == '"') {
                        inString = false;
                    }
                    continue;
                }
                if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        JsonNode candidate = tryParseObject(text.substring(i, j + 1), mapper);
                        if (candidate != null) {
                            return candidate;
                        }
                        break;
                    }
                }
            }
        }
        return null;
    }

    private static JsonNode tryParseObject(String candidate, ObjectMapper mapper) {
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(candidate);
            return node != null && node.isObject() ? node : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private HttpResponse<String> send(String body,
                                      LlmConfig config,
                                      long perRequestTimeoutMs,
                                      long deadlineNanos)
            throws IOException, InterruptedException {
        long timeoutMs = Math.max(1000, perRequestTimeoutMs);
        if (deadlineNanos != Long.MAX_VALUE) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0) {
                throw new HttpTimeoutException("AI 调用总时长预算已用尽");
            }
            timeoutMs = Math.min(timeoutMs, remainingMs);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint(config)))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            builder.header("Authorization", "Bearer " + config.apiKey().trim());
        }
        HttpRequest request = builder
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String buildRequestBody(LlmConfig config,
                                    String systemPrompt,
                                    String userPrompt,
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
        messages.addObject().put("role", "user").put("content", userPrompt);
        return objectMapper.writeValueAsString(payload);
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

    private static boolean isSuccess(HttpResponse<String> response) {
        return response.statusCode() >= 200 && response.statusCode() < 300;
    }

    private static boolean isTruncated(JsonNode envelope) {
        return "length".equals(envelope.path("choices").path(0).path("finish_reason").asString(""));
    }

    private static String endpoint(LlmConfig config) {
        String base = config.baseUrl() == null ? "" : config.baseUrl().trim();
        base = base.replaceAll("/+$", "");
        return base.endsWith("/chat/completions") ? base : base + "/chat/completions";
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

    private static String httpErrorMessage(int statusCode) {
        return switch (statusCode) {
            case 401, 403 -> "模型鉴权失败，请检查 API Key（已保留规则结果）";
            case 404 -> "模型接口地址无效（HTTP 404，已保留规则结果）";
            case 429 -> "模型请求频率或额度受限（HTTP 429，已保留规则结果）";
            default -> statusCode >= 500
                    ? "模型服务暂时不可用（HTTP " + statusCode + "，已保留规则结果）"
                    : "模型请求失败（HTTP " + statusCode + "，已保留规则结果）";
        };
    }

    private static long elapsedMs(long startedAt) {
        return Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
    }

    public record CompletionResult(
            boolean ok,
            JsonNode json,
            String errorCode,
            String errorMessage,
            long elapsedMs,
            String model
    ) {
        public static CompletionResult success(JsonNode json, long elapsedMs, String model) {
            return new CompletionResult(true, json, null, null, elapsedMs, model);
        }

        public static CompletionResult failure(String errorCode, String errorMessage, long elapsedMs, String model) {
            return new CompletionResult(false, null, errorCode, errorMessage, elapsedMs, model);
        }
    }
}
