package com.chatchat.agents.orchestration.model;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelCallLoggingTest {
    // The Native broker now emits provider start and completion receipts.
    // cline-agent-server/test/model-receipt.test.mjs verifies correlation and redaction there.
    @Test void nestedTransportTimingScopesRestoreTheParentRequest() {
        try (var outer = ModelCallTiming.observeTiming()) {
            var outerTiming = ModelCallTiming.currentTiming();
            ModelCallTiming.observeStream().token();
            assertThat(outer.firstTokenMs()).isNotNull();

            try (var inner = ModelCallTiming.observeTiming()) {
                assertThat(ModelCallTiming.currentTiming()).isNotSameAs(outerTiming);
                assertThat(inner.firstTokenMs()).isNull();
                ModelCallTiming.singleAttemptProvider();
                assertThat(inner.retryTimeMs()).isZero();
            }

            assertThat(ModelCallTiming.currentTiming()).isSameAs(outerTiming);
            assertThat(outer.retryTimeMs()).isNull();
        }
    }

    @Test void failedTransportObservationCannotPopulateTheNextRequest() {
        IllegalStateException failure = new IllegalStateException("private provider body");
        assertThatThrownBy(() -> {
            try (var ignored = ModelCallTiming.observeTiming()) {
                var stream = ModelCallTiming.observeStream();
                stream.token();
                stream.complete();
                throw failure;
            }
        }).isSameAs(failure);
        assertThat(ModelCallTiming.currentTiming()).isNull();
        try (var following = ModelCallTiming.observeTiming()) {
            assertThat(following.responseMode()).isEqualTo("NON_STREAMING");
            assertThat(following.firstTokenMs()).isNull();
            assertThat(following.generationTimeMs()).isNull();
        }
    }
}
