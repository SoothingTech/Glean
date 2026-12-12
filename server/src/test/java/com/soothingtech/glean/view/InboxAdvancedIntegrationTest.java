package com.soothingtech.glean.view;

import com.soothingtech.glean.task.TestSuiteIsolation;
import com.soothingtech.glean.task.app.TaskSkeletonService;
import com.soothingtech.glean.task.domain.TaskStatus;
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

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P4–P6 综合集成测试：
 * 1) P4：仅对日程形态（有时间区间）预警精确日程冲突并给出空闲顺延建议，纯截止任务不误报；
 * 2) P5：history?kind=AUTO 与 HANDLED 严格区分，reopen 可将已确认/已忽略任务撤回/恢复至 PENDING_CONFIRM；
 * 3) P6：多渠道相似消息直接挂载到主任务并补全缺失时间，mergedCount/mergedSources 包含主任务原始消息。
 */
@SpringBootTest
@ActiveProfiles("test")
class InboxAdvancedIntegrationTest {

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

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void p4ConflictWarningAppliesOnlyToSchedulesNotDeadlines() throws Exception {
        Session s = newSession();
        LocalDate tomorrow = LocalDate.now(ZoneOffset.ofHours(8)).plusDays(1);
        OffsetDateTime planStart = tomorrow.atTime(14, 0).atOffset(ZoneOffset.ofHours(8));
        OffsetDateTime planEnd = tomorrow.atTime(15, 40).atOffset(ZoneOffset.ofHours(8));

        // 1. 已有日程「操作系统原理」14:00-15:40
        UUID existingFrag = seedFragment(s.userId(), "QQ", "操作系统原理", "教务处", "课程通知群");
        UUID existingTask = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, window_start, window_end, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '操作系统原理', '约定', ?, ?, 0.95, 'SCHEDULED', '{}'::jsonb, 0, now(), now())",
                existingTask, s.userId(), existingFrag, planStart, planEnd);
        jdbcTemplate.update(
                "INSERT INTO plan (id, user_id, task_id, start_at, end_at, reason, solver, version, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'greedy', 'GREEDY', 1, now())",
                UUID.randomUUID(), s.userId(), existingTask, planStart, planEnd);

        // 2. 收件箱日程待办：14:30-15:30（应命中冲突并给出顺延建议）
        UUID schedFrag = seedFragment(s.userId(), "QQ", "下午两点半开组会", "组长", "科研群");
        UUID schedTask = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, window_start, window_end, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '开组会', '约定', ?, ?, 0.72, 'PENDING_CONFIRM', '{}'::jsonb, 0, now(), now())",
                schedTask, s.userId(), schedFrag,
                tomorrow.atTime(14, 30).atOffset(ZoneOffset.ofHours(8)),
                tomorrow.atTime(15, 30).atOffset(ZoneOffset.ofHours(8)));

        // 3. 收件箱纯截止任务：deadline=14:30（不应误报冲突）
        UUID dlFrag = seedFragment(s.userId(), "WECHAT", "明天下午两点半前交表", "班长", "班级群");
        UUID dlTask = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, deadline, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '交登记表', '约定', ?, 0.72, 'PENDING_CONFIRM', '{}'::jsonb, 0, now(), now())",
                dlTask, s.userId(), dlFrag,
                tomorrow.atTime(14, 30).atOffset(ZoneOffset.ofHours(8)));

        MvcResult res = mockMvc.perform(get("/api/v1/views/inbox")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(res.getResponse().getContentAsString()).path("data").path("items");

        JsonNode schedNode = findByTaskId(items, schedTask);
        JsonNode dlNode = findByTaskId(items, dlTask);
        assertThat(schedNode).isNotNull();
        assertThat(dlNode).isNotNull();

        assertThat(schedNode.path("conflicts").size()).isEqualTo(1);
        assertThat(schedNode.path("conflicts").get(0).path("title").asString()).isEqualTo("操作系统原理");
        assertThat(schedNode.path("suggestedSlots").size()).isBetween(1, 2);
        assertThat(schedNode.path("reasons").toString()).contains("CONFLICT");

        assertThat(dlNode.path("conflicts").size()).isZero();
        assertThat(dlNode.path("suggestedSlots").size()).isZero();
    }

    @Test
    void p5HistorySeparatesAutoAndHandledAndSupportsReopen() throws Exception {
        Session s = newSession();

        // 1. 系统自动入程任务（明天下午三点前把快递取了 -> 高置信带时间 -> CONFIRMED, actor=system:ingest）
        UUID autoFrag = seedFragment(s.userId(), "MANUAL", "明天下午三点前把快递取了", null, null);
        assertThat(skeletonService.createSkeleton(
                s.userId(), autoFrag, "MANUAL", "明天下午三点前把快递取了",
                "fp:auto:" + autoFrag, OffsetDateTime.now())).isTrue();
        UUID autoTaskId = jdbcTemplate.queryForObject(
                "SELECT id FROM task WHERE source_message_id = ?", UUID.class, autoFrag);

        // 2. 人工忽略任务
        UUID manualFrag = seedFragment(s.userId(), "MANUAL", "顺便取一下快递", null, null);
        UUID manualTaskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '顺便取一下快递', '取件', 0.65, 'PENDING_CONFIRM', '{}'::jsonb, 0, now(), now())",
                manualTaskId, s.userId(), manualFrag);
        mockMvc.perform(post("/api/v1/tasks/" + manualTaskId + "/cancel")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", "0"))
                .andExpect(status().isOk());

        // 校验 AUTO 只包含系统自动入程
        MvcResult autoRes = mockMvc.perform(get("/api/v1/views/inbox/history?kind=AUTO&days=7")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode autoItems = objectMapper.readTree(autoRes.getResponse().getContentAsString())
                .path("data").path("items");
        assertThat(findByTaskId(autoItems, autoTaskId)).isNotNull();
        assertThat(findByTaskId(autoItems, manualTaskId)).isNull();

        // 校验 HANDLED 只包含人工处理
        MvcResult handledRes = mockMvc.perform(get("/api/v1/views/inbox/history?kind=HANDLED&days=7")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode handledItems = objectMapper.readTree(handledRes.getResponse().getContentAsString())
                .path("data").path("items");
        assertThat(findByTaskId(handledItems, manualTaskId)).isNotNull();
        assertThat(findByTaskId(handledItems, autoTaskId)).isNull();

        // 撤回自动入程任务至收件箱 & 恢复已忽略任务至收件箱
        mockMvc.perform(post("/api/v1/tasks/" + autoTaskId + "/reopen")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/tasks/" + manualTaskId + "/reopen")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM task WHERE id = ?", String.class, autoTaskId))
                .isEqualTo(TaskStatus.PENDING_CONFIRM.name());
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM task WHERE id = ?", String.class, manualTaskId))
                .isEqualTo(TaskStatus.PENDING_CONFIRM.name());
    }

    @Test
    void p6MultiChannelDuplicateMergesIntoMasterAndEnrichesMissingTime() throws Exception {
        Session s = newSession();

        // 第一条（QQ，缺时间）
        UUID frag1 = seedFragment(s.userId(), "QQ", "记得取快递", "室友", "寝室群");
        assertThat(skeletonService.createSkeleton(
                s.userId(), frag1, "QQ", "记得取快递", "fp:m1:" + frag1, OffsetDateTime.now())).isTrue();

        // 第二条（WECHAT，带时间，指向同一事件）
        UUID frag2 = seedFragment(s.userId(), "WECHAT", "明天下午5点前记得取快递", "妈妈", "家庭群");
        assertThat(skeletonService.createSkeleton(
                s.userId(), frag2, "WECHAT", "明天下午5点前记得取快递", "fp:m2:" + frag2, OffsetDateTime.now())).isTrue();

        // 仅新建 1 条任务，不产生重复任务
        Integer taskCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task WHERE user_id = ?", Integer.class, s.userId());
        assertThat(taskCount).isEqualTo(1);

        // 收件箱投影返回 mergedCount=2，mergedSources 含主消息 + 合并消息，且主任务已补全时间
        MvcResult res = mockMvc.perform(get("/api/v1/views/inbox")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(res.getResponse().getContentAsString()).path("data").path("items");
        assertThat(items.size()).isEqualTo(1);
        JsonNode item = items.get(0);
        assertThat(item.path("mergedCount").asInt()).isEqualTo(2);
        assertThat(item.path("mergedSources").size()).isEqualTo(2);
        assertThat(item.path("mergedSources").get(0).path("primary").asBoolean()).isTrue();
        assertThat(item.path("mergedSources").get(1).path("primary").asBoolean()).isFalse();
        assertThat(item.path("deadline").isNull()).isFalse();
    }

    @Test
    void realThreeLabReportMessagesMergeIntoSingleCardWithDeadlineAndPlace() throws Exception {
        Session s = newSession();
        OffsetDateTime now = OffsetDateTime.now();

        String msg1 = "明天需要交实验报告";
        String msg2 = "班长提醒：大家记得交实验报告";
        String msg3 = "请各位同学明晚20:00前在学习通提交操作系统实验报告";

        UUID f1 = seedFragment(s.userId(), "QQ", msg1, "室友", "寝室群");
        UUID f2 = seedFragment(s.userId(), "QQ", msg2, "软工2班班长", "软工2班通知群");
        UUID f3 = seedFragment(s.userId(), "WECHAT", msg3, "助教", "操作系统课程群");

        assertThat(skeletonService.createSkeleton(s.userId(), f1, "QQ", msg1, "fp:r1:" + f1, now)).isTrue();
        assertThat(skeletonService.createSkeleton(s.userId(), f2, "QQ", msg2, "fp:r2:" + f2, now)).isTrue();
        assertThat(skeletonService.createSkeleton(s.userId(), f3, "WECHAT", msg3, "fp:r3:" + f3, now)).isTrue();

        // 1. 数据库只存在 1 条主任务，绝不产生 3 张重复卡片
        Integer taskCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task WHERE user_id = ?", Integer.class, s.userId());
        assertThat(taskCount).isEqualTo(1);

        // 2. 收件箱卡片 mergedCount == 3，补齐了 20:00 截止时间与「学习通」地点
        MvcResult res = mockMvc.perform(get("/api/v1/views/inbox")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(res.getResponse().getContentAsString()).path("data").path("items");
        assertThat(items.size()).isEqualTo(1);
        JsonNode card = items.get(0);
        assertThat(card.path("mergedCount").asInt()).isEqualTo(3);
        assertThat(card.path("mergedSources").size()).isEqualTo(3);
        assertThat(card.path("deadline").asString()).contains("T20:00");
        assertThat(card.path("windowStart").isNull()).isTrue();
        assertThat(card.path("placeText").asString()).isEqualTo("学习通");
    }

    @Test
    void candidateWithoutTimeUpgradesToPendingConfirmAndDropsTimeMissingOnMerge() throws Exception {
        Session s = newSession();
        OffsetDateTime now = OffsetDateTime.now();

        // 模拟一条最初因缺时间+低置信落入「候选」的任务
        UUID f1 = seedFragment(s.userId(), "QQ", "班长提醒：大家记得交实验报告", "班长", "班级群");
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '班长提醒：大家记得交实验报告', '约定', 0.52, 'CANDIDATE', '{\"triageReasons\":[\"TIME_MISSING\",\"LOW_CONFIDENCE\"]}'::jsonb, 0, now(), now())",
                taskId, s.userId(), f1);

        // 后发消息携带精确截止时间与地点
        String msg3 = "请各位同学明晚20:00前在学习通提交操作系统实验报告";
        UUID f3 = seedFragment(s.userId(), "WECHAT", msg3, "助教", "操作系统课程群");
        assertThat(skeletonService.createSkeleton(s.userId(), f3, "WECHAT", msg3, "fp:up:" + f3, now)).isTrue();

        MvcResult res = mockMvc.perform(get("/api/v1/views/inbox")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(res.getResponse().getContentAsString()).path("data").path("items");
        assertThat(items.size()).isEqualTo(1);
        JsonNode card = items.get(0);
        assertThat(card.path("status").asString()).isEqualTo("PENDING_CONFIRM");
        assertThat(card.path("mergedCount").asInt()).isEqualTo(2);
        assertThat(card.path("deadline").asString()).contains("T20:00");
        assertThat(card.path("placeText").asString()).isEqualTo("学习通");
        assertThat(card.path("reasons").toString()).doesNotContain("TIME_MISSING");
    }

    @Test
    void campusBuildingAndRoomPlacesPopulateTaskPlaceTextOnIngest() throws Exception {
        Session s = newSession();
        OffsetDateTime now = OffsetDateTime.now();

        String m1 = "任胜兵：今天下午两点去科教南楼206教室上课";
        String m2 = "通知：明天中午12:40在信息楼114开会";

        UUID f1 = seedFragment(s.userId(), "QQ", m1, "任胜兵", "课程群");
        UUID f2 = seedFragment(s.userId(), "QQ", m2, "辅导员", "年级群");

        assertThat(skeletonService.createSkeleton(s.userId(), f1, "QQ", m1, "fp:p1:" + f1, now)).isTrue();
        assertThat(skeletonService.createSkeleton(s.userId(), f2, "QQ", m2, "fp:p2:" + f2, now)).isTrue();

        String place1 = jdbcTemplate.queryForObject(
                "SELECT place_text FROM task WHERE source_message_id = ?", String.class, f1);
        String place2 = jdbcTemplate.queryForObject(
                "SELECT place_text FROM task WHERE source_message_id = ?", String.class, f2);

        assertThat(place1).isEqualTo("科教南楼206教室");
        assertThat(place2).isEqualTo("信息楼114");
    }

    private JsonNode findByTaskId(JsonNode items, UUID taskId) {
        for (JsonNode node : items) {
            if (taskId.toString().equals(node.path("taskId").asString())) {
                return node;
            }
        }
        return null;
    }

    private UUID seedFragment(UUID userId, String sourceId, String text, String senderId, String convName) {
        UUID id = UUID.randomUUID();
        String meta = convName == null ? "{}" : "{\"conversationName\":\"" + convName + "\"}";
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, sender_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, true, false, ?::jsonb, now(), now())",
                id, userId, sourceId, senderId, text,
                "fp:v1:" + UUID.randomUUID().toString().replace("-", ""), meta);
        return id;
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
                                + "\"deviceId\":\"dev-adv\",\"platform\":\"Web\"}"))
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
