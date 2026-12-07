package com.chatchat.agents.orchestration.evidence;

import com.chatchat.agents.orchestration.planning.validation.InterpretationPlanWorkflowGuard;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PlanGapReconcilerTest {
    private final InterpretationPlanWorkflowGuard guard = new InterpretationPlanWorkflowGuard();

    @Test void successfulEvidenceClosesOnlyItsOwnRequiredStep() {
        var evaluated = assess(evidence(1, "status_query", true), evidence(2, "history_query", false));
        assertThat(evaluated.allowed()).isFalse();
        assertThat(evaluated.missingPlanStepIds()).containsExactly(2);
    }

    @Test void unknownOrFailedSupportCannotCloseTheRequiredGap() {
        var evaluated = assess(evidence(1, "status_query", false), evidence(99, "status_query", true));
        assertThat(evaluated.allowed()).isFalse();
        assertThat(evaluated.missingPlanStepIds()).containsExactly(1, 2);
    }

    @Test void equalTextFromAnUnrelatedStepDoesNotCloseTheHistoryGap() {
        var evaluated = assess(evidence(1, "status_query", true), evidence(3, "unrelated", true));
        assertThat(evaluated.missingPlanStepIds()).containsExactly(2);
        assertThat(assess(evidence(1, "status_query", true), evidence(2, "history_query", true)).allowed()).isTrue();
    }

    private InterpretationPlanWorkflowGuard.GuardResult assess(InterpretationPlanRuntime.StepExecution... steps) {
        var plan = new InterpretationPlan("1", null, null, new InterpretationPlan.Plan(List.of(
            new InterpretationPlan.Step(1, "mcp_tool", "status_query", Map.of(), List.of(), null, null),
            new InterpretationPlan.Step(2, "mcp_tool", "history_query", Map.of(), List.of(1), null, null))), null, null);
        var acquisition = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, null,
            List.of(steps), Map.of("requiredPlanStepIds", List.of(1, 2)), 1);
        return guard.evaluate(plan, acquisition, List.of(), List.of());
    }

    private InterpretationPlanRuntime.StepExecution evidence(int id, String tool, boolean success) {
        return new InterpretationPlanRuntime.StepExecution(id, "mcp_tool", tool, success,
            Map.of("summary", "Returned observation"), null, null, null, 1, Map.of());
    }
}
