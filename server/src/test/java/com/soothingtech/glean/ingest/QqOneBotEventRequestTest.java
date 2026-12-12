package com.soothingtech.glean.ingest;

import com.soothingtech.glean.ingest.api.dto.QqOneBotEventRequest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OneBot 载荷识别（纯单测）：事件必须可识别，客户端 API 响应必须被忽略。
 */
class QqOneBotEventRequestTest {

    @Test
    void standardMessageEventIsAccepted() {
        QqOneBotEventRequest event = new QqOneBotEventRequest(
                "message", "group", "123456789", "20260001", null,
                "qq-msg-001", "[CQ:at,qq=10001] 取快递", null, null, null, null, null, null, null);

        assertThat(event.looksLikeEvent()).isTrue();
        assertThat(event.resolvedText()).isEqualTo("[CQ:at,qq=10001] 取快递");
    }

    @Test
    void simplifiedPayloadWithTextOnlyIsAccepted() {
        QqOneBotEventRequest event = new QqOneBotEventRequest(
                null, null, null, null, null, null, null, null, "明天记得交作业", null, null, null, null, null);

        assertThat(event.looksLikeEvent()).isTrue();
        assertThat(event.resolvedText()).isEqualTo("明天记得交作业");
    }

    /**
     * NapCat 的 API 报错回包：没有 post_type / message_type / raw_message / text。
     * 以前会被当成 qq:private:unknown 的私聊消息入库。
     */
    @Test
    void clientApiResponseIsIgnored() {
        QqOneBotEventRequest response = new QqOneBotEventRequest(
                null, null, null, null, null, null, null,
                "不支持的Api undefined", null, null, null, null, null, null);

        assertThat(response.looksLikeEvent()).isFalse();
        // message 字段仍会被 resolvedText 取到，但调用方先看 looksLikeEvent，不会入库
        assertThat(response.resolvedText()).isEqualTo("不支持的Api undefined");
    }
}
