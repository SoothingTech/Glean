package com.soothingtech.glean.ingest.spi;

import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/** 微信 iLink / ClawBot 回调适配器（5.3.2 / 5.7.3.3） */
@Component
public class WeChatILinkAdapter implements MessageSourceAdapter {

    private static final Logger log = LoggerFactory.getLogger(WeChatILinkAdapter.class);

    @Override
    public SourceType type() {
        return SourceType.WECHAT;
    }

    @Override
    public boolean supports(RawPayload payload) {
        return payload != null && payload.sourceId() == SourceType.WECHAT;
    }

    @Override
    public IngestedMessage parse(RawPayload payload) {
        OffsetDateTime capturedAt = payload.capturedAt() == null ? OffsetDateTime.now() : payload.capturedAt();
        return new IngestedMessage(
                payload.userId(),
                SourceType.WECHAT,
                payload.conversationId(),
                payload.senderId(),
                payload.text() == null ? "" : payload.text().trim(),
                payload.attachmentKey(),
                capturedAt);
    }

    @Override
    public void ack(MessageRef ref) {
        if (ref != null && ref.externalMsgId() != null) {
            log.debug("WeChat iLink ack userId={} conv={} msgId={}", ref.userId(), ref.conversationId(), ref.externalMsgId());
        }
    }
}
