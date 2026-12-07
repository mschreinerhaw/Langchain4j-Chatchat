package com.chatchat.api.runtime.coding.nativecline;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NativeS3SealedProjectionTest {
    @Test
    void projectsAccountingReceiptsAndDeliveryMilestonesFromVerifiedJournal() {
        for (String event : new String[]{"tool.started", "tool.completed", "tool.failed",
                "command.started", "command.completed", "native.node.validation", "delivery.sealed"}) {
            assertThat(NativeS3CodingAdapter.requiresSealedCoreProjection(event)).as(event).isTrue();
        }
        for (String event : new String[]{"status.changed", "model.iteration.started", "permission.requested",
                "permission.decision", "native.event", "worker.ready", "task.started"}) {
            assertThat(NativeS3CodingAdapter.requiresSealedCoreProjection(event)).as(event).isFalse();
        }
    }
}
