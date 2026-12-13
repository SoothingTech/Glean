package com.soothingtech.glean.plan.ai;

import com.soothingtech.glean.plan.app.FreeSlotCalculator;
import com.soothingtech.glean.plan.app.ScheduleHabitStatsService;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.task.config.ExtractionProperties;
import com.soothingtech.glean.task.facade.impl.AiJsonFacadeImpl;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.llm.LlmConfigUpdate;
import com.soothingtech.glean.task.llm.LlmConnectionTester;
import com.soothingtech.glean.task.llm.OpenAiJsonClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** SchedulePlanSkill 纯单测：验证 Prompt 上下文注入与结构化 JSON 解析容错。 */
class SchedulePlanSkillTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void injectsSlotsFixedEventsHabitsAndParsesAssignments() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        String reply = """
                {
                  "summary": "已避开晚饭并将图书馆待办合并到周一课后处理",
                  "matched_habits": ["避开晚饭 17:30–19:00", "中心图书馆顺路打包"],
                  "assignments": [
                    {
                      "task_ref": "T1",
                      "slot_ref": "S1",
                      "start": "2026-12-14T16:00:00+08:00",
                      "end": "2026-12-14T16:20:00+08:00",
                      "ai_plan_reason": "避开晚饭并在系统课后顺路前往中心图书馆归还书籍"
                    }
                  ],
                  "unscheduled": []
                }
                """;

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String resp = objectMapper.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("content", reply)))));
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            UUID userId = UUID.randomUUID();
            ExtractionProperties extProps = new ExtractionProperties();
            extProps.setEnabled(false);
            extProps.setLocalConfigEnabled(true);
            extProps.setConfigDir(tempDir.resolve("llm").toString());
            extProps.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            extProps.setModel("mock-schedule-model");
            extProps.setTimeoutMs(5000);
            extProps.setConnectTimeoutMs(2000);

            LlmConfigStore configStore = new LlmConfigStore(
                    extProps, objectMapper, new LlmConnectionTester(extProps, objectMapper));
            configStore.save(userId, new LlmConfigUpdate(
                    true, "custom", extProps.getBaseUrl(), "mock-schedule-model", "sk-test", 0.0, 2048, true));

            AiJsonFacadeImpl facade = new AiJsonFacadeImpl(configStore, new OpenAiJsonClient(extProps, objectMapper));
            SchedulePlanSkill skill = new SchedulePlanSkill(facade, new PlanProperties(), objectMapper);

            OffsetDateTime now = OffsetDateTime.parse("2026-12-14T08:00:00+08:00");
            SchedulePlanSkill.SchedulePlanInput input = new SchedulePlanSkill.SchedulePlanInput(
                    userId,
                    now,
                    now,
                    now.plusDays(7),
                    new ScheduleHabitStatsService.ScheduleHabitStats(
                            List.of(new ScheduleHabitStatsService.WindowPreference("17:30-19:00", 4)),
                            List.of(new ScheduleHabitStatsService.WindowPreference("16:00-17:30", 3)),
                            Map.of("RETURN", 20),
                            24,
                            List.of("中心图书馆"),
                            8,
                            2),
                    List.of("17:30–19:00 晚饭时段不排任务"),
                    List.of(),
                    List.of(new SchedulePlanSkill.FixedEventContext(
                            UUID.randomUUID(), UUID.randomUUID(), "操作系统课", "中心教学楼",
                            OffsetDateTime.parse("2026-12-14T14:00:00+08:00"),
                            OffsetDateTime.parse("2026-12-14T15:40:00+08:00"))),
                    List.of(new FreeSlotCalculator.FreeSlot(
                            "S1", LocalDate.of(2026, 12, 14),
                            OffsetDateTime.parse("2026-12-14T15:40:00+08:00"),
                            OffsetDateTime.parse("2026-12-14T22:00:00+08:00"),
                            380, false, true)),
                    List.of(new SchedulePlanSkill.FlexibleTaskContext(
                            "T1", UUID.randomUUID(), "归还编译原理", "RETURN", "中心图书馆",
                            null, null, OffsetDateTime.parse("2026-12-15T20:00:00+08:00"),
                            10, null, null, null)));

            SchedulePlanSkill.SchedulePlanOutcome outcome = skill.execute(input);

            assertThat(outcome.ok()).isTrue();
            assertThat(capturedBody.get()).contains("17:30–19:00 晚饭时段不排任务");
            assertThat(capturedBody.get()).contains("操作系统课");
            assertThat(capturedBody.get()).contains("S1");
            assertThat(capturedBody.get()).contains("T1");

            SchedulePlanSkill.SchedulePlanDraft draft = outcome.draft();
            assertThat(draft.matchedHabits()).containsExactly("避开晚饭 17:30–19:00", "中心图书馆顺路打包");
            assertThat(draft.assignments()).hasSize(1);
            assertThat(draft.assignments().get(0).aiPlanReason()).contains("中心图书馆");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void injectsCopilotRefineContextAndParsesReplyConstraintsHabitAndConflicts() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        String replyJson = """
                {
                  "summary": "已避开周二下午并保留已锁定取件",
                  "reply": "已将预约体检挪到周三上午，周二下午留空；顺便识别到你每周三晚不想排杂事。",
                  "matched_habits": ["保留已锁定项", "周二下午留空"],
                  "temp_constraints": ["周二下午留空", "预约体检放周三上午"],
                  "suggested_habit": "每周三晚上不安排弹性杂事",
                  "conflicts": ["「提交实验报告」截止时间过近，请确认是否提前完成"],
                  "assignments": [
                    {
                      "task_ref": "T1",
                      "slot_ref": "S1",
                      "start": "2026-12-16T09:00:00+08:00",
                      "end": "2026-12-16T09:40:00+08:00",
                      "ai_plan_reason": "按你的对话微调要求将预约体检安排至周三上午宽裕时段"
                    }
                  ],
                  "unscheduled": []
                }
                """;

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String resp = objectMapper.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("content", replyJson)))));
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            UUID userId = UUID.randomUUID();
            ExtractionProperties extProps = new ExtractionProperties();
            extProps.setEnabled(false);
            extProps.setLocalConfigEnabled(true);
            extProps.setConfigDir(tempDir.resolve("llm-copilot").toString());
            extProps.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            extProps.setModel("mock-copilot-model");
            extProps.setTimeoutMs(5000);
            extProps.setConnectTimeoutMs(2000);

            LlmConfigStore configStore = new LlmConfigStore(
                    extProps, objectMapper, new LlmConnectionTester(extProps, objectMapper));
            configStore.save(userId, new LlmConfigUpdate(
                    true, "custom", extProps.getBaseUrl(), "mock-copilot-model", "sk-test", 0.0, 2048, true));

            AiJsonFacadeImpl facade = new AiJsonFacadeImpl(configStore, new OpenAiJsonClient(extProps, objectMapper));
            SchedulePlanSkill skill = new SchedulePlanSkill(facade, new PlanProperties(), objectMapper);

            OffsetDateTime now = OffsetDateTime.parse("2026-12-14T20:00:00+08:00");
            SchedulePlanSkill.SchedulePlanInput input = new SchedulePlanSkill.SchedulePlanInput(
                    userId,
                    now,
                    now,
                    now.plusDays(7),
                    null,
                    List.of(),
                    List.of(),
                    List.of(new SchedulePlanSkill.FixedEventContext(
                            UUID.randomUUID(), null, "取京东快递", "南门驿站",
                            OffsetDateTime.parse("2026-12-15T10:00:00+08:00"),
                            OffsetDateTime.parse("2026-12-15T10:20:00+08:00"),
                            true)),
                    List.of(new FreeSlotCalculator.FreeSlot(
                            "S1", LocalDate.of(2026, 12, 16),
                            OffsetDateTime.parse("2026-12-16T08:30:00+08:00"),
                            OffsetDateTime.parse("2026-12-16T12:00:00+08:00"),
                            210, false, false)),
                    List.of(new SchedulePlanSkill.FlexibleTaskContext(
                            "T1", UUID.randomUUID(), "预约体检", "BOOKING", "校医院",
                            null, null, OffsetDateTime.parse("2026-12-17T18:00:00+08:00"),
                            40,
                            OffsetDateTime.parse("2026-12-15T14:30:00+08:00"),
                            OffsetDateTime.parse("2026-12-15T15:10:00+08:00"),
                            "AI")),
                    null,
                    true,
                    "把 @[预约体检](T1) 移到周三上午，以后每周三晚上都别排杂事",
                    List.of("周二下午留空"),
                    List.of(new SchedulePlanSkill.MentionedTaskContext("T1", "预约体检", "FLEXIBLE", null, null)),
                    List.of(new SchedulePlanSkill.ChatTurnContext("把明天下午空出来", "已将下午空出")));

            SchedulePlanSkill.SchedulePlanOutcome outcome = skill.execute(input);

            assertThat(outcome.ok()).isTrue();
            String body = capturedBody.get();
            assertThat(body).contains("refine_mode");
            assertThat(body).contains("locked_by_user");
            assertThat(body).contains("active_temp_constraints");
            assertThat(body).contains("mentioned_tasks");
            assertThat(body).contains("recent_dialogue");

            SchedulePlanSkill.SchedulePlanDraft draft = outcome.draft();
            assertThat(draft.reply()).contains("预约体检");
            assertThat(draft.tempConstraints()).containsExactly("周二下午留空", "预约体检放周三上午");
            assertThat(draft.suggestedHabit()).isEqualTo("每周三晚上不安排弹性杂事");
            assertThat(draft.conflicts()).hasSize(1);
        } finally {
            server.stop(0);
        }
    }
}
