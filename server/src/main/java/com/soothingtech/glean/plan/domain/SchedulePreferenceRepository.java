package com.soothingtech.glean.plan.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface SchedulePreferenceRepository extends JpaRepository<SchedulePreferenceEntity, UUID> {
}
