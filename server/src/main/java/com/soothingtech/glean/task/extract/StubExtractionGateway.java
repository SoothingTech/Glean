package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.task.config.ExtractionProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * 未接入真实模型时的桩实现：永远返回 empty，抽取完全由规则完成。
 *
 * <p>它存在的意义是让 {@code TaskSkeletonService} 只依赖 {@link ExtractionGateway}，
 * 接入真实模型时只需替换 Bean，不动业务代码。
 */
public class StubExtractionGateway implements ExtractionGateway {

    private static final Logger log = LoggerFactory.getLogger(StubExtractionGateway.class);

    private final ExtractionProperties properties;

    public StubExtractionGateway(ExtractionProperties properties) {
        this.properties = properties;
        log.info("未配置大模型抽取实现，使用桩网关（提示词版本 {}）", properties.getPromptVersion());
    }

    @Override
    public Optional<Draft> extract(ExtractionRequest request) {
        return Optional.empty();
    }

    @Override
    public boolean isEnabled(ExtractionRequest request) {
        return false;
    }

    @Override
    public String promptVersion() {
        return properties.getPromptVersion() + "-stub";
    }
}
