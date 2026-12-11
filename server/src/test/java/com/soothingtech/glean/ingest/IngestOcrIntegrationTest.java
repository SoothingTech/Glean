package com.soothingtech.glean.ingest;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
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
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.ThreadLocalRandom;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
class IngestOcrIntegrationTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${glean.external.base-url:http://127.0.0.1:8001}")
    private String externalBaseUrl;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        // external（OCR/ASR）需要本地 venv 与模型，未启动时整条链路返回 503。
        // 这类用例应跳过而不是让 mvnw test 整体变红（#60）。
        Assumptions.assumeTrue(externalReachable(),
                "external 推理服务未启动（" + externalBaseUrl + "），跳过 OCR/ASR 集成测试");
    }

    private boolean externalReachable() {
        try {
            java.net.URI uri = java.net.URI.create(externalBaseUrl);
            String host = uri.getHost() == null ? "127.0.0.1" : uri.getHost();
            int port = uri.getPort() > 0 ? uri.getPort() : 80;
            try (java.net.Socket socket = new java.net.Socket()) {
                socket.connect(new java.net.InetSocketAddress(host, port), 500);
                return true;
            }
        } catch (RuntimeException | java.io.IOException e) {
            return false;
        }
    }

    @Test
    void mergesMultipleScreenshotsIntoSingleUnifiedSubmissionAtL1() throws Exception {
        String phone = "137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        String token = loginAs(phone);

        // 模拟长对话分两张截图：图 1 只有正文和发言者（无顶部群名）；图 2 有顶部群名和后续正文
        byte[] part1Png = renderChatScreenshot(
                null,
                "辅导员李老师",
                "周五下午三点前到菜鸟驿站",
                "取下快递，取件码 8-2-1234");
        byte[] part2Png = renderChatScreenshot(
                "< 23计科2班通知群(42)",
                null,
                "取下快递，取件码 8-2-1234",
                "取完后记得在群里回复收到");
        byte[] blankPng = renderBlankPng();

        MockMultipartFile file1 = new MockMultipartFile("files", "part1.png", "image/png", part1Png);
        MockMultipartFile file2 = new MockMultipartFile("files", "part2.png", "image/png", part2Png);
        MockMultipartFile fileBlank = new MockMultipartFile("files", "blank.png", "image/png", blankPng);

        // 1. 批量识别并归属合并：虽然 part1 无群名，但合并后的 merged 自动补齐群名、发言者、去重重叠行后完整
        mockMvc.perform(multipart("/api/v1/ingest/ocr/analyze")
                        .file(file1)
                        .file(file2)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.merged.complete").value(true))
                .andExpect(jsonPath("$.data.merged.chatType").value("GROUP"))
                .andExpect(jsonPath("$.data.merged.conversationName").value("23计科2班通知群"))
                .andExpect(jsonPath("$.data.merged.sender").isNotEmpty())
                .andExpect(jsonPath("$.data.merged.dialogueContent", containsString("菜鸟驿站")))
                .andExpect(jsonPath("$.data.merged.dialogueContent", containsString("回复收到")));

        // 2. 超过 5 张图片拒绝（400 E9001）
        mockMvc.perform(multipart("/api/v1/ingest/ocr/analyze")
                        .file(file1).file(file1).file(file1).file(file1).file(file1).file(file1)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("E9001"));

        // 3. 仅传识别不完整的空白图且无手动文本 -> 400 E9001 准确提示信息不完整
        mockMvc.perform(multipart("/api/v1/ingest/manual")
                        .file(fileBlank)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("E9001"));

        // 4. L1 默认授权下，仅传这 2 张互补截图（无手打文字）-> 归属合并为 1 条提交入库，并默认加密留存全部 2 张原图！
        mockMvc.perform(multipart("/api/v1/ingest/manual")
                        .file(file1)
                        .file(file2)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.acceptedCount").value(1))
                .andExpect(jsonPath("$.data.attachmentKey").isNotEmpty());

        // 5. 验证数据库里只产生 1 条合并后的消息片段，包含两张截图的内容，且可按索引 0 / 1 解密读取全部图片
        MvcResult fragRes = mockMvc.perform(get("/api/v1/ingest/fragments?limit=10")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].text", containsString("菜鸟驿站")))
                .andExpect(jsonPath("$.data.items[0].text", containsString("回复收到")))
                .andExpect(jsonPath("$.data.items[0].metadata.attachmentCount").value(2))
                .andReturn();

        String fragId = objectMapper.readTree(fragRes.getResponse().getContentAsString())
                .path("data").path("items").get(0).path("id").asString();
        mockMvc.perform(get("/api/v1/ingest/attachments/" + fragId + "?index=0")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/ingest/attachments/" + fragId + "?index=1")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
    }

    private String loginAs(String phone) throws Exception {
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
                                  "deviceId": "ocr-test-dev",
                                  "platform": "Web"
                                }
                                """.formatted(phone)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
    }

    private static byte[] renderChatScreenshot(String header, String speaker, String line1, String line2)
            throws Exception {
        BufferedImage img = new BufferedImage(1080, 1920, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(237, 237, 237));
        g.fillRect(0, 0, 1080, 1920);

        if (header != null) {
            g.setColor(new Color(25, 25, 25));
            g.setFont(new Font("Microsoft YaHei", Font.BOLD, 42));
            g.drawString(header, 260, 140);
        }

        if (speaker != null) {
            g.setColor(new Color(120, 120, 120));
            g.setFont(new Font("Microsoft YaHei", Font.PLAIN, 28));
            g.drawString(speaker, 160, 310);
        }

        g.setColor(Color.WHITE);
        g.fillRoundRect(160, 340, 760, 200, 20, 20);

        g.setColor(new Color(25, 25, 25));
        g.setFont(new Font("Microsoft YaHei", Font.PLAIN, 38));
        g.drawString(line1, 192, 410);
        g.drawString(line2, 192, 476);
        g.dispose();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] renderBlankPng() throws Exception {
        BufferedImage img = new BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 400, 400);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
}