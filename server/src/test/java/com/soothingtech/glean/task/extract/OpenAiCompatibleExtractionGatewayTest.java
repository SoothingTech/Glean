package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.task.config.ExtractionProperties;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.llm.LlmConfigUpdate;
import com.soothingtech.glean.task.llm.LlmConnectionTester;
import com.soothingtech.glean.task.profile.UserProfileEntry;
import com.soothingtech.glean.task.profile.UserProfileProperties;
import com.soothingtech.glean.task.profile.UserProfileStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OpenAI 兼容抽取网关：成功映射、请求内容、失败降级。
 *
 * <p>用 JDK 自带的 HttpServer 模拟模型服务，不依赖外网、不启动 Spring。
 */
class OpenAiCompatibleExtractionGatewayTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void parsesModelJsonIntoDraftWithAbsoluteTimeAndEvidence() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        String modelContent = """
                {
                  "type": "APPOINTMENT",
                  "title": "提交实验报告",
                  "windowStart": null,
                  "windowEnd": null,
                  "deadline": "2026-12-13T20:00:00+08:00",
                  "timePrecision": "MINUTE",
                  "place": "学习通",
                  "confidence": {"type": 0.9, "title": 0.95, "time": 0.95, "place": 0.9},
                  "evidence": {
                    "type": "交",
                    "title": "把实验报告交到学习通",
                    "time": "明晚 20:00 前",
                    "place": "学习通"
                  }
                }
                """;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String body = objectMapper.writeValueAsString(java.util.Map.of(
                    "choices", java.util.List.of(java.util.Map.of(
                            "message", java.util.Map.of("content", modelContent)))));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            ExtractionProperties properties = properties(server.getAddress().getPort());
            LlmConfigStore store = store(properties);
            store.save(null, new LlmConfigUpdate(true, "openai", properties.getBaseUrl(),
                    "test-model", "test-key", 0.0, 600, true));
            UserProfileStore profiles = profileStore();
            profiles.save(null, true, List.of(new UserProfileEntry(
                    UUID.randomUUID().toString(), UserProfileEntry.CATEGORY_PLACE,
                    "常用取件点：南门菜鸟驿站", OffsetDateTime.now())));
            OpenAiCompatibleExtractionGateway gateway =
                    new OpenAiCompatibleExtractionGateway(properties, store, profiles, objectMapper);

            String text = "班长：明晚 20:00 前把实验报告交到学习通";
            OffsetDateTime capturedAt = OffsetDateTime.parse("2026-12-12T10:00:00+08:00");
            ExtractionRequest request = new ExtractionRequest(text, capturedAt, null);
            Draft draft = gateway.extract(request).orElseThrow();

            assertThat(draft.type()).isEqualTo(TaskType.APPOINTMENT);
            assertThat(draft.title()).isEqualTo("提交实验报告");
            assertThat(draft.deadline()).isEqualTo(OffsetDateTime.parse("2026-12-13T20:00:00+08:00"));
            assertThat(draft.timePrecision()).isEqualTo(TimePrecision.MINUTE);
            assertThat(draft.placeMatch().rawText()).isEqualTo("学习通");
            assertThat(draft.degraded()).isFalse();

            assertThat(draft.evidence()).containsKeys("type", "title", "time", "place");
            assertThat(draft.evidence().get("time").text()).isEqualTo("明晚 20:00 前");
            assertThat(draft.evidence().get("place").text()).isEqualTo("学习通");
            assertThat(draft.confidenceParts()).containsEntry("c_type", 0.9)
                    .containsEntry("c_time", 0.95);

            String sent = requestBody.get();
            assertThat(sent).contains("\"response_format\"");
            assertThat(sent).contains("当前时间：2026-12-12T10:00:00+08:00");
            assertThat(sent).contains(text);
            assertThat(sent).contains("用户信息库").contains("南门菜鸟驿站");
            assertThat(gateway.promptVersion(request)).isEqualTo("extract/v1@test-model");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsEmptyOnServerErrorInsteadOfThrowing() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(500, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            ExtractionProperties properties = properties(server.getAddress().getPort());
            LlmConfigStore store = store(properties);
            store.save(null, new LlmConfigUpdate(true, "openai", properties.getBaseUrl(),
                    "test-model", "test-key", 0.0, 600, true));
            OpenAiCompatibleExtractionGateway gateway =
                    new OpenAiCompatibleExtractionGateway(properties, store, profileStore(), objectMapper);

            assertThat(gateway.extract(new ExtractionRequest("明天交报告", OffsetDateTime.now(), null)))
                    .isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesWithoutJsonModeWhenFirstResponseIsMalformed() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        String validContent = "{\"type\":\"APPOINTMENT\",\"title\":\"测试任务\"}";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String body;
            if (calls.incrementAndGet() == 1) {
                body = "not-json";
            } else {
                body = objectMapper.writeValueAsString(java.util.Map.of(
                        "choices", java.util.List.of(java.util.Map.of(
                                "message", java.util.Map.of("content", validContent)))));
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            ExtractionProperties properties = properties(server.getAddress().getPort());
            LlmConfigStore store = store(properties);
            store.save(null, new LlmConfigUpdate(true, "openai", properties.getBaseUrl(),
                    "test-model", "test-key", 0.0, 600, true));
            OpenAiCompatibleExtractionGateway gateway =
                    new OpenAiCompatibleExtractionGateway(properties, store, profileStore(), objectMapper);

            Draft draft = gateway.extract(new ExtractionRequest(
                    "明天交报告", OffsetDateTime.now(), null)).orElseThrow();

            assertThat(draft.title()).isEqualTo("测试任务");
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesWithLargerBudgetWhenReasoningTruncatesOutput() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> lastRequestBody = new AtomicReference<>();
        String validContent = "{\"type\":\"APPOINTMENT\",\"title\":\"科教楼实验\"}";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            lastRequestBody.set(new String(
                    exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String body;
            if (calls.incrementAndGet() == 1) {
                body = objectMapper.writeValueAsString(java.util.Map.of(
                        "choices", java.util.List.of(java.util.Map.of(
                                "message", java.util.Map.of(
                                        "content", "",
                                        "reasoning_content", "thinking..."),
                                "finish_reason", "length"))));
            } else {
                body = objectMapper.writeValueAsString(java.util.Map.of(
                        "choices", java.util.List.of(java.util.Map.of(
                                "message", java.util.Map.of("content", validContent),
                                "finish_reason", "stop"))));
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            ExtractionProperties properties = properties(server.getAddress().getPort());
            LlmConfigStore store = store(properties);
            store.save(null, new LlmConfigUpdate(true, "openai", properties.getBaseUrl(),
                    "test-model", "test-key", 0.0, 600, true));
            OpenAiCompatibleExtractionGateway gateway =
                    new OpenAiCompatibleExtractionGateway(properties, store, profileStore(), objectMapper);

            Draft draft = gateway.extract(new ExtractionRequest(
                    "今晚科教楼实验。", OffsetDateTime.now(), null)).orElseThrow();

            assertThat(draft.title()).isEqualTo("科教楼实验");
            assertThat(calls.get()).isEqualTo(2);
            assertThat(lastRequestBody.get()).contains("\"max_tokens\":4096");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsEmptyWhenNotConfigured() {
        ExtractionProperties properties = properties(59999);
        properties.setEnabled(false);
        LlmConfigStore store = store(properties);
        OpenAiCompatibleExtractionGateway gateway =
                new OpenAiCompatibleExtractionGateway(properties, store, profileStore(), objectMapper);

        ExtractionRequest request = new ExtractionRequest("明天交报告", OffsetDateTime.now(), null);
        assertThat(gateway.isEnabled(request)).isFalse();
        assertThat(gateway.extract(request)).isEmpty();
        assertThat(gateway.promptVersion(request)).isEqualTo("extract/v1-stub");
    }

    private ExtractionProperties properties(int port) {
        ExtractionProperties properties = new ExtractionProperties();
        properties.setEnabled(false);
        properties.setLocalConfigEnabled(true);
        properties.setConfigDir(tempDir.toString());
        properties.setBaseUrl("http://127.0.0.1:" + port + "/v1");
        properties.setModel("test-model");
        properties.setApiKey("test-key");
        properties.setTimeoutMs(3000);
        properties.setConnectTimeoutMs(1000);
        return properties;
    }

    private LlmConfigStore store(ExtractionProperties properties) {
        return new LlmConfigStore(properties, objectMapper,
                new LlmConnectionTester(properties, objectMapper));
    }

    private UserProfileStore profileStore() {
        UserProfileProperties properties = new UserProfileProperties();
        properties.setLocalEnabled(true);
        properties.setDir(tempDir.resolve("profile").toString());
        return new UserProfileStore(properties, objectMapper);
    }
}
