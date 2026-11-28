package com.soothingtech.glean.ingest.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface LexiconEntryRepository extends JpaRepository<LexiconEntryEntity, UUID> {

    List<LexiconEntryEntity> findByEnabledTrueOrderByWeightDescWordAsc();
}
