package com.soothingtech.glean.ingest;

import com.soothingtech.glean.ingest.api.dto.QqOfficialEventRequest;
import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import com.soothingtech.glean.ingest.spi.QqOfficialAdapter;
import com.soothingtech.glean.ingest.spi.RawPayload;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * QQ 官方机器人转发事件的映射规则（纯单测，不需要数据库与平台）。
 */
class QqOfficialAdapterTest {

    private final QqOfficialAdapter adapter = new QqOfficialAdapter();
    private final UUID userId = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Test
    void c2cEventUsesUserOpenidAsConversationAndSender() {
        QqOfficialEventRequest request = new QqOfficialEventRequest(
                QqOfficialEventRequest.C2C_MESSAGE_CREATE,
                "event-1",
                0,
                7L,
                new QqOfficialEventRequest.Data(
                        "msg-1",
                        "明天上午 10 点前到图书馆还书",
                        "2026-12-11T15:02:11+08:00",
                        null,
                        null,
                        new QqOfficialEventRequest.Author("openid-1", "openid-1", null, "union-1"),
                        null));

        assertThat(request.isMessageEvent()).isTrue();
        assertThat(request.isGroupEvent()).isFalse();
        assertThat(request.resolvedMessageId()).isEqualTo("msg-1");
        assertThat(request.resolvedConversationId()).isEqualTo("qqo:c2c:openid-1");
        assertThat(request.resolvedSenderId()).isEqualTo("openid-1");
        assertThat(request.resolvedCapturedAt())
                .isEqualTo(OffsetDateTime.parse("2026-12-11T15:02:11+08:00"));
    }

    @Test
    void groupEventUsesGroupOpenidAndMemberOpenid() {
        QqOfficialEventRequest request = new QqOfficialEventRequest(
                QqOfficialEventRequest.GROUP_AT_MESSAGE_CREATE,
                "event-2",
                0,
                8L,
                new QqOfficialEventRequest.Data(
                        "msg-2",
                        "<@!bot-openid> 本周五前交宿舍电费 50 元",
                        "not-a-timestamp",
                        "group-openid-9",
                        null,
                        new QqOfficialEventRequest.Author("member-1", null, "member-1", null),
                        new QqOfficialEventRequest.Member("member-1", "member-1")));

        assertThat(request.isGroupEvent()).isTrue();
        assertThat(request.resolvedConversationId()).isEqualTo("qqo:group:group-openid-9");
        assertThat(request.resolvedSenderId()).isEqualTo("member-1");
        // 时间戳解析失败时回退到服务端时间，不抛异常
        assertThat(request.resolvedCapturedAt()).isNotNull();
    }

    @Test
    void nonMessageEventsAreIgnored() {
        QqOfficialEventRequest request = new QqOfficialEventRequest(
                "FRIEND_ADD", "event-3", 0, 9L, null);

        assertThat(request.isMessageEvent()).isFalse();
        assertThat(request.resolvedMessageId()).isNull();
    }

    @Test
    void adapterStripsMentionAndKeepsSource() {
        RawPayload payload = new RawPayload(
                SourceType.QQ_OFFICIAL,
                userId,
                "QQ_OFFICIAL",
                "msg-3",
                "qqo:group:group-openid-9",
                "member-1",
                "  <@!123456> 帮我预约周五下午的体检  <@123456> ",
                null,
                OffsetDateTime.parse("2026-12-11T15:03:00+08:00"),
                Map.of());

        IngestedMessage message = adapter.parse(payload);

        assertThat(adapter.type()).isEqualTo(SourceType.QQ_OFFICIAL);
        assertThat(adapter.supports(payload)).isTrue();
        assertThat(message.sourceId()).isEqualTo(SourceType.QQ_OFFICIAL);
        assertThat(message.text()).isEqualTo("帮我预约周五下午的体检");
        assertThat(message.conversationId()).isEqualTo("qqo:group:group-openid-9");
        assertThat(message.userId()).isEqualTo(userId);
    }

    @Test
    void adapterRejectsOtherSources() {
        RawPayload payload = new RawPayload(
                SourceType.QQ, userId, "ONEBOT_11", "m", "qq:group:1", "s", "hi", null, null, Map.of());

        assertThat(adapter.supports(payload)).isFalse();
    }
}
