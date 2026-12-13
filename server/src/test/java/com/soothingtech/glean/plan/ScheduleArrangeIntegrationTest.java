package com.soothingtech.glean.plan;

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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V18「日程安排」工作台与显性排程设定端到端集成测试：
 * 重点验证**完全未配置大模型（0 AI / 0 Token）**的用户能独立完成：
 * 偏好读取 → 修改自定义避让段/默认时长/负荷上限 → 待排池查询 → 勾选排除并生成规则 Diff 预览（不落库）→
 * 应用写入 RULE 快照（ai_plan_reason=NULL）→ 一键撤回恢复原态 → 一键恢复默认设定，以及 L0 授权门禁。
 */
@SpringBootTest
@ActiveProfiles("test")
class ScheduleArrangeIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("glean.remind.scheduler-enabled", () -> "false");
        registry.add("glean.task.extract.enabled", () -> "false");
        registry.add("glean.task.extract.local-config-enabled", () -> "false");
    }

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;
    private final List<UUID> tasks = new ArrayList<>();
    private final List<UUID> fragments = new ArrayList<>();
    private final List<UUID> userIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @AfterEach
    void cleanup() {
        for (UUID taskId : tasks) {
            jdbcTemplate.update("DELETE FROM reminder WHERE task_id = ?", taskId);
            jdbcTemplate.update("DELETE FROM plan WHERE task_id = ?", taskId);
            jdbcTemplate.update("DELETE FROM task_revision WHERE task_id = ?", taskId);
            jdbcTemplate.update("DELETE FROM task WHERE id = ?", taskId);
        }
        for (UUID fragmentId : fragments) {
            jdbcTemplate.update("DELETE FROM message_fragment WHERE id = ?", fragmentId);
        }
        for (UUID uid : userIds) {
            jdbcTemplate.update("DELETE FROM schedule_batch_snapshot WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM schedule_preference WHERE user_id = ?", uid);
        }
        tasks.clear();
        fragments.clear();
        userIds.clear();
    }

    @Test
    void zeroAiFullArrangeWorkflowWithPreferencesExcludeRuleDiffApplyRollbackAndReset() throws Exception {
        Session s = newSession();
        userIds.add(s.userId());

        // 1. 初始读取排程设定：未定制（customized=false），返回完整默认值
        MvcResult initPrefRes = mockMvc.perform(get("/api/v1/plans/preferences")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.customized").value(false))
                .andExpect(jsonPath("$.data.preference.activeStart").value("08:00"))
                .andExpect(jsonPath("$.data.preference.strictAvoidInAi").value(true))
                .andReturn();
        JsonNode defaultPref = objectMapper.readTree(initPrefRes.getResponse().getContentAsString())
                .path("data").path("preference");

        // 2. 在无 AI 环境下保存自定义排程设定（自定义早间 08:00–10:30 避让段 + PICKUP 默认 35 分钟 + 严格避让）
        Map<String, Object> customPref = new LinkedHashMap<>();
        customPref.put("activeStart", "08:00");
        customPref.put("activeEnd", "22:00");
        customPref.put("weekendCustomEnabled", false);
        customPref.put("weekendActiveStart", "09:30");
        customPref.put("weekendActiveEnd", "22:00");
        customPref.put("avoidLunch", true);
        customPref.put("lunchStart", "12:00");
        customPref.put("lunchEnd", "13:30");
        customPref.put("avoidDinner", true);
        customPref.put("dinnerStart", "17:30");
        customPref.put("dinnerEnd", "19:00");
        customPref.put("customAvoidPeriods", List.of(Map.of(
                "id", "morning-focus",
                "label", "深度自习",
                "start", "08:00",
                "end", "10:30",
                "daysOfWeek", List.of(1, 2, 3, 4, 5, 6, 7),
                "enabled", true)));
        customPref.put("preferSamePlaceClustering", true);
        customPref.put("interBlockBufferMinutes", 15);
        customPref.put("samePlaceBufferMinutes", 5);
        customPref.put("ddlLeadDaysMin", 1);
        customPref.put("ddlLeadDaysMax", 2);
        customPref.put("ddlSafetyBufferMinutes", 30);
        customPref.put("maxDailyElasticMinutes", 180);
        customPref.put("taskDurationsMin", Map.of(
                "PICKUP", 35,
                "PAYMENT", 15,
                "BOOKING", 30,
                "RETURN", 20,
                "APPOINTMENT", 60));
        customPref.put("farDdlThresholdHours", 48);
        customPref.put("floatingSpreadDays", 3);
        customPref.put("slotAlignMinutes", 15);
        customPref.put("minBlockMinutes", 10);
        customPref.put("maxBlockMinutes", 180);
        customPref.put("minFallbackBufferMinutes", 5);
        customPref.put("allowExplicitWindowOverride", true);
        customPref.put("strictAvoidInAi", true);

        mockMvc.perform(put("/api/v1/plans/preferences")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(customPref)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.customized").value(true))
                .andExpect(jsonPath("$.data.preference.taskDurationsMin.PICKUP").value(35))
                .andExpect(jsonPath("$.data.preference.customAvoidPeriods[0].label").value("深度自习"));

        // 3. 准备数据：明天 14:00–15:30 固定课、两个明天截止的弹性待办（其中 1 条将被临时排除）、以及 1 条 20 天后截止的视界外任务
        OffsetDateTime tomorrow = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS);
        OffsetDateTime fixedStart = tomorrow.withHour(14).withMinute(0);
        OffsetDateTime fixedEnd = tomorrow.withHour(15).withMinute(30);
        UUID fixedTaskId = seedTask(s.userId(), "操作系统课", "约定", fixedStart, fixedEnd, null, "MINUTE", "三教 201", "CONFIRMED");
        UUID pickupTaskId = seedTask(s.userId(), "取顺丰包裹", "取件", null, null, tomorrow.withHour(21), "HOUR", "南门驿站", "CONFIRMED");
        UUID excludedTaskId = seedTask(s.userId(), "先不排的缴费", "缴费", null, null, tomorrow.withHour(21), "HOUR", null, "CONFIRMED");
        seedTask(s.userId(), "期末论文远期任务", "约定", null, null, tomorrow.plusDays(20), "DAY", null, "CONFIRMED");

        // 4. 查询未来 7 天待排池（无大模型，llmReady 应为 false，且完全不报错）
        OffsetDateTime rangeFrom = OffsetDateTime.now(ZONE).truncatedTo(ChronoUnit.MINUTES);
        OffsetDateTime rangeTo = tomorrow.plusDays(6).withHour(23).withMinute(59);
        MvcResult poolRes = mockMvc.perform(get("/api/v1/plans/arrange/pool")
                        .param("from", rangeFrom.toString())
                        .param("to", rangeTo.toString())
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.llmReady").value(false))
                .andExpect(jsonPath("$.data.outOfHorizonCount").value(1))
                .andExpect(jsonPath("$.data.latestRollback.available").value(false))
                .andReturn();
        JsonNode poolData = objectMapper.readTree(poolRes.getResponse().getContentAsString()).path("data");
        assertThat(poolData.path("fixedEvents")).hasSize(1);
        assertThat(poolData.path("fixedEvents").get(0).path("taskId").asString()).isEqualTo(fixedTaskId.toString());
        assertThat(poolData.path("flexibleTasks")).hasSize(2);
        // 核验 PICKUP 估算时长已读取自定义设定 35 分钟
        JsonNode pickupInPool = findByTaskId(poolData.path("flexibleTasks"), pickupTaskId);
        assertThat(pickupInPool.path("estimatedDurationMin").asInt()).isEqualTo(35);

        // 5. 生成快速规则排程 Diff 预览（0 Token，排除 excludedTaskId）
        Map<String, Object> previewReq = Map.of(
                "mode", "RULE",
                "from", rangeFrom.toString(),
                "to", rangeTo.toString(),
                "excludedTaskIds", List.of(excludedTaskId.toString()));
        MvcResult previewRes = mockMvc.perform(post("/api/v1/plans/preview")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(previewReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("RULE"))
                .andExpect(jsonPath("$.data.stats.excludedCount").value(1))
                .andExpect(jsonPath("$.data.stats.addedCount").value(1))
                .andReturn();
        JsonNode previewData = objectMapper.readTree(previewRes.getResponse().getContentAsString()).path("data");
        String previewId = previewData.path("previewId").asString();
        assertThat(previewId).isNotBlank();
        assertThat(previewData.path("items")).hasSize(1);

        JsonNode previewItem = previewData.path("items").get(0);
        assertThat(previewItem.path("taskId").asString()).isEqualTo(pickupTaskId.toString());
        assertThat(previewItem.path("scheduleSource").asString()).isEqualTo("RULE");
        assertThat(previewItem.path("aiPlanReason").isNull()).isTrue();
        assertThat(previewItem.path("matchedRules").isArray()).isTrue();
        assertThat(previewItem.path("matchedRules").size()).isGreaterThan(0);

        OffsetDateTime newStart = OffsetDateTime.parse(previewItem.path("newStart").asString());
        OffsetDateTime newEnd = OffsetDateTime.parse(previewItem.path("newEnd").asString());
        // 时长为自定义的 35 分钟，且避开了自定义的 08:00–10:30 深度自习段与 12:00–13:30 午休
        assertThat(Duration.between(newStart, newEnd).toMinutes()).isEqualTo(35L);
        assertThat(newStart.toLocalTime().isBefore(LocalTime.of(10, 30))
                && newEnd.toLocalTime().isAfter(LocalTime.of(8, 0))).isFalse();

        // 预览期间数据库绝不落库
        Integer planCountDuringPreview = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE user_id = ?", Integer.class, s.userId());
        assertThat(planCountDuringPreview).isZero();

        // 6. 应用规则排程方案
        mockMvc.perform(post("/api/v1/plans/apply")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"previewId\":\"" + previewId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("RULE"))
                .andExpect(jsonPath("$.data.appliedCount").value(1))
                .andExpect(jsonPath("$.data.plans[0].scheduleSource").value("RULE"))
                .andExpect(jsonPath("$.data.plans[0].aiPlanReason").isEmpty());

        // 被排除的任务仍未排程且保持 CONFIRMED
        String excludedStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, excludedTaskId);
        assertThat(excludedStatus).isEqualTo("CONFIRMED");
        String pickupStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, pickupTaskId);
        assertThat(pickupStatus).isEqualTo("SCHEDULED");

        // 7. 查询可撤回状态：应返回 mode=RULE
        mockMvc.perform(get("/api/v1/plans/rollback/latest")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(true))
                .andExpect(jsonPath("$.data.mode").value("RULE"));

        // 8. 一键撤回规则排程：删除新增块并将任务退回 CONFIRMED
        mockMvc.perform(post("/api/v1/plans/rollback")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("RULE"))
                .andExpect(jsonPath("$.data.restoredCount").value(1));

        String statusAfterRollback = jdbcTemplate.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, pickupTaskId);
        assertThat(statusAfterRollback).isEqualTo("CONFIRMED");
        Integer planCountAfterRollback = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NULL",
                Integer.class, pickupTaskId);
        assertThat(planCountAfterRollback).isZero();

        // 9. 一键恢复默认排程设定
        mockMvc.perform(post("/api/v1/plans/preferences/reset")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.customized").value(false))
                .andExpect(jsonPath("$.data.preference.taskDurationsMin.PICKUP")
                        .value(defaultPref.path("taskDurationsMin").path("PICKUP").asInt()))
                .andExpect(jsonPath("$.data.preference.customAvoidPeriods").isEmpty());
    }

    @Test
    void rejectsArrangeEndpointsAtConsentL0() throws Exception {
        Session s = newSession();
        userIds.add(s.userId());
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/plans/preferences")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(get("/api/v1/plans/arrange/pool")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(post("/api/v1/plans/preview")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"RULE\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(get("/api/v1/plans/rollback/latest")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("E5005"));
    }

    @Test
    void unlockedFixedTaskCanBeMovedInRulePreviewAppliedAndRolledBack() throws Exception {
        Session s = newSession();
        userIds.add(s.userId());

        // 1. 添加自定义避让段 14:00–16:00，迫使解锁后的 14:00–15:30 固定日程挪到其他空闲时段
        MvcResult prefRes = mockMvc.perform(get("/api/v1/plans/preferences")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        @SuppressWarnings("unchecked")
        Map<String, Object> prefBody = objectMapper.convertValue(
                objectMapper.readTree(prefRes.getResponse().getContentAsString()).path("data").path("preference"),
                LinkedHashMap.class);
        prefBody.put("customAvoidPeriods", List.of(Map.of(
                "id", "pm-block",
                "label", "下午专注",
                "start", "14:00",
                "end", "16:00",
                "daysOfWeek", List.of(1, 2, 3, 4, 5, 6, 7),
                "enabled", true)));
        mockMvc.perform(put("/api/v1/plans/preferences")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(prefBody)))
                .andExpect(status().isOk());

        // 2. 创建明天 14:00–15:30（90 分钟）的固定日程并先落入排程块
        OffsetDateTime tomorrow = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS);
        OffsetDateTime origStart = tomorrow.withHour(14).withMinute(0);
        OffsetDateTime origEnd = tomorrow.withHour(15).withMinute(30);
        UUID fixedTaskId = seedTask(s.userId(), "操作系统研讨", "约定",
                origStart, origEnd, null, "MINUTE", "三教 201", "CONFIRMED");

        mockMvc.perform(post("/api/v1/plans/replan")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk());

        // 3. 不传 unlockedFixedTaskIds 时，该固定日程在待排池属于 fixedEvents，预览无弹性可排
        OffsetDateTime rangeFrom = tomorrow.withHour(8).withMinute(0);
        OffsetDateTime rangeTo = tomorrow.plusDays(2).withHour(23).withMinute(59);
        mockMvc.perform(post("/api/v1/plans/preview")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "mode", "RULE",
                                "from", rangeFrom.toString(),
                                "to", rangeTo.toString()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty());

        // 4. 传入 unlockedFixedTaskIds 解锁该固定日程：快速规则排程将其挪出 14:00–16:00 且完整保留 90 分钟原时长
        MvcResult previewRes = mockMvc.perform(post("/api/v1/plans/preview")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "mode", "RULE",
                                "from", rangeFrom.toString(),
                                "to", rangeTo.toString(),
                                "unlockedFixedTaskIds", List.of(fixedTaskId.toString())))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].taskId").value(fixedTaskId.toString()))
                .andExpect(jsonPath("$.data.items[0].changed").value(true))
                .andReturn();
        JsonNode previewData = objectMapper.readTree(previewRes.getResponse().getContentAsString()).path("data");
        String previewId = previewData.path("previewId").asString();
        OffsetDateTime movedStart = OffsetDateTime.parse(previewData.path("items").get(0).path("newStart").asString());
        OffsetDateTime movedEnd = OffsetDateTime.parse(previewData.path("items").get(0).path("newEnd").asString());
        assertThat(Duration.between(movedStart, movedEnd)).isEqualTo(Duration.ofMinutes(90));
        assertThat(movedStart).isNotEqualTo(origStart);
        assertThat(movedStart.toLocalTime().isBefore(LocalTime.of(16, 0))
                && movedEnd.toLocalTime().isAfter(LocalTime.of(14, 0))).isFalse();

        // 5. 应用方案：新时段落库成功
        mockMvc.perform(post("/api/v1/plans/apply")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"previewId\":\"" + previewId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.appliedCount").value(1))
                .andExpect(jsonPath("$.data.plans[0].taskId").value(fixedTaskId.toString()));

        OffsetDateTime dbStartAfterApply = jdbcTemplate.queryForObject(
                "SELECT start_at FROM plan WHERE task_id = ? AND superseded_by IS NULL",
                OffsetDateTime.class, fixedTaskId);
        assertThat(dbStartAfterApply.toInstant()).isEqualTo(movedStart.toInstant());

        // 6. 一键撤回：恢复至原 14:00–15:30 时段
        mockMvc.perform(post("/api/v1/plans/rollback")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.restoredCount").value(1));

        OffsetDateTime dbStartAfterRollback = jdbcTemplate.queryForObject(
                "SELECT start_at FROM plan WHERE task_id = ? AND superseded_by IS NULL",
                OffsetDateTime.class, fixedTaskId);
        assertThat(dbStartAfterRollback.toInstant()).isEqualTo(origStart.toInstant());
    }

    private static JsonNode findByTaskId(JsonNode array, UUID taskId) {
        for (JsonNode n : array) {
            if (taskId.toString().equals(n.path("taskId").asString())) {
                return n;
            }
        }
        throw new AssertionError("Item not found for taskId=" + taskId + " in " + array);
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
        String phone = "135" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-arrange\",\"platform\":\"Web\"}"))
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
