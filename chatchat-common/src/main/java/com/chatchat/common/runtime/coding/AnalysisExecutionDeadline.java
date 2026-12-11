package com.chatchat.common.runtime.coding;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Absolute deadline inherited by all Native steps of a governed analysis attempt. */
public final class AnalysisExecutionDeadline {
    public static final String ATTRIBUTE = "__analysisExecutionDeadlineAt";
    public static final Duration MAX_DURATION = Duration.ofHours(1);

    private AnalysisExecutionDeadline() {}

    public static Duration boundedDuration(Duration configured) {
        if (configured == null || configured.isZero() || configured.isNegative()) return MAX_DURATION;
        return configured.compareTo(MAX_DURATION) > 0 ? MAX_DURATION : configured;
    }

    public static Instant forNativeTask(Instant startedAt, Duration maximum, Instant inherited, Integer requestedSeconds) {
        Instant deadline = startedAt.plus(boundedDuration(maximum));
        if (requestedSeconds != null) {
            Instant requested = startedAt.plusSeconds(requestedSeconds);
            if (requested.isBefore(deadline)) deadline = requested;
        }
        if (inherited != null && inherited.isBefore(deadline)) deadline = inherited;
        return deadline.truncatedTo(ChronoUnit.MILLIS);
    }
}
