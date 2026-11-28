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
