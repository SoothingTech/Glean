package com.soothingtech.glean.ingest;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.ingest.api.dto.AsrTranscribeResult;
import com.soothingtech.glean.ingest.config.MediaAiProperties;
import com.soothingtech.glean.ingest.ocr.MediaAiClient;
import com.soothingtech.glean.ingest.ocr.OcrDocument;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaAiClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void parsesOcrAndAsrResponsesFromLocalHttpServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ocr", exchange -> {
            byte[] body = """
                    {
                      "text": "请于明天上午九点到图书馆还书",
                      "width": 1080,
                      "height": 1920,
                      "elapsed_ms": 124.5,
                      "lines": [
                        {"text": "请于明天上午九点到图书馆还书", "x": 160, "y": 320, "width": 520, "height": 36, "score": 0.98}
                      ]
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/asr", exchange -> {
            byte[] body = """
                    {
                      "text": "周五下午三点前到菜鸟驿站取快递。",
                      "elapsed_ms": 342.1,
                      "duration_seconds": 3.4
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            MediaAiProperties props = new MediaAiProperties();
            props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            props.setReadTimeoutMs(60_000);
            MediaAiClient client = new MediaAiClient(props, objectMapper);

            OcrDocument doc = client.recognizeImage("shot.png", new byte[]{1, 2, 3});
            assertThat(doc.imageWidth()).isEqualTo(1080);
            assertThat(doc.lines()).hasSize(1);
            assertThat(doc.lines().get(0).text()).contains("图书馆还书");

            AsrTranscribeResult asr = client.transcribeAudio("voice.mp3", new byte[]{4, 5, 6}, "audio/mpeg");
            assertThat(asr.text()).isEqualTo("周五下午三点前到菜鸟驿站取快递。");
            assertThat(asr.elapsedMs()).isEqualTo(342L);
            assertThat(asr.durationSeconds()).isEqualTo(3.4);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsClearDegradedErrorWhenMediaAiIsUnavailable() {
        MediaAiProperties props = new MediaAiProperties();
        props.setBaseUrl("http://127.0.0.1:59999");
        props.setConnectTimeoutMs(1000);
        props.setReadTimeoutMs(60_000);
        MediaAiClient client = new MediaAiClient(props, objectMapper);

        assertThatThrownBy(() -> client.transcribeAudio("voice.mp3", new byte[]{1, 2, 3}, "audio/mpeg"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> {
                    BizException biz = (BizException) ex;
                    assertThat(biz.getCode()).isEqualTo(ErrorCodes.MEDIA_AI_UNAVAILABLE);
                    assertThat(biz.getStatus()).isEqualTo(503);
                    assertThat(biz.getMessage()).contains("media-ai");
                });
    }
}
