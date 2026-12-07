package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

class ProblemAnalysisLifecycleTest {
    private final WorkflowEntryPlan entry = WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME, "NATIVE_TASK");

    @Test @Timeout(20)
    void fiveNativeParentTasksWaitForTheirOwnChildrenBeforePublishing() throws Exception {
        var pool = Executors.newFixedThreadPool(5);
        var entered = new CountDownLatch(5);
        var release = new CountDownLatch(1);
        try {
            List<Future<InteractionResponse>> tasks = IntStream.range(0, 5)
                .mapToObj(index -> pool.submit(() -> {
                    var execution = new InteractionExecution(InteractionRequest.builder().build());
                    var result = execution.call("GOVERNED_RUNTIME", () -> {
                        entered.countDown();
                        await(release);
                        return response("verified-" + index);
                    });
                    return execution.complete(result, entry);
                })).toList();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(tasks).allMatch(task -> !task.isDone());
            release.countDown();
            for (int i = 0; i < tasks.size(); i++) {
                var result = tasks.get(i).get(5, TimeUnit.SECONDS);
                assertThat(result.getAnswer()).isEqualTo("verified-" + i);
                assertThat(result.getMetadata()).containsEntry("runtimeLifecycle",
                    List.of("GOVERNED_RUNTIME", "EVALUATE", "COMPLETE"));
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void cancellationDuringNativeInferenceCannotPublishItsLateResult() {
        var cancelled = new AtomicBoolean();
        var request = InteractionRequest.builder()
            .toolInput(Map.of("__agentCancellation", (BooleanSupplier) cancelled::get)).build();
        var execution = new InteractionExecution(request);
        assertThatThrownBy(() -> execution.call("GOVERNED_RUNTIME", () -> {
            cancelled.set(true);
            return response("late result");
        })).isInstanceOf(CancellationException.class);
        assertThatThrownBy(() -> execution.complete(response("late result"), entry))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void nativeInterruptionPropagatesCancellationAndRetainsTheThreadFlag() {
        var execution = new InteractionExecution(InteractionRequest.builder().build());
        try {
            assertThatThrownBy(() -> execution.call("GOVERNED_RUNTIME",
                () -> { throw new IllegalStateException(new InterruptedException("native task interrupted")); }))
                .isInstanceOf(CancellationException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out waiting for the fixture");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new CancellationException("interrupted");
        }
    }

    private InteractionResponse response(String answer) {
        return InteractionResponse.builder().answer(answer)
            .metadata(Map.of("agent", Map.of("publicStatus", "SUCCESS"))).build();
    }
}
