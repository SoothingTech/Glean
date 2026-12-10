package com.soothingtech.glean.ingest.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** allowed-origins 解析：逗号分隔、trim、空值回退。 */
class WebSocketConfigTest {

    @Test
    void blankFallsBackToWildcard() {
        assertThat(WebSocketConfig.resolveAllowedOrigins(null)).containsExactly("*");
        assertThat(WebSocketConfig.resolveAllowedOrigins("")).containsExactly("*");
        assertThat(WebSocketConfig.resolveAllowedOrigins("   ")).containsExactly("*");
    }

    @Test
    void singleOriginIsPreserved() {
        assertThat(WebSocketConfig.resolveAllowedOrigins("https://a.example.com"))
                .containsExactly("https://a.example.com");
    }

    @Test
    void multipleOriginsAreSplitAndTrimmed() {
        assertThat(WebSocketConfig.resolveAllowedOrigins(" https://a.example.com , https://b.example.com "))
                .containsExactly("https://a.example.com", "https://b.example.com");
    }

    @Test
    void emptyTokensAreDroppedAndAllEmptyFallsBack() {
        assertThat(WebSocketConfig.resolveAllowedOrigins("https://a.example.com,,"))
                .containsExactly("https://a.example.com");
        assertThat(WebSocketConfig.resolveAllowedOrigins(" , , ")).containsExactly("*");
    }
}
