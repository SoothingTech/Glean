package com.soothingtech.glean.ingest.ocr;

import java.util.List;

/** 单张图片的原始 OCR 识别文档（含图片宽高与所有坐标行） */
public record OcrDocument(
        int imageWidth,
        int imageHeight,
        List<OcrBoxedLine> lines,
        String error
) {
    public static OcrDocument empty(String error) {
        return new OcrDocument(0, 0, List.of(), error);
    }
}
