package com.soothingtech.glean.task.triage;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.TaskStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 三档分流（#33）+ 自动入程档位（P3）。
 *
 * <ul>
 *   <li>{@link AutoScheduleMode#CONSERVATIVE}：不自动入程，conf ≥ low 进待确认，其余进候选</li>
 *   <li>{@link AutoScheduleMode#BALANCED}（默认）：conf ≥ high 且有确定时间且要素齐全且无冲突 → 自动入程；其余 conf ≥ low 进待确认，&lt; low 进候选</li>
 *   <li>{@link AutoScheduleMode#AGGRESSIVE}：conf ≥ low 且有时间且无冲突 → 自动入程；缺时间或冲突进待确认；&lt; low 进候选</li>
 * </ul>
 */
@Component
public class TriagePolicy {

    private final TriageProperties properties;

    public TriagePolicy(TriageProperties properties) {
        this.properties = properties;
    }

    /** 兼容既有两参调用：按平衡档、无冲突、要素齐全判定 */
    public TaskStatus decide(double confidence, boolean hasTime) {
        return decide(confidence, hasTime, true, false, true, false, false, AutoScheduleMode.BALANCED).status();
    }

    public Decision decide(double confidence,
                           boolean hasTime,
                           boolean preciseTime,
                           boolean timeDefaulted,
                           boolean titleRecognized,
                           boolean placeAmbiguous,
                           boolean hasConflict,
                           AutoScheduleMode mode) {
        double value = Double.isNaN(confidence) ? 0.0 : confidence;
        AutoScheduleMode effectiveMode = mode == null ? AutoScheduleMode.DEFAULT : mode;
        boolean requireTime = properties.isRequireTimeForAutoConfirm();
        boolean timeSatisfied = !requireTime || hasTime;

        TaskStatus status;
        switch (effectiveMode) {
            case CONSERVATIVE -> status = value >= properties.getLow()
                    ? TaskStatus.PENDING_CONFIRM
                    : TaskStatus.CANDIDATE;
            case AGGRESSIVE -> {
                if (value >= properties.getLow() && timeSatisfied && !hasConflict) {
                    status = TaskStatus.CONFIRMED;
                } else if (value >= properties.getLow()) {
                    status = TaskStatus.PENDING_CONFIRM;
                } else {
                    status = TaskStatus.CANDIDATE;
                }
            }
            case BALANCED -> {
                boolean timeReady = !requireTime || (hasTime && preciseTime && !timeDefaulted);
                if (value >= properties.getHigh() && timeReady && titleRecognized && !hasConflict) {
                    status = TaskStatus.CONFIRMED;
                } else if (value >= properties.getLow()) {
                    status = TaskStatus.PENDING_CONFIRM;
                } else {
                    status = TaskStatus.CANDIDATE;
                }
            }
            default -> status = TaskStatus.PENDING_CONFIRM;
        }

        if (status == TaskStatus.CONFIRMED) {
            return new Decision(status, List.of());
        }

        Set<String> reasons = new LinkedHashSet<>();
        if (effectiveMode == AutoScheduleMode.CONSERVATIVE && value >= properties.getHigh() && timeSatisfied) {
            reasons.add(TriageReasons.MODE_MANUAL);
        }
        if (hasConflict) {
            reasons.add(TriageReasons.CONFLICT);
        }
        if (!hasTime) {
            reasons.add(TriageReasons.TIME_MISSING);
        } else if (!preciseTime) {
            reasons.add(TriageReasons.TIME_VAGUE);
        } else if (timeDefaulted) {
            reasons.add(TriageReasons.TIME_DEFAULTED);
        }
        if (!titleRecognized) {
            reasons.add(TriageReasons.TITLE_UNRECOGNIZED);
        }
        if (placeAmbiguous) {
            reasons.add(TriageReasons.PLACE_AMBIGUOUS);
        }
        if (reasons.isEmpty()) {
            reasons.add(TriageReasons.LOW_CONFIDENCE);
        }
        return new Decision(status, new ArrayList<>(reasons));
    }

    public record Decision(TaskStatus status, List<String> reasons) {
    }
}
