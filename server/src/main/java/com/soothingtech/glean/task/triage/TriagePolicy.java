package com.soothingtech.glean.task.triage;

import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.TaskStatus;
import org.springframework.stereotype.Component;

/**
 * 三档分流（#33）：≥ high → 直接入库；[low, high) → 待确认；< low → 静默候选。
 *
 * <p>阈值来自 {@link TriageProperties}，对应需求表 5 的 0.85 / 0.60。
 */
@Component
public class TriagePolicy {

    private final TriageProperties properties;

    public TriagePolicy(TriageProperties properties) {
        this.properties = properties;
    }

    public TaskStatus decide(double confidence) {
        if (confidence >= properties.getHigh()) {
            return TaskStatus.CONFIRMED;        // 直接入库，可一键撤销
        }
        if (confidence >= properties.getLow()) {
            return TaskStatus.PENDING_CONFIRM;  // 进收件箱等待拍板
        }
        return TaskStatus.CANDIDATE;            // 静默候选，不打扰
    }
}
