package com.soothingtech.glean.task.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

/**
 * 待办信箱 AI 优化独立异步线程池配置。
 *
 * <p>与 Spring {@code @Scheduled} 线程池完全隔离，避免大模型网络慢响应或超时拖垮
 * 事件消费（MessageIngestedConsumer）和提醒投递（ReminderService）。
 */
@Configuration
@EnableConfigurationProperties(InboxOptimizeProperties.class)
public class InboxOptimizeConfig {

    @Bean(name = "aiOptimizeExecutor")
    public Executor aiOptimizeExecutor(InboxOptimizeProperties properties) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        int core = Math.max(1, properties.getCorePoolSize());
        int max = Math.max(core, properties.getMaxPoolSize());
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(Math.max(10, properties.getQueueCapacity()));
        executor.setThreadNamePrefix("ai-opt-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(15);
        executor.initialize();
        return executor;
    }
}
