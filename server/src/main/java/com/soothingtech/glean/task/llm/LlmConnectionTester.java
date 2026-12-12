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

/**
 * “测试连接”：用最小的 chat 请求验证地址、模型与 Key 是否可用。
 *
 * <p>失败也返回 {@link LlmTestResult#ok()}=false，不抛 500；只有配置本身不合法才由上层拒绝。
 * 任何日志都不包含 API Key。
 */
@Component
public class LlmConnectionTester {

    private static final Logger log = LoggerFactory.getLogger(LlmConnectionTester.class);

    private final ExtractionProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LlmConnectionTester(ExtractionProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(Math.max(500, properties.getConnectTimeoutMs())))
                .build();
    }

    public LlmTestResult test(LlmConfig config) {
        long startedAt = System.nanoTime();
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("model", config.model());
            payload.put("temperature", 0.0);
            payload.put("max_tokens", 16);
            ArrayNode messages = payload.putArray("messages");
            messages.addObject().put("role", "user").put("content", "ping");

            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint(config)))
                    .timeout(Duration.ofMillis(Math.max(5000, properties.getTimeoutMs())))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json");
            if (config.apiKey() != null && !config.apiKey().isBlank()) {
                builder.header("Authorization", "Bearer " + config.apiKey().trim());
            }
            HttpRequest request = builder
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long latency = elapsedMs(startedAt);

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String message = switch (response.statusCode()) {
                    case 401, 403 -> "鉴权失败，请检查 API Key";
                    case 404 -> "接口地址不存在，请检查 Base URL";
                    case 429 -> "请求被限流或额度不足";
                    default -> response.statusCode() >= 500
                            ? "供应商服务异常（HTTP " + response.statusCode() + "）"
                            : "请求失败（HTTP " + response.statusCode() + "）";
                };
                return new LlmTestResult(false, latency, config.model(), message);
            }

            JsonNode root = objectMapper.readTree(response.body());
            boolean hasChoice = root.path("choices").isArray() && !root.path("choices").isEmpty();
            if (!hasChoice) {
                return new LlmTestResult(false, latency, config.model(),
                        "接口返回成功，但响应里没有 choices，可能不是 OpenAI 兼容协议");
            }
            return new LlmTestResult(true, latency, config.model(), "连接成功");
        } catch (HttpTimeoutException e) {
            return new LlmTestResult(false, elapsedMs(startedAt), config.model(), "连接超时，请检查 Base URL");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new LlmTestResult(false, elapsedMs(startedAt), config.model(), "测试被中断，请重试");
        } catch (IOException | RuntimeException e) {
            log.warn("大模型连接测试失败 model={} error={}",
                    config.model(), e.getClass().getSimpleName());
            return new LlmTestResult(false, elapsedMs(startedAt), config.model(),
                    "无法连接供应商，请检查 Base URL 与网络");
        }
    }

    private static String endpoint(LlmConfig config) {
        String base = config.baseUrl() == null ? "" : config.baseUrl().trim();
        base = base.replaceAll("/+$", "");
        return base.endsWith("/chat/completions") ? base : base + "/chat/completions";
    }

    private static long elapsedMs(long startedAt) {
        return Math.max(0, (System.nanoTime() - startedAt) / 1_000_000);
    }
}
