package com.soothingtech.glean.task.facade;

import java.util.Collection;
import java.util.UUID;

/**
 * 任务状态的系统侧变更入口（#41 排程成功后把任务标为已排程）。
 *
 * <p>排程模块不直接改 task 表：状态迁移的判定集中在 {@code TaskStatus.canTransitionTo}，
 * 并且要留修订记录，所以统一走这个门面。
 */
public interface TaskStatusFacade {

    /**
     * 把一批任务从 {@code CONFIRMED} 迁到 {@code SCHEDULED}；已是 SCHEDULED 或状态不符的跳过。
     *
     * @return 实际迁移的条数
     */
    int markScheduled(UUID userId, Collection<UUID> taskIds);
}
