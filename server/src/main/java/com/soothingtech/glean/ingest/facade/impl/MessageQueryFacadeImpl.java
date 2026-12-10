package com.soothingtech.glean.ingest.facade.impl;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.domain.MessageFragmentEntity;
import com.soothingtech.glean.ingest.domain.MessageFragmentRepository;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class MessageQueryFacadeImpl implements MessageQueryFacade {

    private final MessageFragmentRepository repository;

    public MessageQueryFacadeImpl(MessageFragmentRepository repository) {
        this.repository = repository;
    }

    @Override
    public Optional<MessageFragment> byId(UUID messageId) {
        if (messageId == null) {
            return Optional.empty();
        }
        return repository.findById(messageId).map(MessageQueryFacadeImpl::toDto);
    }

    @Override
    public List<MessageFragment> byConversation(UUID userId, String conversationId, int limit) {
        if (userId == null || conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        int safeLimit = limit <= 0 ? 20 : Math.min(limit, 100);
        return repository.findByUserIdAndConversationIdOrderByCapturedAtDesc(
                        userId, conversationId, PageRequest.of(0, safeLimit))
                .stream()
                .map(MessageQueryFacadeImpl::toDto)
                .toList();
    }

    @Override
    public java.util.Map<UUID, MessageFragment> byIds(UUID userId, java.util.Collection<UUID> messageIds) {
        if (userId == null || messageIds == null || messageIds.isEmpty()) {
            return java.util.Map.of();
        }
        return repository.findByUserIdAndIdIn(userId, messageIds).stream()
                .map(MessageQueryFacadeImpl::toDto)
                .collect(java.util.stream.Collectors.toMap(MessageFragment::id, fragment -> fragment,
                        (left, right) -> left, java.util.LinkedHashMap::new));
    }

    public static MessageFragment toDto(MessageFragmentEntity entity) {
        return new MessageFragment(
                entity.getId(),
                entity.getUserId(),
                entity.getSourceId(),
                entity.getConversationId(),
                entity.getSenderId(),
                entity.getText(),
                entity.getFingerprint(),
                entity.getAttachmentKey(),
                entity.isPrefiltered(),
                entity.isTruncated(),
                entity.getMetadata(),
                Times.of(entity.getCapturedAt()),
                Times.of(entity.getCreatedAt()));
    }
}
