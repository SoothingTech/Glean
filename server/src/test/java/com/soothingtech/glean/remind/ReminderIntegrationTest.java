package com.soothingtech.glean.remind;

import com.soothingtech.glean.remind.app.ReminderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.context.TestPropertySource;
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
 * 提醒骨架（#46）：排程后自动注册触发器；到点投递并回写结果；确认回执幂等。
 */
/**
 * 提醒投递/取消/延期。免打扰时段会改变投递预期，这里显式关闭（起止相同 = 关闭），
 * 免打扰本身由 {@link ReminderQuietHoursIntegrationTest} 覆盖。
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "glean.remind.suppress.quiet-start=00:00",
        "glean.remind.suppress.quiet-end=00:00",
        // 独立流 key：断言 ReminderFired 时不与其它上下文/运行互相干扰
        "glean.events.reminder-fired-key=test:glean:events:reminder_fired",
        // 关掉后台投递/对账：用例自己显式调用，避免 5s/30s 定时器把断言搅乱
        "glean.remind.scheduler-enabled=false"
})
class ReminderIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ReminderService reminderService;

    @Autowired
    private StringRedisTemplate redis;

    private MockMvc mockMvc;

    private final List<UUID> tasks = new ArrayList<>();
    private final List<UUID> fragments = new ArrayList<>();
    private final List<UUID> plans = new ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        // 用例末尾的 cleanup() 在断言失败时不会执行，这里兜底，避免污染共享库
        cleanup();
    }

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void replanRegistersArmedReminder() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(10);
        seedTask(s.userId(), "取快递", day, day.plusHours(1));

        JsonNode plans = replan(s);
        assertThat(plans.size()).isEqualTo(1);
        UUID planId = UUID.fromString(plans.get(0).path("id").asString());
        plans.forEach(p -> { });

        String state = jdbcTemplate.queryForObject(
                "SELECT state FROM reminder WHERE plan_id = ?", String.class, planId);
        assertThat(state).isEqualTo("ARMED");

        // 触发器应在方案开始前（提前量 10 分钟）
        OffsetDateTime triggerAt = jdbcTemplate.queryForObject(
                "SELECT trigger_at FROM reminder WHERE plan_id = ?", OffsetDateTime.class, planId);
        OffsetDateTime start = OffsetDateTime.parse(plans.get(0).path("start").asString());
        assertThat(triggerAt).isBefore(start);

        // 队列里有成员
        Long size = redis.opsForZSet().size(ReminderService.ZSET_KEY);
        assertThat(size).isNotNull();
        assertThat(size).isGreaterThanOrEqualTo(1);
        cleanup();
    }

    /** 回归：改期生成新方案时，旧方案的 ARMED 提醒必须被取消，否则同一任务会提醒两次 */
    @Test
    void movingPlanCancelsPreviousReminder() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(10);
        seedTask(s.userId(), "改期取消旧提醒", day, day.plusHours(1));

        JsonNode plan = replan(s).get(0);
        UUID planId = UUID.fromString(plan.path("id").asString());
        UUID planTaskId = jdbcTemplate.queryForObject(
                "SELECT task_id FROM plan WHERE id = ?", UUID.class, planId);
        // 评审 I8：共享库上不能对全表断言，必须按本任务过滤
        Integer armedBefore = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reminder WHERE task_id = ? AND state = 'ARMED'", Integer.class, planTaskId);
        assertThat(armedBefore).isEqualTo(1);

        OffsetDateTime newStart = day.plusHours(4);
        mockMvc.perform(post("/api/v1/plans/" + plan.path("id").asString() + "/move")
                        .param("start", newStart.toString())
                        .param("end", newStart.plusMinutes(10).toString())
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(plan.path("version").asInt())))
                .andExpect(status().isOk());

        Integer armedAfter = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reminder WHERE task_id = ? AND state = 'ARMED'", Integer.class, planTaskId);
        Integer cancelled = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reminder WHERE task_id = ? AND state = 'CANCELLED'", Integer.class, planTaskId);
        assertThat(armedAfter).isEqualTo(1);   // 只剩新方案那一条
        assertThat(cancelled).isEqualTo(1);    // 旧的那条被取消
        cleanup();
    }

    @Test
    void dueReminderIsDeliveredAndRemovedFromQueue() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "到点提醒", OffsetDateTime.now(ZONE).plusDays(2), null);
        UUID reminderId = UUID.randomUUID();
        OffsetDateTime past = OffsetDateTime.now().minusMinutes(1);
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, created_at) "
                        + "VALUES (?, ?, NULL, ?, ?, 'POLL', 'ARMED', now())",
                reminderId, s.userId(), taskId, past);
        redis.opsForZSet().add(ReminderService.ZSET_KEY, reminderId.toString(),
                (double) past.toInstant().toEpochMilli());

        reminderService.pollDue();

        String state = jdbcTemplate.queryForObject(
                "SELECT state FROM reminder WHERE id = ?", String.class, reminderId);
        String result = jdbcTemplate.queryForObject(
                "SELECT result FROM reminder WHERE id = ?", String.class, reminderId);
        assertThat(state).isEqualTo("SENT");
        assertThat(result).isEqualTo("DELIVERED");
        assertThat(redis.opsForZSet().score(ReminderService.ZSET_KEY, reminderId.toString())).isNull();

        // 投递要发 ReminderFired（5.4.2）：下游推送/审计据此工作
        var records = redis.opsForStream()
                .range("test:glean:events:reminder_fired", org.springframework.data.domain.Range.unbounded());
        assertThat(records).isNotNull();
        assertThat(records.stream().anyMatch(r ->
                reminderId.toString().equals(String.valueOf(r.getValue().get("reminderId")))
                        && "DELIVERED".equals(String.valueOf(r.getValue().get("result")))
                        && "ReminderFired".equals(String.valueOf(r.getValue().get("eventType"))))).isTrue();
        cleanup();
    }

    /** 事件里的 result 必须与库里一致：抑制的提醒同样要发（否则忽略率统计不准） */
    @Test
    void firedEventCarriesStoredResult() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "被抑制提醒", OffsetDateTime.now(ZONE).plusDays(3), null);
        UUID reminderId = UUID.randomUUID();
        OffsetDateTime past = OffsetDateTime.now().minusMinutes(1);
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, created_at) "
                        + "VALUES (?, ?, NULL, ?, ?, 'POLL', 'ARMED', now())",
                reminderId, s.userId(), taskId, past);
        redis.opsForZSet().add(ReminderService.ZSET_KEY, reminderId.toString(),
                (double) past.toInstant().toEpochMilli());
        reminderService.pollDue();

        var records = redis.opsForStream()
                .range("test:glean:events:reminder_fired", org.springframework.data.domain.Range.unbounded());
        String storedResult = jdbcTemplate.queryForObject(
                "SELECT result FROM reminder WHERE id = ?", String.class, reminderId);
        assertThat(records.stream().anyMatch(r ->
                reminderId.toString().equals(String.valueOf(r.getValue().get("reminderId")))
                        && storedResult.equals(String.valueOf(r.getValue().get("result"))))).isTrue();
        cleanup();
    }

    @Test
    void ackIsIdempotentAndListFiltersByTask() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "确认提醒", OffsetDateTime.now(ZONE).plusDays(2), null);
        UUID reminderId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, result, created_at) "
                        + "VALUES (?, ?, NULL, ?, ?, 'POLL', 'SENT', 'DELIVERED', now())",
                reminderId, s.userId(), taskId, OffsetDateTime.now());

        ack(s, reminderId, "ACKED");
        ack(s, reminderId, "ACKED");   // 重复确认不报错

        MvcResult res = mockMvc.perform(get("/api/v1/reminders")
                        .param("taskId", taskId.toString())
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(data.size()).isEqualTo(1);
        assertThat(data.get(0).path("result").asString()).isEqualTo("ACKED");
        cleanup();
    }

    /** 延期：旧提醒取消、新提醒按新时刻入队；过时/已取消的延期被拒（5.7.3.6） */
    @Test
    void snoozeReplacesReminderWithNewTrigger() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "延期用例", OffsetDateTime.now(ZONE).plusDays(2), null);
        UUID reminderId = UUID.randomUUID();
        OffsetDateTime original = OffsetDateTime.now().plusMinutes(30);
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, created_at) "
                        + "VALUES (?, ?, NULL, ?, ?, 'POLL', 'ARMED', now())",
                reminderId, s.userId(), taskId, original);
        redis.opsForZSet().add(ReminderService.ZSET_KEY, reminderId.toString(),
                (double) original.toInstant().toEpochMilli());

        OffsetDateTime until = OffsetDateTime.now().plusHours(3);
        MvcResult res = mockMvc.perform(post("/api/v1/reminders/" + reminderId + "/snooze")
                        .param("snoozeUntil", until.toString())
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        String newId = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("id").asString();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM reminder WHERE id = ?", String.class, reminderId)).isEqualTo("CANCELLED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM reminder WHERE id = ?::uuid", String.class, newId)).isEqualTo("ARMED");
        assertThat(redis.opsForZSet().score(ReminderService.ZSET_KEY, reminderId.toString())).isNull();
        assertThat(redis.opsForZSet().score(ReminderService.ZSET_KEY, newId)).isNotNull();

        // 过去的时间点延期 → 400
        mockMvc.perform(post("/api/v1/reminders/" + newId + "/snooze")
                        .param("snoozeUntil", OffsetDateTime.now().minusHours(1).toString())
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isBadRequest());

        // 已取消的提醒再延期 → 409
        mockMvc.perform(post("/api/v1/reminders/" + reminderId + "/snooze")
                        .param("snoozeUntil", OffsetDateTime.now().plusHours(1).toString())
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isConflict());
        cleanup();
    }

    /** 断线补发（#49）：只返回「已投递未确认」，ack 之后消失，被抑制的不进清单 */
    @Test
    void pendingListsDeliveredUnackedOnly() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "补发用例", OffsetDateTime.now(ZONE).plusDays(2), null);
        UUID delivered = seedReminder(s.userId(), taskId, ReminderServiceZsetNow(), "SENT", "DELIVERED");
        UUID suppressed = seedReminder(s.userId(), taskId, ReminderServiceZsetNow(), "SENT", "SUPPRESSED");

        MvcResult res = mockMvc.perform(get("/api/v1/reminders/pending")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        var data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        var ids = new java.util.ArrayList<String>();
        data.forEach(node -> ids.add(node.path("id").asString()));
        assertThat(ids).contains(delivered.toString());
        assertThat(ids).doesNotContain(suppressed.toString());

        ack(s, delivered, "ACKED");

        MvcResult after = mockMvc.perform(get("/api/v1/reminders/pending")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        var dataAfter = objectMapper.readTree(after.getResponse().getContentAsString()).path("data");
        assertThat(dataAfter.size()).isZero();
        cleanup();
    }

    private java.time.OffsetDateTime ReminderServiceZsetNow() {
        return OffsetDateTime.now().minusMinutes(5);
    }

    private UUID seedReminder(UUID userId, UUID taskId, OffsetDateTime triggerAt, String state, String result) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, result, created_at) "
                        + "VALUES (?, ?, NULL, ?, ?, 'POLL', ?, ?, now())",
                id, userId, taskId, triggerAt, state, result);
        return id;
    }

    private void ack(Session s, UUID reminderId, String result) throws Exception {
        mockMvc.perform(post("/api/v1/reminders/" + reminderId + "/ack")
                        .param("result", result)
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk());
    }

    private JsonNode replan(Session s) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/plans/replan")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    private UUID seedTask(UUID userId, String title, OffsetDateTime start, OffsetDateTime end) {
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, title, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, window_start, window_end, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, '取件', ?, ?, 0.60, 'CONFIRMED', '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId, title, start, end);
        tasks.add(taskId);
        fragments.add(fragmentId);
        return taskId;
    }

    /**
     * 同意级别 L0：提醒列表与补发都必须被拒（E5005）。
     * 提醒含任务标题与时间，属于用户数据，不能因为"只是读"就放行。
     */
    @Test
    void l0UserIsRejectedOnReminderEndpoints() throws Exception {
        Session s = newSession();
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\",\"scope\":{},\"clientRequestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/reminders")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(get("/api/v1/reminders/pending")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
        // 写操作同样要门禁（审查发现 ack/snooze 之前完全没有 atLeast）
        mockMvc.perform(post("/api/v1/reminders/" + UUID.randomUUID() + "/ack")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(post("/api/v1/reminders/ack-all")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(post("/api/v1/reminders/" + UUID.randomUUID() + "/snooze")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .param("snoozeUntil", OffsetDateTime.now().plusHours(1).toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
    }

    /**
     * 越权：别人的提醒不能 ack、也不能 snooze。
     * 提醒 id 可被猜到，按 userId 过滤是唯一防线；两者都应回 E4001（不区分"不存在"与"不是你的"）。
     */
    @Test
    void otherUsersReminderCannotBeAckedOrSnoozed() throws Exception {
        Session owner = newSession();
        UUID taskId = seedTask(owner.userId(), "别人的提醒", OffsetDateTime.now(ZONE).plusDays(2), null);
        UUID reminderId = UUID.randomUUID();
        // 用**未来**时刻：过去的 ARMED 会被对账补进队列、再被投递成 SENT，
        // 断言 state=='ARMED' 就会偶发失败（审查指出）
        OffsetDateTime future = OffsetDateTime.now().plusHours(2);
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, created_at) "
                        + "VALUES (?, ?, NULL, ?, ?, 'POLL', 'ARMED', now())",
                reminderId, owner.userId(), taskId, future);

        Session stranger = newSession();
        mockMvc.perform(post("/api/v1/reminders/" + reminderId + "/ack")
                        .header("Authorization", "Bearer " + stranger.accessToken()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("E4001"));
        mockMvc.perform(post("/api/v1/reminders/" + reminderId + "/snooze")
                        .header("Authorization", "Bearer " + stranger.accessToken())
                        .param("snoozeUntil", OffsetDateTime.now().plusHours(1).toString()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("E4001"));
        // 原提醒不受影响
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM reminder WHERE id = ?", String.class, reminderId)).isEqualTo("ARMED");
        cleanup();
    }

    /** 日程重构 P3：pending 返回关联日程标题/分类/排程时间/地点与原文摘要，且 ack-all 仅清理本人待确认提醒 */
    @Test
    void pendingReturnsTaskContextAndAckAllClearsCurrentUserOnly() throws Exception {
        Session alice = newSession();
        Session bob = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(10);
        UUID aliceTask = seedTask(alice.userId(), "北门取快递", day, day.plusHours(1));
        jdbcTemplate.update("UPDATE task SET place_text = '菜鸟驿站2号柜' WHERE id = ?", aliceTask);
        jdbcTemplate.update(
                "UPDATE message_fragment SET text = '您的快递已到菜鸟驿站，取件码 4-2-108，请尽快领取' "
                        + "WHERE id = (SELECT source_message_id FROM task WHERE id = ?)",
                aliceTask);
        JsonNode alicePlans = replan(alice);
        UUID alicePlanId = UUID.fromString(alicePlans.get(0).path("id").asString());

        UUID r1 = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, result, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'POLL', 'SENT', 'DELIVERED', now())",
                r1, alice.userId(), alicePlanId, aliceTask, OffsetDateTime.now().minusMinutes(3));
        UUID r2 = seedReminder(alice.userId(), aliceTask, OffsetDateTime.now().minusMinutes(1), "SENT", "DELIVERED");

        UUID bobTask = seedTask(bob.userId(), "Bob的任务", day, day.plusHours(1));
        seedReminder(bob.userId(), bobTask, OffsetDateTime.now().minusMinutes(2), "SENT", "DELIVERED");

        MvcResult pendingRes = mockMvc.perform(get("/api/v1/reminders/pending")
                        .header("Authorization", "Bearer " + alice.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode pendingData = objectMapper.readTree(pendingRes.getResponse().getContentAsString()).path("data");
        assertThat(pendingData.size()).isEqualTo(2);
        JsonNode first = pendingData.get(0);
        assertThat(first.path("taskTitle").asString()).isEqualTo("北门取快递");
        assertThat(first.path("taskType").asString()).isEqualTo("PICKUP");
        assertThat(first.path("taskTypeLabel").asString()).isEqualTo("取件");
        assertThat(first.path("place").asString()).isEqualTo("菜鸟驿站2号柜");
        assertThat(first.path("sourceSnippet").asString()).contains("4-2-108");
        assertThat(first.path("planStart").asString()).isNotBlank();
        assertThat(first.path("planEnd").asString()).isNotBlank();

        // 批量全部已读
        MvcResult ackAllRes = mockMvc.perform(post("/api/v1/reminders/ack-all")
                        .header("Authorization", "Bearer " + alice.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(ackAllRes.getResponse().getContentAsString())
                .path("data").path("ackedCount").asInt()).isEqualTo(2);

        // Alice 已清空，Bob 未受影响
        MvcResult aliceAfter = mockMvc.perform(get("/api/v1/reminders/pending")
                        .header("Authorization", "Bearer " + alice.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(aliceAfter.getResponse().getContentAsString()).path("data").size()).isZero();

        MvcResult bobAfter = mockMvc.perform(get("/api/v1/reminders/pending")
                        .header("Authorization", "Bearer " + bob.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(bobAfter.getResponse().getContentAsString()).path("data").size()).isEqualTo(1);
        cleanup();
    }

    private void cleanup() {
        // 先清 Redis 队列成员，再删行：否则会留下孤儿成员（评审 B1）
        for (UUID taskId : tasks) {
            jdbcTemplate.queryForList("SELECT id::text FROM reminder WHERE task_id = ?", String.class, taskId)
                    .forEach(member -> redis.opsForZSet().remove(ReminderService.ZSET_KEY, member));
        }
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM reminder WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM plan WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM task WHERE id = ?", id));
        fragments.forEach(id -> jdbcTemplate.update("DELETE FROM message_fragment WHERE id = ?", id));
        tasks.clear();
        fragments.clear();
        plans.clear();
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
                                + "\"deviceId\":\"dev-remind\",\"platform\":\"Web\"}"))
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