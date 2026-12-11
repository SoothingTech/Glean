package com.soothingtech.glean.ingest;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.ingest.domain.IngestOutboxRepository;
import com.soothingtech.glean.ingest.domain.IngestRetryRepository;
import com.soothingtech.glean.ingest.domain.MessageFragmentRepository;
import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.event.ConsentChangedConsumer;
import com.soothingtech.glean.ingest.facade.IdempotencyKey;
import com.soothingtech.glean.ingest.facade.IngestFacade;
import com.soothingtech.glean.ingest.facade.IngestResult;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
class IngestIntegrationTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private IngestFacade ingestFacade;

    @Autowired
    private MessageQueryFacade messageQueryFacade;

    @Autowired
    private MessageFragmentRepository fragmentRepository;

    @Autowired
    private IngestOutboxRepository outboxRepository;

    @Autowired
    private IngestRetryRepository retryRepository;

    @Autowired
    private ConsentChangedConsumer consentChangedConsumer;

    private MockMvc mockMvc;

    @BeforeEach
    void setupMockMvc() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void fullIngestLifecycleAcrossSourcesAndConsentLevels() throws Exception {
        String phone = "139" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        AuthSession session = loginAs(phone);
        String token = session.accessToken();
        UUID userId = session.userId();

        // 1. L1 手动投递命中待办特征 -> 入库并写 Outbox
        MvcResult manualRes = mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "idem-manual-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "text": "周五下午三点前到菜鸟驿站取下快递，取件码 8-2-1234",
                                  "channel": "TEXT",
                                  "senderId": "13800001234"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.prefiltered").value(true))
                .andExpect(jsonPath("$.data.deduped").value(false))
                .andReturn();

        UUID firstId = UUID.fromString(
                objectMapper.readTree(manualRes.getResponse().getContentAsString()).path("data").path("messageId").asString());
        assertThat(messageQueryFacade.byId(firstId)).isPresent();
        assertThat(messageQueryFacade.byId(firstId).get().senderId()).isEqualTo("138****1234");
        assertThat(outboxRepository.count()).isGreaterThan(0);

        // 2. 相同语义归一化后 5 分钟内去重（E1003 静默，code=0，deduped=true）
        mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "text": "　周五下午三点前到菜鸟驿站取下快递，取件码　８－２－１２３４ 📦 ",
                                  "channel": "TEXT",
                                  "senderId": "13800001234"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.deduped").value(true))
                .andExpect(jsonPath("$.data.accepted").value(false))
                .andExpect(jsonPath("$.data.messageId").value(firstId.toString()));

        // 3. 幂等键复用但载荷不同 -> 409 E5004
        mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "idem-manual-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "text": "明天交电费",
                                  "channel": "TEXT"
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("E5004"));

        // 4. D1 丢弃路径：未命中待办特征，仍入库但 accepted=false
        mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "text": "哈哈哈哈今天天气真好",
                                  "channel": "TEXT"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.prefiltered").value(false))
                .andExpect(jsonPath("$.data.accepted").value(false));

        // 4.5 验证碎片分页列表查询（含无筛选条件、条件筛选与游标翻页）
        MvcResult pageRes = mockMvc.perform(get("/api/v1/ingest/fragments?limit=1")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.nextCursor").isNotEmpty())
                .andReturn();
        String nextCursor = objectMapper.readTree(pageRes.getResponse().getContentAsString())
                .path("data").path("nextCursor").asString();
        mockMvc.perform(get("/api/v1/ingest/fragments")
                        .param("limit", "5")
                        .param("sourceId", "MANUAL")
                        .param("prefiltered", "true")
                        .param("cursor", nextCursor)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"));

        // 5. 不支持的消息源 -> HTTP 200 + E1001
        mockMvc.perform(post("/api/v1/ingest/dispatch")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sourceType": "TELEGRAM",
                                  "text": "明天交电费"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("E1001"));

        // 6. L1 下访问 QQ 机器人 -> 403 E5005
        mockMvc.perform(post("/api/v1/ingest/bot/qq")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "message_type": "group",
                                  "group_id": "123456",
                                  "user_id": "8888",
                                  "message_id": "qq-1",
                                  "raw_message": "明天图书馆还书"
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));

        // 7. 升级至 L2（限定 qqGroups = ["123456"]）
        updateConsent(token, "L2", "{\"qqGroups\":[\"123456\"],\"notifyApps\":[\"com.tencent.mm\"]}");

        // 白名单群命中
        mockMvc.perform(post("/api/v1/ingest/bot/qq")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "post_type": "message",
                                  "message_type": "group",
                                  "group_id": "123456",
                                  "user_id": "8888",
                                  "message_id": "qq-1",
                                  "raw_message": "[CQ:at,qq=100] 明天上午去图书馆还书"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.accepted").value(true));

        // 同一 message_id 重复回调 -> 去重
        mockMvc.perform(post("/api/v1/ingest/bot/qq")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "message_type": "group",
                                  "group_id": "123456",
                                  "user_id": "8888",
                                  "message_id": "qq-1",
                                  "raw_message": "[CQ:at,qq=100] 明天上午去图书馆还书"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deduped").value(true));

        // 非白名单群被过滤
        mockMvc.perform(post("/api/v1/ingest/bot/qq")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "message_type": "group",
                                  "group_id": "999999",
                                  "user_id": "8888",
                                  "message_id": "qq-2",
                                  "raw_message": "明天交电费"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accepted").value(false))
                .andExpect(jsonPath("$.data.reason").value("GROUP_NOT_IN_WHITELIST"));

        // 机器人离线 -> E1004 并写入 ingest_retry
        mockMvc.perform(put("/api/v1/ingest/sources/QQ/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\":false,\"note\":\"测试离线\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.online").value(false));

        long retryBefore = retryRepository.countByUserIdAndStatus(userId, "PENDING");
        mockMvc.perform(post("/api/v1/ingest/bot/qq")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "message_type": "group",
                                  "group_id": "123456",
                                  "user_id": "8888",
                                  "message_id": "qq-offline-1",
                                  "raw_message": "周五前交电费 30 元"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("E1004"));
        assertThat(retryRepository.countByUserIdAndStatus(userId, "PENDING")).isEqualTo(retryBefore + 1);

        // 8. 升级至 L3 测试端侧通知批量上报
        updateConsent(token, "L3", "{\"qqGroups\":[\"123456\"],\"notifyApps\":[\"com.tencent.mm\"]}");

        // 超过 50 条通知 -> 400 E9001
        StringBuilder tooManyItems = new StringBuilder("{\"items\":[");
        for (int i = 0; i < 51; i++) {
            if (i > 0) tooManyItems.append(',');
            tooManyItems.append("{\"appPackage\":\"com.tencent.mm\",\"text\":\"明天交电费 ").append(i).append("\"}");
        }
        tooManyItems.append("]}");
        mockMvc.perform(post("/api/v1/ingest/notification")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tooManyItems.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("E9001"));

        mockMvc.perform(post("/api/v1/ingest/notification")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "items": [
                                    {
                                      "appPackage": "com.tencent.mm",
                                      "title": "班级通知",
                                      "text": "周三前交班费 20 元",
                                      "senderId": "monitor",
                                      "notificationId": "n-1"
                                    },
                                    {
                                      "appPackage": "com.other.app",
                                      "title": "广告",
                                      "text": "周五前取快递",
                                      "senderId": "promo",
                                      "notificationId": "n-2"
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.acceptedCount").value(1))
                .andExpect(jsonPath("$.data.scopeFilteredCount").value(1));

        // 9. L1 下图片附件默认加密上传、下载解密与级联删除
        MockMultipartFile sampleImg = new MockMultipartFile(
                "file", "pickup.png", "image/png", "fake-png-binary-content".getBytes(StandardCharsets.UTF_8));

        // 超过 10 MB 附件 -> 413 E1002
        byte[] oversized = new byte[10 * 1024 * 1024 + 128];
        MockMultipartFile oversizedFile = new MockMultipartFile(
                "file", "huge.png", "image/png", oversized);
        mockMvc.perform(multipart("/api/v1/ingest/manual")
                        .file(oversizedFile)
                        .param("text", "超大截图测试")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().is(413))
                .andExpect(jsonPath("$.code").value("E1002"));

        // 降回 L1，验证不需要高级权限即可默认加密留存原始图片
        updateConsent(token, "L1", "{\"qqGroups\":[],\"notifyApps\":[]}");

        MvcResult uploadRes = mockMvc.perform(multipart("/api/v1/ingest/manual")
                        .file(sampleImg)
                        .param("text", "截图识别：明天下午校医院体检预约")
                        .param("channel", "OCR")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.attachmentKey").isNotEmpty())
                .andReturn();

        JsonNode uploadData = objectMapper.readTree(uploadRes.getResponse().getContentAsString()).path("data");
        UUID attachedFragId = UUID.fromString(uploadData.path("messageId").asString());
        assertThat(uploadData.path("attachmentKey").asString()).startsWith(userId + "/");

        mockMvc.perform(get("/api/v1/ingest/attachments/" + attachedFragId + "?index=0")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .isEqualTo("fake-png-binary-content"));

        // 删除消息片段并验证级联删除附件
        mockMvc.perform(delete("/api/v1/ingest/fragments/" + attachedFragId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());
        assertThat(fragmentRepository.findById(attachedFragId)).isEmpty();

        // 10. 校验 ConsentChanged 水位（乱序旧事件丢弃）与 IngestFacade
        OffsetDateTime futureWatermark = OffsetDateTime.now().plusMinutes(5);
        boolean appliedNew = consentChangedConsumer.applyConsentChange(
                UUID.randomUUID().toString(), userId, ConsentLevel.L1, Map.of(), futureWatermark);
        boolean appliedLate = consentChangedConsumer.applyConsentChange(
                UUID.randomUUID().toString(), userId, ConsentLevel.L3, Map.of(), futureWatermark.minusMinutes(1));
        assertThat(appliedNew).isTrue();
        assertThat(appliedLate).isFalse();

        // IngestFacade 直接调用
        IngestResult facadeResult = ingestFacade.ingest(
                new IngestedMessage(
                        userId, SourceType.MANUAL, "facade-conv", "13711112222",
                        "周四前到财务处缴费 100 元", null, OffsetDateTime.now()),
                IdempotencyKey.of("facade-idem-1"));
        assertThat(facadeResult.accepted()).isTrue();
    }

    /**
     * 删除片段：幂等 + 不越权。
     * - 别人删我的片段：204，但我的片段还在（不是"删成功"，只是不暴露存在性）
     * - 我自己删两次：两次都 204（DELETE 幂等），第二次不再报错
     */
    @Test
    void deleteFragmentIsIdempotentAndScopedToOwner() throws Exception {
        AuthSession owner = loginAs("137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000)));
        updateConsent(owner.accessToken(), "L1", "{}");
        MvcResult created = mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + owner.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "删除幂等用例：周四上午十点前把合同寄出去", "channel": "TEXT"}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        UUID fragmentId = UUID.fromString(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("messageId").asString());

        AuthSession stranger = loginAs("136" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000)));
        updateConsent(stranger.accessToken(), "L1", "{}");
        mockMvc.perform(delete("/api/v1/ingest/fragments/" + fragmentId)
                        .header("Authorization", "Bearer " + stranger.accessToken()))
                .andExpect(status().isNoContent());
        // 别人的删除不应真的删掉
        mockMvc.perform(get("/api/v1/ingest/fragments/" + fragmentId)
                        .header("Authorization", "Bearer " + owner.accessToken()))
                .andExpect(status().isOk());

        mockMvc.perform(delete("/api/v1/ingest/fragments/" + fragmentId)
                        .header("Authorization", "Bearer " + owner.accessToken()))
                .andExpect(status().isNoContent());
        // 再删一次仍然是 204（幂等），而不是 403/404
        mockMvc.perform(delete("/api/v1/ingest/fragments/" + fragmentId)
                        .header("Authorization", "Bearer " + owner.accessToken()))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/ingest/fragments/" + fragmentId)
                        .header("Authorization", "Bearer " + owner.accessToken()))
                .andExpect(status().isForbidden());

        // 删除必须释放去重指纹：同一文本应能再次入库。
        // 否则把 ifPresent 改成空壳、或漏掉 releaseFingerprint，这条就会红（审查指出原用例测不出副作用）
        mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + owner.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "删除幂等用例：周四上午十点前把合同寄出去", "channel": "TEXT"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.deduped").value(false));
    }

    private AuthSession loginAs(String phone) throws Exception {
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"%s\"}".formatted(phone)))
                .andExpect(status().isOk());

        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "phone": "%s",
                                  "code": "123456",
                                  "deviceId": "test-dev-ingest",
                                  "platform": "Web"
                                }
                                """.formatted(phone)))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();

        MvcResult meRes = mockMvc.perform(get("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        UUID userId = UUID.fromString(
                objectMapper.readTree(meRes.getResponse().getContentAsString()).path("data").path("userId").asString());
        return new AuthSession(userId, token);
    }

    private void updateConsent(String token, String level, String scopeJson) throws Exception {
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "level": "%s",
                                  "scope": %s,
                                  "clientRequestId": "%s"
                                }
                                """.formatted(level, scopeJson, UUID.randomUUID())))
                .andExpect(status().isOk());
    }

    private record AuthSession(UUID userId, String accessToken) {
    }
}
