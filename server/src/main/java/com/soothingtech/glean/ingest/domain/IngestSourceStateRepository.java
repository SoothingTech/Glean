package com.soothingtech.glean.ingest.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IngestSourceStateRepository
        extends JpaRepository<IngestSourceStateEntity, IngestSourceStateEntity.SourceStateId> {

    List<IngestSourceStateEntity> findByUserId(UUID userId);

    Optional<IngestSourceStateEntity> findByUserIdAndSourceId(UUID userId, SourceType sourceId);

    /** 启动时清空连接标记：进程重启必然断连，等客户端重连再置上 */
    @Modifying
    @Query("update IngestSourceStateEntity s set s.connectedAt = null, s.updatedAt = :now "
            + "where s.connectedAt is not null")
    int clearAllConnections(@Param("now") OffsetDateTime now);
}
