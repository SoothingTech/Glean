package com.soothingtech.glean.ingest.gateway;

import com.soothingtech.glean.ingest.api.dto.QqOfficialEventRequest;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 被动回复的请求体与端点选择（纯单测，不发网络请求）。
 */
class QqOfficialApiClientTest {

    @Test
    void replyBodyIsPlainTextPassiveReply() {
        Map<String, Object> body = QqOfficialApiClient.replyBody("OK", "msg-1");

        assertThat(body).containsEntry("content", "OK");
        assertThat(body).containsEntry("msg_type", 0);
        assertThat(body).containsEntry("msg_id", "msg-1");
        assertThat(body).containsEntry("msg_seq", 1);
    }

    @Test
    void replyBodyOmitsMsgIdWhenAbsent() {
        Map<String, Object> body = QqOfficialApiClient.replyBody("OK", null);

        assertThat(body).containsEntry("content", "OK");
        assertThat(body).doesNotContainKey("msg_id");
        assertThat(body).doesNotContainKey("msg_seq");
    }

    @Test
    void c2cEventRepliesToUserEndpoint() {
        QqOfficialEventRequest event = new QqOfficialEventRequest(
                QqOfficialEventRequest.C2C_MESSAGE_CREATE, "e1", 0, 1L,
                new QqOfficialEventRequest.Data("m1", "hi", null, null, null,
                        new QqOfficialEventRequest.Author("u1", "openid-user", null, null), null));

        assertThat(QqOfficialApiClient.replyPath(event)).isEqualTo("/v2/users/openid-user/messages");
    }

    @Test
    void groupEventRepliesToGroupEndpoint() {
        QqOfficialEventRequest event = new QqOfficialEventRequest(
                QqOfficialEventRequest.GROUP_AT_MESSAGE_CREATE, "e2", 0, 2L,
                new QqOfficialEventRequest.Data("m2", "hi", null, "openid-group", null,
                        new QqOfficialEventRequest.Author("m1", null, "openid-member", null), null));

        assertThat(QqOfficialApiClient.replyPath(event)).isEqualTo("/v2/groups/openid-group/messages");
    }

    @Test
    void missingOpenidYieldsNoPath() {
        QqOfficialEventRequest event = new QqOfficialEventRequest(
                QqOfficialEventRequest.C2C_MESSAGE_CREATE, "e3", 0, 3L,
                new QqOfficialEventRequest.Data("m3", "hi", null, null, null, null, null));

        assertThat(QqOfficialApiClient.replyPath(event)).isNull();
    }
}
