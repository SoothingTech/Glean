package com.soothingtech.glean.task.optimize;

import com.soothingtech.glean.task.config.ExtractionProperties;
import com.soothingtech.glean.task.config.InboxOptimizeProperties;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.TimePrecision;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.llm.LlmConfigUpdate;
import com.soothingtech.glean.task.llm.LlmConnectionTester;
import com.soothingtech.glean.task.llm.OpenAiJsonClient;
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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * InboxOptimizeSkill + OpenAiJsonClient 纯单测：
 * 验证动态上下文注入（精确时间+星期/分类枚举/用户信息库/合并消息）、
 * JSON 模式 400 自动降级重试、Markdown 代码块与推理模型 reasoning_content 容错。
 */
class InboxOptimizeSkillTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void injectsDynamicContextAndExtractsMarkdownFencedJsonAfterJsonModeFallback() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> lastBody = new AtomicReference<>();

        String markdownReply = """
                好的，这是优化后的待办 JSON：
                ```json
                {
                  "title": "取中通快递 (5-2-4088)",
                  "task_form": "DEADLINE",
                  "category": "PICKUP",
                  "window_start": null,
                  "window_end": null,
                  "deadline": "2026-12-14T20:00:00+08:00",
                  "time_precision": "MINUTE",
                  "place": "南门菜鸟驿站",
                  "note": "取件码：5-2-4088；中通快递",
                  "confidence": {"overall": 0.96, "type": 0.98, "title": 0.96, "time": 0.95, "place": 0.95},
                  "inferred_from_profile": [],
                  "optimize_reason": "提炼快递标题并提取取件码至备注"
                }
                ```
                以上供参考。
                """;

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastBody.set(req);
            int attempt = calls.incrementAndGet();
            if (attempt == 1 && req.contains("response_format")) {
                // 模拟供应商不支持 response_format，返回 400
                byte[] err = "{\"error\":\"response_format not supported\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(400, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            String resp = objectMapper.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("content", markdownReply)))));
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            UUID userId = UUID.randomUUID();
            ExtractionProperties extProps = extractionProps(server.getAddress().getPort());
            LlmConfigStore configStore = llmStore(extProps);
            configStore.save(userId, new LlmConfigUpdate(true, "custom", extProps.getBaseUrl(),
                    "test-weak-model", "sk-test", 0.0, 2048, true));

            UserProfileStore profileStore = profileStore();
            profileStore.save(userId, true, List.of(new UserProfileEntry(
                    UUID.randomUUID().toString(), UserProfileEntry.CATEGORY_PLACE,
                    "常用驿站：南门菜鸟驿站", OffsetDateTime.now())));

            OpenAiJsonClient client = new OpenAiJsonClient(extProps, objectMapper);
            InboxOptimizeSkill skill = new InboxOptimizeSkill(
                    configStore, profileStore, client, new InboxOptimizeProperties(), objectMapper);

            OptimizeInput input = new OptimizeInput(
                    userId,
                    OffsetDateTime.parse("2026-12-13T15:30:00+08:00"),
                    OffsetDateTime.parse("2026-12-13T15:20:00+08:00"),
                    "【菜鸟驿站】同学你好，中通快递已到，明晚20:00前凭取件码 5-2-4088 领取",
                    List.of(),
                    "系统通知",
                    "短信",
                    "菜鸟驿站",
                    new OptimizeInput.RuleBaseline(
                            "【菜鸟驿站】同学你好，中通快递已到", TaskType.PICKUP,
                            null, null, OffsetDateTime.parse("2026-12-14T20:00:00+08:00"),
                            "MINUTE", null, null, 0.78));

            InboxOptimizeSkill.OptimizeOutcome outcome = skill.execute(input);

            assertThat(outcome.ok()).isTrue();
            assertThat(calls.get()).isEqualTo(2); // 第一次 400，第二次自动关闭 response_format 成功
            assertThat(lastBody.get()).doesNotContain("response_format");
            assertThat(lastBody.get()).contains("星期日");
            assertThat(lastBody.get()).contains("PICKUP(取件)");
            assertThat(lastBody.get()).contains("南门菜鸟驿站");

            OptimizeDraft draft = outcome.draft();
            assertThat(draft.title()).isEqualTo("取中通快递 (5-2-4088)");
            assertThat(draft.taskForm()).isEqualTo(OptimizeDraft.TaskForm.DEADLINE);
            assertThat(draft.category()).isEqualTo(TaskType.PICKUP);
            assertThat(draft.timePrecision()).isEqualTo(TimePrecision.MINUTE);
            assertThat(draft.optimizeReason()).isEqualTo("提炼快递标题并提取取件码至备注");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void extractsBalancedJsonIgnoringBracesInSurroundingProse() {
        String noisy = "说明：原文中的{无关括号}忽略，输出如下：\n"
                + "{\"title\":\"缴纳宿舍电费\",\"task_form\":\"UNSET\",\"category\":\"PAYMENT\","
                + "\"window_start\":null,\"window_end\":null,\"deadline\":null,"
                + "\"time_precision\":\"UNKNOWN\",\"place\":null,\"note\":\"约100元\","
                + "\"confidence\":{\"overall\":0.8,\"type\":0.9,\"title\":0.9,\"time\":null,\"place\":null},"
                + "\"inferred_from_profile\":[],\"optimize_reason\":\"提炼缴费主题\"} 结束。";

        var node = OpenAiJsonClient.extractJsonObject(noisy, objectMapper);
        assertThat(node).isNotNull();
        assertThat(node.path("title").asString()).isEqualTo("缴纳宿舍电费");
        assertThat(node.path("category").asString()).isEqualTo("PAYMENT");
    }

    private ExtractionProperties extractionProps(int port) {
        ExtractionProperties props = new ExtractionProperties();
        props.setEnabled(false);
        props.setLocalConfigEnabled(true);
        props.setConfigDir(tempDir.resolve("llm").toString());
        props.setBaseUrl("http://127.0.0.1:" + port + "/v1");
        props.setModel("test-weak-model");
        props.setTimeoutMs(5000);
        props.setConnectTimeoutMs(2000);
        return props;
    }

    private LlmConfigStore llmStore(ExtractionProperties props) {
        return new LlmConfigStore(props, objectMapper, new LlmConnectionTester(props, objectMapper));
    }

    private UserProfileStore profileStore() {
        UserProfileProperties props = new UserProfileProperties();
        props.setLocalEnabled(true);
        props.setDir(tempDir.resolve("profile").toString());
        return new UserProfileStore(props, objectMapper);
    }
}
