package com.soothingtech.glean.ingest.spi;

import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/** Android NotificationListenerService 通知栏上报适配器（5.1.3 / 5.3.2） */
@Component
public class NotificationPushAdapter implements MessageSourceAdapter {

    @Override
    public SourceType type() {
        return SourceType.NOTIFY;
    }

    @Override
    public boolean supports(RawPayload payload) {
        return payload != null && payload.sourceId() == SourceType.NOTIFY;
    }

    @Override
    public IngestedMessage parse(RawPayload payload) {
        String conversationId = payload.conversationId();
        if ((conversationId == null || conversationId.isBlank()) && payload.attributes() != null) {
            Object pkg = payload.attributes().get("appPackage");
            if (pkg != null) {
                conversationId = String.valueOf(pkg);
            }
        }
        OffsetDateTime capturedAt = payload.capturedAt() == null ? OffsetDateTime.now() : payload.capturedAt();
        return new IngestedMessage(
                payload.userId(),
                SourceType.NOTIFY,
                conversationId,
                payload.senderId(),
                payload.text() == null ? "" : payload.text().trim(),
                payload.attachmentKey(),
                capturedAt);
    }
}
