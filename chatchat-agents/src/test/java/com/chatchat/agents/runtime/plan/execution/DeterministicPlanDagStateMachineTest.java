package com.chatchat.agents.runtime.plan.execution;

import com.chatchat.agents.orchestration.planning.evolution.AgentPlanPhaseActivityCoordinator;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class DeterministicPlanDagStateMachineTest {

    private final DeterministicPlanDagStateMachine machine = new DeterministicPlanDagStateMachine();
    private final AgentPlanPhaseActivityCoordinator activity =
        new AgentPlanPhaseActivityCoordinator(null, mock(ToolRuntimeService.class), null, null);

    @Test
    void computesStableReadyWavesAndDescendants() {
        InterpretationPlan plan = plan(List.of(
            step(3, List.of(1, 2)), step(1, List.of()),
            step(4, List.of(3)), step(2, List.of())
        ));
        DeterministicPlanDagStateMachine.Graph graph = machine.compile(plan);

        assertThat(machine.ready(graph, List.of(4, 3, 2, 1), List.of()))
            .containsExactly(1, 2);
        assertThat(machine.ready(graph, List.of(4, 3), List.of(2, 1)))
            .containsExactly(3);
        assertThat(machine.descendants(graph, List.of(1)))
            .containsExactlyInAnyOrder(3, 4);
    }

    @Test
    void barrierRejectsPreparedSiblingsUnlessIndependentCommitIsAdmitted() {
        List<DeterministicPlanDagStateMachine.NodeOutcome> outcomes = List.of(
            new DeterministicPlanDagStateMachine.NodeOutcome(2, true),
            new DeterministicPlanDagStateMachine.NodeOutcome(1, false));

        assertThat(machine.decideBarrier(outcomes, false))
            .isEqualTo(new DeterministicPlanDagStateMachine.BarrierDecision(
                List.of(), List.of(2), List.of(1), "REJECT_WAVE"));
        assertThat(machine.decideBarrier(outcomes, true))
            .isEqualTo(new DeterministicPlanDagStateMachine.BarrierDecision(
                List.of(2), List.of(), List.of(1), "COMMIT_INDEPENDENT"));
    }

    @Test
    void temporalActivityAdmitsOnlyReadyStepsAndHonorsParallelPolicy() {
        var steps = List.of(step(3, List.of(1, 2)), step(2, List.of()), step(1, List.of()));

        var parallel = activity.arbitrate(wave(plan(steps), List.of(1, 2, 3), List.of(), List.of(1, 2)));
        assertThat(parallel.action()).isEqualTo("execute_parallel_steps");
        assertThat(parallel.selectedStepIds()).containsExactly(1, 2);
        assertThat(parallel.parameterOverrides()).isEmpty();

        var serialPlan = plan(new InterpretationPlan.Plan(steps), false);
        var serial = activity.arbitrate(wave(serialPlan, List.of(1, 2, 3), List.of(), List.of(1, 2)));
        assertThat(serial.action()).isEqualTo("execute_step");
        assertThat(serial.selectedStepIds()).containsExactly(1);

        var next = activity.arbitrate(wave(serialPlan, List.of(3),
            List.of(receipt(1, true), receipt(2, true)), List.of(3)));
        assertThat(next.selectedStepIds()).containsExactly(3);
        var rejected = activity.arbitrate(wave(serialPlan, List.of(3),
            List.of(receipt(1, true), receipt(2, false)), List.of(3)));
        assertThat(rejected.action()).isEqualTo("abort");
        assertThat(rejected.reason()).isEqualTo("DAG_READY_WAVE_MISMATCH");
    }

    @Test
    void temporalActivityDoesNotSelectBothSidesOfAnExclusiveBranch() {
        var graph = new InterpretationPlan.Plan(
            List.of(step(1, List.of()), step(2, List.of()), step(3, List.of(1, 2))),
            List.of(), List.of(), List.of(), null, null, List.of(),
            List.of(new InterpretationPlan.BranchGroup("branch", List.of(1, 2), 3, "exclusive", null)));
        var decision = activity.arbitrate(wave(plan(graph, true), List.of(1, 2, 3), List.of(), List.of(1, 2)));

        assertThat(decision.reason()).isEqualTo("CLINE_DAG_ARBITRATION_REQUIRED");
        assertThat(decision.selectedStepIds()).isEmpty();
    }

    @Test
    void temporalActivityKeepsIndependentWorkMovingBeforeClineBranchSelection() {
        var graph = new InterpretationPlan.Plan(
            List.of(step(1, List.of()), step(2, List.of()), step(3, List.of()), step(4, List.of())),
            List.of(), List.of(), List.of(), null, null, List.of(),
            List.of(new InterpretationPlan.BranchGroup("branch", List.of(1, 2), 3, "exclusive", "llm")));
        var result = activity.arbitrate(wave(plan(graph, true), List.of(1, 2, 3, 4),
            List.of(), List.of(1, 2, 3, 4)));

        assertThat(result.action()).isEqualTo("execute_step");
        assertThat(result.selectedStepIds()).containsExactly(4);
    }

    @Test
    void checkpointCommitsIndependentSuccessAndBlocksOnlyFailedDescendants() {
        var plan = plan(List.of(step(1, List.of()), step(2, List.of()),
            step(3, List.of(1)), step(4, List.of(2))));
        var before = wave(plan, List.of(1, 2, 3, 4), List.of(), List.of(1, 2)).continuation();
        var decision = activity.persist(new PlanNodePersistenceCommand(
            PlanNodePersistenceCommand.CHECKPOINT_SCHEMA_VERSION, before, 1,
            "COMMIT_INDEPENDENT", List.of(receipt(1, true), receipt(2, false))));

        assertThat(decision.status()).isEqualTo("RUNNING");
        assertThat(decision.continuation().remainingStepIds()).containsExactly(3);
        assertThat(decision.continuation().skippedStepIds()).containsExactly(4);
        assertThat(decision.continuation().failedStepIds()).containsExactly(2);
        assertThat(decision.continuation().context()).containsKey("stepAttemptHistory");

        var checkpoint = activity.persist(new PlanNodePersistenceCommand(
            PlanNodePersistenceCommand.CHECKPOINT_SCHEMA_VERSION, decision.continuation(), 2,
            "COMMIT_ALL", List.of(receipt(3, true))));
        assertThat(checkpoint.status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(checkpoint.continuation().completedSteps())
            .extracting(InterpretationPlanRuntime.StepExecution::stepId).containsExactly(1, 2, 3);
    }

    @Test
    void checkpointRejectsStaleAndDuplicateReceiptsAndNeverCommitsRejectedSuccesses() {
        var plan = plan(List.of(step(1, List.of()), step(2, List.of()), step(3, List.of(1))));
        var before = wave(plan, List.of(1, 2, 3), List.of(), List.of(1, 2)).continuation();

        assertThatThrownBy(() -> activity.persist(new PlanNodePersistenceCommand(
            PlanNodePersistenceCommand.CHECKPOINT_SCHEMA_VERSION, before, 2,
            "COMMIT_ALL", List.of(receipt(1, true))))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> activity.persist(new PlanNodePersistenceCommand(
            PlanNodePersistenceCommand.CHECKPOINT_SCHEMA_VERSION, before, 1,
            "COMMIT_ALL", List.of(receipt(1, true), receipt(1, false))))).isInstanceOf(IllegalArgumentException.class);

        var rejected = activity.persist(new PlanNodePersistenceCommand(
            PlanNodePersistenceCommand.CHECKPOINT_SCHEMA_VERSION, before, 1,
            "REJECT_WAVE", List.of(receipt(1, true), receipt(2, false))));
        assertThat(rejected.status()).isEqualTo("FAILED");
        assertThat(rejected.continuation().completedSteps())
            .extracting(InterpretationPlanRuntime.StepExecution::stepId).containsExactly(2);
        assertThat(rejected.continuation().skippedStepIds()).containsExactly(1, 3);
    }

    private PlanModelArbitrationCommand wave(InterpretationPlan plan, List<Integer> remaining,
                                            List<InterpretationPlanRuntime.StepExecution> receipts,
                                            List<Integer> ready) {
        var state = new PlanExecutionContinuation(null, "test", plan, remaining,
            receipts, List.of(), List.of(), 0, Map.of());
        return new PlanModelArbitrationCommand(null, state, ready, null);
    }

    private InterpretationPlanRuntime.StepExecution receipt(int id, boolean success) {
        return new InterpretationPlanRuntime.StepExecution(
            id, "mcp_tool", "query", success, null, null, null, null, 0);
    }

    private InterpretationPlan plan(List<InterpretationPlan.Step> steps) {
        return plan(new InterpretationPlan.Plan(steps), true);
    }

    private InterpretationPlan plan(InterpretationPlan.Plan graph, boolean parallel) {
        return new InterpretationPlan(
            "1.0", new InterpretationPlan.Intent("analysis", "test", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            graph,
            new InterpretationPlan.ExecutionPolicy(graph.steps().size(), parallel, List.of("query"), List.of(), 10_000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(1.0, 0.0, true, List.of()), List.of()));
    }

    private InterpretationPlan.Step step(int id, List<Integer> dependencies) {
        return new InterpretationPlan.Step(
            id, "mcp_tool", "query", Map.of(), dependencies, null, null);
    }
}
