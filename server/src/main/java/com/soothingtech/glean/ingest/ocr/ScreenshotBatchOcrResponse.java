package com.soothingtech.glean.ingest.ocr;

import java.util.List;

/** 批量截图识别响应：包含单张图明细（items）与归属到一起的合并结果（merged） */
public record ScreenshotBatchOcrResponse(
        List<ScreenshotOcrResult> items,
        ScreenshotOcrResult merged
) {
}
