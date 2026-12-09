package com.soothingtech.glean.task.triage;

import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.TaskStatus;
import org.springframework.stereotype.Component;

/**
 * 三档分流（#33）。
 *
 * <ul>
 *   <li>置信度 ≥ high <b>且</b>（未要求时间，或本次确实有时间分项）→ {@link TaskStatus#CONFIRMED}</li>
 *   <li>置信度 ≥ low（但自动入库条件不满足）→ {@link TaskStatus#PENDING_CONFIRM}</li>
 *   <li>其余 → {@link TaskStatus#CANDIDATE}</li>
 * </ul>
 *
 * <p>「要求时间」的理由：没有时间的任务排不进日程，自动确认只会制造无法排程的条目；
 * 等 #31 时间归一化接入后，带时间的任务才会真正自动入库。
 */
@Component
public class TriagePolicy {

    private final TriageProperties properties;

    public TriagePolicy(TriageProperties properties) {
        this.properties = properties;
    }

    public TaskStatus decide(double confidence, boolean hasTime) {
        double value = Double.isNaN(confidence) ? 0.0 : confidence;
        boolean autoConfirmAllowed = !properties.isRequireTimeForAutoConfirm() || hasTime;
        if (value >= properties.getHigh() && autoConfirmAllowed) {
            return TaskStatus.CONFIRMED;
        }
        if (value >= properties.getLow()) {
            return TaskStatus.PENDING_CONFIRM;
        }
        return TaskStatus.CANDIDATE;
    }
}
