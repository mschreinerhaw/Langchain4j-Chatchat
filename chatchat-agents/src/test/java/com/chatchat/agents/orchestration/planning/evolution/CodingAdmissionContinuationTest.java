package com.chatchat.agents.orchestration.planning.evolution;

import com.chatchat.agents.runtime.plan.*;
import com.chatchat.agents.runtime.plan.execution.*;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;
import com.chatchat.agents.runtime.tool.ToolRuntimeRequest;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CodingAdmissionContinuationTest {
    @Test void finalizationRejectsAReceiptFromAnotherAttemptEvenWithTheSameKey() {
        var step = new InterpretationPlan.Step(1, "mcp_tool", "query", Map.of(), List.of(), null, null);
        var plan = new InterpretationPlan("1", null, null, new InterpretationPlan.Plan(List.of(step)), null, null);
        var state = new PlanExecutionContinuation(null, "session", plan, List.of(1),
            List.of(), List.of(), List.of(), 0, Map.of());
        var expected = invocation("2", 1, "first");
        var stale = invocation("1", 1, "first");
        var execution = new ToolRuntimeExecution(null, null, null, "SUCCESS", Map.of());
        var validReceipt = new PlanToolExecutionReceipt(expected, execution);
        var staleReceipt = new PlanToolExecutionReceipt(stale, execution);
        var coordinator = new AgentPlanPhaseActivityCoordinator(mock(ToolRegistry.class),
            mock(ToolRuntimeService.class), null, mock(AgentPlanPhaseActivityCoordinator.Operations.class));

        try (var runtimes = mockConstruction(InterpretationPlanRuntime.class, (runtime, context) -> {
            var port = (PlanToolExecutionPort) context.arguments().get(7);
            when(runtime.executeAdmittedWave(any(), anyList(), anyList(), anyString())).thenAnswer(call -> {
                var result = port.execute(expected);
                return List.of(new InterpretationPlanRuntime.StepExecution(
                    1, "mcp_tool", "query", true, null, null, result, null, 0));
            });
        })) {
            assertThat(coordinator.finalizeStep(new PlanStepFinalizationCommand(
                PlanStepFinalizationCommand.SCHEMA_VERSION, state, 1, Map.of(), List.of(staleReceipt)))
                .immediateResult().success()).isTrue();
            var version = PlanStepFinalizationCommand.ORDERED_RECEIPTS_SCHEMA_VERSION;
            assertThatThrownBy(() -> coordinator.finalizeStep(new PlanStepFinalizationCommand(
                version, state, 1, Map.of(), List.of(staleReceipt))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("next invocation");
            assertThat(coordinator.finalizeStep(new PlanStepFinalizationCommand(
                version, state, 1, Map.of(), List.of(validReceipt))).immediateResult().success()).isTrue();
            var extra = new PlanToolExecutionReceipt(invocation("2", 1, "second"), execution);
            assertThatThrownBy(() -> coordinator.finalizeStep(new PlanStepFinalizationCommand(
                version, state, 1, Map.of(), List.of(validReceipt, extra))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("recorded tool invocation prefix");
        }
    }

    @Test void replayRejectsReorderedDuplicateAndCrossNodeReceipts() {
        var first = invocation("1", 1, "first");
        var second = invocation("1", 1, "second");
        var execution = new ToolRuntimeExecution(null, null, null, "SUCCESS", Map.of());
        var prior = new PlanToolExecutionReceipt(first, execution);
        var later = new PlanToolExecutionReceipt(second, execution);
        var replay = new PlanToolReceiptReplay(1, List.of(prior, later));
        assertThatThrownBy(() -> replay.execute(second))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("next invocation");
        assertThat(replay.execute(first)).isSameAs(execution);
        assertThat(replay.execute(second)).isSameAs(execution);
        replay.requireConsumed();
        assertThatThrownBy(() -> replay.execute(second))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already consumed");
        assertThatThrownBy(() -> new PlanToolReceiptReplay(1, List.of(prior, prior)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("repeats an invocation");
        assertThatThrownBy(() -> new PlanToolReceiptReplay(2, List.of(prior)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("another node");
    }

    private static PlanToolExecutionCommand invocation(String attempt, int stepId, String key) {
        return new PlanToolExecutionCommand(null, "run", "scope", attempt, stepId, "PRIMARY",
            "fingerprint-" + key, key, ToolRuntimeRequest.builder().toolName("query")
                .tenantId("tenant").userId("user").build());
    }

    @Test void durableStepReviewReceivesTheOriginalCodingOwnershipAttributes() {
        var attrs=Map.<String,Object>of("workflowFamily","DATA_ANALYSIS","tenantId","tenant");
        var step=new InterpretationPlan.Step(1,"mcp_tool","data",Map.of(),List.of(),null,null);
        var plan=new InterpretationPlan("1",null,null,new InterpretationPlan.Plan(List.of(step)),null,null);
        var continuation=new PlanExecutionContinuation(null,"session",plan,List.of(1),List.of(),List.of(),List.of(),0,
            Map.of("attributes",attrs,"tenantId","tenant","userId","user"));
        var execution=new InterpretationPlanRuntime.StepExecution(1,"mcp_tool","data",true,Map.of(),null,null,null,0L);
        var review=new InterpretationPlanRuntime.StepReviewRequest(plan,step,execution,Map.of(),1,1);
        var operations=mock(AgentPlanPhaseActivityCoordinator.Operations.class);
        try (var runtimes=mockConstruction(InterpretationPlanRuntime.class,(runtime,context) -> {
            ((InterpretationPlanRuntime.StepResultReviewer)context.arguments().get(4)).review(review);
            when(runtime.executeAdmittedWave(any(),anyList(),anyList(),anyString())).thenReturn(List.of(execution));
        })) {
            var coordinator=new AgentPlanPhaseActivityCoordinator(mock(ToolRegistry.class),mock(ToolRuntimeService.class),null,operations);
            coordinator.prepare(new PlanStepPreparationCommand(null,continuation,List.of(1),Map.of()));
            var request = ArgumentCaptor.forClass(InterpretationPlanRuntime.ExecutionRequest.class);
            verify(operations).review(isNull(),isNull(),request.capture(),same(review));
            assertThat(request.getValue().attributes()).isEqualTo(attrs);
            assertThat(request.getValue().tenantId()).isEqualTo("tenant");
            assertThat(request.getValue().userId()).isEqualTo("user");
            assertThat(runtimes.constructed()).hasSize(1);
        }
    }
}
