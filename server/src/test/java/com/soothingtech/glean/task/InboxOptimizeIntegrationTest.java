package com.soothingtech.glean.task;

import com.soothingtech.glean.task.ai.AiPreviewStore;
import com.soothingtech.glean.task.app.TaskSkeletonService;
import com.soothingtech.glean.task.domain.AiOptimizeStatus;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.extract.PlaceMatch;
import com.soothingtech.glean.task.extract.TimePrecision;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 待办信箱 AI 优化端到端集成测试：
 * 1) 未配置大模型时返回 E2007 引导配置；
 * 2) 单条手动 AI 优化 → 异步落库 + 硬校验补回丢失凭证 + Inbox 投影 + DONE 防重 + 一键还原原文；
 * 3) 批量 AI 优化自动跳过 DONE 条目；
 * 4) 三档模式联动：保守模式 0 自动消耗；平衡模式 B1 精修标题后自动入程、极简短标题直接跳过省 Token。
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "glean.task.extract.local-config-enabled=true",
        "glean.task.extract.config-dir=target/test-inbox-optimize-llm",
        "glean.task.extract.timeout-ms=5000"
})
class InboxOptimizeIntegrationTest {

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        TestSuiteIsolation.register(registry);
    }

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TaskSkeletonService skeletonService;

    @Autowired
    private AiPreviewStore aiPreviewStore;

    private MockMvc mockMvc;
    private HttpServer mockLlmServer;
    private AtomicInteger llmCallCount;
    private AtomicReference<String> llmReplyContent;

    @BeforeEach
    void setUp() throws Exception {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        this.llmCallCount = new AtomicInteger();
        OffsetDateTime tomorrow = OffsetDateTime.now(ZoneOffset.ofHours(8))
                .plusDays(1).withHour(20).withMinute(0).withSecond(0).withNano(0);
        this.llmReplyContent = new AtomicReference<>(objectMapper.writeValueAsString(Map.of(
                "title", "取中通快递",
                "task_form", "DEADLINE",
                "category", "PICKUP",
                "deadline", tomorrow.toString(),
                "time_precision", "MINUTE",
                "place", "南门菜鸟驿站",
                "note", "中通快递，尽快领取",
                "confidence", Map.of("overall", 0.94, "type", 0.96, "title", 0.95, "time", 0.94, "place", 0.92),
                "inferred_from_profile", List.of(),
                "optimize_reason", "去除通知客套语并提炼快递标题")));
        this.mockLlmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.mockLlmServer.createContext("/v1/chat/completions", exchange -> {
            llmCallCount.incrementAndGet();
            String resp = objectMapper.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("content", llmReplyContent.get())))));
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        this.mockLlmServer.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mockLlmServer != null) {
            mockLlmServer.stop(0);
        }
        FileSystemUtils.deleteRecursively(Path.of("target/test-inbox-optimize-llm"));
    }

    @Test
    void manualOptimizeGuardrailIdempotencyBatchAndRestoreFlow() throws Exception {
        Session s = newSession();
        String auth = "Bearer " + s.accessToken();

        // 准备一条规则抽取待办（含取件码 5-2-4088 与自定义发件人身份）
        UUID fragId = seedFragment(s.userId(), "【菜鸟驿站】同学你好，中通快递已到，明晚20:00前凭取件码 5-2-4088 领取");
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, sender_label, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '【菜鸟驿站】同学你好，中通快递已到', '取件', 0.72, 'PENDING_CONFIRM', '{}'::jsonb, '菜鸟驿站', 0, now(), now())",
                taskId, s.userId(), fragId);

        // 1. 未配置大模型时触发单条优化 → 返回 E2007
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/ai-optimize").header("Authorization", auth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("E2007"));

        // 2. 配置本地模拟大模型
        configureLocalLlm(auth);

        // 3. 触发单条手动优化 → 秒返 PENDING，异步完成后变 DONE
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/ai-optimize").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.aiOptimizeStatus").value("PENDING"));

        waitForOptimizeStatus(taskId, AiOptimizeStatus.DONE, 5000);
        assertThat(llmCallCount.get()).isEqualTo(1);

        // 4. 校验收件箱投影：标题精修、AI 漏掉的取件码 5-2-4088 被硬护栏强补进备注、发件人身份只读未变、支持一键还原
        MvcResult inboxRes = mockMvc.perform(get("/api/v1/views/inbox").header("Authorization", auth))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode item = findByTaskId(
                objectMapper.readTree(inboxRes.getResponse().getContentAsString()).path("data").path("items"),
                taskId);
        assertThat(item).isNotNull();
        assertThat(item.path("title").asString()).isEqualTo("取中通快递");
        assertThat(item.path("note").asString()).contains("5-2-4088");
        assertThat(item.path("senderLabel").asString()).isEqualTo("菜鸟驿站");
        assertThat(item.path("aiOptimizeStatus").asString()).isEqualTo("DONE");
        assertThat(item.path("aiOptimizeReason").asString()).isEqualTo("去除通知客套语并提炼快递标题");
        assertThat(item.path("canRestoreOriginal").asBoolean()).isTrue();

        // 5. DONE 防重：再次单条点击或批量提交均不重复调用模型
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/ai-optimize").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alreadyOptimized").value(true));

        UUID secondFrag = seedFragment(s.userId(), "明晚8点前把宿舍电费交一下，记得充100块");
        UUID secondTask = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '明晚8点前把宿舍电费交一下', '缴费', 0.70, 'PENDING_CONFIRM', '{}'::jsonb, 0, now(), now())",
                secondTask, s.userId(), secondFrag);

        mockMvc.perform(post("/api/v1/tasks/batch/ai-optimize")
                        .header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("taskIds", List.of(taskId, secondTask)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.acceptedCount").value(1))
                .andExpect(jsonPath("$.data.skippedCount").value(1));

        waitForOptimizeStatus(secondTask, AiOptimizeStatus.DONE, 5000);
        assertThat(llmCallCount.get()).isEqualTo(2);

        // 6. 一键还原原文：恢复规则标题与备注、清空快照并重置状态为 NONE
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/ai-restore").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("【菜鸟驿站】同学你好，中通快递已到"))
                .andExpect(jsonPath("$.data.aiOptimizeStatus").value("NONE"))
                .andExpect(jsonPath("$.data.canRestoreOriginal").value(false));
    }

    @Test
    void conservativeZeroAutoAndBalancedB1TitleRefineBeforeAutoConfirm() throws Exception {
        Session s = newSession();
        String auth = "Bearer " + s.accessToken();
        configureLocalLlm(auth);

        // 1. 保守模式：0 自动消耗（归还示波器）
        setAutoMode(auth, "CONSERVATIVE");
        String conservativeText = "助教提醒：明晚20:00前把借的示波器还回实验室";
        UUID frag1 = seedFragment(s.userId(), conservativeText);
        assertThat(skeletonService.createSkeleton(
                s.userId(), frag1, "MANUAL", conservativeText, "fp:c1:" + frag1,
                OffsetDateTime.now(ZoneOffset.ofHours(8)))).isTrue();
        Map<String, Object> row1 = jdbcTemplate.queryForMap(
                "SELECT status, ai_optimize_status FROM task WHERE source_message_id = ?", frag1);
        assertThat(row1.get("status")).isEqualTo(TaskStatus.PENDING_CONFIRM.code());
        assertThat(row1.get("ai_optimize_status")).isEqualTo(AiOptimizeStatus.NONE.code());
        assertThat(llmCallCount.get()).isZero();

        // 2. 平衡模式 B1（无条件精修）：即使是短标题自动入程事项，也先经 AI 精修标题后再写入日程
        setAutoMode(auth, "BALANCED");
        OffsetDateTime tomorrowAfternoon = OffsetDateTime.now(ZoneOffset.ofHours(8))
                .plusDays(1).withHour(15).withMinute(0).withSecond(0).withNano(0);
        llmReplyContent.set(objectMapper.writeValueAsString(Map.ofEntries(
                Map.entry("title", "缴纳宿舍电费"),
                Map.entry("task_form", "DEADLINE"),
                Map.entry("category", "PAYMENT"),
                Map.entry("deadline", tomorrowAfternoon.toString()),
                Map.entry("time_precision", "MINUTE"),
                Map.entry("place", "校园一卡通"),
                Map.entry("note", "按时缴费"),
                Map.entry("confidence", Map.of("overall", 0.94, "type", 0.96, "title", 0.95, "time", 0.95, "place", 0.90)),
                Map.entry("inferred_from_profile", List.of()),
                Map.entry("optimize_reason", "自动入程前精修短标题"))));
        String shortText = "明天下午三点交电费";
        UUID fragShort = seedFragment(s.userId(), shortText);
        assertThat(skeletonService.createSkeleton(
                s.userId(), fragShort, "MANUAL", shortText, "fp:b1s:" + fragShort,
                OffsetDateTime.now(ZoneOffset.ofHours(8)))).isTrue();
        UUID shortTaskId = jdbcTemplate.queryForObject(
                "SELECT id FROM task WHERE source_message_id = ?", UUID.class, fragShort);
        waitForOptimizeStatus(shortTaskId, AiOptimizeStatus.DONE, 5000);
        Map<String, Object> rowShort = jdbcTemplate.queryForMap(
                "SELECT title, status, ai_optimize_status FROM task WHERE id = ?", shortTaskId);
        assertThat(rowShort.get("title")).isEqualTo("缴纳宿舍电费");
        assertThat(rowShort.get("status")).isEqualTo(TaskStatus.CONFIRMED.code());
        assertThat(rowShort.get("ai_optimize_status")).isEqualTo(AiOptimizeStatus.DONE.code());
        assertThat(llmCallCount.get()).isEqualTo(1);

        // 3. 平衡模式 B1 + 采集页「AI处理 → 提交采集」未手改标题回归用例：
        //    复现「借阅到期提醒：请于明天 17:00 前到中心图书馆归还《英语六级全攻略》」直接提交的场景，
        //    确认不再被 PREVIEW_REUSED 旁路，必须先精修标题后再写入日程 CONFIRMED
        OffsetDateTime tomorrow5pm = OffsetDateTime.now(ZoneOffset.ofHours(8))
                .plusDays(1).withHour(17).withMinute(0).withSecond(0).withNano(0);
        String libraryText = "借阅到期提醒：请于明天 17:00 前到中心图书馆归还《英语六级全攻略》";
        Draft previewRawDraft = new Draft(
                TaskType.RETURN,
                libraryText,
                Map.of(),
                Map.of("c_type", 1.0, "c_title", 1.0, "c_time", 1.0, "c_place", 0.9),
                null,
                false,
                null,
                null,
                tomorrow5pm,
                TimePrecision.MINUTE,
                null,
                null,
                new PlaceMatch(null, null, List.of(), 0.9, Map.of("text", "中心图书馆"), PlaceMatch.MatchKind.MISS));
        String previewId = aiPreviewStore.save(s.userId(), libraryText, previewRawDraft, true, "extract/v1@mock");

        llmReplyContent.set(objectMapper.writeValueAsString(Map.ofEntries(
                Map.entry("title", "归还《英语六级全攻略》"),
                Map.entry("task_form", "DEADLINE"),
                Map.entry("category", "RETURN"),
                Map.entry("deadline", tomorrow5pm.toString()),
                Map.entry("time_precision", "MINUTE"),
                Map.entry("place", "中心图书馆"),
                Map.entry("note", "借阅到期提醒，17:00前归还"),
                Map.entry("confidence", Map.of("overall", 0.96, "type", 0.98, "title", 0.96, "time", 0.96, "place", 0.95)),
                Map.entry("inferred_from_profile", List.of()),
                Map.entry("optimize_reason", "去除借阅提醒前缀，精炼图书归还标题"))));
        UUID fragLib = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, ?::jsonb, now(), now())",
                fragLib, s.userId(), libraryText, "fp:b1lib:" + fragLib,
                objectMapper.writeValueAsString(Map.of(
                        "aiPreviewId", previewId,
                        "aiPreviewOverride", Map.of(
                                "title", libraryText,
                                "type", "RETURN",
                                "deadline", tomorrow5pm.toString(),
                                "timePrecision", "MINUTE",
                                "place", "中心图书馆"))));
        assertThat(skeletonService.createSkeleton(
                s.userId(), fragLib, "MANUAL", libraryText, "fp:b1lib:" + fragLib,
                OffsetDateTime.now(ZoneOffset.ofHours(8)))).isTrue();

        UUID libTaskId = jdbcTemplate.queryForObject(
                "SELECT id FROM task WHERE source_message_id = ?", UUID.class, fragLib);
        waitForOptimizeStatus(libTaskId, AiOptimizeStatus.DONE, 5000);

        Map<String, Object> rowLib = jdbcTemplate.queryForMap(
                "SELECT title, status, ai_optimize_status FROM task WHERE id = ?", libTaskId);
        assertThat(rowLib.get("title")).isEqualTo("归还《英语六级全攻略》");
        assertThat(rowLib.get("status")).isEqualTo(TaskStatus.CONFIRMED.code());
        assertThat(rowLib.get("ai_optimize_status")).isEqualTo(AiOptimizeStatus.DONE.code());
        assertThat(llmCallCount.get()).isEqualTo(2);

        // 4. 全自动模式（AGGRESSIVE）：全量托管自动 AI 优化并按中高置信自动入程
        setAutoMode(auth, "AGGRESSIVE");
        OffsetDateTime dayAfter = OffsetDateTime.now(ZoneOffset.ofHours(8))
                .plusDays(2).withHour(14).withMinute(30).withSecond(0).withNano(0);
        llmReplyContent.set(objectMapper.writeValueAsString(Map.ofEntries(
                Map.entry("title", "参加软工中期预演会 (834-920-115)"),
                Map.entry("task_form", "SCHEDULE"),
                Map.entry("category", "APPOINTMENT"),
                Map.entry("window_start", dayAfter.toString()),
                Map.entry("window_end", dayAfter.plusMinutes(90).toString()),
                Map.entry("time_precision", "MINUTE"),
                Map.entry("place", "腾讯会议"),
                Map.entry("note", "会议号：834-920-115"),
                Map.entry("confidence", Map.of("overall", 0.93, "type", 0.94, "title", 0.95, "time", 0.94, "place", 0.92)),
                Map.entry("inferred_from_profile", List.of()),
                Map.entry("optimize_reason", "全自动模式精修会议日程并收纳会议号"))));
        String aggText = "@全体成员 后天下午2点半到4点开软工预演会，腾讯会议号 834-920-115";
        UUID fragAgg = seedFragment(s.userId(), aggText);
        assertThat(skeletonService.createSkeleton(
                s.userId(), fragAgg, "MANUAL", aggText, "fp:agg:" + fragAgg,
                OffsetDateTime.now(ZoneOffset.ofHours(8)))).isTrue();
        UUID aggTaskId = jdbcTemplate.queryForObject(
                "SELECT id FROM task WHERE source_message_id = ?", UUID.class, fragAgg);
        waitForOptimizeStatus(aggTaskId, AiOptimizeStatus.DONE, 5000);
        Map<String, Object> rowAgg = jdbcTemplate.queryForMap(
                "SELECT title, status, ai_optimize_status, note FROM task WHERE id = ?", aggTaskId);
        assertThat(rowAgg.get("title")).isEqualTo("参加软工中期预演会 (834-920-115)");
        assertThat(rowAgg.get("status")).isEqualTo(TaskStatus.SCHEDULED.code());
        assertThat(rowAgg.get("ai_optimize_status")).isEqualTo(AiOptimizeStatus.DONE.code());
        assertThat(String.valueOf(rowAgg.get("note"))).contains("834-920-115");
        assertThat(llmCallCount.get()).isEqualTo(3);
    }

    @Test
    void crossDayAndNextWeekScheduleTasksAutoPlacePlanBlocksAndRemainVisibleInWeekView() throws Exception {
        Session s = newSession();
        String auth = "Bearer " + s.accessToken();
        configureLocalLlm(auth);
        setAutoMode(auth, "BALANCED");

        OffsetDateTime baseDay = OffsetDateTime.now(ZoneOffset.ofHours(8))
                .withHour(0).withMinute(0).withSecond(0).withNano(0);
        // 1. 明天 09:00-09:30（30 分钟 APPOINTMENT 日程，deadline 为空）
        OffsetDateTime tomorrow9am = baseDay.plusDays(1).withHour(9).withMinute(0);
        llmReplyContent.set(objectMapper.writeValueAsString(Map.ofEntries(
                Map.entry("title", "参加校园定向期末考试"),
                Map.entry("task_form", "SCHEDULE"),
                Map.entry("category", "APPOINTMENT"),
                Map.entry("window_start", tomorrow9am.toString()),
                Map.entry("window_end", tomorrow9am.plusMinutes(30).toString()),
                Map.entry("time_precision", "MINUTE"),
                Map.entry("place", "南区田径场"),
                Map.entry("note", "携带学生证"),
                Map.entry("confidence", Map.of("overall", 0.95, "type", 0.96, "title", 0.96, "time", 0.96, "place", 0.92)),
                Map.entry("inferred_from_profile", List.of()),
                Map.entry("optimize_reason", "精炼考试日程标题并固定时段"))));

        String examText = "教务通知：请于明天上午9:00到南区田径场参加校园定向期末考试，记得携带学生证";
        UUID fragExam = seedFragment(s.userId(), examText);
        assertThat(skeletonService.createSkeleton(
                s.userId(), fragExam, "MANUAL", examText, "fp:exam:" + fragExam,
                OffsetDateTime.now(ZoneOffset.ofHours(8)))).isTrue();
        UUID examTaskId = jdbcTemplate.queryForObject(
                "SELECT id FROM task WHERE source_message_id = ?", UUID.class, fragExam);
        waitForOptimizeStatus(examTaskId, AiOptimizeStatus.DONE, 5000);

        // 2. 下周（+8 天）10:00-10:30（跨周 30 分钟 APPOINTMENT 实验日程，deadline 为空）
        OffsetDateTime nextWeek10am = baseDay.plusDays(8).withHour(10).withMinute(0);
        llmReplyContent.set(objectMapper.writeValueAsString(Map.ofEntries(
                Map.entry("title", "做软件架构平台实验"),
                Map.entry("task_form", "SCHEDULE"),
                Map.entry("category", "APPOINTMENT"),
                Map.entry("window_start", nextWeek10am.toString()),
                Map.entry("window_end", nextWeek10am.plusMinutes(30).toString()),
                Map.entry("time_precision", "MINUTE"),
                Map.entry("place", "计算中心B302"),
                Map.entry("note", "提前启动Docker环境"),
                Map.entry("confidence", Map.of("overall", 0.94, "type", 0.95, "title", 0.95, "time", 0.95, "place", 0.90)),
                Map.entry("inferred_from_profile", List.of()),
                Map.entry("optimize_reason", "精炼实验课日程标题"))));

        String labText = "课程提醒：下周同一时间上午10:00去计算中心B302做软件架构平台实验";
        UUID fragLab = seedFragment(s.userId(), labText);
        assertThat(skeletonService.createSkeleton(
                s.userId(), fragLab, "MANUAL", labText, "fp:lab:" + fragLab,
                OffsetDateTime.now(ZoneOffset.ofHours(8)))).isTrue();
        UUID labTaskId = jdbcTemplate.queryForObject(
                "SELECT id FROM task WHERE source_message_id = ?", UUID.class, fragLab);
        waitForOptimizeStatus(labTaskId, AiOptimizeStatus.DONE, 5000);

        // 断言：无需手动点击「重新排程」，两条 SCHEDULE 任务均已立即推进至 SCHEDULED（已排程）
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM task WHERE id = ?", String.class, examTaskId))
                .isEqualTo(TaskStatus.SCHEDULED.code());
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM task WHERE id = ?", String.class, labTaskId))
                .isEqualTo(TaskStatus.SCHEDULED.code());

        // 断言：周视图查询（明天所在周 & 下周所在周）均能立即查到对应 30 分钟排程块
        MvcResult tomorrowWeekRes = mockMvc.perform(get("/api/v1/plans")
                        .header("Authorization", auth)
                        .param("from", baseDay.plusDays(1).toString())
                        .param("to", baseDay.plusDays(8).toString()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode tomorrowWeekPlans = objectMapper.readTree(tomorrowWeekRes.getResponse().getContentAsString()).path("data");
        JsonNode examPlan = findByTaskId(tomorrowWeekPlans, examTaskId);
        assertThat(examPlan).as("明天周视图应立即显示期末考试排程块").isNotNull();
        assertThat(examPlan.path("title").asString()).isEqualTo("参加校园定向期末考试");
        assertThat(OffsetDateTime.parse(examPlan.path("start").asString())).isEqualTo(tomorrow9am);
        assertThat(OffsetDateTime.parse(examPlan.path("end").asString())).isEqualTo(tomorrow9am.plusMinutes(30));
        assertThat(examPlan.path("taskStatus").asString()).isEqualTo("SCHEDULED");

        MvcResult nextWeekRes = mockMvc.perform(get("/api/v1/plans")
                        .header("Authorization", auth)
                        .param("from", baseDay.plusDays(8).toString())
                        .param("to", baseDay.plusDays(15).toString()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode nextWeekPlans = objectMapper.readTree(nextWeekRes.getResponse().getContentAsString()).path("data");
        JsonNode labPlan = findByTaskId(nextWeekPlans, labTaskId);
        assertThat(labPlan).as("下周视图应立即显示软件架构实验排程块").isNotNull();
        assertThat(labPlan.path("title").asString()).isEqualTo("做软件架构平台实验");
        assertThat(OffsetDateTime.parse(labPlan.path("start").asString())).isEqualTo(nextWeek10am);
        assertThat(OffsetDateTime.parse(labPlan.path("end").asString())).isEqualTo(nextWeek10am.plusMinutes(30));

        // 断言：在未来周视图再次点击「重新排程」，30 分钟 APPOINTMENT 日程不会被 60 分钟默认时长误删，依旧保留原时段
        mockMvc.perform(post("/api/v1/plans/replan")
                        .header("Authorization", auth)
                        .param("from", baseDay.plusDays(8).toString())
                        .param("to", baseDay.plusDays(15).toString()))
                .andExpect(status().isOk());

        MvcResult afterReplanRes = mockMvc.perform(get("/api/v1/plans")
                        .header("Authorization", auth)
                        .param("from", baseDay.plusDays(1).toString())
                        .param("to", baseDay.plusDays(15).toString()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode afterReplanPlans = objectMapper.readTree(afterReplanRes.getResponse().getContentAsString()).path("data");
        assertThat(findByTaskId(afterReplanPlans, examTaskId)).isNotNull();
        assertThat(findByTaskId(afterReplanPlans, labTaskId)).isNotNull();
    }

    private void configureLocalLlm(String auth) throws Exception {
        String baseUrl = "http://127.0.0.1:" + mockLlmServer.getAddress().getPort() + "/v1";
        String body = objectMapper.writeValueAsString(Map.of(
                "enabled", true,
                "provider", "custom",
                "baseUrl", baseUrl,
                "model", "mock-opt-model",
                "apiKey", "sk-mock-key",
                "temperature", 0.0,
                "maxOutputTokens", 2048,
                "jsonMode", true));
        mockMvc.perform(put("/api/v1/llm/config")
                        .header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    private void setAutoMode(String auth, String mode) throws Exception {
        mockMvc.perform(put("/api/v1/consent/auto-schedule")
                        .header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"" + mode + "\"}"))
                .andExpect(status().isOk());
    }

    private void waitForOptimizeStatus(UUID taskId, AiOptimizeStatus expected, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String cur = jdbcTemplate.queryForObject(
                    "SELECT ai_optimize_status FROM task WHERE id = ?", String.class, taskId);
            if (expected.code().equals(cur)) {
                return;
            }
            Thread.sleep(50);
        }
        String finalStatus = jdbcTemplate.queryForObject(
                "SELECT ai_optimize_status FROM task WHERE id = ?", String.class, taskId);
        assertThat(finalStatus).isEqualTo(expected.code());
    }

    private UUID seedFragment(UUID userId, String text) {
        UUID fragId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragId, userId, text, "fp:opt:" + fragId);
        return fragId;
    }

    private static JsonNode findByTaskId(JsonNode items, UUID taskId) {
        for (JsonNode node : items) {
            if (taskId.toString().equals(node.path("taskId").asString())) {
                return node;
            }
        }
        return null;
    }

    private Session newSession() throws Exception {
        String phone = "137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-ai-opt\",\"platform\":\"Web\"}"))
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
