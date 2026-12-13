package com.soothingtech.glean.plan;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AI 智能排程端到端集成测试：
 * 覆盖预览不落库、固定日程保护、局部护栏降级、应用写快照、一键撤回恢复原态、
 * 隐性反馈采集与撤销清理、手动刷新排程习惯同步至 UserProfileStore、以及 L0 授权门禁。
 */
@SpringBootTest
@ActiveProfiles("test")
class AiScheduleIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static HttpServer mockLlmServer;
    private static Path tempDataDir;
    private static final AtomicReference<String> nextLlmJson = new AtomicReference<>("{}");
    private static final AtomicReference<String> lastLlmRequestBody = new AtomicReference<>("");

    @BeforeAll
    static void startMockLlm() throws Exception {
        tempDataDir = Files.createTempDirectory("glean-ai-plan-test-");
        mockLlmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockLlmServer.createContext("/v1/chat/completions", exchange -> {
            lastLlmRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ObjectMapper om = new ObjectMapper();
            String resp = om.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("content", nextLlmJson.get())))));
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockLlmServer.start();
    }

    @AfterAll
    static void stopMockLlm() {
        if (mockLlmServer != null) {
            mockLlmServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("glean.remind.scheduler-enabled", () -> "false");
        registry.add("glean.task.extract.local-config-enabled", () -> "true");
        registry.add("glean.task.extract.config-dir", () -> tempDataDir.resolve("llm").toString());
        registry.add("glean.task.profile.local-enabled", () -> "true");
        registry.add("glean.task.profile.dir", () -> tempDataDir.resolve("profile").toString());
    }

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private org.springframework.data.redis.core.StringRedisTemplate redis;

    private MockMvc mockMvc;
    private final List<UUID> tasks = new ArrayList<>();
    private final List<UUID> fragments = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @AfterEach
    void cleanup() {
        for (UUID taskId : tasks) {
            List<UUID> reminderIds = jdbcTemplate.queryForList(
                    "SELECT id FROM reminder WHERE task_id = ?", UUID.class, taskId);
            reminderIds.forEach(reminderId -> redis.opsForZSet()
                    .remove(com.soothingtech.glean.remind.app.ReminderService.ZSET_KEY, reminderId.toString()));
        }
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM schedule_feedback_log WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM reminder WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM plan WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM task WHERE id = ?", id));
        fragments.forEach(id -> jdbcTemplate.update("DELETE FROM message_fragment WHERE id = ?", id));
        tasks.clear();
        fragments.clear();
    }

    @Test
    void previewApplyRollbackAndHabitSynthesisEndToEnd() throws Exception {
        Session s = newSession();
        configureMockLlm(s);

        OffsetDateTime tomorrow = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS);
        // 1. 固定课程：明天 14:00–15:40（不可移动）
        UUID fixedClassId = seedTask(s.userId(), "软件工程课", "约定",
                tomorrow.plusHours(14), tomorrow.plusHours(15).plusMinutes(40), null, "MINUTE", "中心教学楼", "CONFIRMED");
        // 2. 弹性任务 T1：明天 20:00 截止的还书，先用快速规则排程落块
        UUID task1Id = seedTask(s.userId(), "归还编译原理", "归还",
                null, null, tomorrow.plusHours(20), "HOUR", "中心图书馆", "CONFIRMED");

        // 执行快速规则排程，确认 RULE 来源且 aiPlanReason 为 null
        MvcResult ruleRes = mockMvc.perform(post("/api/v1/plans/replan")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rulePlans = objectMapper.readTree(ruleRes.getResponse().getContentAsString()).path("data");
        assertThat(rulePlans.size()).isEqualTo(2);
        JsonNode ruleTask1 = findByTaskId(rulePlans, task1Id);
        assertThat(ruleTask1.path("scheduleSource").asString()).isEqualTo("RULE");
        assertThat(ruleTask1.path("aiPlanReason").isNull()).isTrue();
        assertThat(ruleTask1.path("isFixed").asBoolean()).isFalse();
        JsonNode fixedPlan = findByTaskId(rulePlans, fixedClassId);
        assertThat(fixedPlan.path("isFixed").asBoolean()).isTrue();
        String originalTask1Start = ruleTask1.path("start").asString();

        // 再插入一条未排程的纯截止 CONFIRMED 任务 T2（测试应用后新增块 + 撤回后还原回 CONFIRMED 且删块）
        UUID task2Id = seedTask(s.userId(), "领取社团资料", "取件",
                null, null, tomorrow.plusHours(21), "HOUR", "中心图书馆", "CONFIRMED");

        // 设置 Mock LLM 输出：把 T1 放 16:00–16:20（合法 AI），把 T2 故意撞到固定课 14:30–14:45（触发局部护栏规则兜底）
        OffsetDateTime aiStart1 = tomorrow.plusHours(16);
        OffsetDateTime aiEnd1 = aiStart1.plusMinutes(20);
        nextLlmJson.set(objectMapper.writeValueAsString(Map.of(
                "summary", "将图书馆还书安排在软件工程课后顺路完成",
                "matched_habits", List.of("避开晚饭 17:30–19:00", "课后顺路处理"),
                "assignments", List.of(
                        Map.of("task_ref", "T1", "slot_ref", "S1",
                                "start", aiStart1.toString(), "end", aiEnd1.toString(),
                                "ai_plan_reason", "软件工程课 15:40 下课后留 20 分钟步行至中心图书馆顺路还书"),
                        Map.of("task_ref", "T2", "slot_ref", "S1",
                                "start", tomorrow.plusHours(14).plusMinutes(30).toString(),
                                "end", tomorrow.plusHours(14).plusMinutes(45).toString(),
                                "ai_plan_reason", "撞上固定课会被护栏拦截")),
                "unscheduled", List.of())));

        // 3. 调用 AI 预览（不落库）
        MvcResult previewRes = mockMvc.perform(post("/api/v1/plans/ai-preview")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode preview = objectMapper.readTree(previewRes.getResponse().getContentAsString()).path("data");
        String previewId = preview.path("previewId").asString();
        assertThat(previewId).isNotBlank();
        assertThat(preview.path("stats").path("correctedCount").asInt()).isEqualTo(1);
        assertThat(preview.path("fixedPlanIds").toString()).contains(fixedPlan.path("id").asString());

        // 验证预览未改库：T1 仍为原 RULE 时段，T2 仍无 plan
        String dbStartBeforeApply = jdbcTemplate.queryForObject(
                "SELECT schedule_source FROM plan WHERE task_id = ? AND superseded_by IS NULL",
                String.class, task1Id);
        assertThat(dbStartBeforeApply).isEqualTo("RULE");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NULL",
                Integer.class, task2Id)).isZero();

        // 4. 应用 AI 方案
        MvcResult applyRes = mockMvc.perform(post("/api/v1/plans/ai-apply")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"previewId\":\"" + previewId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode applied = objectMapper.readTree(applyRes.getResponse().getContentAsString()).path("data");
        String batchId = applied.path("batchId").asString();
        assertThat(batchId).isNotBlank();
        assertThat(applied.path("appliedCount").asInt()).isEqualTo(2);

        // 验证 T1 已成为 AI 来源并保留个性化理由；T2 因护栏降级为 RULE 且无假 AI 理由；固定课原封不动
        JsonNode appliedT1 = findByTaskId(applied.path("plans"), task1Id);
        assertThat(appliedT1.path("scheduleSource").asString()).isEqualTo("AI");
        assertThat(appliedT1.path("aiPlanReason").asString()).contains("中心图书馆");
        JsonNode appliedT2 = findByTaskId(applied.path("plans"), task2Id);
        assertThat(appliedT2.path("scheduleSource").asString()).isEqualTo("RULE");
        assertThat(appliedT2.path("aiPlanReason").isNull()).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, task2Id)).isEqualTo("SCHEDULED");

        // 可撤回状态查询应返回 available=true
        mockMvc.perform(get("/api/v1/plans/ai-rollback/latest")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(true))
                .andExpect(jsonPath("$.data.batchId").value(batchId));

        // 5. 一键撤回 AI 排程
        MvcResult rollbackRes = mockMvc.perform(post("/api/v1/plans/ai-rollback")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rolled = objectMapper.readTree(rollbackRes.getResponse().getContentAsString()).path("data");
        assertThat(rolled.path("restoredCount").asInt()).isEqualTo(2);

        // 验证 T1 恢复到 RULE 与原时间；T2 的 AI 新增块被移除且任务状态退回 CONFIRMED
        JsonNode restoredT1 = findByTaskId(rolled.path("plans"), task1Id);
        assertThat(restoredT1.path("scheduleSource").asString()).isEqualTo("RULE");
        assertThat(restoredT1.path("aiPlanReason").isNull()).isTrue();
        assertThat(OffsetDateTime.parse(restoredT1.path("start").asString()))
                .isEqualTo(OffsetDateTime.parse(originalTask1Start));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NULL",
                Integer.class, task2Id)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, task2Id)).isEqualTo("CONFIRMED");

        // 重复撤回返回 E3005
        mockMvc.perform(post("/api/v1/plans/ai-rollback")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("E3005"));

        // 6. 隐性反馈采集 + 撤销防污染 + 手动刷新排程习惯
        OffsetDateTime movedStart = tomorrow.plusHours(19).plusMinutes(15);
        OffsetDateTime movedEnd = movedStart.plusMinutes(25);
        MvcResult moveRes = mockMvc.perform(post("/api/v1/plans/" + restoredT1.path("id").asString() + "/move")
                        .param("start", movedStart.toString())
                        .param("end", movedEnd.toString())
                        .param("feedbackSource", "DRAG_MOVE")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(restoredT1.path("version").asInt())))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode moved = objectMapper.readTree(moveRes.getResponse().getContentAsString()).path("data");
        assertThat(moved.path("scheduleSource").asString()).isEqualTo("MANUAL");
        assertThat(moved.path("aiPlanReason").isNull()).isTrue();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM schedule_feedback_log WHERE user_id = ? AND action_type = 'DRAG_MOVE'",
                Integer.class, s.userId())).isEqualTo(1);

        // 模拟 5 秒撤销条点击撤销（UNDO_REVERT）→ 清除误操作日志
        MvcResult revertRes = mockMvc.perform(post("/api/v1/plans/" + moved.path("id").asString() + "/move")
                        .param("start", originalTask1Start)
                        .param("end", restoredT1.path("end").asString())
                        .param("feedbackSource", "UNDO_REVERT")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(moved.path("version").asInt())))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode reverted = objectMapper.readTree(revertRes.getResponse().getContentAsString()).path("data");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM schedule_feedback_log WHERE user_id = ?",
                Integer.class, s.userId())).isZero();

        // 再次做一次真实拉时长 + 完成任务
        mockMvc.perform(post("/api/v1/plans/" + reverted.path("id").asString() + "/move")
                        .param("start", originalTask1Start)
                        .param("end", OffsetDateTime.parse(originalTask1Start).plusMinutes(25).toString())
                        .param("feedbackSource", "RESIZE_DURATION")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(reverted.path("version").asInt())))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/tasks/" + task1Id + "/done")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM schedule_feedback_log WHERE user_id = ? AND action_type IN ('RESIZE_DURATION','TASK_DONE')",
                Integer.class, s.userId())).isEqualTo(2);

        // 手动触发刷新排程习惯，验证写入 UserProfileStore 并把反馈日志标记 summarized=true
        nextLlmJson.set(objectMapper.writeValueAsString(Map.of(
                "habits", List.of("归还类任务通常需要 25 分钟", "17:30–19:00 晚饭时段不排任务"),
                "summary", "根据你的调时长与完成记录更新了 2 条排程习惯")));

        mockMvc.perform(post("/api/v1/plans/habits/refresh")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.updated").value(true))
                .andExpect(jsonPath("$.data.learnedCount").value(2));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM schedule_feedback_log WHERE user_id = ? AND summarized = false",
                Integer.class, s.userId())).isZero();

        // 在 /api/v1/profile 可直接查到来源为 AI_LEARNED 的排程习惯
        mockMvc.perform(get("/api/v1/profile")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.entries[0].category").value("SCHEDULE_HABIT"))
                .andExpect(jsonPath("$.data.entries[0].source").value("AI_LEARNED"));
    }

    @Test
    void l0UserIsRejectedOnAllNewAiScheduleEndpoints() throws Exception {
        Session s = newSession();
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\",\"scope\":{},\"clientRequestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/plans/ai-preview")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(post("/api/v1/plans/ai-apply")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"previewId\":\"x\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(get("/api/v1/plans/ai-rollback/latest")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(post("/api/v1/plans/ai-rollback")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(get("/api/v1/plans/habits")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(post("/api/v1/plans/habits/refresh")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(post("/api/v1/plans/preview/refine")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"previewId\":\"x\",\"instruction\":\"重排\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
    }

    @Test
    void copilotMultiRoundRefineWithLockingMentionsConstraintsAndConflictEndToEnd() throws Exception {
        Session s = newSession();
        configureMockLlm(s);

        OffsetDateTime day1 = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS);
        OffsetDateTime day2 = day1.plusDays(1);
        UUID t1Id = seedTask(s.userId(), "取京东快递", "取件", null, null, day1.plusHours(21), "HOUR", "南门驿站", "CONFIRMED");
        UUID t2Id = seedTask(s.userId(), "预约体检", "预约", null, null, day2.plusHours(18), "HOUR", "校医院", "CONFIRMED");

        // Round 1: 生成前携带自然语言诉求 + @引用任务
        OffsetDateTime r1T1Start = day1.plusHours(10);
        OffsetDateTime r1T1End = r1T1Start.plusMinutes(20);
        OffsetDateTime r1T2Start = day1.plusHours(14).plusMinutes(30);
        OffsetDateTime r1T2End = r1T2Start.plusMinutes(40);
        nextLlmJson.set(objectMapper.writeValueAsString(Map.of(
                "summary", "首轮已为取件与体检安排合适时段",
                "reply", "已按你的要求优先安排好取件和预约体检。",
                "matched_habits", List.of("避开午休与晚饭"),
                "temp_constraints", List.of("尽量避开中午"),
                "assignments", List.of(
                        Map.of("task_ref", "T1", "slot_ref", "S1",
                                "start", r1T1Start.toString(), "end", r1T1End.toString(),
                                "ai_plan_reason", "上午顺路前往南门驿站取件"),
                        Map.of("task_ref", "T2", "slot_ref", "S2",
                                "start", r1T2Start.toString(), "end", r1T2End.toString(),
                                "ai_plan_reason", "午休后前往校医院办理体检")),
                "unscheduled", List.of())));

        MvcResult r1Res = mockMvc.perform(post("/api/v1/plans/preview")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "mode", "AI",
                                "instruction", "帮我把 @[预约体检] 和取件尽量避开中午",
                                "mentionedTaskIds", List.of(t2Id.toString())))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("AI"))
                .andExpect(jsonPath("$.data.reply").value("已按你的要求优先安排好取件和预约体检。"))
                .andExpect(jsonPath("$.data.tempConstraints[0]").value("尽量避开中午"))
                .andExpect(jsonPath("$.data.chatHistory.length()").value(1))
                .andReturn();
        String previewId = objectMapper.readTree(r1Res.getResponse().getContentAsString())
                .path("data").path("previewId").asString();
        assertThat(lastLlmRequestBody.get()).contains("mentioned_tasks");
        assertThat(lastLlmRequestBody.get()).contains("@[预约体检](T2)");

        // Round 2: 锁定 T1（取京东快递），要求将 T2（预约体检）挪到后天上午，并附长期习惯意愿
        // 注意：T1 锁定后被移出 flexible_tasks，因此解锁池中仅剩 T2，其 task_ref 为 T1！
        OffsetDateTime r2T2Start = day2.plusHours(9);
        OffsetDateTime r2T2End = r2T2Start.plusMinutes(40);
        nextLlmJson.set(objectMapper.writeValueAsString(Map.of(
                "summary", "保留已锁定的取件不动，已将预约体检挪至后天上午",
                "reply", "已保留「取京东快递」不动，并将「预约体检」调整至后天 09:00–09:40。",
                "matched_habits", List.of("保留已锁定项"),
                "temp_constraints", List.of("尽量避开中午", "预约体检放后天上午"),
                "suggested_habit", "以后每周三晚上不安排弹性杂事",
                "conflicts", List.of(),
                "assignments", List.of(
                        Map.of("task_ref", "T1", "slot_ref", "S1",
                                "start", r2T2Start.toString(), "end", r2T2End.toString(),
                                "ai_plan_reason", "按对话要求移至后天上午宽裕时段办理体检")),
                "unscheduled", List.of())));

        MvcResult r2Res = mockMvc.perform(post("/api/v1/plans/preview/refine")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "previewId", previewId,
                                "instruction", "把 @[预约体检] 改到后天上午，以后每周三晚上别排杂事",
                                "lockedTaskIds", List.of(t1Id.toString()),
                                "activeTempConstraints", List.of("尽量避开中午"),
                                "mentionedTaskIds", List.of(t2Id.toString())))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.previewId").value(previewId))
                .andExpect(jsonPath("$.data.suggestedLongTermHabit").value("以后每周三晚上不安排弹性杂事"))
                .andExpect(jsonPath("$.data.tempConstraints.length()").value(2))
                .andExpect(jsonPath("$.data.lockedTaskIds[0]").value(t1Id.toString()))
                .andExpect(jsonPath("$.data.changedTaskIds.length()").value(1))
                .andExpect(jsonPath("$.data.changedTaskIds[0]").value(t2Id.toString()))
                .andExpect(jsonPath("$.data.chatHistory.length()").value(2))
                .andReturn();

        // 验证发送给模型的请求中：T1 已并入 fixed_events 且标有 locked_by_user:true
        assertThat(lastLlmRequestBody.get()).contains("locked_by_user");
        assertThat(lastLlmRequestBody.get()).contains("refine_mode");

        // 验证返回清单中 T1 原封不动、T2 更新至后天上午
        JsonNode r2Items = objectMapper.readTree(r2Res.getResponse().getContentAsString()).path("data").path("items");
        assertThat(r2Items).hasSize(2);
        assertThat(OffsetDateTime.parse(findByTaskId(r2Items, t1Id).path("newStart").asString())).isEqualTo(r1T1Start);
        assertThat(OffsetDateTime.parse(findByTaskId(r2Items, t2Id).path("newStart").asString())).isEqualTo(r2T2Start);

        // Round 3: 冲突微调（AI 声明冲突并把解锁的 T2 放入 unscheduled，护栏不得强行塞回）
        nextLlmJson.set(objectMapper.writeValueAsString(Map.of(
                "summary", "保留锁定取件，预约体检与临时要求冲突暂未排入",
                "reply", "「预约体检」与「今明后三天全空出」冲突，已暂留待定，建议取消该约束。",
                "matched_habits", List.of("冲突不硬塞"),
                "temp_constraints", List.of("今明后三天全空出"),
                "conflicts", List.of("「预约体检」截止在后天 18:00，与「今明后三天全空出」冲突"),
                "assignments", List.of(),
                "unscheduled", List.of(Map.of("task_ref", "T1", "reason", "与「今明后三天全空出」冲突")))));

        mockMvc.perform(post("/api/v1/plans/preview/refine")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "previewId", previewId,
                                "instruction", "今明后三天都空出来",
                                "lockedTaskIds", List.of(t1Id.toString()),
                                "activeTempConstraints", List.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.conflicts.length()").value(1))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].taskId").value(t1Id.toString()))
                .andExpect(jsonPath("$.data.unscheduled.length()").value(1))
                .andExpect(jsonPath("$.data.unscheduled[0].taskId").value(t2Id.toString()));

        // Apply: 用同一个 previewId 落库（仅提交合法且保留在预览中的 T1）
        mockMvc.perform(post("/api/v1/plans/apply")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"previewId\":\"" + previewId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.appliedCount").value(1))
                .andExpect(jsonPath("$.data.plans[0].taskId").value(t1Id.toString()));
    }

    @Test
    void unlockedFixedTaskFlowsThroughAiPreviewRefineApplyAndRollback() throws Exception {
        Session s = newSession();
        configureMockLlm(s);

        OffsetDateTime tomorrow = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS);
        OffsetDateTime origStart = tomorrow.plusHours(14);
        OffsetDateTime origEnd = tomorrow.plusHours(15).plusMinutes(40); // 100 分钟
        UUID fixedClassId = seedTask(s.userId(), "软件工程研讨", "约定",
                origStart, origEnd, null, "MINUTE", "中心教学楼204", "CONFIRMED");

        // 先通过规则排程落地原固定块
        mockMvc.perform(post("/api/v1/plans/replan")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk());

        // Round 1: AI 预览携带 unlockedFixedTaskIds，将 100 分钟固定日程挪到上午 09:00–10:40
        OffsetDateTime r1Start = tomorrow.plusHours(9);
        OffsetDateTime r1End = r1Start.plusMinutes(100);
        nextLlmJson.set(objectMapper.writeValueAsString(Map.of(
                "summary", "已将临时解锁的软件工程研讨挪至明天上午",
                "reply", "已按要求将「软件工程研讨」挪至明天 09:00–10:40，完整保留 100 分钟时长。",
                "matched_habits", List.of("临时解锁改期"),
                "temp_constraints", List.of("软件工程研讨改到上午"),
                "conflicts", List.of(),
                "assignments", List.of(Map.of(
                        "task_ref", "T1",
                        "slot_ref", "S1",
                        "start", r1Start.toString(),
                        "end", r1End.toString(),
                        "ai_plan_reason", "你临时解锁了该研讨会，挪至明天上午空档并完整保留 100 分钟")),
                "unscheduled", List.of())));

        OffsetDateTime rangeFrom = tomorrow.plusHours(8);
        OffsetDateTime rangeTo = tomorrow.plusDays(2).plusHours(22);
        MvcResult r1Res = mockMvc.perform(post("/api/v1/plans/preview")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "mode", "AI",
                                "from", rangeFrom.toString(),
                                "to", rangeTo.toString(),
                                "instruction", "把软件工程研讨挪到上午",
                                "unlockedFixedTaskIds", List.of(fixedClassId.toString())))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].taskId").value(fixedClassId.toString()))
                .andExpect(jsonPath("$.data.items[0].scheduleSource").value("AI"))
                .andReturn();
        String previewId = objectMapper.readTree(r1Res.getResponse().getContentAsString())
                .path("data").path("previewId").asString();
        assertThat(previewId).isNotBlank();

        // 核验发给 LLM 的上下文：该任务在 flexible_tasks 中（而非 fixed_events），带 unlocked_from_fixed=true 且保留 100 分钟时长
        String llmPromptR1 = lastLlmRequestBody.get();
        assertThat(llmPromptR1).contains("\\\"unlocked_from_fixed\\\":true");
        assertThat(llmPromptR1).contains("\\\"default_duration_min\\\":100");
        assertThat(llmPromptR1).contains("\\\"fixed_events\\\":[]");

        // Round 2: 多轮微调 /preview/refine 自动复用缓存中的 unlockedFixedTaskIds，再次挪至下午 15:45–17:25
        OffsetDateTime r2Start = tomorrow.plusHours(15).plusMinutes(45);
        OffsetDateTime r2End = r2Start.plusMinutes(100);
        nextLlmJson.set(objectMapper.writeValueAsString(Map.of(
                "summary", "已将软件工程研讨微调至明天下午 15:45–17:25",
                "reply", "已按要求将「软件工程研讨」改到明天 15:45–17:25，避开晚饭时段。",
                "matched_habits", List.of("避开晚饭时段"),
                "temp_constraints", List.of("软件工程研讨改到下午"),
                "conflicts", List.of(),
                "assignments", List.of(Map.of(
                        "task_ref", "T1",
                        "slot_ref", "S2",
                        "start", r2Start.toString(),
                        "end", r2End.toString(),
                        "ai_plan_reason", "按本轮微调移至明天下午 15:45–17:25，避开 17:30 晚饭时段")),
                "unscheduled", List.of())));

        mockMvc.perform(post("/api/v1/plans/preview/refine")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "previewId", previewId,
                                "instruction", "改到下午晚饭前",
                                "lockedTaskIds", List.of(),
                                "activeTempConstraints", List.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].taskId").value(fixedClassId.toString()))
                .andExpect(jsonPath("$.data.items[0].scheduleSource").value("AI"))
                .andExpect(jsonPath("$.data.changedTaskIds[0]").value(fixedClassId.toString()));

        // Apply: 事务应用新时段并写入快照
        mockMvc.perform(post("/api/v1/plans/apply")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"previewId\":\"" + previewId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.appliedCount").value(1))
                .andExpect(jsonPath("$.data.plans[0].scheduleSource").value("AI"));

        OffsetDateTime dbStartAfterApply = jdbcTemplate.queryForObject(
                "SELECT start_at FROM plan WHERE task_id = ? AND superseded_by IS NULL",
                OffsetDateTime.class, fixedClassId);
        assertThat(dbStartAfterApply.toInstant()).isEqualTo(r2Start.toInstant());

        // Rollback: 一键撤回恢复原 14:00–15:40
        mockMvc.perform(post("/api/v1/plans/rollback")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.restoredCount").value(1));

        OffsetDateTime dbStartAfterRollback = jdbcTemplate.queryForObject(
                "SELECT start_at FROM plan WHERE task_id = ? AND superseded_by IS NULL",
                OffsetDateTime.class, fixedClassId);
        assertThat(dbStartAfterRollback.toInstant()).isEqualTo(origStart.toInstant());
    }

    private void configureMockLlm(Session s) throws Exception {
        String baseUrl = "http://127.0.0.1:" + mockLlmServer.getAddress().getPort() + "/v1";
        String body = objectMapper.writeValueAsString(Map.of(
                "enabled", true,
                "provider", "custom",
                "baseUrl", baseUrl,
                "model", "mock-plan-llm",
                "apiKey", "sk-test-123456",
                "temperature", 0.0,
                "maxOutputTokens", 2048,
                "jsonMode", true));
        mockMvc.perform(put("/api/v1/llm/config")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    private static JsonNode findByTaskId(JsonNode array, UUID taskId) {
        for (JsonNode n : array) {
            if (taskId.toString().equals(n.path("taskId").asString())) {
                return n;
            }
        }
        throw new AssertionError("Plan not found for taskId=" + taskId + " in " + array);
    }

    private UUID seedTask(UUID userId,
                          String title,
                          String typeDb,
                          OffsetDateTime ws,
                          OffsetDateTime we,
                          OffsetDateTime ddl,
                          String prec,
                          String placeText,
                          String status) {
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, title, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, window_start, window_end, deadline, time_precision, place_text, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0.90, ?, '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId, title, typeDb, ws, we, ddl, prec, placeText, status);
        tasks.add(taskId);
        fragments.add(fragmentId);
        return taskId;
    }

    private Session newSession() throws Exception {
        String phone = "136" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-ai-plan\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult me = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());
        return new Session(token, userId);
    }

    private record Session(String accessToken, UUID userId) {
    }
}
