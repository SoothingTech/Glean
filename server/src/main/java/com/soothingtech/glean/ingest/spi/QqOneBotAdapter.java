package com.soothingtech.glean.ingest.spi;

import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.regex.Pattern;

/**
 * QQ OneBot 11 适配器（5.3.2 / 5.7.3.3）：剥离 CQ 码并映射为统一 IngestedMessage。
 */
@Component
public class QqOneBotAdapter implements MessageSourceAdapter {

    private static final Logger log = LoggerFactory.getLogger(QqOneBotAdapter.class);
    private static final Pattern CQ_AT = Pattern.compile("\\[CQ:at,[^\\]]*\\]");
    private static final Pattern CQ_REPLY = Pattern.compile("\\[CQ:reply,[^\\]]*\\]");
    private static final Pattern CQ_FACE = Pattern.compile("\\[CQ:face,[^\\]]*\\]");
    private static final Pattern CQ_OTHER = Pattern.compile("\\[CQ:[^\\]]*\\]");

    @Override
    public SourceType type() {
        return SourceType.QQ;
    }

    @Override
    public boolean supports(RawPayload payload) {
        return payload != null && payload.sourceId() == SourceType.QQ;
    }

    @Override
    public IngestedMessage parse(RawPayload payload) {
        String cleaned = stripCqCodes(payload.text());
        OffsetDateTime capturedAt = payload.capturedAt() == null ? OffsetDateTime.now() : payload.capturedAt();
        return new IngestedMessage(
                payload.userId(),
                SourceType.QQ,
                payload.conversationId(),
                payload.senderId(),
                cleaned,
                payload.attachmentKey(),
                capturedAt);
    }

    @Override
    public void ack(MessageRef ref) {
        if (ref != null && ref.externalMsgId() != null) {
            log.debug("OneBot ack userId={} conv={} msgId={}", ref.userId(), ref.conversationId(), ref.externalMsgId());
        }
    }

    static String stripCqCodes(String raw) {
        if (raw == null) {
            return "";
        }
        String text = CQ_AT.matcher(raw).replaceAll(" ");
        text = CQ_REPLY.matcher(text).replaceAll(" ");
        text = CQ_FACE.matcher(text).replaceAll(" ");
        text = CQ_OTHER.matcher(text).replaceAll(" ");
        return text.trim();
    }
}
