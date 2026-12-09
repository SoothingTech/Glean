package com.soothingtech.glean.view;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 日历投影（#52）：左闭右开区间；跨边界任务保留；终态任务不进日历。
 */
@SpringBootTest
class CalendarViewIntegrationTest {

    private static final OffsetDateTime BASE = OffsetDateTime.parse("2026-12-10T00:00:00+08:00");

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;

    private final List<UUID> createdTasks = new ArrayList<>();
    private final List<UUID> createdFragments = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void calendarReturnsTasksOverlappingRange() throws Exception {
        Session session = newSession();
        try {
            UUID inside = seedTask(session.userId(), "区间内", BASE.plusHours(2), BASE.plusHours(3), "CANDIDATE");
            UUID before = seedTask(session.userId(), "区间前", BASE.minusDays(2), BASE.minusDays(1), "CANDIDATE");
            UUID cross = seedTask(session.userId(), "跨左边界", BASE.minusHours(1), BASE.plusHours(1), "CONFIRMED");
            UUID atEnd = seedTask(session.userId(), "结束点等于起点", BASE.minusHours(2), BASE, "CANDIDATE");

            JsonNode items = calendar(session.accessToken(),
                    BASE.toString(), BASE.plusDays(1).toString()).path("items");

            List<String> titles = new ArrayList<>();
            items.forEach(node -> titles.add(node.path("title").asString()));

            assertThat(titles).contains("区间内", "跨左边界");
            assertThat(titles).doesNotContain("区间前", "结束点等于起点");
            assertThat(items.size()).isEqualTo(2);

            // 字段与时间正确
            JsonNode first = items.get(0);
            assertThat(first.path("start").asString()).startsWith("2026-12-09T23:00:00");
            assertThat(first.path("taskId").asString()).isEqualTo(cross.toString());

            // 结束时间恰好等于 to 的任务也不出现（左闭右开）
            UUID atTo = seedTask(session.userId(), "起点等于终点", BASE.plusDays(1), BASE.plusDays(1).plusHours(1), "CANDIDATE");
            JsonNode again = calendar(session.accessToken(), BASE.toString(), BASE.plusDays(1).toString()).path("items");
            List<String> againTitles = new ArrayList<>();
            again.forEach(node -> againTitles.add(node.path("title").asString()));
            assertThat(againTitles).doesNotContain("起点等于终点");
            assertThat(atTo).isNotNull();
        } finally {
            cleanup();
        }
    }

    @Test
    void invalidRangeIsRejected() throws Exception {
        String phone = "131" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        String token = login(phone);
        MvcResult res = mockMvc.perform(get("/api/v1/views/calendar")
                        .param("from", BASE.toString())
                        .param("to", BASE.toString())
                        .header("Authorization", "Bearer " + token))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(400);
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString()).path("code").asString())
                .isEqualTo("E9001");
    }

    private JsonNode calendar(String token, String from, String to) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/views/calendar")
                        .param("from", from)
                        .param("to", to)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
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
                        + "VALUES (?, ?, ?, ?, '取件', ?, ?, 0.50, ?, '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId, title, start, end, status);
        createdTasks.add(taskId);
        createdFragments.add(fragmentId);
        return taskId;
    }

    private void cleanup() {
        createdTasks.forEach(id -> jdbcTemplate.update("DELETE FROM task WHERE id = ?", id));
        createdFragments.forEach(id -> jdbcTemplate.update("DELETE FROM message_fragment WHERE id = ?", id));
        createdTasks.clear();
        createdFragments.clear();
    }

    private Session newSession() throws Exception {
        String phone = "130" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        String token = login(phone);
        MvcResult me = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());
        return new Session(token, userId);
    }

    private String login(String phone) throws Exception {
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-calendar\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
    }

    private record Session(String accessToken, UUID userId) {
    }
}
