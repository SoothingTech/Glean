package com.soothingtech.glean.ingest.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface QqOfficialBindingRepository extends JpaRepository<QqOfficialBindingEntity, UUID> {

    /** 单实例部署：启动时恢复最近一次登录的凭据 */
    Optional<QqOfficialBindingEntity> findFirstByOrderByUpdatedAtDesc();
}
