package com.soothingtech.glean.task.config;

import com.soothingtech.glean.task.extract.ExtractionGateway;
import com.soothingtech.glean.task.extract.StubExtractionGateway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 抽取相关装配（#35）：未注册真实网关时提供桩实现。
 *
 * <p>接入真实模型只需新增一个 {@link ExtractionGateway} Bean（例如带 @Primary 的实现），
 * 桩实现会被 {@link ConditionalOnMissingBean} 自动让位。
 */
@Configuration
@EnableConfigurationProperties(ExtractionProperties.class)
public class ExtractionConfig {

    @Bean
    @ConditionalOnMissingBean(ExtractionGateway.class)
    public ExtractionGateway stubExtractionGateway(ExtractionProperties properties) {
        return new StubExtractionGateway(properties);
    }
}
