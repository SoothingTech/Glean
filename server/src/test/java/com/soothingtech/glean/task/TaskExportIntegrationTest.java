package com.soothingtech.glean.task;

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
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 任务 CSV 导出（5.7.3.7）：列顺序冻结、type/status 导出 code、按 RFC 4180 转义、支持状态过滤。
 */
@SpringBootTest
@ActiveProfiles("test")
class TaskExportIntegrationTest {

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

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void exportsFrozenHeaderAndEscapedRows() throws Exception {
        Session s = newSession();
        seedTask(s.userId(), "取快递,顺便买\"牛奶\"", "CONFIRMED");
        seedTask(s.userId(), "普通任务", "CANDIDATE");

        MvcResult res = mockMvc.perform(get("/api/v1/export/tasks.csv")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        String csv = res.getResponse().getContentAsString();

        assertThat(csv).startsWith("\uFEFF");
        String[] lines = csv.replace("\uFEFF", "").split("\r\n");
        assertThat(lines[0]).isEqualTo("id,taskId,title,type,status,deadline,placeId,confidence,updatedAt");
        assertThat(lines).hasSize(3);
        // 标题里的逗号与引号按 RFC 4180 处理：整段加引号、内部引号翻倍
        assertThat(csv).contains("\"取快递,顺便买\"\"牛奶\"\"\"");
        // type/status 导出 code
        assertThat(csv).contains("PICKUP");
        assertThat(csv).contains("CONFIRMED");
        // id 与 taskId 同值
        String dataLine = lines[1];
        String[] cols = dataLine.split(",", 3);
        assertThat(cols[0]).isEqualTo(cols[1]);
    }

    /** L0 用户不能导出：导出是个人数据的批量外带，必须过同意级别门禁 */
    @Test
    void l0UserCannotExport() throws Exception {
        Session s = newSession();
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\",\"scope\":{},\"clientRequestId\":\"" + java.util.UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());
        seedTask(s.userId(), "L0 不该导出", "CONFIRMED");

        MvcResult res = mockMvc.perform(get("/api/v1/export/tasks.csv")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"))
                .andReturn();
        // 响应体必须没有 CSV 内容（不能"报错但泄露了数据"）
        assertThat(res.getResponse().getContentAsString()).doesNotContain("L0 不该导出");
    }

    /** 公式注入：= + - @ 开头的单元格必须前置单引号（OWASP CSV Injection） */
    @Test
    void guardsAgainstCsvFormulaInjection() throws Exception {
        Session s = newSession();
        seedTask(s.userId(), "=1+1", "CONFIRMED");
        seedTask(s.userId(), "@cmd", "CONFIRMED");

        MvcResult res = mockMvc.perform(get("/api/v1/export/tasks.csv")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        String csv = res.getResponse().getContentAsString();
        assertThat(csv).contains("'=1+1");
        assertThat(csv).contains("'@cmd");
        assertThat(csv).doesNotContain(",=1+1,");
    }

    /** 跨用户隔离：只导出自己的任务 */
    @Test
    void doesNotLeakOtherUsersTasks() throws Exception {
        Session owner = newSession();
        Session stranger = newSession();
        seedTask(owner.userId(), "我的任务", "CONFIRMED");

        MvcResult res = mockMvc.perform(get("/api/v1/export/tasks.csv")
                        .header("Authorization", "Bearer " + stranger.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        String csv = res.getResponse().getContentAsString();
        assertThat(csv).doesNotContain("我的任务");
        assertThat(csv.replace("\uFEFF", "").split("\r\n")).hasSize(1);   // 只有表头
    }

    /** ?bom=false 时应无 BOM；响应带 no-store，避免个人数据被缓存 */
    @Test
    void bomCanBeDisabledAndResponseIsNotCacheable() throws Exception {
        Session s = newSession();
        seedTask(s.userId(), "无 BOM 导出", "CONFIRMED");

        MvcResult res = mockMvc.perform(get("/api/v1/export/tasks.csv")
                        .param("bom", "false")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        String csv = res.getResponse().getContentAsString();
        assertThat(csv).doesNotStartWith("\uFEFF");
        assertThat(csv).startsWith("id,taskId,title");
        assertThat(res.getResponse().getHeader("Cache-Control")).contains("no-store");
    }

    @Test
    void filtersByStatusAndRejectsUnknown() throws Exception {
        Session s = newSession();
        seedTask(s.userId(), "已确认的", "CONFIRMED");
        seedTask(s.userId(), "候选的", "CANDIDATE");

        MvcResult res = mockMvc.perform(get("/api/v1/export/tasks.csv")
                        .param("status", "CONFIRMED")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        String csv = res.getResponse().getContentAsString();
        assertThat(csv).contains("已确认的");
        assertThat(csv).doesNotContain("候选的");

        MvcResult bad = mockMvc.perform(get("/api/v1/export/tasks.csv")
                        .param("status", "NOT_A_STATUS")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(objectMapper.readTree(bad.getResponse().getContentAsString()).path("code").asString())
                .isEqualTo("E9001");

        // limit<=0 与 /tasks 一致：取默认值，而不是压成 1 行
        MvcResult zero = mockMvc.perform(get("/api/v1/export/tasks.csv")
                        .param("limit", "0")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(zero.getResponse().getContentAsString().replace("\uFEFF", "")
                .split("\r\n")).hasSize(3);   // 表头 + 2 条
    }

    private UUID seedTask(UUID userId, String title, String status) {
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, title, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, '取件', 0.90, ?, '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId, title, status);
        return taskId;
    }

    private Session newSession() throws Exception {
        String phone = "137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dev-csv\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk()).andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult me = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());
        return new Session(token, userId);
    }

    private record Session(String accessToken, UUID userId) {
    }
}