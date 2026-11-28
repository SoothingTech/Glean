package com.soothingtech.glean.ingest.spi;

import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestedMessage;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/** 手动投递适配器：覆盖文本输入、截图 OCR 识别与语音转写文本（5.3.2 / 5.7.3.3）；历史 FORWARD 通道保留兼容 */
@Component
public class ManualUploadAdapter implements MessageSourceAdapter {

    @Override
    public SourceType type() {
        return SourceType.MANUAL;
    }

    @Override
    public boolean supports(RawPayload payload) {
        return payload != null && payload.sourceId() == SourceType.MANUAL;
    }

    @Override
    public IngestedMessage parse(RawPayload payload) {
        String conversationId = payload.conversationId();
        if (conversationId == null || conversationId.isBlank()) {
            String channel = payload.channel() == null ? "TEXT" : payload.channel().trim().toUpperCase();
            conversationId = "manual:" + channel.toLowerCase();
        }
        String sender = payload.senderId();
        if (sender == null || sender.isBlank()) {
            sender = "self";
        }
        OffsetDateTime capturedAt = payload.capturedAt() == null ? OffsetDateTime.now() : payload.capturedAt();
        return new IngestedMessage(
                payload.userId(),
                SourceType.MANUAL,
                conversationId,
                sender,
                payload.text(),
                payload.attachmentKey(),
                capturedAt);
    }
}
