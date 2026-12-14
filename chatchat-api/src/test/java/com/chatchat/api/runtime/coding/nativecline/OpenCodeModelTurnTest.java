package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingContractException;
import com.chatchat.common.runtime.coding.CodingErrorCode;
import com.chatchat.common.runtime.coding.CodingRuntimeContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OpenCodeModelTurnTest {
    private final NativeCodingTasks tasks = mock(NativeCodingTasks.class);
    private final CodingInvocationContext identity = mock(CodingInvocationContext.class);
    private final OpenCodeModelTurn turn = new OpenCodeModelTurn(tasks, identity, new ObjectMapper());
    private final InteractionRequest request = InteractionRequest.builder().tenantId("tenant-a").userId("user-a").build();
    private final InteractionContext context = InteractionContext.builder().requestId("run-a").conversationId("session-a").build();

    @Test
    void preservesScopeAndUsesOnlyTheBoundedTextDelivery() {
        when(identity.as(any(), anySet(), any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(2)).get());
        when(tasks.resolveModel("published")).thenReturn("published");
        when(tasks.submit(any(), anyString(), eq(List.of()), anyString(), eq("published"), eq(List.of("TEXT")),
                eq(Map.of()), anyMap(), eq(12))).thenAnswer(call -> {
            KernelDataScope scope = call.getArgument(0);
            Map<String, Object> properties = call.getArgument(7);
            assertThat(scope).extracting(KernelDataScope::tenantId, KernelDataScope::userId, KernelDataScope::conversationId)
                .containsExactly("tenant-a", "user-a", "session-a");
            assertThat(properties).containsEntry("model", Map.of("codingEngine", "OPENCODE"))
                .containsEntry(CodingRuntimeContext.NATIVE_DIALOG_OUTPUT_LIMIT, 768);
            return new NativeCodingTasks.Submitted("native-dialog", scope.runId(), null);
        });
        when(tasks.await(any(), eq("native-dialog"), any(), any())).thenReturn(
            Map.of("status", "COMPLETED", "nativeTurnCompleted", false, "answer", "Unverified"));
        var prompt = List.of(Map.of("role", "user", "content", "Summarize the question"));
        assertThatThrownBy(() -> turn.run(request, context, "published", prompt, "recovery", Duration.ofSeconds(12), 768))
            .isInstanceOfSatisfying(CodingContractException.class, error -> {
                assertThat(error.error().code()).isEqualTo(CodingErrorCode.ADAPTER_UNAVAILABLE);
                assertThat(error).hasMessage(
                    "The agent did not return a text answer. Please try again or switch to another available model.");
            });
        when(tasks.await(any(), eq("native-dialog"), any(), any())).thenReturn(
            Map.of("status", "COMPLETED", "nativeTurnCompleted", true, "answer", "Verified"));
        assertThat(turn.run(request, context, "published", prompt, "recovery", Duration.ofSeconds(12), 768).answer())
            .isEqualTo("Verified");
    }

    @Test
    void carriesTheAuthoritativeAdmissionFailureToTheInteraction() {
        when(identity.as(any(), anySet(), any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(2)).get());
        when(tasks.resolveModel("published")).thenReturn("published");
        when(tasks.dialogTurn(any(), anyString(), anyString(), any(), eq("published"), anyMap(), eq(12)))
            .thenReturn(new NativeCodingTasks.Submitted("native-dialog", "dialog-run", null));
        when(tasks.await(any(), eq("native-dialog"), any(), any())).thenReturn(Map.of(
            "status", "FAILED", "terminal", true, "reasonCode", "EXECUTION_FAILED",
            "summary", "Execution node denied task admission (HTTP 403). Authorization: Bearer example-token"));
        var prompt = List.of(Map.of("role", "user", "content", "Summarize the question"));
        assertThatThrownBy(() -> turn.run(request, context, "published", prompt, "answer", Duration.ofSeconds(12), 768))
            .isInstanceOfSatisfying(CodingContractException.class, error -> {
                assertThat(error.error().code()).isEqualTo(CodingErrorCode.EXECUTION_FAILED);
                assertThat(error.getMessage()).contains("HTTP 403").doesNotContain("example-token");
            });
    }

    @Test
    void sendsOnlyTheCurrentTurnToTheSameConversationScope() {
        when(identity.as(any(), anySet(), any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(2)).get());
        when(tasks.resolveModel("published")).thenReturn("published");
        var runs = new java.util.ArrayList<String>();
        var keys = new java.util.ArrayList<String>();
        when(tasks.dialogTurn(any(), anyString(), anyString(), any(), eq("published"), anyMap(), eq(12)))
            .thenAnswer(call -> {
                KernelDataScope scope = call.getArgument(0);
                runs.add(scope.runId());
                keys.add(call.getArgument(1));
                String objective = call.getArgument(2);
                Supplier<String> bootstrap = call.getArgument(3);
                assertThat(objective).contains("current question").doesNotContain("old assistant text");
                assertThat(bootstrap.get()).contains("old assistant text");
                return new NativeCodingTasks.Submitted("native-dialog", scope.runId(), null);
            });
        when(tasks.await(any(), eq("native-dialog"), any(), any())).thenReturn(
            Map.of("status", "COMPLETED", "nativeTurnCompleted", true, "answer", "Verified"));
        var prompt = List.of(Map.of("role", "system", "content", "Answer clearly"),
            Map.of("role", "assistant", "content", "old assistant text"),
            Map.of("role", "user", "content", "current question"));
        for (String requestId : List.of("request-a", "request-b")) {
            var current = InteractionContext.builder().requestId(requestId).conversationId("session-a").build();
            assertThat(turn.run(request, current, "published", prompt, "answer", Duration.ofSeconds(12), 768).answer())
                .isEqualTo("Verified");
        }
        assertThat(runs).hasSize(2).containsOnly(runs.get(0));
        assertThat(keys).doesNotHaveDuplicates();
        verify(tasks, never()).submit(any(), anyString(), anyList(), anyString(), anyString(), anyList(), anyMap(), anyMap(), anyInt());
    }
}
