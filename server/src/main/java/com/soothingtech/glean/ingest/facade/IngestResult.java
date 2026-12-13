package com.soothingtech.glean.ingest.facade;

import com.soothingtech.glean.ingest.domain.SourceType;

import java.util.List;
import java.util.UUID;

/**
 * 采集结果（5.7.3.3 第 233—240 行）：
 * - deduped=true：命中 5 分钟去重指纹，code 仍为 "0"，内部计 E1003；
 * - prefiltered=false：未命中规则待办特征；大模型启用时仍会投递 MessageIngested 由模型判断，
 *   未启用时才走 D1 丢弃路径；
 * - accepted=true：已入库且成功进入任务抽取事件流。
 */
public record IngestResult(
        UUID messageId,
        boolean deduped,
        boolean prefiltered,
        boolean accepted,
        SourceType sourceId,
        String fingerprint,
        boolean truncated,
        String attachmentKey,
        List<String> matchedKeywords,
        String reason
) {
}
