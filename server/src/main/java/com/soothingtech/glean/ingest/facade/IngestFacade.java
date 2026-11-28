package com.soothingtech.glean.ingest.facade;

/** 采集接入对内入口（5.7.3.3 第 245—247 行） */
public interface IngestFacade {

    IngestResult ingest(IngestedMessage message, IdempotencyKey key);
}
