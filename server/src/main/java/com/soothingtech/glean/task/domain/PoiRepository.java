package com.soothingtech.glean.task.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PoiRepository extends JpaRepository<Poi, UUID> {

    List<Poi> findByUserIdAndEnabledTrueOrderByNameAsc(UUID userId);

    Optional<Poi> findByUserIdAndName(UUID userId, String name);
}
