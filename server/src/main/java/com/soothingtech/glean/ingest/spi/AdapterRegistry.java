package com.soothingtech.glean.ingest.spi;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.ingest.domain.SourceType;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 适配器注册表（5.7.3.3 第 207 行）：由 Spring 自动收集全部 MessageSourceAdapter 实现。
 */
@Component
public class AdapterRegistry {

    private final Map<SourceType, MessageSourceAdapter> adapters = new EnumMap<>(SourceType.class);

    public AdapterRegistry(List<MessageSourceAdapter> adapterList) {
        for (MessageSourceAdapter adapter : adapterList) {
            adapters.put(adapter.type(), adapter);
        }
    }

    public MessageSourceAdapter require(SourceType sourceType) {
        if (sourceType == null) {
            throw new BizException(ErrorCodes.UNSUPPORTED_SOURCE, 200, "该来源暂不支持，可转发给助手");
        }
        MessageSourceAdapter adapter = adapters.get(sourceType);
        if (adapter == null) {
            throw new BizException(ErrorCodes.UNSUPPORTED_SOURCE, 200, "该来源暂不支持，可转发给助手");
        }
        return adapter;
    }

    public boolean supports(SourceType sourceType) {
        return sourceType != null && adapters.containsKey(sourceType);
    }
}
