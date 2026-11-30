package com.chatchat.runtime.temporal.workflow.plan;

import com.chatchat.agents.orchestration.planning.evolution.AgentPlanPhaseActivityCoordinator;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.execution.PlanExecutionContinuation;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationResult;
import com.chatchat.agents.runtime.plan.execution.PlanNodePersistenceCommand;
import com.chatchat.agents.runtime.plan.execution.PlanNodePersistenceResult;
import com.chatchat.agents.runtime.plan.execution.PlanStepFinalizationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanStepPreparationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanStepPreparationResult;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionCommand;
import com.chatchat.agents.runtime.plan.execution.PreparedPlanStep;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;
import com.chatchat.agents.runtime.tool.ToolRuntimeRequest;
import com.chatchat.runtime.temporal.activity.plan.RuntimeOsPlanStageActivity;
import com.chatchat.runtime.temporal.contract.plan.TemporalPlanExecutionCommand;
import com.chatchat.runtime.temporal.contract.tool.TemporalToolActivityCommand;
import com.chatchat.runtime.temporal.contract.tool.TemporalToolExecutionSnapshot;
import com.chatchat.runtime.temporal.workflow.tool.RuntimeOsToolExecutionWorkflow;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.WorkflowReplayer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeOsPlanExecutionWorkflowTest {

    @Test
    void replaysHistoryWrittenBeforeOrderedReceipts() throws Exception {
        try (var resource = getClass().getResourceAsStream("/temporal/plan-before-ordered-receipts.json")) {
            assertThat(resource).isNotNull();
            var history = io.temporal.common.WorkflowExecutionHistory.fromJson(
                new String(resource.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8), "plan-two-invocations");
            WorkflowReplayer.replayWorkflowExecution(history, RuntimeOsPlanExecutionWorkflowImpl.class);
        }
    }

    @Test
    void twoInvocationsOfOneStepHaveDistinctDurableIdentitiesAndReplay() throws Exception {
        try (var environment = TestWorkflowEnvironment.newInstance()) {
            var worker = environment.newWorker("plan-checkpoint-test");
            worker.registerWorkflowImplementationTypes(RuntimeOsPlanExecutionWorkflowImpl.class, ToolWorkflow.class);
            worker.registerActivitiesImplementations(new Stages());
            environment.start();

            String id = "plan-two-invocations";
            var workflow = environment.getWorkflowClient().newWorkflowStub(RuntimeOsPlanExecutionWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue("plan-checkpoint-test").setWorkflowId(id).build());
            var step = new InterpretationPlan.Step(1, "mcp_tool", "query", Map.of(), List.of(), null, null);
            var plan = new InterpretationPlan("1.0", null, null, new InterpretationPlan.Plan(List.of(step)),
                new InterpretationPlan.ExecutionPolicy(1, false, List.of("query"), List.of(), null), null);
            var continuation = new PlanExecutionContinuation(null, "run-session", plan, List.of(1),
                List.of(), List.of(), List.of(), 0, Map.of());
            var result = workflow.execute(new TemporalPlanExecutionCommand(null, continuation, 20, 15, true));

            assertThat(result.status()).isEqualTo("COMPLETED");
            assertThat(result.continuation().sessionId()).isEqualTo(continuation.sessionId());
            assertThat(result.continuation().decisionCount()).isEqualTo(1);
            var history = environment.getWorkflowClient().fetchHistory(id);
            var childIds = history.getHistory().getEventsList().stream()
                .filter(event -> event.hasStartChildWorkflowExecutionInitiatedEventAttributes())
                .map(event -> event.getStartChildWorkflowExecutionInitiatedEventAttributes().getWorkflowId())
                .toList();
            assertThat(childIds).containsExactly(
                id + "::step::1::decision::0::invocation::1",
                id + "::step::1::decision::0::invocation::2");
            WorkflowReplayer.replayWorkflowExecution(history, RuntimeOsPlanExecutionWorkflowImpl.class);
        }
    }

    @Test
    void repeatedInvocationKeyStopsBeforeASecondToolChildIsStarted() {
        try (var environment = TestWorkflowEnvironment.newInstance()) {
            var worker = environment.newWorker("duplicate-tool-test");
            worker.registerWorkflowImplementationTypes(RuntimeOsPlanExecutionWorkflowImpl.class, ToolWorkflow.class);
            worker.registerActivitiesImplementations(new Stages(true));
            environment.start();

            String id = "duplicate-tool-key";
            var workflow = environment.getWorkflowClient().newWorkflowStub(RuntimeOsPlanExecutionWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue("duplicate-tool-test").setWorkflowId(id).build());
            var step = new InterpretationPlan.Step(1, "mcp_tool", "query", Map.of(), List.of(), null, null);
            var plan = new InterpretationPlan("1.0", null, null, new InterpretationPlan.Plan(List.of(step)),
                new InterpretationPlan.ExecutionPolicy(1, false, List.of("query"), List.of(), null), null);
            var state = new PlanExecutionContinuation(null, "duplicate-session", plan, List.of(1),
                List.of(), List.of(), List.of(), 0, Map.of());

            assertThatThrownBy(() -> workflow.execute(new TemporalPlanExecutionCommand(null, state, 20, 15, true)))
                .isInstanceOf(WorkflowFailedException.class)
                .hasRootCauseInstanceOf(io.temporal.failure.ApplicationFailure.class)
                .satisfies(failure -> assertThat(failure.getCause().getMessage())
                    .contains("Prepared step repeated an already dispatched invocation"));
            assertThat(environment.getWorkflowClient().fetchHistory(id).getHistory().getEventsList().stream()
                .filter(event -> event.hasStartChildWorkflowExecutionInitiatedEventAttributes())).hasSize(1);
        }
    }

    @Test
    void temporalSchedulesBothIndependentChildrenBeforeTheirWaveCommits() {
        try (var environment = TestWorkflowEnvironment.newInstance()) {
            var worker = environment.newWorker("parallel-wave-test");
            worker.registerWorkflowImplementationTypes(RuntimeOsPlanExecutionWorkflowImpl.class, ToolWorkflow.class);
            worker.registerActivitiesImplementations(new ParallelStages());
            environment.start();

            String id = "parallel-plan";
            var workflow = environment.getWorkflowClient().newWorkflowStub(RuntimeOsPlanExecutionWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue("parallel-wave-test").setWorkflowId(id).build());
            var steps = List.of(
                new InterpretationPlan.Step(1, "mcp_tool", "query", Map.of(), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", "query", Map.of(), List.of(), null, null));
            var plan = new InterpretationPlan("1.0", null, null, new InterpretationPlan.Plan(steps),
                new InterpretationPlan.ExecutionPolicy(2, true, List.of("query"), List.of(), null), null);
            var state = new PlanExecutionContinuation(null, "parallel-session", plan, List.of(1, 2),
                List.of(), List.of(), List.of(), 0, Map.of());

            var result = workflow.execute(new TemporalPlanExecutionCommand(null, state, 20, 15, true));
            assertThat(result.status()).isEqualTo("COMPLETED");
            assertThat(result.executions()).extracting(InterpretationPlanRuntime.StepExecution::stepId)
                .containsExactly(1, 2);
            var events = environment.getWorkflowClient().fetchHistory(id).getHistory().getEventsList();
            var childrenStarted = events.stream()
                .filter(event -> event.hasStartChildWorkflowExecutionInitiatedEventAttributes())
                .map(event -> event.getEventId()).toList();
            assertThat(childrenStarted).hasSize(2);
            long firstCompletion = events.stream().filter(event -> event.hasChildWorkflowExecutionCompletedEventAttributes())
                .findFirst().orElseThrow().getEventId();
            assertThat(childrenStarted).allMatch(event -> event < firstCompletion);
        }
    }

    public static final class ToolWorkflow implements RuntimeOsToolExecutionWorkflow {
        @Override
        public ToolRuntimeExecution execute(TemporalToolActivityCommand command) {
            if (command.idempotencyKey().startsWith("parallel-")) {
                io.temporal.workflow.Workflow.sleep(java.time.Duration.ofSeconds(2));
            }
            return new ToolRuntimeExecution(null, null, null, "SUCCESS", Map.of("receipt", command.idempotencyKey()));
        }

        @Override
        public TemporalToolExecutionSnapshot status() {
            return null;
        }
    }

    public static final class ParallelStages implements RuntimeOsPlanStageActivity {
        private final AgentPlanPhaseActivityCoordinator coordinator =
            new AgentPlanPhaseActivityCoordinator(null, null, null, null);

        @Override
        public PlanModelArbitrationResult arbitrate(PlanModelArbitrationCommand command) {
            return new PlanModelArbitrationResult("execute_parallel_steps", command.readyStepIds(), Map.of(), null, null);
        }

        @Override
        public PlanStepPreparationResult prepare(PlanStepPreparationCommand command) {
            var steps = command.selectedStepIds().stream().map(id -> {
                var request = ToolRuntimeRequest.builder().toolName("query").build();
                var invoke = new PlanToolExecutionCommand(null, "run", "plan", "1",
                    id, "TEST", "fingerprint-" + id, "parallel-" + id, request);
                return new PreparedPlanStep(id, "mcp_tool", "query", invoke, 1, 20, false, null, null, Map.of());
            }).toList();
            return new PlanStepPreparationResult(steps);
        }

        @Override
        public PreparedPlanStep finalizeStep(PlanStepFinalizationCommand command) {
            assertThat(command.receipts()).hasSize(1);
            int id = command.stepId();
            var outcome = new InterpretationPlanRuntime.StepExecution(
                id, "mcp_tool", "query", true, null, null, null, null, 0);
            return new PreparedPlanStep(id, "mcp_tool", "query", null, 1, 20, false, null, outcome, Map.of());
        }

        @Override
        public PlanNodePersistenceResult persist(PlanNodePersistenceCommand command) {
            return coordinator.persist(command);
        }
    }

    public static final class Stages implements RuntimeOsPlanStageActivity {
        private final boolean repeatInvocation;

        Stages() {
            this(false);
        }

        Stages(boolean repeatInvocation) {
            this.repeatInvocation = repeatInvocation;
        }

        private final AgentPlanPhaseActivityCoordinator coordinator =
            new AgentPlanPhaseActivityCoordinator(null, null, null, null);

        @Override
        public PlanModelArbitrationResult arbitrate(PlanModelArbitrationCommand command) {
            return new PlanModelArbitrationResult("execute_step", command.readyStepIds(), Map.of(), null, null);
        }

        @Override
        public PlanStepPreparationResult prepare(PlanStepPreparationCommand command) {
            return new PlanStepPreparationResult(List.of(invocation(1)));
        }

        @Override
        public PreparedPlanStep finalizeStep(PlanStepFinalizationCommand command) {
            assertThat(command.schemaVersion()).isEqualTo(PlanStepFinalizationCommand.ORDERED_RECEIPTS_SCHEMA_VERSION);
            if (command.receipts().size() == 1) return invocation(repeatInvocation ? 1 : 2);
            assertThat(command.receipts()).extracting(receipt -> receipt.execution().audit().get("receipt"))
                .containsExactly("key-1", "key-2");
            var result = new InterpretationPlanRuntime.StepExecution(
                1, "mcp_tool", "query", true, null, null, null, null, 0);
            return new PreparedPlanStep(1, "mcp_tool", "query", null, 1, 20, false, null, result, Map.of());
        }

        @Override
        public PlanNodePersistenceResult persist(PlanNodePersistenceCommand command) {
            assertThat(command.schemaVersion()).isEqualTo(PlanNodePersistenceCommand.CHECKPOINT_SCHEMA_VERSION);
            return coordinator.persist(command);
        }

        private PreparedPlanStep invocation(int index) {
            var request = ToolRuntimeRequest.builder().toolName("query").build();
            var command = new PlanToolExecutionCommand(null, "run", "plan", "1",
                1, "TEST", "fingerprint-" + index, "key-" + index, request);
            return new PreparedPlanStep(1, "mcp_tool", "query", command, 1, 20, false, null, null, Map.of());
        }
    }
}
