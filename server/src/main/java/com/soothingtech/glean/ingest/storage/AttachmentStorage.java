package com.soothingtech.glean.ingest.storage;

/** 对象存储抽象：支持本地 AES-GCM 加密落盘，后续可平滑切换至 MinIO/S3（5.3.2 / 5.12.4） */
public interface AttachmentStorage {

    void put(String objectKey, byte[] encryptedBytes);

    byte[] get(String objectKey);

    void delete(String objectKey);
}
