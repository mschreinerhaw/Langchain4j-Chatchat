package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.AnalysisExecutionDeadline;
import com.chatchat.common.runtime.coding.CodingContractException;
import com.chatchat.common.runtime.coding.CodingErrorCode;
import com.chatchat.common.runtime.coding.CodingRuntimeContext;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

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
        when(tasks.dialogTurn(any(), anyString(), anyString(), any(), eq("published"), anyMap()))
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

    @ParameterizedTest
    @ValueSource(strings = {"route", "context", "search"})
    void userFacingTextTurnsDeferToTheTaskDeadline(String purpose) {
        when(identity.as(any(), anySet(), any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(2)).get());
        when(tasks.resolveModel("published")).thenReturn("published");
        when(tasks.submit(any(), anyString(), eq(List.of()), anyString(), eq("published"), eq(List.of("TEXT")),
                eq(Map.of()), anyMap(), isNull()))
            .thenReturn(new NativeCodingTasks.Submitted("native-text", "run-a", null));
        when(tasks.await(any(), eq("native-text"), any(), any())).thenReturn(
            Map.of("status", "COMPLETED", "nativeTurnCompleted", true, "answer", "Verified"));
        var prompt = List.of(Map.of("role", "user", "content", "Summarize the question"));
        assertThat(turn.run(request, context, "published", prompt, purpose, Duration.ofSeconds(90), 768).answer())
            .isEqualTo("Verified");
    }

    @Test
    void sendsOnlyTheCurrentTurnToTheSameConversationScope() {
        when(identity.as(any(), anySet(), any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(2)).get());
        when(tasks.resolveModel("published")).thenReturn("published");
        var runs = new java.util.ArrayList<String>();
        var keys = new java.util.ArrayList<String>();
        var deadline = Instant.now().plusSeconds(300);
        request.setAnalysisDeadline(deadline);
        when(tasks.dialogTurn(any(), anyString(), anyString(), any(), eq("published"), anyMap()))
            .thenAnswer(call -> {
                KernelDataScope scope = call.getArgument(0);
                runs.add(scope.runId());
                keys.add(call.getArgument(1));
                String objective = call.getArgument(2);
                Supplier<String> bootstrap = call.getArgument(3);
                Map<String, Object> properties = call.getArgument(5);
                assertThat(properties).containsEntry(AnalysisExecutionDeadline.ATTRIBUTE, deadline);
                assertThat(objective).contains("current question", "长文本".repeat(3000)).doesNotContain("old assistant text");
                assertThat(bootstrap.get()).contains("old assistant text");
                return new NativeCodingTasks.Submitted("native-dialog", scope.runId(), null);
            });
        when(tasks.await(any(), eq("native-dialog"), any(), any())).thenReturn(
            Map.of("status", "COMPLETED", "nativeTurnCompleted", true, "answer", "Verified"));
        var prompt = List.of(Map.of("role", "system", "content", "Answer clearly"),
            Map.of("role", "assistant", "content", "old assistant text"),
            Map.of("role", "user", "content", "current question " + "长文本".repeat(3000)));
        for (String requestId : List.of("request-a", "request-b")) {
            var current = InteractionContext.builder().requestId(requestId).conversationId("session-a").build();
            assertThat(turn.run(request, current, "published", prompt, "answer", Duration.ofSeconds(12), 768).answer())
                .isEqualTo("Verified");
        }
        assertThat(runs).hasSize(2).containsOnly(runs.get(0));
        assertThat(keys).doesNotHaveDuplicates();
        verify(tasks, never()).submit(any(), anyString(), anyList(), anyString(), anyString(), anyList(), anyMap(), anyMap(), nullable(Integer.class));
    }

    @Test
    void textTaskContractUsesTheConfiguredDeadlineAndTheEarlierParentDeadline() {
        var capture = mock(NativeSiloTaskService.class);
        var adapter = mock(NativeS3CodingAdapter.class);
        var assets = mock(UserAssetService.class);
        var input = mock(UserAssetService.File.class);
        when(input.id()).thenReturn("empty-input");
        when(assets.store(any(), eq(UserAssetService.Kind.DATASET), any(), anyString(),
                anyString(), anyString(), anyString(), any(byte[].class))).thenReturn(input);
        when(capture.taskIdentity(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(1));
        var nativeTasks = new NativeCodingTasks(capture, adapter, mock(NativeS3Settings.class),
            identity, assets, null, null);
        var scope = new KernelDataScope("tenant-a", "user-a", "request-a", "session-a", "run-a", null, Map.of());
        Map<String, Object> textContext = Map.of("model", Map.of("codingEngine", "OPENCODE"),
            CodingRuntimeContext.NATIVE_DIALOG_OUTPUT_LIMIT, 768);
        var inherited = Instant.now().plusSeconds(240).truncatedTo(ChronoUnit.MILLIS);
        var childContext = new java.util.LinkedHashMap<>(textContext);
        childContext.put(AnalysisExecutionDeadline.ATTRIBUTE, inherited);

        var start = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        nativeTasks.submit(scope, "default-text", List.of(), "Answer", "published", List.of("TEXT"), Map.of(), textContext);
        ReflectionTestUtils.setField(nativeTasks, "analysisMaxDuration", Duration.ofMinutes(10));
        nativeTasks.submit(scope, "configured-text", List.of(), "Answer", "published", List.of("TEXT"), Map.of(), textContext);
        nativeTasks.submit(scope, "child-text", List.of(), "Answer", "published", List.of("TEXT"), Map.of(), childContext);
        var end = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        var budgets = ArgumentCaptor.forClass(CodingTaskContract.Budget.class);
        verify(capture, times(3)).capture(eq(scope), anyString(), eq(List.of("empty-input")), eq("Answer"),
            eq("published"), budgets.capture(), anyMap(), eq(List.of("TEXT")), eq(Map.of()), anyMap());
        var deadlines = budgets.getAllValues().stream().map(CodingTaskContract.Budget::deadlineAt).toList();
        assertThat(deadlines.get(0)).isBetween(start.plusSeconds(3600), end.plusSeconds(3600));
        assertThat(deadlines.get(1)).isBetween(start.plusSeconds(600), end.plusSeconds(600));
        assertThat(deadlines.get(2)).isEqualTo(inherited);
    }

    @Test void routingKeepsTheFileCatalogWhenDroppingLongDialogue() {
        var messages = List.of(Map.of("role","system","content","route policy"),
            Map.of("role","assistant","content","old".repeat(9000)),
            Map.of("role","catalog","content","{\"historyFiles\":[]}"),
            Map.of("role","user","content","question"));
        assertThat(turn.objective(messages,true)).contains("route policy","historyFiles","question")
            .doesNotContain("oldold","Reply to the latest");
        assertThat(turn.objective(messages,false)).contains("Reply to the latest");
    }
}
