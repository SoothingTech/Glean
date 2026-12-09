package com.soothingtech.glean.task.triage;

import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.TaskStatus;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 三档阈值边界（#33）：0.85 / 0.60 的归属必须明确。 */
class TriagePolicyTest {

    private final TriagePolicy policy = new TriagePolicy(new TriageProperties());

    @Test
    void highBoundaryIsInclusive() {
        assertThat(policy.decide(0.85)).isEqualTo(TaskStatus.CONFIRMED);
        assertThat(policy.decide(0.849)).isEqualTo(TaskStatus.PENDING_CONFIRM);
    }

    @Test
    void lowBoundaryIsInclusive() {
        assertThat(policy.decide(0.60)).isEqualTo(TaskStatus.PENDING_CONFIRM);
        assertThat(policy.decide(0.599)).isEqualTo(TaskStatus.CANDIDATE);
    }

    @Test
    void extremesMapCorrectly() {
        assertThat(policy.decide(1.0)).isEqualTo(TaskStatus.CONFIRMED);
        assertThat(policy.decide(0.0)).isEqualTo(TaskStatus.CANDIDATE);
    }
}
