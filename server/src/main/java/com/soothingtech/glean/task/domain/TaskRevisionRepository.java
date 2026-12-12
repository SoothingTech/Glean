package com.soothingtech.glean.task.domain;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface TaskRevisionRepository extends JpaRepository<TaskRevision, UUID> {

    List<TaskRevision> findByTaskIdOrderByVersionDesc(UUID taskId, Pageable pageable);

    /** 游标翻页：只看比 beforeVersion 更早的修订（版本号倒序） */
    List<TaskRevision> findByTaskIdAndVersionLessThanOrderByVersionDesc(
            UUID taskId, int beforeVersion, Pageable pageable);

    long countByTaskId(UUID taskId);

    boolean existsByTaskIdAndAction(UUID taskId, String action);

    /** 收件箱 7 天历史：按用户 + 动作集合 + 时间窗倒序查询修订 */
    @Query("select r from TaskRevision r, Task t "
            + "where r.taskId = t.id and t.userId = :userId "
            + "and r.action in :actions and r.createdAt >= :since "
            + "order by r.createdAt desc, r.version desc")
    List<TaskRevision> findUserRevisionsSince(@Param("userId") UUID userId,
                                              @Param("actions") Collection<String> actions,
                                              @Param("since") OffsetDateTime since,
                                              Pageable pageable);
}
