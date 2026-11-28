package com.soothingtech.glean.ingest.api.dto;

/**
 * 音频上传转写结果（由 media-ai SenseVoice 返回）。
 */
public record AsrTranscribeResult(
        String text,
        long elapsedMs,
        Double durationSeconds
) {
}
