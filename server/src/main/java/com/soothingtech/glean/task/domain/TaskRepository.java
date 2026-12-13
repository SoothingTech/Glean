package com.soothingtech.glean.task.domain;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TaskRepository extends JpaRepository<Task, UUID>, JpaSpecificationExecutor<Task> {

    Optional<Task> findByIdAndUserId(UUID id, UUID userId);

    Optional<Task> findBySourceMessageId(UUID sourceMessageId);

    long countByUserId(UUID userId);

    List<Task> findByUserIdAndStatusOrderByCreatedAtDesc(UUID userId, TaskStatus status, Pageable pageable);

     /**
     * 增量同步（5.7.3.7 `/sync/changes`）：游标指向上一页最后一条，
     * 下一页是**不新于**该时刻的记录（倒序翻页），id 作同一时刻的次级键，内存里再裁一次。
     */
    List<Task> findByUserIdAndUpdatedAtLessThanEqualOrderByUpdatedAtDescIdDesc(
            UUID userId, java.time.OffsetDateTime cursorUpdatedAt, Pageable pageable);

    /** 增量同步首屏（无游标） */
    List<Task> findByUserIdOrderByUpdatedAtDescIdDesc(UUID userId, Pageable pageable);

    /** 导出用：按用户取最近任务 */
    List<Task> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

    /** 分流近似冲突检查：取同用户已确认/已排程的活跃任务（不反向依赖 plan 模块） */
    List<Task> findByUserIdAndStatusInOrderByCreatedAtDesc(
            UUID userId, java.util.Collection<TaskStatus> statuses, Pageable pageable);

    /**
     * CAS 原子抢占 AI 优化权：仅当当前状态为 NONE 或 FAILED 时置为 PENDING，
     * 彻底杜绝 DONE / PENDING 重复触发与并发双跑。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Task t SET t.aiOptimizeStatus = :pending, t.aiOptimizeReason = null, t.updatedAt = :now "
            + "WHERE t.id = :taskId AND t.userId = :userId "
            + "AND t.aiOptimizeStatus IN (:allowedStatuses)")
    int claimForOptimize(@Param("taskId") UUID taskId,
                         @Param("userId") UUID userId,
                         @Param("pending") AiOptimizeStatus pending,
                         @Param("allowedStatuses") java.util.Collection<AiOptimizeStatus> allowedStatuses,
                         @Param("now") OffsetDateTime now);

    /** 僵死 PENDING 自愈扫描：找出超时未收口的优化中任务 */
    List<Task> findByAiOptimizeStatusAndUpdatedAtBefore(AiOptimizeStatus status, OffsetDateTime cutoff, Pageable pageable);
}
