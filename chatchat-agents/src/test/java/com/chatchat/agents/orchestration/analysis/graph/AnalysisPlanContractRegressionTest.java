package com.chatchat.agents.orchestration.analysis.graph;

import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolOutput;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class AnalysisPlanContractRegressionTest {
    private final GovernanceIsolationScope scope = GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation");

    private Map<String,Object> plan(String goal) {
        return Map.of("version", "1.0", "intent", Map.of("type", "analysis", "goal", goal),
            "context", Map.of("key_facts", List.of(), "assumptions", List.of(), "missing_info", List.of(), "constraints", List.of()),
            "plan", Map.of("steps", List.of(Map.of("id", 1, "action_type", "reasoning",
                "input", Map.of("objective", goal, "required_evidence", List.of("authorized evidence"),
                    "expected_output", "Supported answer", "acceptance_conditions", List.of("Cite evidence")), "depends_on", List.of()))));
    }

    @Test void missingPlanIsCorrectableWithoutBypassingTheGate() {
        String readTool = "read_evidence";
        var registry = mock(ToolRegistry.class);
        var tools = mock(ToolRuntimeService.class);
        var runtime = new InterpretationPlanRuntime(tools, new InterpretationPlanValidator(),
            mock(InterpretationPlanRuntime.DagExecutionController.class));
        var rejected = runtime.execute(new InterpretationPlanRuntime.ExecutionRequest(null, registry,
            List.of(readTool), "tenant", "request", "conversation", "user", Map.of()));
        assertThat(rejected.status()).isEqualTo("INVALID_REQUEST");
        assertThat(rejected.errorMessage()).contains("plan are required");
        assertThat(rejected.steps()).isEmpty();
        assertThat(rejected.finalAnswer()).isNull();
        verifyNoInteractions(tools);

        var metadata = ToolMetadata.builder().id(readTool).riskLevel("low").build();
        when(registry.hasTool(readTool)).thenReturn(true);
        when(registry.getToolMetadata(readTool)).thenReturn(metadata);
        when(tools.execute(any())).thenReturn(new ToolRuntimeExecution(
            ToolOutput.success(Map.of("summary", "Captured evidence")), metadata, null, "result", Map.of()));
        var admitted = new InterpretationPlan("1.0",
            new InterpretationPlan.Intent("explanation", "Assess authorized evidence", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", readTool, Map.of(), List.of(), null, null),
                new InterpretationPlan.Step(2, "final_answer", "", Map.of("answer", "Limited evidence answer"),
                    List.of(1), null, null)), List.of(), List.of(), List.of(), null),
            new InterpretationPlan.ExecutionPolicy(2, false, List.of(readTool), List.of(), 30000),
            new InterpretationPlan.Review(new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of()));
        var result = runtime.execute(new InterpretationPlanRuntime.ExecutionRequest(admitted, registry,
            List.of(readTool), "tenant", "request", "conversation", "user", Map.of()));
        assertThat(result.success()).as("%s: %s", result.status(), result.errorMessage()).isTrue();
        assertThat(result.steps()).hasSize(2);
        assertThat(result.finalAnswer()).isEqualTo("Limited evidence answer");
        verify(tools).execute(any());
    }

    @Test void revisionsRequireReasonAndRemainModelAuthoredWithoutDispatchingSteps() {
        var events = new ArrayList<Map<String,Object>>();
        var state = new HarnessPlanState(new LinkedHashMap<>(), AnalysisEvidenceSpillStore.disabled(), scope, events::add, "Question");
        assertThatThrownBy(() -> state.prepare(Map.of("evidenceRequests", List.of())))
            .hasMessageContaining("PLAN_REQUIRED");
        state.commit(state.prepare(Map.of("plan", plan("Explore initial evidence"))));
        assertThat(state.prepare(Map.of())).isNull();
        assertThatThrownBy(() -> state.prepare(Map.of("plan", plan("Explore newly discovered gap"))))
            .hasMessageContaining("PLAN_CHANGE_REASON_REQUIRED");
        state.commit(state.prepare(Map.of("plan", plan("Explore newly discovered gap"),
            "plan_change_reason", "Initial evidence lacks the requested field")));
        assertThat(state.view()).containsEntry("revision", 2).containsEntry("status", "ACCEPTED");
        assertThat(state.read(Map.of("revision", 1)).get("text").toString()).contains("Explore initial evidence");
        assertThat(events).hasSize(2).allSatisfy(event -> assertThat(event).containsEntry("eventKind", "ANALYSIS_PLAN"));
    }
}
