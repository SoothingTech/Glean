package com.soothingtech.glean.task.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 任务中心配置装配（#33）：三档分流阈值。 */
@Configuration
@EnableConfigurationProperties(TriageProperties.class)
public class TriageConfig {
}
