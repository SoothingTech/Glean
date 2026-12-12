package com.soothingtech.glean.ingest.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * QQ 官方机器人登录凭据（5.7.3.3 采集页登录入口，每个用户至多一条）。
 *
 * <p>AppSecret 只以 AES-GCM 密文落库（{@code app_secret_cipher}），明文仅在进程内存中短暂存在；
 * {@code app_secret_hint} 只是末四位，用于界面确认，永远不能用于鉴权。
 */
@Entity
@Table(name = "qq_official_binding")
public class QqOfficialBindingEntity {

    @Id
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "app_id", nullable = false, length = 64)
    private String appId;

    @Column(name = "app_secret_cipher", nullable = false, length = 512)
    private String appSecretCipher;

    @Column(name = "app_secret_hint", nullable = false, length = 16)
    private String appSecretHint;

    @Column(name = "bind_phone", length = 32)
    private String bindPhone;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected QqOfficialBindingEntity() {
    }

    public QqOfficialBindingEntity(UUID userId,
                                   String appId,
                                   String appSecretCipher,
                                   String appSecretHint,
                                   String bindPhone) {
        this.userId = userId;
        this.updatedAt = OffsetDateTime.now();
        update(appId, appSecretCipher, appSecretHint, bindPhone);
    }

    /** 重新登录：覆盖凭据，无需先删除再插入 */
    public void update(String appId, String appSecretCipher, String appSecretHint, String bindPhone) {
        this.appId = appId;
        this.appSecretCipher = appSecretCipher;
        this.appSecretHint = appSecretHint;
        this.bindPhone = bindPhone == null || bindPhone.isBlank() ? null : bindPhone.trim();
        this.updatedAt = OffsetDateTime.now();
    }

    public UUID getUserId() {
        return userId;
    }

    public String getAppId() {
        return appId;
    }

    public String getAppSecretCipher() {
        return appSecretCipher;
    }

    public String getAppSecretHint() {
        return appSecretHint;
    }

    public String getBindPhone() {
        return bindPhone;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
