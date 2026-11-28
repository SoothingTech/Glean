package com.soothingtech.glean.ingest.ocr;

import java.util.List;

/**
 * 聊天截图结构化识别结果：包含会话类型（群聊/私聊）、群/对象名称、发言者、对话内容与完整性判断。
 */
public record ScreenshotOcrResult(
        int index,
        String filename,
        long sizeBytes,
        boolean recognized,
        boolean complete,
        String chatType,
        String chatTypeLabel,
        String conversationName,
        String sender,
        List<String> speakers,
        String dialogueContent,
        String rawText,
        List<ChatTurn> messages,
        List<String> missingFields,
        String summary
) {
    public record ChatTurn(
            String speaker,
            String content,
            String side
    ) {
    }
}
