package com.chatchat.common.runtime.coding;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class AnalysisExecutionDeadlineTest {
    private final Instant start = Instant.parse("2026-12-10T10:00:00Z");

    @Test
    void defaultsToSixtyMinutesAndCapsOversizedConfiguration() {
        assertThat(AnalysisExecutionDeadline.forNativeTask(start, null, null, null)).isEqualTo(start.plusSeconds(3600));
        assertThat(AnalysisExecutionDeadline.forNativeTask(start, Duration.ofHours(5), null, null))
            .isEqualTo(start.plusSeconds(3600));
    }

    @Test
    void choosesEarlierInheritedOrExplicitDeadlineEvenWhenAlreadyExpired() {
        Instant parent = start.plusSeconds(20);
        assertThat(AnalysisExecutionDeadline.forNativeTask(start, Duration.ofHours(1), parent, 300)).isEqualTo(parent);
        assertThat(AnalysisExecutionDeadline.forNativeTask(start, Duration.ofHours(1), parent, 5)).isEqualTo(start.plusSeconds(5));
        assertThat(AnalysisExecutionDeadline.forNativeTask(start, null, start.minusSeconds(1), null))
            .isEqualTo(start.minusSeconds(1));
    }
}
