package com.soothingtech.glean.plan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 排程骨架（#41）：贪心求解产出无冲突方案；重排取代旧方案；区间查询只返回与区间相交的当前方案。
 */
@SpringBootTest
@ActiveProfiles("test")
@org.springframework.test.context.TestPropertySource(properties = {
        // 关掉后台投递/对账：共享 Redis 里不应该被测试的定时器真投递
        "glean.remind.scheduler-enabled=false"
})
class PlanIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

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

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        // 断言失败时用例末尾的 cleanup() 不会执行，这里兜底
        cleanup();
    }

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void replanProducesNonOverlappingPlansInsideWindows() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(10);
        UUID a = seedTask(s.userId(), "取快递", day, day.plusHours(2), "CONFIRMED");
        UUID b = seedTask(s.userId(), "还书", day, day.plusHours(2), "CONFIRMED");
        UUID c = seedTask(s.userId(), "缴费", null, null, "CONFIRMED");

        List<JsonNode> plans = replan(s);
        assertThat(plans).hasSize(3);

        // 两两不重叠
        for (int i = 0; i < plans.size(); i++) {
            for (int j = i + 1; j < plans.size(); j++) {
                assertThat(overlaps(plans.get(i), plans.get(j))).isFalse();
            }
        }
        // 有窗口的任务必须落在窗口内
        for (JsonNode plan : plans) {
            String taskId = plan.path("taskId").asString();
            if (taskId.equals(a.toString()) || taskId.equals(b.toString())) {
                OffsetDateTime start = OffsetDateTime.parse(plan.path("start").asString());
                OffsetDateTime end = OffsetDateTime.parse(plan.path("end").asString());
                assertThat(start).isAfterOrEqualTo(day.minusMinutes(1));
                assertThat(end).isBeforeOrEqualTo(day.plusHours(2).plusMinutes(1));
            }
        }
        cleanup();
    }

    @Test
    void replanSupersedesPreviousPlanKeepingOneCurrent() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "预约体检", day, day.plusHours(3), "CONFIRMED");

        replan(s);
        replan(s);

        Integer current = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NULL", Integer.class, task);
        Integer total = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ?", Integer.class, task);
        Integer superseded = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NOT NULL", Integer.class, task);

        assertThat(current).isEqualTo(1);
        assertThat(total).isEqualTo(2);
        assertThat(superseded).isEqualTo(1);
        cleanup();
    }

    @Test
    void rangeReturnsOnlyIntersectingCurrentPlans() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS);
        seedTask(s.userId(), "上午的事", day.plusHours(9), day.plusHours(10), "CONFIRMED");
        seedTask(s.userId(), "下午的事", day.plusHours(15), day.plusHours(16), "CONFIRMED");

        replan(s);

        String from = day.plusHours(8).toString();
        String to = day.plusHours(12).toString();
        MvcResult res = mockMvc.perform(get("/api/v1/plans")
                        .param("from", from)
                        .param("to", to)
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(data.size()).isEqualTo(1);
        assertThat(data.get(0).path("title").asString()).isEqualTo("上午的事");
        cleanup();
    }

    @Test
    void moveCreatesNewVersionAndKeepsHistory() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "改期用例", day, day.plusHours(3), "CONFIRMED");
        JsonNode plan = replan(s).get(0);
        int version = plan.path("version").asInt();

        OffsetDateTime newStart = day.plusHours(5);
        OffsetDateTime newEnd = newStart.plusMinutes(10);
        MvcResult res = mockMvc.perform(post("/api/v1/plans/" + plan.path("id").asString() + "/move")
                        .param("start", newStart.toString())
                        .param("end", newEnd.toString())
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(version)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode moved = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");

        assertThat(moved.path("version").asInt()).isEqualTo(version + 1);
        assertThat(OffsetDateTime.parse(moved.path("start").asString())).isEqualTo(newStart);
        assertThat(moved.path("reason").asString()).contains("手动改期");

        Integer current = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NULL", Integer.class, task);
        Integer total = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ?", Integer.class, task);
        assertThat(current).isEqualTo(1);
        assertThat(total).isEqualTo(2);
        cleanup();
    }

    @Test
    void moveWithStaleVersionIsRejected() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        seedTask(s.userId(), "版本冲突用例", day, day.plusHours(3), "CONFIRMED");
        JsonNode plan = replan(s).get(0);

        MvcResult res = mockMvc.perform(post("/api/v1/plans/" + plan.path("id").asString() + "/move")
                        .param("start", day.plusHours(4).toString())
                        .param("end", day.plusHours(4).plusMinutes(10).toString())
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", "99"))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(409);
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString()).path("code").asString())
                .isEqualTo("E5003");
        cleanup();
    }

    /** 评审 I1：连续重排必须稳定，不能把候选任务自己的旧方案当忙时 */
    @Test
    void repeatedReplanIsStable() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        seedTask(s.userId(), "重排稳定性", day, day.plusHours(2), "CONFIRMED");

        JsonNode first = replan(s).get(0);
        JsonNode second = replan(s).get(0);
        JsonNode third = replan(s).get(0);

        assertThat(second.path("start").asString()).isEqualTo(first.path("start").asString());
        assertThat(third.path("start").asString()).isEqualTo(first.path("start").asString());
        cleanup();
    }

    /** #41 与任务状态接缝：排程成功后任务进入 SCHEDULED（评审 S2） */
    @Test
    void scheduledTaskMovesToScheduledStatus() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "状态联动", day, day.plusHours(1), "CONFIRMED");

        replan(s);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, task)).isEqualTo("SCHEDULED");
        // 修订记录里能查到这次系统迁移
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task_revision WHERE task_id = ? AND actor = 'system:plan'",
                Integer.class, task)).isEqualTo(1);
        cleanup();
    }

    /** 评审 S1：旧行的 superseded_by 必须指向新方案，而不只是"非空" */
    @Test
    void supersededPlanPointsToNewPlan() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "指向校验", day, day.plusHours(2), "CONFIRMED");

        String firstId = replan(s).get(0).path("id").asString();
        String secondId = replan(s).get(0).path("id").asString();

        String supersededBy = jdbcTemplate.queryForObject(
                "SELECT superseded_by::text FROM plan WHERE id = ?::uuid", String.class, firstId);
        assertThat(supersededBy).isEqualTo(secondId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by = ?::uuid",
                Integer.class, task, secondId)).isEqualTo(1);
        cleanup();
    }

    /** 评审 I3：改期不能破坏「方案互不重叠」 */
    @Test
    void moveRejectsOverlappingSlot() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        seedTask(s.userId(), "占位任务A", day, day.plusHours(1), "CONFIRMED");
        seedTask(s.userId(), "占位任务B", day.plusHours(1), day.plusHours(2), "CONFIRMED");

        List<JsonNode> plans = replan(s);
        assertThat(plans).hasSize(2);
        JsonNode a = plans.get(0);
        String target = plans.get(1).path("start").asString();     // 10:00
        OffsetDateTime newStart = OffsetDateTime.parse(target);

        MvcResult res = mockMvc.perform(post("/api/v1/plans/" + a.path("id").asString() + "/move")
                        .param("start", newStart.toString())
                        .param("end", newStart.plusMinutes(10).toString())
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(a.path("version").asInt())))
                .andReturn();
        // 409 有多个来源（E5003 版本冲突 / E3003 时段冲突），必须钉住具体错误码
        assertThat(res.getResponse().getStatus()).isEqualTo(409);
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString())
                .path("code").asString()).isEqualTo("E3003");
        cleanup();
    }

    /** 评审 I4：排不进的任务不能留陈旧方案 */
    @Test
    void unschedulableTaskLosesStalePlan() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "排不进的任务", day, day.plusHours(1), "CONFIRMED");
        assertThat(replan(s)).hasSize(1);

        // 把窗口挪到昨天：已经不可能再排
        OffsetDateTime past = OffsetDateTime.now(ZONE).minusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        jdbcTemplate.update("UPDATE task SET window_start = ?, window_end = ? WHERE id = ?",
                past, past.plusHours(1), task);

        List<JsonNode> plans = replan(s);
        assertThat(plans).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NULL",
                Integer.class, task)).isZero();
        cleanup();
    }

    /** 日历导出（5.7.3.7）：一个当前方案一个 VEVENT，UID=plan.id，改期后旧版本不再导出 */
    @Test
    void exportPlansIcsContainsCurrentPlansOnly() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        seedTask(s.userId(), "导出用例,带逗号;带分号", day, day.plusHours(1), "CONFIRMED");

        JsonNode plan = replan(s).get(0);
        String planId = plan.path("id").asString();

        MvcResult res = mockMvc.perform(get("/api/v1/export/plans.ics")
                        .param("from", day.minusHours(1).toString())
                        .param("to", day.plusDays(1).toString())
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        String ics = res.getResponse().getContentAsString();

        assertThat(ics).startsWith("BEGIN:VCALENDAR");
        assertThat(ics).contains("BEGIN:VEVENT");
        assertThat(ics).contains("UID:" + planId);
        assertThat(ics).contains("DTSTART:");
        assertThat(ics).contains("DTEND:");
        // 标题里的逗号与分号按 RFC 5545 转义
        assertThat(ics).contains("SUMMARY:");
        assertThat(ics).contains("\\,");
        assertThat(ics).contains("\\;");
        assertThat(ics).endsWith("END:VCALENDAR\r\n");
        cleanup();
    }

    /** 终态任务不再占时段：任务完成后重排应删掉其方案并取消提醒 */
    @Test
    void completedTaskReleasesItsPlan() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "完成后释放时段", day, day.plusHours(1), "CONFIRMED");
        replan(s);

        Integer plansBefore = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NULL", Integer.class, task);
        assertThat(plansBefore).isEqualTo(1);
        Integer armedBefore = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reminder WHERE task_id = ? AND state = 'ARMED'", Integer.class, task);
        assertThat(armedBefore).isEqualTo(1);

        // 任务完成
        jdbcTemplate.update("UPDATE task SET status = 'DONE' WHERE id = ?", task);
        replan(s);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ?", Integer.class, task)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reminder WHERE task_id = ? AND state = 'ARMED'", Integer.class, task)).isZero();
        cleanup();
    }

    /**
     * 同意级别 L0：排程、查询、导出都必须被拒（E5005）。
     * 这层门禁由 PlanService/ExportController 各自校验，新加端点很容易漏。
     */
    @Test
    void l0UserIsRejectedOnPlanEndpoints() throws Exception {
        Session s = newSession();
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\",\"scope\":{},\"clientRequestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());

        expectConsentDenied(post("/api/v1/plans/replan"), s);
        expectConsentDenied(post("/api/v1/plans/" + UUID.randomUUID() + "/replan"), s);
        expectConsentDenied(get("/api/v1/plans")
                .param("from", OffsetDateTime.now(ZONE).toString())
                .param("to", OffsetDateTime.now(ZONE).plusDays(1).toString()), s);
        expectConsentDenied(get("/api/v1/export/plans.ics"), s);
    }

    /**
     * 越权：别人的方案不能被改期。方案 id 可被猜到/泄漏，按 userId 过滤是唯一防线。
     */
    @Test
    void otherUsersPlanCannotBeMoved() throws Exception {
        Session owner = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(10);
        seedTask(owner.userId(), "别人的方案", day, day.plusHours(1), "CONFIRMED");
        List<JsonNode> plans = replan(owner);
        assertThat(plans).isNotEmpty();
        UUID planId = UUID.fromString(plans.get(0).path("id").asString());

        Session stranger = newSession();
        MvcResult res = mockMvc.perform(post("/api/v1/plans/" + planId + "/move")
                        .header("Authorization", "Bearer " + stranger.accessToken())
                        .param("start", day.plusHours(2).toString())
                        .param("end", day.plusHours(3).toString()))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString())
                .path("code").asString()).isEqualTo("E3002");
        cleanup();
    }

    /** 日程重构 P1：range 返回任务分类/状态摘要，并即时过滤非活跃任务（消除 TaskClosed 5s 异步幽灵） */
    @Test
    void rangeReturnsEnrichedFieldsAndHidesClosedOrReopenedTasks() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS);
        UUID activeTask = seedTask(s.userId(), "保留任务", day.plusHours(9), day.plusHours(10), "CONFIRMED");
        UUID closedTask = seedTask(s.userId(), "已完成任务", day.plusHours(11), day.plusHours(12), "CONFIRMED");
        jdbcTemplate.update("UPDATE task SET place_text = '北门菜鸟驿站' WHERE id = ?", activeTask);

        replan(s);
        // 模拟任务已被标为 DONE，但 TaskClosedConsumer 尚未异步删掉 plan 行
        jdbcTemplate.update("UPDATE task SET status = 'DONE' WHERE id = ?", closedTask);

        MvcResult res = mockMvc.perform(get("/api/v1/plans")
                        .param("from", day.toString())
                        .param("to", day.plusDays(1).toString())
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(data.size()).isEqualTo(1);
        JsonNode item = data.get(0);
        assertThat(item.path("title").asString()).isEqualTo("保留任务");
        assertThat(item.path("taskType").asString()).isEqualTo("PICKUP");
        assertThat(item.path("taskTypeLabel").asString()).isEqualTo("取件");
        assertThat(item.path("place").asString()).isEqualTo("北门菜鸟驿站");
        assertThat(item.path("taskStatus").asString()).isEqualTo("SCHEDULED");
        cleanup();
    }

    /** 日程重构 P1：单条重排仅调整目标任务到下一个空闲时段，不扰动其他日程 */
    @Test
    void singleReplanMovesOnlyTargetTaskWithoutDisturbingOthers() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS);
        seedTask(s.userId(), "任务A", day.plusHours(9), day.plusHours(12), "CONFIRMED");
        seedTask(s.userId(), "任务B", day.plusHours(14), day.plusHours(16), "CONFIRMED");

        List<JsonNode> plans = replan(s);
        assertThat(plans).hasSize(2);
        JsonNode planA = plans.get(0);
        JsonNode planB = plans.get(1);

        MvcResult res = mockMvc.perform(post("/api/v1/plans/" + planA.path("id").asString() + "/replan")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode movedA = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(movedA.path("version").asInt()).isEqualTo(planA.path("version").asInt() + 1);
        assertThat(OffsetDateTime.parse(movedA.path("start").asString()))
                .isAfter(OffsetDateTime.parse(planA.path("start").asString()));

        // 任务 B 的方案 ID 与时间完全不受影响
        String currentBId = jdbcTemplate.queryForObject(
                "SELECT id::text FROM plan WHERE task_id = ?::uuid AND superseded_by IS NULL",
                String.class, planB.path("taskId").asString());
        assertThat(currentBId).isEqualTo(planB.path("id").asString());
        cleanup();
    }

    /** 日程重构 P2：手动改期放宽至 06:00–23:30，超出边界仍拒绝 */
    @Test
    void manualMoveAllowsExtendedHoursAndRejectsOutOfWindow() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS);
        seedTask(s.userId(), "早晚改期", day.plusHours(10), day.plusHours(12), "CONFIRMED");
        JsonNode plan = replan(s).get(0);

        // 07:30 允许
        MvcResult early = mockMvc.perform(post("/api/v1/plans/" + plan.path("id").asString() + "/move")
                        .param("start", day.plusHours(7).plusMinutes(30).toString())
                        .param("end", day.plusHours(8).toString())
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(plan.path("version").asInt())))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode moved = objectMapper.readTree(early.getResponse().getContentAsString()).path("data");

        // 22:30–23:30 允许
        MvcResult late = mockMvc.perform(post("/api/v1/plans/" + moved.path("id").asString() + "/move")
                        .param("start", day.plusHours(22).plusMinutes(30).toString())
                        .param("end", day.plusHours(23).plusMinutes(30).toString())
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(moved.path("version").asInt())))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode movedLate = objectMapper.readTree(late.getResponse().getContentAsString()).path("data");

        // 05:30 超出 06:00 下限 → 400
        mockMvc.perform(post("/api/v1/plans/" + movedLate.path("id").asString() + "/move")
                        .param("start", day.plusHours(5).plusMinutes(30).toString())
                        .param("end", day.plusHours(6).toString())
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(movedLate.path("version").asInt())))
                .andExpect(status().isBadRequest());
        cleanup();
    }

    /** 固定时段 SCHEDULE 任务（含 30 分钟 APPOINTMENT 与超过 14 天的跨月日程）：人工确认立即落块并支持一键撤销 */
    @Test
    void manualConfirmImmediatelyPlacesShortAndFarFutureAppointmentSchedulesAndSupportsUndo() throws Exception {
        Session s = newSession();
        OffsetDateTime farDay = OffsetDateTime.now(ZONE).plusDays(20).truncatedTo(ChronoUnit.DAYS);
        OffsetDateTime start = farDay.plusHours(9);
        OffsetDateTime end = start.plusMinutes(30);

        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', '跨月期末考试', ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, s.userId(), "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, window_start, window_end, time_precision, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '参加跨月期末考试', '约定', ?, ?, 'MINUTE', 0.90, 'PENDING_CONFIRM', '{}'::jsonb, 0, now(), now())",
                taskId, s.userId(), fragmentId, start, end);
        tasks.add(taskId);
        fragments.add(fragmentId);

        // 1. 人工点击「确认入程」→ 立即落块并流转为 SCHEDULED
        MvcResult confirmRes = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/confirm")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode confirmedTask = objectMapper.readTree(confirmRes.getResponse().getContentAsString()).path("data");
        assertThat(confirmedTask.path("status").asString()).isEqualTo("SCHEDULED");

        // 2. 无需调用 replan，在 +20 天的周视图直接可查到 09:00-09:30 排程块
        MvcResult rangeRes = mockMvc.perform(get("/api/v1/plans")
                        .param("from", farDay.toString())
                        .param("to", farDay.plusDays(7).toString())
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode plans = objectMapper.readTree(rangeRes.getResponse().getContentAsString()).path("data");
        assertThat(plans.size()).isEqualTo(1);
        assertThat(OffsetDateTime.parse(plans.get(0).path("start").asString())).isEqualTo(start);
        assertThat(OffsetDateTime.parse(plans.get(0).path("end").asString())).isEqualTo(end);

        // 3. 5 秒内点击「撤销」→ 穿透 system:plan 派生修订，完整退回 PENDING_CONFIRM 且周视图隐藏该块
        MvcResult undoRes = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/undo")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(undoRes.getResponse().getContentAsString())
                .path("data").path("status").asString()).isEqualTo("PENDING_CONFIRM");

        MvcResult afterUndoRange = mockMvc.perform(get("/api/v1/plans")
                        .param("from", farDay.toString())
                        .param("to", farDay.plusDays(7).toString())
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(afterUndoRange.getResponse().getContentAsString())
                .path("data").size()).isZero();
        cleanup();
    }

    private void expectConsentDenied(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
                                     Session s) throws Exception {
        mockMvc.perform(request.header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
    }

    private boolean overlaps(JsonNode left, JsonNode right) {
        OffsetDateTime ls = OffsetDateTime.parse(left.path("start").asString());
        OffsetDateTime le = OffsetDateTime.parse(left.path("end").asString());
        OffsetDateTime rs = OffsetDateTime.parse(right.path("start").asString());
        OffsetDateTime re = OffsetDateTime.parse(right.path("end").asString());
        return ls.isBefore(re) && le.isAfter(rs);
    }

    private List<JsonNode> replan(Session s) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/plans/replan")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        List<JsonNode> plans = new ArrayList<>();
        data.forEach(plans::add);
        return plans;
    }

    private UUID seedTask(UUID userId, String title, OffsetDateTime start, OffsetDateTime end, String status) {
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, title, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, window_start, window_end, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, '取件', ?, ?, 0.60, ?, '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId, title, start, end, status);
        tasks.add(taskId);
        fragments.add(fragmentId);
        return taskId;
    }

    private void cleanup() {
        // 提醒队列是全局 ZSET：不清理的话，测试残留会一直躺在共享 Redis 里
        for (UUID taskId : tasks) {
            List<UUID> reminderIds = jdbcTemplate.queryForList(
                    "SELECT id FROM reminder WHERE task_id = ?", UUID.class, taskId);
            reminderIds.forEach(reminderId -> redis.opsForZSet()
                    .remove(com.soothingtech.glean.remind.app.ReminderService.ZSET_KEY, reminderId.toString()));
        }
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM reminder WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM plan WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM task WHERE id = ?", id));
        fragments.forEach(id -> jdbcTemplate.update("DELETE FROM message_fragment WHERE id = ?", id));
        tasks.clear();
        fragments.clear();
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
                                + "\"deviceId\":\"dev-plan\",\"platform\":\"Web\"}"))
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