package com.soothingtech.glean.ingest.facade;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 供 task / view 模块溯源消息原文（5.7.3.3 第 249—252 行） */
public interface MessageQueryFacade {

    Optional<MessageFragment> byId(UUID messageId);

    List<MessageFragment> byConversation(UUID userId, String conversationId, int limit);

    /**
     * 批量取原文：返回 userId 名下、命中给定 id 的片段。
     * 不存在或不属于该用户的 id 不会出现在结果里（调用方按缺失处理）。
     */
    java.util.Map<UUID, MessageFragment> byIds(UUID userId, java.util.Collection<UUID> messageIds);
}
