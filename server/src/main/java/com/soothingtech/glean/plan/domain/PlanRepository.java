package com.soothingtech.glean.plan.domain;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PlanRepository extends JpaRepository<Plan, UUID> {

    List<Plan> findByUserIdAndSupersededByIsNullOrderByStartAtAsc(UUID userId);

    List<Plan> findByUserIdAndSupersededByIsNullAndStartAtLessThanAndEndAtGreaterThanOrderByStartAtAsc(
            UUID userId, OffsetDateTime to, OffsetDateTime from);

    Optional<Plan> findByTaskIdAndSupersededByIsNull(UUID taskId);

    List<Plan> findByUserIdAndTaskIdInAndSupersededByIsNull(UUID userId, java.util.Collection<UUID> taskIds);

    Optional<Plan> findByIdAndUserIdAndSupersededByIsNull(UUID id, UUID userId);

    /**
     * 取当前方案并加行锁（评审 B2）：并发重排同一任务时，第二个事务会等锁，
     * 避免两边都读到旧行、随后双双 INSERT 撞 uq_plan_task_current。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Plan p where p.taskId = :taskId and p.supersededBy is null")
    Optional<Plan> lockCurrentByTaskId(@Param("taskId") UUID taskId);
}
