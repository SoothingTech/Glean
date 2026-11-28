package com.soothingtech.glean.ingest.ocr;

/** OCR 识别出的单行文字及其像素坐标框 */
public record OcrBoxedLine(
        String text,
        int x,
        int y,
        int width,
        int height
) {
}
