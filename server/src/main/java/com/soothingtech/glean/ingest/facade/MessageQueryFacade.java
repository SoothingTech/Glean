package com.soothingtech.glean.ingest.facade;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 供 task / view 模块溯源消息原文（5.7.3.3 第 249—252 行） */
public interface MessageQueryFacade {

    Optional<MessageFragment> byId(UUID messageId);

    List<MessageFragment> byConversation(UUID userId, String conversationId, int limit);
}
