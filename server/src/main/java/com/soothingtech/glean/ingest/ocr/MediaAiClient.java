package com.soothingtech.glean.ingest.ocr;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.ingest.api.dto.AsrTranscribeResult;
import com.soothingtech.glean.ingest.config.MediaAiProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 调用本地独立 Python media-ai 服务执行 RapidOCR 图片识别与 SenseVoice 语音转写。
 */
@Component
public class MediaAiClient {

    private static final Logger log = LoggerFactory.getLogger(MediaAiClient.class);

    private final MediaAiProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public MediaAiClient(MediaAiProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(Math.max(1000, properties.getConnectTimeoutMs())))
                .build();
    }

    public boolean isConfigured() {
        return properties.isEnabled()
                && properties.getBaseUrl() != null
                && !properties.getBaseUrl().isBlank();
    }

    public OcrDocument recognizeImage(String filename, byte[] bytes) {
        JsonNode root = postMultipart("/ocr", filename, bytes, "image/png", "图片文字识别");
        int width = root.path("width").asInt(0);
        int height = root.path("height").asInt(0);
        List<OcrBoxedLine> lines = new ArrayList<>();
        JsonNode linesNode = root.path("lines");
        if (linesNode.isArray()) {
            for (JsonNode ln : linesNode) {
                String txt = ln.path("text").asString("");
                if (!txt.isBlank()) {
                    lines.add(new OcrBoxedLine(
                            txt,
                            ln.path("x").asInt(0),
                            ln.path("y").asInt(0),
                            ln.path("width").asInt(0),
                            ln.path("height").asInt(0)));
                }
            }
        } else {
            String fullText = root.path("text").asString("");
            if (!fullText.isBlank()) {
                int y = 0;
                for (String line : fullText.split("\\R")) {
                    if (!line.isBlank()) {
                        lines.add(new OcrBoxedLine(line.trim(), 0, y, 400, 30));
                        y += 40;
                    }
                }
            }
        }
        return new OcrDocument(width, height, List.copyOf(lines), null);
    }

    public AsrTranscribeResult transcribeAudio(String filename, byte[] bytes, String contentType) {
        String safeCt = (contentType == null || contentType.isBlank()) ? "audio/mpeg" : contentType;
        JsonNode root = postMultipart("/asr", filename, bytes, safeCt, "语音转写");
        String text = root.path("text").asString("").trim();
        long elapsedMs = Math.round(root.path("elapsed_ms").asDouble(0));
        Double durationSeconds = root.path("duration_seconds").isNumber()
                ? root.path("duration_seconds").asDouble()
                : null;
        return new AsrTranscribeResult(text, elapsedMs, durationSeconds);
    }

    private JsonNode postMultipart(String path,
                                   String filename,
                                   byte[] bytes,
                                   String contentType,
                                   String sceneLabel) {
        if (!isConfigured()) {
            throw new BizException(ErrorCodes.MEDIA_AI_UNAVAILABLE, 503, "本地媒体识别服务（media-ai）未启用");
        }
        String base = properties.getBaseUrl().trim().replaceAll("/+$", "");
        String boundary = "----GleanMediaBoundary" + UUID.randomUUID().toString().replace("-", "");
        String safeName = (filename == null || filename.isBlank()) ? "upload.bin" : filename.replace("\"", "_");
        byte[] body = buildMultipartBody(boundary, safeName, contentType, bytes);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(base + path))
                .timeout(Duration.ofMillis(Math.max(60_000, properties.getReadTimeoutMs())))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

        try {
            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return objectMapper.readTree(response.body());
            }
            String detail = extractErrorDetail(response.body());
            log.warn("media-ai {} 返回异常 status={} body={}", path, response.statusCode(), response.body());
            if (response.statusCode() >= 400 && response.statusCode() < 500) {
                throw new BizException(ErrorCodes.BAD_REQUEST, 400,
                        detail != null ? detail : sceneLabel + "请求参数不合法");
            }
            throw new BizException(ErrorCodes.MEDIA_AI_UNAVAILABLE, 503,
                    detail != null ? detail : "本地媒体识别服务（media-ai）处理" + sceneLabel + "失败，请稍后重试");
        } catch (BizException ex) {
            throw ex;
        } catch (HttpTimeoutException ex) {
            log.warn("media-ai {} 请求超时", path, ex);
            throw new BizException(ErrorCodes.MEDIA_AI_UNAVAILABLE, 504,
                    "本地媒体识别服务（media-ai）" + sceneLabel + "超时，请缩短文件时长或减少图片数量后重试");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCodes.MEDIA_AI_UNAVAILABLE, 503, "请求已中断，请重试");
        } catch (IOException ex) {
            log.warn("无法连接 media-ai 服务 ({}{}): {}", base, path, ex.getMessage());
            throw new BizException(ErrorCodes.MEDIA_AI_UNAVAILABLE, 503,
                    "本地媒体识别服务（media-ai）未启动或无法连接，请确认服务已运行在 " + base);
        }
    }

    private String extractErrorDetail(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(responseBody);
            String detail = node.path("detail").asString("");
            if (!detail.isBlank()) {
                return detail;
            }
            String msg = node.path("message").asString("");
            return msg.isBlank() ? null : msg;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static byte[] buildMultipartBody(String boundary,
                                             String filename,
                                             String contentType,
                                             byte[] fileBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(fileBytes.length + 512);
        String header = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: " + contentType + "\r\n\r\n";
        String footer = "\r\n--" + boundary + "--\r\n";
        out.writeBytes(header.getBytes(StandardCharsets.UTF_8));
        out.writeBytes(fileBytes);
        out.writeBytes(footer.getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }
}
