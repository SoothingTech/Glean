package com.soothingtech.glean.ingest;

import com.soothingtech.glean.ingest.ocr.ChatScreenshotParser;
import com.soothingtech.glean.ingest.ocr.OcrBoxedLine;
import com.soothingtech.glean.ingest.ocr.OcrDocument;
import com.soothingtech.glean.ingest.ocr.ScreenshotOcrResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChatScreenshotParserTest {

    private final ChatScreenshotParser parser = new ChatScreenshotParser();

    @Test
    void parsesGroupChatScreenshotWithHeaderSpeakerAndDialogue() {
        OcrDocument doc = new OcrDocument(1080, 1920, List.of(
                new OcrBoxedLine("14 ： 22", 60, 30, 70, 22),
                new OcrBoxedLine("5G 92 ％", 920, 30, 95, 22),
                new OcrBoxedLine("< 23 计 科 2 班 通 知 群 （ 42 ）", 280, 120, 440, 26),
                new OcrBoxedLine("14 ： 20", 480, 220, 70, 22),
                new OcrBoxedLine("辅 导 员 李 老 师", 160, 295, 170, 24),
                new OcrBoxedLine("请 大 家 周 五 下 午 三 点 前 到 菜 鸟 驿 站", 190, 370, 580, 36),
                new OcrBoxedLine("取 下 快 递 ， 取 件 码 8 一 2 一 1234", 190, 440, 480, 34)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "group.png", 102400, doc);

        assertThat(res.recognized()).isTrue();
        assertThat(res.complete()).isTrue();
        assertThat(res.chatType()).isEqualTo(ChatScreenshotParser.CHAT_GROUP);
        assertThat(res.chatTypeLabel()).isEqualTo("群聊");
        assertThat(res.conversationName()).isEqualTo("23计科2班通知群");
        assertThat(res.sender()).isEqualTo("辅导员李老师");
        assertThat(res.dialogueContent()).contains("菜鸟驿站").contains("8-2-1234");
        assertThat(res.missingFields()).isEmpty();
    }

    @Test
    void parsesPrivateChatAndInheritsContactAsSender() {
        OcrDocument doc = new OcrDocument(1080, 1920, List.of(
                new OcrBoxedLine("< 张 三", 460, 120, 160, 28),
                new OcrBoxedLine("明 天 下 午 三 点 到 图 书 馆 还 书", 190, 360, 520, 36)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "private.png", 64000, doc);

        assertThat(res.recognized()).isTrue();
        assertThat(res.complete()).isTrue();
        assertThat(res.chatType()).isEqualTo(ChatScreenshotParser.CHAT_PRIVATE);
        assertThat(res.conversationName()).isEqualTo("张三");
        assertThat(res.sender()).isEqualTo("张三");
        assertThat(res.dialogueContent()).contains("图书馆还书");
    }

    @Test
    void labelsOtherChatType() {
        assertThat(ChatScreenshotParser.chatTypeLabel(ChatScreenshotParser.CHAT_OTHER)).isEqualTo("其它");
    }

    @Test
    void omitsSelfLabelFromDialogueContent() {
        OcrDocument doc = new OcrDocument(1080, 1920, List.of(
                new OcrBoxedLine("23计科2班通知群", 280, 120, 400, 26),
                new OcrBoxedLine("辅导员李老师", 160, 300, 170, 24),
                new OcrBoxedLine("请周五前交材料", 190, 350, 500, 36),
                new OcrBoxedLine("收到，我周五去", 620, 460, 350, 36)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "group.png", 102400, doc);

        assertThat(res.sender()).isEqualTo("辅导员李老师");
        assertThat(res.speakers()).doesNotContain("我");
        assertThat(res.dialogueContent()).contains("辅导员李老师：请周五前交材料");
        assertThat(res.dialogueContent()).contains("收到，我周五去");
        assertThat(res.dialogueContent()).doesNotContain("我：");
    }

    @Test
    void ignoresAvatarWatermarkText() {
        OcrDocument doc = new OcrDocument(1080, 1920, List.of(
                new OcrBoxedLine("23计科2班通知群(42)", 280, 120, 400, 26),
                new OcrBoxedLine("01王奕童", 100, 250, 120, 24),
                new OcrBoxedLine("@煌 你还在信息楼吗", 140, 300, 400, 36),
                new OcrBoxedLine("煌", 900, 250, 30, 18),
                new OcrBoxedLine("我爱学习", 900, 300, 50, 30),
                new OcrBoxedLine("我爱学习", 900, 450, 50, 30),
                new OcrBoxedLine("在啊", 850, 340, 120, 60)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "avatar.png", 102400, doc);

        assertThat(res.dialogueContent()).doesNotContain("我爱学习");
        assertThat(res.dialogueContent()).doesNotContain("煌我爱学习");
        assertThat(res.dialogueContent()).doesNotContain("煌在啊");
        assertThat(res.dialogueContent()).contains("你还在信息楼吗");
        assertThat(res.dialogueContent()).contains("在啊");
    }

    @Test
    void keepsShortLeftQuestionBeforeWiderRightBubble() {
        OcrDocument doc = new OcrDocument(1080, 1920, List.of(
                new OcrBoxedLine("23计科2班通知群(42)", 280, 120, 400, 26),
                new OcrBoxedLine("01王奕童", 160, 280, 120, 24),
                new OcrBoxedLine("你在信息楼吗", 190, 330, 240, 36),
                new OcrBoxedLine("煜在啊", 620, 430, 300, 36),
                new OcrBoxedLine("要准备回宿舍吗", 190, 520, 300, 36),
                new OcrBoxedLine("煜对啊", 620, 600, 300, 36)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "chat.png", 102400, doc);

        // 短句后接更宽的右侧气泡时，不能把这句话误当成昵称标签吞掉
        assertThat(res.dialogueContent()).contains("你在信息楼吗");
        assertThat(res.dialogueContent()).contains("要准备回宿舍吗");
    }

    @Test
    void keepsShortRightAlignedMessageAboveLongerRightBubble() {
        OcrDocument doc = new OcrDocument(1080, 1920, List.of(
                new OcrBoxedLine("23计科2班通知群(42)", 280, 120, 400, 26),
                new OcrBoxedLine("01王奕童", 160, 280, 120, 24),
                new OcrBoxedLine("你在信息楼吗", 620, 330, 300, 30),
                new OcrBoxedLine("要准备回宿舍吗", 620, 430, 380, 36),
                new OcrBoxedLine("煜对啊", 620, 530, 300, 36)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "chat.png", 102400, doc);

        // 右侧连续气泡里较短的上一句不是头像昵称，不能被右边缘噪声过滤掉
        assertThat(res.dialogueContent()).contains("你在信息楼吗");
        assertThat(res.dialogueContent()).contains("要准备回宿舍吗");
    }

    @Test
    void keepsLeftQuestionWhenRightNicknameIsSeparateLine() {
        // 真实 700×500 截图（群聊）的 OCR 坐标：右侧昵称“煜”与蓝色气泡是两行
        OcrDocument doc = new OcrDocument(700, 500, List.of(
                new OcrBoxedLine("01王奕童", 102, 27, 72, 21),
                new OcrBoxedLine("@煜 你还在信息楼吗", 114, 65, 185, 24),
                new OcrBoxedLine("煜", 606, 145, 23, 22),
                new OcrBoxedLine("在啊", 561, 183, 45, 26),
                new OcrBoxedLine("01王奕童", 102, 272, 72, 21),
                new OcrBoxedLine("要准备回宿舍吗", 115, 310, 137, 24),
                new OcrBoxedLine("煜", 606, 401, 23, 21),
                new OcrBoxedLine("对啊", 558, 438, 50, 27)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "real.png", 72000, doc);

        assertThat(res.dialogueContent()).contains("01王奕童：@煜你还在信息楼吗");
        assertThat(res.dialogueContent()).contains("煜：在啊");
        assertThat(res.dialogueContent()).contains("01王奕童：要准备回宿舍吗");
        assertThat(res.dialogueContent()).contains("煜：对啊");
    }

    @Test
    void keepsQuestionWithoutAtMentionFromBeingTreatedAsSpeakerLabel() {
        // OCR 有时会漏掉开头的“@”，短问句更容易被误判成昵称标签
        OcrDocument doc = new OcrDocument(700, 500, List.of(
                new OcrBoxedLine("01王奕童", 102, 27, 72, 21),
                new OcrBoxedLine("煜 你还在信息楼吗", 114, 65, 160, 20),
                new OcrBoxedLine("煜", 606, 145, 23, 22),
                new OcrBoxedLine("在啊", 561, 183, 45, 26),
                new OcrBoxedLine("01王奕童", 102, 272, 72, 21),
                new OcrBoxedLine("要准备回宿舍吗", 115, 310, 137, 24),
                new OcrBoxedLine("煜", 606, 401, 23, 21),
                new OcrBoxedLine("对啊", 558, 438, 50, 27)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "real.png", 72000, doc);

        assertThat(res.dialogueContent()).contains("你还在信息楼吗");
    }

    @Test
    void keepsFirstMessageWhenTopLabelFallsOutsideHeaderZone() {
        // 实际 698×515 截图放大 2 倍后的 OCR 坐标：顶部昵称 y=27 落在 3% 标题区之外，
        // 第一条消息 y=117 反而落在标题区，旧逻辑会把这条消息当成会话标题吞掉。
        OcrDocument doc = new OcrDocument(1396, 1030, List.of(
                new OcrBoxedLine("01王奕童", 169, 27, 160, 45),
                new OcrBoxedLine("@煜 你还在信息楼吗", 201, 117, 399, 50),
                new OcrBoxedLine("煜", 1208, 277, 54, 52),
                new OcrBoxedLine("我爱学习", 1299, 309, 51, 18),
                new OcrBoxedLine("在啊", 1129, 364, 103, 60),
                new OcrBoxedLine("01王奕童", 169, 531, 160, 45),
                new OcrBoxedLine("要准备回宿舍吗", 197, 619, 306, 53),
                new OcrBoxedLine("煜", 1209, 784, 52, 48),
                new OcrBoxedLine("我爱学习", 1299, 811, 52, 21),
                new OcrBoxedLine("对啊", 1130, 873, 100, 52)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "1111.png", 149679, doc);

        assertThat(res.dialogueContent()).isEqualTo("""
                01王奕童：@煜你还在信息楼吗
                煜：在啊
                01王奕童：要准备回宿舍吗
                煜：对啊""");
    }

    @Test
    void flagsIncompleteWhenHeaderAndSpeakerAreMissing() {
        OcrDocument doc = new OcrDocument(1080, 1920, List.of(
                new OcrBoxedLine("周 五 记 得 交 电 费 50 元", 180, 520, 440, 36)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "crop.png", 32000, doc);

        assertThat(res.recognized()).isTrue();
        assertThat(res.complete()).isFalse();
        assertThat(res.missingFields()).contains("群聊/私聊类型", "群聊名称或私聊对象名称", "发言者");
    }

    @Test
    void ignoresTimestampAndQrDigitNoiseAsSpeaker() {
        OcrDocument doc = new OcrDocument(1080, 1920, List.of(
                new OcrBoxedLine("计科志愿服务联络群", 260, 120, 400, 26),
                new OcrBoxedLine("昨天16", 160, 240, 80, 22),
                new OcrBoxedLine("昨天16： 38", 160, 280, 160, 22),
                new OcrBoxedLine("000000 000", 160, 320, 140, 22),
                new OcrBoxedLine("青志协张同学", 160, 360, 160, 24),
                new OcrBoxedLine("周六上午八点到教学楼集合", 190, 420, 520, 36)
        ), null);

        ScreenshotOcrResult res = parser.parse(0, "dark.png", 50000, doc);

        assertThat(res.chatType()).isEqualTo(ChatScreenshotParser.CHAT_GROUP);
        assertThat(res.sender()).isEqualTo("青志协张同学");
        assertThat(res.speakers()).doesNotContain("昨天16", "000000 000");
        assertThat(res.dialogueContent()).contains("周六上午八点到教学楼集合");
    }
}
