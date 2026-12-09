package com.soothingtech.glean.remind.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 提醒模块配置装配（#48）。 */
@Configuration
@EnableConfigurationProperties(RemindSuppressProperties.class)
public class RemindConfig {
}
