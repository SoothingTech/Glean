package com.soothingtech.glean.task.domain;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 任务实体，对应表 task（概要设计 5.6.2 / 5.7.3.4）。
 *
 * <p>{@code type} 以中文 db 值落库（列 {@code typeDb}，对外经 {@link #getType()} 转回枚举），
 * {@code status} 以 code 落库；字符串常量只出现在枚举里，实体不再散落字面量。
 */
@Entity
@Table(name = "task")
public class Task {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "source_message_id", nullable = false)
    private UUID sourceMessageId;

    @Column(name = "title", nullable = false, length = 60)
    private String title;

    /** 以 {@link TaskType#dbValue()} 的中文值落库（enums.json: TaskType.db） */
    @Column(name = "type", nullable = false, length = 16)
    private String typeDb;

    @Column(name = "window_start")
    private OffsetDateTime windowStart;

    @Column(name = "window_end")
    private OffsetDateTime windowEnd;

    @Column(name = "deadline")
    private OffsetDateTime deadline;

    @Column(name = "place_id")
    private UUID placeId;

    @Column(name = "confidence", nullable = false, precision = 3, scale = 2)
    private BigDecimal confidence;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private TaskStatus status;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "evidence", nullable = false)
    private Map<String, Object> evidence = new LinkedHashMap<>();

    /** 时间解析精度（V6 新增列）：DAY/HOUR/MINUTE/RANGE/UNKNOWN，见 {@link com.soothingtech.glean.task.extract.TimePrecision} */
    @Column(name = "time_precision", length = 16)
    private String timePrecision;

    @Column(name = "degraded_reason", length = 32)
    private String degradedReason;

    /** 用户手动补充的发件人身份（V13，如「软工2班班长」「助教」） */
    @Column(name = "sender_label", length = 64)
    private String senderLabel;

    /** 用户手动补充的地点自由文本（V13，如教室号或线上会议链接） */
    @Column(name = "place_text", length = 120)
    private String placeText;

    /** 备注信息（V13） */
    @Column(name = "note", length = 500)
    private String note;

    /** AI 优化状态（V16）：NONE / PENDING / DONE / FAILED */
    @Enumerated(EnumType.STRING)
    @Column(name = "ai_optimize_status", nullable = false, length = 16)
    private AiOptimizeStatus aiOptimizeStatus = AiOptimizeStatus.NONE;

    /** AI 优化简短理由或失败降级提示（V16） */
    @Column(name = "ai_optimize_reason", length = 200)
    private String aiOptimizeReason;

    /** 首次 AI 优化前的规则抽取字段快照（V16，用于一键还原） */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "raw_snapshot")
    private Map<String, Object> rawSnapshot;

    /** 乐观锁版本号（5.7.3.4：PATCH 携带 If-Match，冲突 E5003） */
    @Version
    @Column(name = "version", nullable = false)
    private int version;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected Task() {
    }

    public Task(UUID id,
                UUID userId,
                UUID sourceMessageId,
                String title,
                TaskType type,
                BigDecimal confidence,
                TaskStatus status,
                Map<String, Object> evidence) {
        this.id = id == null ? UUID.randomUUID() : id;
        this.userId = userId;
        this.sourceMessageId = sourceMessageId;
        this.title = title;
        this.typeDb = type == null ? null : type.dbValue();
        this.confidence = confidence == null ? BigDecimal.ZERO : confidence;
        this.status = status == null ? TaskStatus.CANDIDATE : status;
        this.evidence = evidence == null ? new LinkedHashMap<>() : new LinkedHashMap<>(evidence);
        this.version = 0;
        this.createdAt = OffsetDateTime.now();
        this.updatedAt = this.createdAt;
    }

    /** 由落库中文值转回枚举 */
    public TaskType getType() {
        return TaskType.fromDbValue(typeDb);
    }

    /** 编辑标题（PATCH 用）；长度校验由调用方负责 */
    public void setTitle(String title) {
        this.title = title;
        touch();
    }

    /**
     * 撤销用：按修订记录把状态直接还原，<b>不经</b>迁移校验。
     * 撤销是受控回滚，反向迁移（如 CONFIRMED → CANDIDATE）本身并不在状态机的正向转移表里。
     */
    public void restoreStatus(TaskStatus status) {
        this.status = status;
        touch();
    }

    public void setType(TaskType type) {
        this.typeDb = type == null ? null : type.dbValue();
        touch();
    }

    /**
     * 状态迁移的唯一入口（返修 N5）：先由 {@link TaskStatus#canTransitionTo(TaskStatus)} 判定，
     * 非法迁移抛 {@link BizException}(E2006)，且**不改动任何字段**。
     *
     * <p>#34 的确认 / 完成 / 取消 / 撤销写操作将直接复用此入口，不再各自判状态。
     */
    public void changeStatus(TaskStatus target) {
        // 同状态幂等：允许，不触发迁移校验（避免重复确认报错）
        if (target == this.status) {
            return;
        }
        if (!this.status.canTransitionTo(target)) {
            throw new BizException(ErrorCodes.TASK_ILLEGAL_TRANSITION, 409,
                    "非法状态迁移：" + this.status.code() + " → "
                            + (target == null ? "null" : target.code()));
        }
        this.status = target;
        touch();
    }

    private void touch() {
        this.updatedAt = OffsetDateTime.now();
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getSourceMessageId() {
        return sourceMessageId;
    }

    public String getTitle() {
        return title;
    }

    public String getTypeDb() {
        return typeDb;
    }

    public OffsetDateTime getWindowStart() {
        return windowStart;
    }

    public void setWindowStart(OffsetDateTime windowStart) {
        this.windowStart = windowStart;
    }

    public OffsetDateTime getWindowEnd() {
        return windowEnd;
    }

    public void setWindowEnd(OffsetDateTime windowEnd) {
        this.windowEnd = windowEnd;
    }

    public OffsetDateTime getDeadline() {
        return deadline;
    }

    public void setDeadline(OffsetDateTime deadline) {
        this.deadline = deadline;
    }

    public UUID getPlaceId() {
        return placeId;
    }

    public void setPlaceId(UUID placeId) {
        this.placeId = placeId;
    }

    public BigDecimal getConfidence() {
        return confidence;
    }

    public void setConfidence(BigDecimal confidence) {
        this.confidence = confidence;
    }

    public TaskStatus getStatus() {
        return status;
    }

    public Map<String, Object> getEvidence() {
        return evidence;
    }

    public void setEvidence(Map<String, Object> evidence) {
        this.evidence = evidence == null ? new LinkedHashMap<>() : new LinkedHashMap<>(evidence);
    }

    public String getTimePrecision() {
        return timePrecision;
    }

    public void setTimePrecision(String timePrecision) {
        this.timePrecision = timePrecision;
    }

    public String getDegradedReason() {
        return degradedReason;
    }

    public void setDegradedReason(String degradedReason) {
        this.degradedReason = degradedReason;
    }

    public String getSenderLabel() {
        return senderLabel;
    }

    public void setSenderLabel(String senderLabel) {
        this.senderLabel = senderLabel;
        touch();
    }

    public String getPlaceText() {
        return placeText;
    }

    public void setPlaceText(String placeText) {
        this.placeText = placeText;
        touch();
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
        touch();
    }

    public AiOptimizeStatus getAiOptimizeStatus() {
        return aiOptimizeStatus == null ? AiOptimizeStatus.NONE : aiOptimizeStatus;
    }

    public void setAiOptimizeStatus(AiOptimizeStatus aiOptimizeStatus) {
        this.aiOptimizeStatus = aiOptimizeStatus == null ? AiOptimizeStatus.NONE : aiOptimizeStatus;
        touch();
    }

    public String getAiOptimizeReason() {
        return aiOptimizeReason;
    }

    public void setAiOptimizeReason(String aiOptimizeReason) {
        this.aiOptimizeReason = aiOptimizeReason;
        touch();
    }

    public Map<String, Object> getRawSnapshot() {
        return rawSnapshot;
    }

    public void setRawSnapshot(Map<String, Object> rawSnapshot) {
        this.rawSnapshot = rawSnapshot == null ? null : new LinkedHashMap<>(rawSnapshot);
        touch();
    }

    public boolean hasRawSnapshot() {
        return rawSnapshot != null && !rawSnapshot.isEmpty();
    }

    public int getVersion() {
        return version;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
