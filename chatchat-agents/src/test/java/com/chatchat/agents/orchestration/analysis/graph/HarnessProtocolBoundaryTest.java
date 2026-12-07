package com.chatchat.agents.orchestration.analysis.graph;

import com.chatchat.agents.orchestration.AgentRunResultAdapter;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisSummaryGovernanceCoordinator;
import com.chatchat.agents.orchestration.analysis.nodes.synthesis.FinalSynthesisNode;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.answer.AnswerCandidateCollector;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolOutput;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HarnessProtocolBoundaryTest {
    private static final String READ = "read_evidence";
    private static final String ANSWER = "Final answer";
    private final ToolRuntimeService toolRuntime = mock(ToolRuntimeService.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final InterpretationPlanValidator validator = new InterpretationPlanValidator();
    private final InterpretationPlanRuntime runtime = new InterpretationPlanRuntime(toolRuntime, validator,
        mock(InterpretationPlanRuntime.DagExecutionController.class));

    private InterpretationPlan executionPlan(InterpretationPlan.Step... steps) {
        return new InterpretationPlan("1.0", new InterpretationPlan.Intent("explanation", "Read scoped evidence", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(steps), List.of(), List.of(), List.of(), null),
            new InterpretationPlan.ExecutionPolicy(6, false, List.of(READ), List.of(), 30_000),
            new InterpretationPlan.Review(new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of()));
    }

    private InterpretationPlanRuntime.ExecutionResult execute(InterpretationPlan plan) {
        return runtime.execute(new InterpretationPlanRuntime.ExecutionRequest(plan, registry, List.of(READ),
            "tenant", "request", "session", "user", Map.of()));
    }

    private InterpretationPlan.Step read(int id, List<Integer> dependencies) {
        return new InterpretationPlan.Step(id, "mcp_tool", READ, Map.of("slice", id), dependencies, null, null);
    }

    private InterpretationPlan.Step answer(int id, List<Integer> dependencies) {
        return new InterpretationPlan.Step(id, "final_answer", "", Map.of("answer", ANSWER), dependencies, null, null);
    }

    private void allowRead() {
        var metadata = ToolMetadata.builder().id(READ).riskLevel("low").build();
        when(registry.hasTool(READ)).thenReturn(true);
        when(registry.getToolMetadata(READ)).thenReturn(metadata);
        when(toolRuntime.execute(any())).thenReturn(new ToolRuntimeExecution(
            ToolOutput.success(Map.of("summary", "Authorized evidence")), metadata, null, "result", Map.of()));
    }

    private FinalSynthesisNode.FinalSynthesisResult deliver(Map<String, Object> metadata) {
        var adapter = mock(AgentRunResultAdapter.class);
        var node = new FinalSynthesisNode(adapter, "agentRunId",
            new AnalysisSummaryGovernanceCoordinator(adapter, "agentRunId"), new AnswerCandidateCollector());
        return node.synthesizeFinal(new FinalSynthesisNode.FinalModelSynthesisRequest("completed", "run",
            0, 0, true, true, true, 0, 0, List.of(), List.of(), Map.of("agentRunId", "run"), metadata));
    }

    @Test void missingPlanBlocksReadsAndProvidesFeedback() {
        var result = execute(null);
        assertThat(result.status()).isEqualTo("INVALID_REQUEST");
        assertThat(result.errorMessage()).contains("plan are required");
        assertThat(result.steps()).isEmpty();
        verifyNoInteractions(toolRuntime);
    }

    @Test void validatedPlanExecutesDependentReadsBeforeFinalizing() {
        allowRead();
        var result = execute(executionPlan(read(1, List.of()), read(2, List.of(1)), answer(3, List.of(2))));
        assertThat(result.success()).as("%s: %s", result.status(), result.errorMessage()).isTrue();
        assertThat(result.steps()).extracting(InterpretationPlanRuntime.StepExecution::stepId).containsExactly(1, 2, 3);
        verify(toolRuntime, times(2)).execute(any());
        assertThat(result.finalAnswer()).isEqualTo(ANSWER);
    }

    @Test void externalDispatchIsUnavailableAndExplicitlyRejected() {
        var outside = new InterpretationPlan.Step(1, "mcp_tool", "asset_discovery", Map.of(), List.of(), null, null);
        var result = execute(executionPlan(outside, answer(2, List.of(1))));
        assertThat(result.success()).isFalse();
        assertThat(result.steps()).isEmpty();
        verifyNoInteractions(toolRuntime);
        var outline = validator.validateAnalysisPlan(executionPlan(outside));
        assertThat(outline.valid()).isFalse();
        assertThat(outline.errors().toString()).contains("external workflow tools are unavailable");
    }

    @Test void finalWithRequestsCannotExecuteOrReplaceAcceptedState() {
        allowRead();
        var result = execute(executionPlan(answer(1, List.of()), read(2, List.of(1))));
        assertThat(result.success()).isFalse();
        assertThat(result.finalAnswer()).isNullOrEmpty();
        verify(toolRuntime, never()).execute(any());
    }

    @Test void unsupportedWaitProducesFeedbackWithoutStateTransition() {
        var wait = new InterpretationPlan.Step(1, "wait", "", Map.of(), List.of(), null, null);
        var rejected = validator.validateAnalysisPlan(executionPlan(wait));
        assertThat(rejected.valid()).isFalse();
        assertThat(rejected.errors().toString()).contains("Use analysis actions only");
        var corrected = validator.validateAnalysisPlan(executionPlan(answer(1, List.of())));
        assertThat(corrected.errors().toString()).doesNotContain("Use analysis actions only");
        verifyNoInteractions(toolRuntime);
    }

    @Test void budgetStopPreservesAuthoredContentWithoutPublishingIt() {
        var metadata = new LinkedHashMap<String, Object>(Map.of("modelAnalysisProtocol", "model_native_analysis.v2",
            "executionStopReason", "RESOURCE_BUDGET_EXHAUSTED", "modelDecision", Map.of("action", "CONTINUE"),
            "modelOutput", Map.of("author", "MODEL", "type", "INTERMEDIATE"), "modelAnalysisOutput", "Progress"));
        assertThat(deliver(metadata).generated()).isFalse();
        assertThat(metadata).containsEntry("modelAnalysisOutput", "Progress")
            .containsEntry("executionStopReason", "RESOURCE_BUDGET_EXHAUSTED")
            .containsEntry("publicationState", "NOT_REQUESTED");
    }

    @Test void runtimeAcceptsOnlyTheBoundFinalContentAndSnapshot() {
        var metadata = new LinkedHashMap<String, Object>(Map.of("modelAnalysisProtocol", "model_native_analysis.v2",
            "modelOutput", Map.of("author", "MODEL", "type", "FINAL"),
            "modelAnalysisOutput", ANSWER, "publicationState", "REQUESTED", "modelEvidenceSnapshotRef", "snapshot"));
        var runtimeBinding = Map.of("authority", "RUNTIME", "reportSha256", ModelProtocolJson.sha256Hex(ANSWER),
            "evidenceSnapshotRef", "snapshot");
        metadata.put("modelPublicationRequest", Map.of("authority", "MODEL", "reportSha256",
            ModelProtocolJson.sha256Hex("Previous draft"), "evidenceSnapshotRef", "unrelated-snapshot"));
        assertThatThrownBy(() -> deliver(metadata)).hasMessageContaining("version binding");
        metadata.put("modelPublicationRequest", runtimeBinding);
        metadata.put("publicationState", "REQUESTED");
        assertThat(deliver(metadata).content()).isEqualTo(ANSWER);
    }
}
