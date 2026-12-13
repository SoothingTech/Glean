package com.soothingtech.glean.task.config;

import com.soothingtech.glean.task.extract.ExtractionGateway;
import com.soothingtech.glean.task.extract.OpenAiCompatibleExtractionGateway;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.profile.UserProfileStore;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * 抽取相关装配（#35）。
 *
 * <p>网关本身是“动态”的：每次抽取都向 {@link LlmConfigStore} 解析当前用户的本机配置，
 * 没有配置或开关关闭时返回 empty，上游继续走规则抽取。这样页面保存配置后无需重启。
 */
@Configuration
@EnableConfigurationProperties(ExtractionProperties.class)
public class ExtractionConfig {

    @Bean
    public ExtractionGateway extractionGateway(ExtractionProperties properties,
                                               LlmConfigStore configStore,
                                               UserProfileStore profileStore,
                                               ObjectMapper objectMapper) {
        return new OpenAiCompatibleExtractionGateway(properties, configStore, profileStore, objectMapper);
    }
}
