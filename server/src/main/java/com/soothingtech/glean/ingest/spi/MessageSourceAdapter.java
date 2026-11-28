package com.soothingtech.glean.ingest.spi;

import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestedMessage;

/**
 * 消息源适配器 SPI（5.7.3.3 第 198—207 行）。
 * 新增来源只需要加一个实现类并在枚举中登记，管道代码零改动。
 */
public interface MessageSourceAdapter {

    SourceType type();

    boolean supports(RawPayload payload);

    /** 只做结构映射与通道特有符号剥离，不做业务判断 */
    IngestedMessage parse(RawPayload payload);

    /** 回调确认（OneBot / iLink 需要） */
    default void ack(MessageRef ref) {
    }
}
