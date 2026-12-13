package com.soothingtech.glean.task.extract;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 一次抽取请求。
 *
 * <p>必须带 {@code capturedAt}：模型要把「明天下午三点」解析成绝对时间，
 * 只能以消息捕获时间为基准，不能用 {@code now()}（补投的旧消息会算错）。
 * {@code userId} 预留给后续个性化提示词，当前实现不强制使用。
 *
 * @param text       待抽取原文
 * @param capturedAt 消息捕获时间（相对时间的唯一基准），可空
 * @param userId     消息归属用户，可空
 */
public record ExtractionRequest(String text, OffsetDateTime capturedAt, UUID userId) {

    public ExtractionRequest(String text, OffsetDateTime capturedAt) {
        this(text, capturedAt, null);
    }
}
