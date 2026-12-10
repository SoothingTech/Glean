package com.soothingtech.glean.task.triage;

import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.TaskStatus;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 三档阈值与「自动入库需有时间」规则（#33）。 */
class TriagePolicyTest {

    private static TriagePolicy policy(boolean requireTime) {
        TriageProperties properties = new TriageProperties();
        properties.setRequireTimeForAutoConfirm(requireTime);
        return new TriagePolicy(properties);
    }

    @Test
    void highBoundaryIsInclusiveWhenTimePresent() {
        TriagePolicy p = policy(true);
        assertThat(p.decide(0.85, true)).isEqualTo(TaskStatus.CONFIRMED);
        assertThat(p.decide(0.849, true)).isEqualTo(TaskStatus.PENDING_CONFIRM);
    }

    @Test
    void highConfidenceWithoutTimeGoesToPending() {
        TriagePolicy p = policy(true);
        assertThat(p.decide(1.00, false)).isEqualTo(TaskStatus.PENDING_CONFIRM);
    }

    @Test
    void timeRequirementCanBeDisabled() {
        TriagePolicy p = policy(false);
        assertThat(p.decide(1.00, false)).isEqualTo(TaskStatus.CONFIRMED);
    }

    @Test
    void lowBoundaryIsInclusive() {
        TriagePolicy p = policy(true);
        assertThat(p.decide(0.60, false)).isEqualTo(TaskStatus.PENDING_CONFIRM);
        assertThat(p.decide(0.599, false)).isEqualTo(TaskStatus.CANDIDATE);
    }

    @Test
    void nanIsTreatedAsZero() {
        assertThat(policy(true).decide(Double.NaN, true)).isEqualTo(TaskStatus.CANDIDATE);
    }
}
