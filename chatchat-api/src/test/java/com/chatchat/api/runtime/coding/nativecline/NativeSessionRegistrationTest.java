package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NativeSessionRegistrationTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void registersCoreWhenItAppearsAndKeepsTheSameIdentityAcrossRounds() throws Exception {
        var existing = json.readTree("""
            {"sessionId":"gateway-session","receiptSessionId":"worker-session","receiptEpoch":"epoch","fencingToken":5}
            """);
        var first = json.readTree("""
            {"sessionId":"gateway-session","runtimeTaskId":"task","workerId":"worker",
             "native":{"sessionId":"worker-session","epoch":"epoch","nativeSessionId":"core","taskId":"round-1"}}
            """);
        var persisted = NativeS3CodingAdapter.observedSessionBinding(existing, first, "run", "task");
        assertThat(persisted.path("coreSessionId").asText()).isEqualTo("core");
        assertThat(persisted.path("workerId").asText()).isEqualTo("worker");
        assertThat(persisted.path("runId").asText()).isEqualTo("run");
        assertThat(persisted.path("fencingToken").asLong()).isEqualTo(5);
        assertThat(NativeS3CodingAdapter.observedSessionBinding(persisted, first, "run", "task"))
            .isEqualTo(persisted);
        var next = json.readTree(first.toString().replace("round-1", "round-2"));
        assertThat(NativeS3CodingAdapter.observedSessionBinding(persisted, next, "run", "task")
            .path("observedRoundId").asText()).isEqualTo("round-2");
        assertThat(persisted.path("observedRoundId").asText()).isEqualTo("round-1");
    }

    @Test
    void rejectsWorkerCoreAndEpochSubstitutionUnderAnExistingBinding() throws Exception {
        var active = json.readTree("""
            {"sessionId":"gateway-session","runtimeTaskId":"task","workerId":"worker",
             "native":{"sessionId":"worker-session","epoch":"epoch","nativeSessionId":"core","taskId":"round"}}
            """);
        var initial = json.readTree("""
            {"sessionId":"gateway-session"}
            """);
        var persisted = NativeS3CodingAdapter.observedSessionBinding(initial, active, "run", "task");
        for (var id : new String[]{"worker", "core", "epoch"}) {
            var substituted = json.readTree(active.toString().replace(":" + json.writeValueAsString(id),
                ":\"substituted\""));
            assertThatThrownBy(() -> NativeS3CodingAdapter.observedSessionBinding(persisted, substituted, "run", "task"))
                .isInstanceOf(SecurityException.class);
        }
        assertThatThrownBy(() -> NativeS3CodingAdapter.observedSessionBinding(persisted, active, "other-run", "task"))
            .isInstanceOf(SecurityException.class);
    }
}
