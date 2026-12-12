package com.soothingtech.glean.plan.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 排程模块配置装配。 */
@Configuration
@EnableConfigurationProperties({TaskClosedProperties.class, PlanProperties.class})
public class PlanConfig {
}
