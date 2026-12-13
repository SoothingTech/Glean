package com.soothingtech.glean.plan.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

/** 排程模块配置装配（含低频排程习惯异步提炼线程池，与 @Scheduled 隔离）。 */
@Configuration
@EnableConfigurationProperties({TaskClosedProperties.class, PlanProperties.class})
public class PlanConfig {

    @Bean(name = "scheduleHabitExecutor")
    public Executor scheduleHabitExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("sched-habit-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }
}
