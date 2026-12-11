package com.soothingtech.glean.task;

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

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 任务写路径（#34）：确认/完成/取消/编辑/撤销、乐观锁与非法迁移。
 */
@SpringBootTest
@ActiveProfiles("test")
@org.springframework.test.context.TestPropertySource(properties =
        "glean.events.task-closed-key=test:glean:events:task_closed:write")
class TaskWriteIntegrationTest {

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
        cleanup();   // 断言失败时用例末尾的 cleanup 不会执行
    }

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void confirmThenIdempotentThenDone() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "明天取快递");

        JsonNode first = postOk(s, "/api/v1/tasks/" + taskId + "/confirm", null);
        assertThat(first.path("status").asString()).isEqualTo("CONFIRMED");
        assertThat(first.path("version").asInt()).isEqualTo(1);

        // 重复确认：幂等，不报错也不再加版本
        JsonNode again = postOk(s, "/api/v1/tasks/" + taskId + "/confirm", null);
        assertThat(again.path("status").asString()).isEqualTo("CONFIRMED");
        assertThat(again.path("version").asInt()).isEqualTo(1);

        JsonNode done = postOk(s, "/api/v1/tasks/" + taskId + "/done", null);
        assertThat(done.path("status").asString()).isEqualTo("DONE");
        cleanup();
    }

    /**
     * 回归：真实链路的任务在建任务时就写了一条 CREATED 修订（version=0）。
     * 首次迁移如果不等 @Version 自增就写修订，会撞 (task_id, version) 唯一键，
     * 表现为 500 被 /error 二次分派成 401。——本用例专门锁住这个坑。
     */
    @Test
    void transitionWorksForTaskCreatedByPipeline() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "流水线建的任务");
        seedCreatedRevision(taskId);

        JsonNode confirmed = postOk(s, "/api/v1/tasks/" + taskId + "/confirm", null);
        assertThat(confirmed.path("status").asString()).isEqualTo("CONFIRMED");
        assertThat(confirmed.path("version").asInt()).isEqualTo(1);

        // 撤销也应在有 CREATED 修订的情况下正常工作
        JsonNode undone = postOk(s, "/api/v1/tasks/" + taskId + "/undo", null);
        assertThat(undone.path("status").asString()).isEqualTo("CANDIDATE");
        cleanup();
    }

    @Test
    void staleVersionIsRejected() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "版本冲突用例");
        postOk(s, "/api/v1/tasks/" + taskId + "/confirm", null);

        // 用过期版本 0 再改：应 409 E5003
        MvcResult res = mockMvc.perform(patch("/api/v1/tasks/" + taskId)
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", "0")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"改标题\"}"))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(409);
        assertThat(code(res)).isEqualTo("E5003");
        cleanup();
    }

    @Test
    void illegalTransitionIsRejected() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "非法迁移用例");
        // CANDIDATE 不能直接 DONE
        MvcResult res = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/done")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(409);
        assertThat(code(res)).isEqualTo("E2006");
        cleanup();
    }

    @Test
    void cancelIsTerminal() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "取消后不可确认");
        JsonNode cancelled = postOk(s, "/api/v1/tasks/" + taskId + "/cancel", null);
        assertThat(cancelled.path("status").asString()).isEqualTo("CANCELLED");

        MvcResult res = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/confirm")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(409);
        assertThat(code(res)).isEqualTo("E2006");
        cleanup();
    }

    @Test
    void patchUpdatesTitleAndUndoRestoresStatus() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "原标题");
        JsonNode confirmed = postOk(s, "/api/v1/tasks/" + taskId + "/confirm", null);
        int version = confirmed.path("version").asInt();

        // PATCH 改标题并带版本号
        MvcResult patchedRes = mockMvc.perform(patch("/api/v1/tasks/" + taskId)
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("If-Match", String.valueOf(version))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"新标题\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode patched = data(patchedRes);
        assertThat(patched.path("title").asString()).isEqualTo("新标题");
        assertThat(patched.path("version").asInt()).isEqualTo(version + 1);

        // 撤销最近一次写入：状态回到 CONFIRMED（上次写入是 PATCH，状态不变）
        JsonNode undone = postOk(s, "/api/v1/tasks/" + taskId + "/undo", null);
        assertThat(undone.path("status").asString()).isEqualTo("CONFIRMED");

        // 再撤销一次：最近一次已是 UNDONE，应拒绝
        MvcResult twice = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/undo")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andReturn();
        assertThat(twice.getResponse().getStatus()).isEqualTo(409);
        assertThat(code(twice)).isEqualTo("E2004");
        cleanup();
    }

    @Test
    void undoExpiresAfterFiveMinutes() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "撤销过期用例");
        postOk(s, "/api/v1/tasks/" + taskId + "/confirm", null);

        jdbcTemplate.update(
                "UPDATE task_revision SET created_at = now() - interval '6 minutes' WHERE task_id = ?", taskId);

        MvcResult res = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/undo")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(409);
        assertThat(code(res)).isEqualTo("E2004");
        cleanup();
    }

    /**
     * 越权：done / cancel / undo 也必须按 userId 过滤（审查指出只测了 PATCH/confirm）。
     * 三个端点都走 transition/undo 的 load()，应统一 E2001，且状态不变。
     */
    @Test
    void otherUsersTaskCannotBeTransitionedOrUndone() throws Exception {
        Session owner = newSession();
        UUID taskId = seedTask(owner.userId(), "别人的状态机");
        Session stranger = newSession();

        for (String action : new String[] {"confirm", "done", "cancel", "undo"}) {
            MvcResult res = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/" + action)
                            .header("Authorization", "Bearer " + stranger.accessToken()))
                    .andReturn();
            assertThat(res.getResponse().getStatus())
                    .as("action=%s 应 404", action).isEqualTo(404);
            assertThat(code(res)).as("action=%s 应 E2001", action).isEqualTo("E2001");
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, taskId)).isEqualTo("CANDIDATE");
        cleanup();
    }

    /** L0 用户不能写：PATCH/confirm 都要 403/E5005，且任务状态不变（门禁在 TaskWriteService.requireWritable） */
    @Test
    void l0UserCannotWriteTask() throws Exception {
        Session s = newSession();
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\",\"scope\":{},\"clientRequestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());
        UUID taskId = seedTask(s.userId(), "L0 写路径");

        mockMvc.perform(patch("/api/v1/tasks/" + taskId)
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"不该生效\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/confirm")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT title FROM task WHERE id = ?", String.class, taskId)).isEqualTo("L0 写路径");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, taskId)).isEqualTo("CANDIDATE");
        cleanup();
    }

    /**
     * 越权：别人的任务不能改、不能确认；必须回 E2001（不区分"不存在"与"不是你的"，避免泄露存在性）。
     * 同时断言数据没被改动——只查状态码可能漏掉"改了但返回 404"的实现。
     */
    @Test
    void otherUsersTaskCannotBeModified() throws Exception {
        Session owner = newSession();
        UUID taskId = seedTask(owner.userId(), "别人的任务");
        Session stranger = newSession();

        MvcResult patchRes = mockMvc.perform(patch("/api/v1/tasks/" + taskId)
                        .header("Authorization", "Bearer " + stranger.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"被篡改\"}"))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(code(patchRes)).isEqualTo("E2001");

        MvcResult confirmRes = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/confirm")
                        .header("Authorization", "Bearer " + stranger.accessToken()))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(code(confirmRes)).isEqualTo("E2001");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT title FROM task WHERE id = ?", String.class, taskId)).isEqualTo("别人的任务");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, taskId)).isEqualTo("CANDIDATE");
        cleanup();
    }

    private JsonNode postOk(Session s, String url, String ifMatch) throws Exception {
        var builder = post(url).header("Authorization", "Bearer " + s.accessToken());
        if (ifMatch != null) {
            builder = builder.header("If-Match", ifMatch);
        }
        MvcResult res = mockMvc.perform(builder).andExpect(status().isOk()).andReturn();
        return data(res);
    }

    private JsonNode data(MvcResult res) throws Exception {
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    private String code(MvcResult res) throws Exception {
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("code").asString();
    }

    private UUID seedTask(UUID userId, String title) {
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, title, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, '取件', 0.50, 'CANDIDATE', '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId, title);
        tasks.add(taskId);
        fragments.add(fragmentId);
        return taskId;
    }

    /** 模拟建任务时写入的 CREATED 修订（version=0），与 TaskSkeletonService 一致 */
    private void seedCreatedRevision(UUID taskId) {
        jdbcTemplate.update(
                "INSERT INTO task_revision (id, task_id, version, action, before, after, created_at) "
                        + "VALUES (?, ?, 0, 'CREATED', '{}'::jsonb, '{}'::jsonb, now())",
                UUID.randomUUID(), taskId);
    }

    /** 取消也要发 TaskClosed，且 status 是 CANCELLED */
    @Test
    void cancelPublishesTaskClosedWithCancelledStatus() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "取消事件");
        postOk(s, "/api/v1/tasks/" + taskId + "/cancel", null);

        var records = redis.opsForStream()
                .range("test:glean:events:task_closed:write", org.springframework.data.domain.Range.unbounded());
        assertThat(records).isNotNull();
        assertThat(records.stream().anyMatch(r ->
                taskId.toString().equals(String.valueOf(r.getValue().get("taskId")))
                        && "CANCELLED".equals(String.valueOf(r.getValue().get("status"))))).isTrue();
        cleanup();
    }

    /** 完成/取消要发 TaskClosed（5.4.2）：plan/remind 订阅后立刻释放时段与提醒 */
    @Test
    void donePublishesTaskClosedEvent() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "事件发布");
        // 先确认再完成（合法迁移路径）
        postOk(s, "/api/v1/tasks/" + taskId + "/confirm", null);
        postOk(s, "/api/v1/tasks/" + taskId + "/done", null);

        var records = redis.opsForStream()
                .range("test:glean:events:task_closed:write", org.springframework.data.domain.Range.unbounded());
        assertThat(records).isNotNull();
        assertThat(records.stream().anyMatch(r -> taskId.toString()
                .equals(String.valueOf(r.getValue().get("taskId"))))).isTrue();
        assertThat(records.stream().anyMatch(r -> "TaskClosed"
                .equals(String.valueOf(r.getValue().get("eventType"))))).isTrue();
        cleanup();
    }

    private void cleanup() {
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM task WHERE id = ?", id));
        fragments.forEach(id -> jdbcTemplate.update("DELETE FROM message_fragment WHERE id = ?", id));
        tasks.clear();
        fragments.clear();
    }

    private Session newSession() throws Exception {
        String phone = "139" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-write\",\"platform\":\"Web\"}"))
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