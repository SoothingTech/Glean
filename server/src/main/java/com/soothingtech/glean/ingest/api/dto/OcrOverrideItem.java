package com.soothingtech.glean.ingest.api.dto;

/** 前端在图片识别预览后对单张图片识别字段的补充/修正 */
public record OcrOverrideItem(
        String chatType,
        String conversationName,
        String sender,
        String dialogueContent
) {
}
