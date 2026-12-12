package com.soothingtech.glean.task.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 多渠道合并挂载记录：指向同一事件的新消息直接挂到主任务下，不再新建重复任务（V14） */
@Entity
@Table(name = "task_merged_source")
public class TaskMergedSource {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "task_id", nullable = false)
    private UUID taskId;

    @Column(name = "message_id", nullable = false)
    private UUID messageId;

    @Column(name = "merged_at", nullable = false)
    private OffsetDateTime mergedAt;

    protected TaskMergedSource() {
    }

    public TaskMergedSource(UUID taskId, UUID messageId) {
        this.id = UUID.randomUUID();
        this.taskId = taskId;
        this.messageId = messageId;
        this.mergedAt = OffsetDateTime.now();
    }

    public UUID getId() {
        return id;
    }

    public UUID getTaskId() {
        return taskId;
    }

    public UUID getMessageId() {
        return messageId;
    }

    public OffsetDateTime getMergedAt() {
        return mergedAt;
    }
}
