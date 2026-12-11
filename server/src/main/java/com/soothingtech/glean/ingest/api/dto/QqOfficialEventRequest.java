package com.soothingtech.glean.ingest.api.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

/**
 * QQ 官方机器人事件转发载荷。
 *
 * <p>约定由桥接进程（DSH 等）把平台 Gateway / Webhook 收到的事件 <b>原样</b>转发过来，
 * 即保留 {@code t}（事件类型）与 {@code d}（事件体），字段名保持平台下发的 snake_case。
 * 只有消息事件会入库，其余事件（FRIEND_ADD、GROUP_ADD_ROBOT 等）返回 200 并忽略。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record QqOfficialEventRequest(
        String t,
        String id,
        Integer op,
        Long s,
        Data d
) {

    public static final String C2C_MESSAGE_CREATE = "C2C_MESSAGE_CREATE";
    public static final String GROUP_AT_MESSAGE_CREATE = "GROUP_AT_MESSAGE_CREATE";
    public static final String GROUP_MESSAGE_CREATE = "GROUP_MESSAGE_CREATE";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Data(
            String id,
            String content,
            String timestamp,
            @JsonAlias("group_openid") String groupOpenid,
            @JsonAlias("group_id") String groupId,
            Author author,
            Member member
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Author(
            String id,
            @JsonAlias("user_openid") String userOpenid,
            @JsonAlias("member_openid") String memberOpenid,
            @JsonAlias("union_openid") String unionOpenid
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Member(
            String id,
            @JsonAlias("member_openid") String memberOpenid
    ) {
    }

    public boolean isMessageEvent() {
        return C2C_MESSAGE_CREATE.equalsIgnoreCase(t)
                || GROUP_AT_MESSAGE_CREATE.equalsIgnoreCase(t)
                || GROUP_MESSAGE_CREATE.equalsIgnoreCase(t);
    }

    public boolean isGroupEvent() {
        return GROUP_AT_MESSAGE_CREATE.equalsIgnoreCase(t) || GROUP_MESSAGE_CREATE.equalsIgnoreCase(t);
    }

    public String resolvedMessageId() {
        return d == null || isBlank(d.id()) ? null : d.id().trim();
    }

    public String resolvedGroupOpenid() {
        if (d == null) {
            return null;
        }
        String value = !isBlank(d.groupOpenid()) ? d.groupOpenid() : d.groupId();
        return isBlank(value) ? null : value.trim();
    }

    public String resolvedUserOpenid() {
        if (d == null || d.author() == null) {
            return null;
        }
        return isBlank(d.author().userOpenid()) ? null : d.author().userOpenid().trim();
    }

    /** 群里是 member_openid，单聊是 user_openid（平台不提供昵称与 QQ 号） */
    public String resolvedSenderId() {
        if (d == null) {
            return null;
        }
        String memberOpenid = d.member() == null ? null : d.member().memberOpenid();
        String authorMemberOpenid = d.author() == null ? null : d.author().memberOpenid();
        String value = firstNonBlank(memberOpenid, authorMemberOpenid, resolvedUserOpenid());
        return value;
    }

    public String resolvedConversationId() {
        if (isGroupEvent()) {
            String group = resolvedGroupOpenid();
            return "qqo:group:" + (group == null ? "unknown" : group);
        }
        String user = resolvedUserOpenid();
        return "qqo:c2c:" + (user == null ? "unknown" : user);
    }

    public String resolvedText() {
        return d == null || d.content() == null ? "" : d.content();
    }

    /** 平台时间戳形如 {@code 2024-09-24T18:09:04+08:00}，解析失败时以服务端时间为准 */
    public OffsetDateTime resolvedCapturedAt() {
        if (d == null || isBlank(d.timestamp())) {
            return OffsetDateTime.now();
        }
        try {
            return OffsetDateTime.parse(d.timestamp().trim());
        } catch (DateTimeParseException e) {
            return OffsetDateTime.now();
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (!isBlank(value)) {
                return value.trim();
            }
        }
        return null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
