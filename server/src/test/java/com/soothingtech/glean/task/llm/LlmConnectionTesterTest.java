package com.soothingtech.glean.task.llm;

import com.soothingtech.glean.task.config.ExtractionProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** 连接测试：成功与 401 都返回可读结果，不抛异常。 */
class LlmConnectionTesterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void reportsSuccessWithLatency() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"pong\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            LlmConnectionTester tester = new LlmConnectionTester(properties(), objectMapper);
            LlmTestResult result = tester.test(config(server.getAddress().getPort()));

            assertThat(result.ok()).isTrue();
            assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0);
            assertThat(result.model()).isEqualTo("test-model");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsAuthFailureWithoutThrowing() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] body = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            LlmConnectionTester tester = new LlmConnectionTester(properties(), objectMapper);
            LlmTestResult result = tester.test(config(server.getAddress().getPort()));

            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("API Key");
        } finally {
            server.stop(0);
        }
    }

    private static ExtractionProperties properties() {
        ExtractionProperties properties = new ExtractionProperties();
        properties.setTimeoutMs(3000);
        properties.setConnectTimeoutMs(1000);
        return properties;
    }

    private static LlmConfig config(int port) {
        return new LlmConfig(true, "openai", "http://127.0.0.1:" + port + "/v1",
                "test-model", "sk-test", 0.0, 600, true, null, LlmConfig.SOURCE_LOCAL);
    }
}
