package com.soothingtech.glean.task;

import org.springframework.test.context.DynamicPropertyRegistry;

import java.util.UUID;

/**
 * 测试套件隔离项（返修 R1）：
 * 给 task 消费组名加一个<b>每次 JVM 唯一</b>的后缀，多个测试类、CI 并发作业、
 * 以及本机开发实例之间不会抢同一消费组的消息。
 */
public final class TestSuiteIsolation {

    /** 每次 JVM 启动唯一 */
    public static final String GROUP_SUFFIX = "test-" + UUID.randomUUID().toString().substring(0, 8);

    private TestSuiteIsolation() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        // 每个测试上下文一个独立消费组：只按 JVM 区分是不够的——
        // 同一 JVM 内多个上下文若共享消费组，仍会互相抢 Redis stream 里的消息。
        String contextSuffix = GROUP_SUFFIX + "-" + UUID.randomUUID().toString().substring(0, 6);
        registry.add("glean.task.consumer-group-suffix", () -> contextSuffix);
        registry.add("glean.external.auto-start", () -> "false");
        registry.add("glean.external.enabled", () -> "false");
    }
}