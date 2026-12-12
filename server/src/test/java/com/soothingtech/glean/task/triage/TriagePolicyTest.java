package com.soothingtech.glean.task.triage;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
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

    @Test
    void conservativeModeNeverAutoConfirms() {
        TriagePolicy p = policy(true);
        TriagePolicy.Decision high = p.decide(
                0.95, true, true, false, true, false, false, AutoScheduleMode.CONSERVATIVE);
        assertThat(high.status()).isEqualTo(TaskStatus.PENDING_CONFIRM);
        assertThat(high.reasons()).contains(TriageReasons.MODE_MANUAL);

        TriagePolicy.Decision low = p.decide(
                0.40, true, true, false, true, false, false, AutoScheduleMode.CONSERVATIVE);
        assertThat(low.status()).isEqualTo(TaskStatus.CANDIDATE);
    }

    @Test
    void balancedModeInterceptsConflictOrVagueOrDefaultedTime() {
        TriagePolicy p = policy(true);
        TriagePolicy.Decision conflict = p.decide(
                0.95, true, true, false, true, false, true, AutoScheduleMode.BALANCED);
        assertThat(conflict.status()).isEqualTo(TaskStatus.PENDING_CONFIRM);
        assertThat(conflict.reasons()).contains(TriageReasons.CONFLICT);

        TriagePolicy.Decision vague = p.decide(
                0.95, true, false, false, true, false, false, AutoScheduleMode.BALANCED);
        assertThat(vague.status()).isEqualTo(TaskStatus.PENDING_CONFIRM);
        assertThat(vague.reasons()).contains(TriageReasons.TIME_VAGUE);

        TriagePolicy.Decision defaulted = p.decide(
                0.95, true, true, true, true, false, false, AutoScheduleMode.BALANCED);
        assertThat(defaulted.status()).isEqualTo(TaskStatus.PENDING_CONFIRM);
        assertThat(defaulted.reasons()).contains(TriageReasons.TIME_DEFAULTED);
    }

    @Test
    void aggressiveModeAutoConfirmsMidConfidenceWhenTimedAndNoConflict() {
        TriagePolicy p = policy(true);
        TriagePolicy.Decision mid = p.decide(
                0.70, true, false, false, true, false, false, AutoScheduleMode.AGGRESSIVE);
        assertThat(mid.status()).isEqualTo(TaskStatus.CONFIRMED);
        assertThat(mid.reasons()).isEmpty();

        TriagePolicy.Decision conflict = p.decide(
                0.90, true, true, false, true, false, true, AutoScheduleMode.AGGRESSIVE);
        assertThat(conflict.status()).isEqualTo(TaskStatus.PENDING_CONFIRM);
        assertThat(conflict.reasons()).contains(TriageReasons.CONFLICT);

        TriagePolicy.Decision noTime = p.decide(
                0.90, false, false, false, true, false, false, AutoScheduleMode.AGGRESSIVE);
        assertThat(noTime.status()).isEqualTo(TaskStatus.PENDING_CONFIRM);
        assertThat(noTime.reasons()).contains(TriageReasons.TIME_MISSING);
    }
}
