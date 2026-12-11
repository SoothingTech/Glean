package com.soothingtech.glean.ingest.spi;

import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.regex.Pattern;

/**
 * QQ 官方机器人适配器：把平台事件转发过来的内容映射为统一 IngestedMessage。
 *
 * <p>与 {@link QqOneBotAdapter} 的区别：官方事件没有 CQ 码，只有 {@code <@!openid>} 形式的提及标记；
 * 发送者标识是 openid（按 AppID 隔离），拿不到昵称与 QQ 号。
 */
@Component
public class QqOfficialAdapter implements MessageSourceAdapter {

    /** 官方事件的 @ 提及：{@code <@!123456>} 或 {@code <@123456>} */
    private static final Pattern MENTION = Pattern.compile("<@!?[^>]*>");

    @Override
    public SourceType type() {
        return SourceType.QQ_OFFICIAL;
    }

    @Override
    public boolean supports(RawPayload payload) {
        return payload != null && payload.sourceId() == SourceType.QQ_OFFICIAL;
    }

    @Override
    public IngestedMessage parse(RawPayload payload) {
        String cleaned = stripMentions(payload.text());
        OffsetDateTime capturedAt = payload.capturedAt() == null ? OffsetDateTime.now() : payload.capturedAt();
        return new IngestedMessage(
                payload.userId(),
                SourceType.QQ_OFFICIAL,
                payload.conversationId(),
                payload.senderId(),
                cleaned,
                payload.attachmentKey(),
                capturedAt);
    }

    /** 只剥离通道特有符号，不做业务判断；空白折叠交给 TextNormalizer */
    static String stripMentions(String raw) {
        if (raw == null) {
            return "";
        }
        return MENTION.matcher(raw).replaceAll(" ").trim();
    }
}
