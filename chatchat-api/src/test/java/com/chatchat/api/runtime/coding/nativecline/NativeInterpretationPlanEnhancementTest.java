package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingExecutionEvent;
import com.chatchat.common.runtime.coding.CodingProtocol;
import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NativeInterpretationPlanEnhancementTest {
    @Test
    void forwardsPlanningMilestonesFromDurableReceiptsWithTheNodeIdentity() {
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var zero = new CodingTaskOutcome.Counters(0, 0, 0, 0, 0, 0, 0, "0");
        var usage = new CodingTaskOutcome.Usage("budget", "USD", zero, zero, true);
        var wait = new CodingExecutionEvent(CodingProtocol.VERSION, "event-1", "coding-task", scope, 1, 1,
            Instant.parse("2026-12-03T01:00:00Z"), CodingExecutionEvent.Type.RECOVERY_RECONCILED, null, null,
            CodingTaskOutcome.Status.RUNNING, null, List.of(), usage, "Waiting");
        var received = new ArrayList<Map<String, Object>>();
        var observer = NativeCodingProgress.planning("CATALOG_SELECTION", received::add);

        observer.accept(NativeCodingProgress.trace(wait.withPayload(Map.of("stage", "WAITING_MODEL"))));
        observer.accept(NativeCodingProgress.trace(wait.withPayload(Map.of("normalizedType", "NODE_STRUCTURE_CHECK",
            "validationState", "FAILED", "terminal", true, "stdout", "private output"))));
        observer.accept(NativeCodingProgress.trace(wait.withPayload(Map.of("normalizedType", "TOOL_STARTED", "tool", "editor"))));
        var read = Map.<String, Object>of("normalizedType", "TOOL_COMPLETED", "tool", "read_files", "toolCallId", "read-1");
        var failedRead = Map.<String, Object>of("normalizedType", "ERROR_OCCURRED", "tool", "search_codebase", "toolCallId", "read-2");
        observer.accept(NativeCodingProgress.trace(wait.withPayload(read)));
        observer.accept(NativeCodingProgress.trace(wait.withPayload(failedRead)));
        observer.accept(NativeCodingProgress.trace(wait.withPayload(Map.of("normalizedType", "TOOL_COMPLETED", "tool", "editor"))));

        assertThat(received).hasSize(4).allSatisfy(trace ->
            assertThat(trace).containsEntry("nodeType", "CATALOG_SELECTION"));
        assertThat(received.get(0)).containsEntry("payload", Map.of("stage", "WAITING_MODEL"));
        assertThat(received.get(1)).containsEntry("payload", Map.of("normalizedType", "NODE_STRUCTURE_CHECK",
            "validationState", "FAILED", "terminal", true));
        assertThat(received.get(2)).containsEntry("payload", read);
        assertThat(received.get(3)).containsEntry("payload", failedRead);
    }

    @Test
    void interpretationArtifactPreservesRoleAndAuthorizedToolContext() throws Exception {
        var context = (com.fasterxml.jackson.databind.node.ObjectNode) new ObjectMapper().readTree("""
            {"contractVersion":"interpretation-plan-enhancement.v4","query":"Review account balances",
             "agent":{"agentId":"finance","roleName":"Financial analyst"},
             "authorizedTools":[{"name":"account_summary","role":"DIRECT","serviceId":"financial-api"}],
             "mandatoryTools":["account_summary"],"workflow":[{"tool":"account_summary"}],"planBudget":{}}
            """);
        var frozen = NativeInterpretationPlanEnhancement.interpretationContext(context);

        assertThat(frozen.path("agent")).isEqualTo(context.path("agent"));
        assertThat(frozen.path("authorizedTools")).isEqualTo(context.path("authorizedTools"));
        assertThat(frozen.path("mandatoryTools")).isEqualTo(context.path("mandatoryTools"));
        assertThat(frozen.has("workflow")).isFalse();
        assertThat(context.has("workflow")).isTrue();

        context.put("contractVersion", "interpretation-plan-enhancement.v3");
        var legacy = NativeInterpretationPlanEnhancement.interpretationContext(context);
        assertThat(legacy.toString()).isEqualTo(
            "{\"contractVersion\":\"interpretation-plan-enhancement.v3\",\"query\":\"Review account balances\"}");
    }

    @Test
    void onlySendsOriginalQuestionAndAgentIdentityToTheLeanInterpretation() throws Exception {
        var mapper = new ObjectMapper();
        var context = mapper.readTree("""
            {"contractVersion":"interpretation-plan-enhancement.v5","query":"Inspect InnoDB on lab-db_42",
             "agent":{"agentId":"ops","roleName":"Operations Assistant","businessDescription":"Long configuration"},
             "systemPrompt":"Internal policy","observations":["Previous outputs"],"boundDocumentTags":["private"],
             "authorizedTools":[{"name":"asset_query","description":"Large tool catalog"}],
             "mandatoryTools":["asset_query"],"workflow":[{"tool":"asset_query"}],"planningInputAvailable":true}
            """);
        assertThat(NativeInterpretationPlanEnhancement.interpretationContext(context)).isEqualTo(mapper.readTree("""
            {"contractVersion":"interpretation-plan-enhancement.v5","query":"Inspect InnoDB on lab-db_42",
             "agent":{"agentId":"ops","roleName":"Operations Assistant"}}
            """));
        assertThat(context.has("authorizedTools")).isTrue();
        var withEvidence = ((com.fasterxml.jackson.databind.node.ObjectNode) context.deepCopy())
            .put("authorizedFileCount", 2).put("externalEvidenceRequired", true)
            .put("fileReference", "private");
        var projected = NativeInterpretationPlanEnhancement.interpretationContext(withEvidence);
        assertThat(projected.path("authorizedFileCount").asInt()).isEqualTo(2);
        assertThat(projected.path("externalEvidenceRequired").asBoolean()).isTrue();
        assertThat(projected.has("fileReference")).isFalse();
    }

    @Test
    void requiresConfirmedNativeStopBeforeAdmittingFallbackAfterAWaitFailure() {
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var adapter = mock(NativeS3CodingAdapter.class);
        var coding = new NativeCodingTasks(null, adapter, null, null, null, null, null);
        var outage = new IllegalStateException("Native proposal transport unavailable");
        var stopping = mock(CodingTaskOutcome.class);
        when(stopping.status()).thenReturn(CodingTaskOutcome.Status.RUNNING);
        when(adapter.cancel(scope, "task", "Authenticated caller cancelled Native task")).thenReturn(stopping);
        var pending = coding.reconcileProposalWaitFailure(scope, "task", outage);
        assertThat(pending).isInstanceOfSatisfying(
            com.chatchat.common.runtime.coding.CodingContractException.class, blocked ->
                assertThat(blocked.error().code()).isEqualTo(com.chatchat.common.runtime.coding.CodingErrorCode.RECONCILIATION_REQUIRED));
        assertThat(pending.getSuppressed()).containsExactly(outage);
        when(stopping.status()).thenReturn(CodingTaskOutcome.Status.FAILED);
        when(stopping.executionControl()).thenReturn(new CodingTaskOutcome.ExecutionControl(null, null, true, false));
        assertThat(coding.reconcileProposalWaitFailure(scope, "task", outage)).isSameAs(outage);
    }

    @Test
    void onlyUsesTheNormalizedViewForTheSealedArtifactHash() throws Exception {
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var durable = mock(com.chatchat.agents.runtime.coding.DurableCodingTaskService.class);
        var tasks = new NativeCodingTasks(null, null, null, null, null, null, durable);
        var state = new ObjectMapper().readTree(
            "{\"sha256\":\"original\",\"plan\":{\"user_intent\":\"Compare\",\"required_data\":[]}}");
        when(durable.privateState(scope, "task", NativeS3CodingAdapter.NORMALIZED_INTERPRETATION)).thenReturn(state);
        assertThat(tasks.normalizedInterpretation(scope, "task", "original")).isEqualTo(state.path("plan"));
        assertThatThrownBy(() -> tasks.normalizedInterpretation(scope, "task", "different"))
            .isInstanceOf(SecurityException.class);
        assertThat(tasks.normalizedInterpretation(scope, "historical-task", "original")).isNull();
    }

    @Test
    void wrapsFrozenJsonOnlyAtStructuralBoundaries() throws Exception {
        var mapper = new ObjectMapper();
        var context = mapper.createObjectNode();
        context.put("systemPrompt", "规划文本 contains { [, :, \"quoted\" and \\ }. ".repeat(25));
        var tools = context.putArray("tools");
        for (int i = 0; i < 80; i++) {
            tools.addObject().put("name", "capability_" + i).put("description", "Use only authorized records.");
        }

        String packed = NativeInterpretationPlanEnhancement.readableContext(context.toString());

        assertThat(mapper.readTree(packed)).isEqualTo(context);
        assertThat(packed.lines().count()).isBetween(2L, 10L);
        assertThat(packed.lines().mapToInt(String::length).max().orElseThrow()).isLessThan(2000);
    }
}
