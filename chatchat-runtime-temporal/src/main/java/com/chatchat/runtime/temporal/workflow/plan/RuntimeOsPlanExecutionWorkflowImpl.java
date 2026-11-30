package com.chatchat.runtime.temporal.workflow.plan;

import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.execution.DeterministicPlanDagStateMachine;
import com.chatchat.agents.runtime.plan.execution.PlanExecutionContinuation;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationResult;
import com.chatchat.agents.runtime.plan.execution.PlanNodePersistenceCommand;
import com.chatchat.agents.runtime.plan.execution.PlanNodePersistenceResult;
import com.chatchat.agents.runtime.plan.execution.PlanStepPreparationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanStepPreparationResult;
import com.chatchat.agents.runtime.plan.execution.PlanStepFinalizationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionReceipt;
import com.chatchat.agents.runtime.plan.execution.PreparedPlanStep;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;
import com.chatchat.runtime.temporal.activity.plan.RuntimeOsPlanStageActivity;
import com.chatchat.runtime.temporal.contract.plan.TemporalPlanExecutionCommand;
import com.chatchat.runtime.temporal.contract.plan.TemporalPlanExecutionResult;
import com.chatchat.runtime.temporal.contract.tool.TemporalToolActivityCommand;
import com.chatchat.runtime.temporal.workflow.tool.RuntimeOsToolExecutionWorkflow;
import io.temporal.activity.ActivityCancellationType;
import io.temporal.activity.ActivityOptions;
import io.temporal.api.enums.v1.ParentClosePolicy;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.workflow.Async;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.Workflow;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Deterministic owner of the complete Ready-wave scheduling loop. */
public class RuntimeOsPlanExecutionWorkflowImpl implements RuntimeOsPlanExecutionWorkflow {

    private final DeterministicPlanDagStateMachine machine = new DeterministicPlanDagStateMachine();

    @Override
    public TemporalPlanExecutionResult execute(TemporalPlanExecutionCommand command) {
        RuntimeOsPlanStageActivity stages = Workflow.newActivityStub(
            RuntimeOsPlanStageActivity.class, activityOptions(command));
        boolean checkpointWaves = Workflow.getVersion("checkpoint-plan-waves", Workflow.DEFAULT_VERSION, 1) == 1;
        boolean bindInvocationProgress = checkpointWaves
            && Workflow.getVersion("plan-invocation-progress", Workflow.DEFAULT_VERSION, 1) == 1;
        String finalizationSchema = bindInvocationProgress
            && Workflow.getVersion("plan-ordered-tool-receipts", Workflow.DEFAULT_VERSION, 1) == 1
            ? PlanStepFinalizationCommand.ORDERED_RECEIPTS_SCHEMA_VERSION
            : PlanStepFinalizationCommand.SCHEMA_VERSION;
        PlanExecutionContinuation state = command.continuation();
        DeterministicPlanDagStateMachine.Graph graph = machine.compile(state.plan());
        List<InterpretationPlanRuntime.StepExecution> executions =
            new ArrayList<>(state.completedSteps());
        String finalAnswer = executions.stream()
            .filter(receipt -> !checkpointWaves || receipt.success())
            .map(InterpretationPlanRuntime.StepExecution::finalAnswer)
            .filter(value -> value != null && !value.isBlank())
            .reduce((ignored, value) -> value).orElse(null);
        long revision = checkpointWaves ? state.decisionCount() : 0L;

        while (!state.remainingStepIds().isEmpty()) {
            List<Integer> completedIds = executions.stream()
                .filter(step -> step != null && step.success() && step.stepId() != null)
                .map(InterpretationPlanRuntime.StepExecution::stepId)
                .distinct().sorted().toList();
            List<Integer> ready = machine.ready(graph, state.remainingStepIds(), completedIds);
            if (ready.isEmpty()) {
                return terminal("DAG_NO_PROGRESS", state, executions, finalAnswer,
                    "Unfinished DAG contains no Ready nodes");
            }

            PlanModelArbitrationResult decision = stages.arbitrate(
                new PlanModelArbitrationCommand(
                    PlanModelArbitrationCommand.SCHEMA_VERSION,
                    state, ready, "READY_WAVE_ARBITRATION"));
            if (Set.of("abort", "rewrite_plan").contains(decision.action())) {
                return terminal(decision.action().toUpperCase(), state, executions,
                    firstText(decision.finalAnswer(), finalAnswer), decision.reason());
            }
            validateSelectedReadyNodes(ready, decision.selectedStepIds());

            PlanStepPreparationResult prepared = stages.prepare(
                new PlanStepPreparationCommand(
                    PlanStepPreparationCommand.SCHEMA_VERSION,
                    state, decision.selectedStepIds(), decision.parameterOverrides()));
            validatePreparedWave(decision.selectedStepIds(), prepared);
            PlanExecutionContinuation waveState = state;
            List<InterpretationPlanRuntime.StepExecution> waveResults = new ArrayList<>();
            if (checkpointWaves && "execute_parallel_steps".equals(decision.action())) {
                var pending = prepared.steps().stream()
                    .map(step -> Async.function(() -> finishPreparedStep(
                        stages, waveState, decision.parameterOverrides(), step, true, bindInvocationProgress,
                        finalizationSchema)))
                    .toList();
                pending.forEach(result -> waveResults.add(result.get()));
            } else {
                for (PreparedPlanStep step : prepared.steps()) {
                    waveResults.add(finishPreparedStep(stages, state, decision.parameterOverrides(), step,
                        checkpointWaves, bindInvocationProgress, finalizationSchema));
                }
            }
            if (!checkpointWaves) {
                for (var receipt : waveResults) {
                    finalAnswer = firstText(receipt.finalAnswer(), finalAnswer);
                }
            }
            if (waveResults.isEmpty()) {
                return terminal("EMPTY_PREPARED_WAVE", state, executions, finalAnswer,
                    "Step preparation returned no executable nodes");
            }

            DeterministicPlanDagStateMachine.BarrierDecision barrier = machine.decideBarrier(
                waveResults.stream().map(result ->
                    new DeterministicPlanDagStateMachine.NodeOutcome(
                        result.stepId(), result.success())).toList(),
                command.commitIndependentSuccesses());
            revision++;
            PlanNodePersistenceResult persisted = stages.persist(
                new PlanNodePersistenceCommand(
                    checkpointWaves ? PlanNodePersistenceCommand.CHECKPOINT_SCHEMA_VERSION
                        : PlanNodePersistenceCommand.SCHEMA_VERSION,
                    state, revision, barrier.action(), waveResults));
            PlanExecutionContinuation previous = state;
            state = persisted.continuation();
            validateContinuationProgress(previous, state);
            executions = new ArrayList<>(state.completedSteps());
            if (checkpointWaves) {
                for (var receipt : executions) {
                    if (receipt.success()) finalAnswer = firstText(receipt.finalAnswer(), finalAnswer);
                }
            }
            if ("FAILED".equalsIgnoreCase(persisted.status())) {
                return terminal("FAILED", state, executions, finalAnswer,
                    "Node persistence rejected the wave");
            }
        }
        String status = checkpointWaves && !state.failedStepIds().isEmpty() ? "PARTIAL_SUCCESS" : "COMPLETED";
        return terminal(status, state, executions, finalAnswer, null);
    }

    private InterpretationPlanRuntime.StepExecution finishPreparedStep(
        RuntimeOsPlanStageActivity stages,
        PlanExecutionContinuation state,
        Map<Integer, Map<String, Object>> parameterOverrides,
        PreparedPlanStep initial,
        boolean checkpointWaves,
        boolean bindInvocationProgress,
        String finalizationSchema) {
        PreparedPlanStep current = initial;
        List<PlanToolExecutionReceipt> receipts = new ArrayList<>();
        Set<String> invocations = new LinkedHashSet<>();
        while (current.immediateResult() == null) {
            if (current.toolCommand() == null) {
                throw invariantViolation("Prepared step did not return a Tool Child command");
            }
            if (bindInvocationProgress) {
                if (!java.util.Objects.equals(initial.stepId(), current.toolCommand().stepId())) {
                    throw invariantViolation("Prepared step returned an invocation for another node");
                }
                if (!invocations.add(current.toolCommand().idempotencyKey())) {
                    throw invariantViolation("Prepared step repeated an already dispatched invocation");
                }
            } else if (receipts.size() >= 4) {
                throw invariantViolation("Prepared step exceeded its Tool Child invocation limit");
            }
            ToolRuntimeExecution execution = executeToolChild(state, current,
                checkpointWaves ? receipts.size() + 1 : null);
            receipts.add(new PlanToolExecutionReceipt(current.toolCommand(), execution));
            current = stages.finalizeStep(new PlanStepFinalizationCommand(
                finalizationSchema, state, current.stepId(),
                parameterOverrides, receipts));
            if (current.stepId() != initial.stepId()) {
                throw invariantViolation(
                    "Step finalization changed the prepared node identity");
            }
        }
        if (checkpointWaves && !java.util.Objects.equals(initial.stepId(), current.immediateResult().stepId())) {
            throw invariantViolation("Step returned a receipt for another node");
        }
        return current.immediateResult();
    }

    private ToolRuntimeExecution executeToolChild(
        PlanExecutionContinuation state, PreparedPlanStep step, Integer invocation) {
        String workflowId = Workflow.getInfo().getWorkflowId() + "::step::" + step.stepId()
            + "::decision::" + state.decisionCount();
        if (invocation != null) workflowId += "::invocation::" + invocation;
        ChildWorkflowOptions options = ChildWorkflowOptions.newBuilder()
            .setWorkflowId(workflowId)
            .setTaskQueue(Workflow.getInfo().getTaskQueue())
            .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
            .setParentClosePolicy(ParentClosePolicy.PARENT_CLOSE_POLICY_TERMINATE)
            .build();
        RuntimeOsToolExecutionWorkflow tool = Workflow.newChildWorkflowStub(
            RuntimeOsToolExecutionWorkflow.class, options);
        return tool.execute(new TemporalToolActivityCommand(
            step.toolCommand().request(), step.toolCommand().idempotencyKey(),
            step.toolActivityMaximumAttempts(), step.toolActivityStartToCloseSeconds(),
            step.toolActivityRetrySafe(), step.toolActivityRetryReason()));
    }

    private ActivityOptions activityOptions(TemporalPlanExecutionCommand command) {
        return ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(command.activityStartToCloseSeconds()))
            .setHeartbeatTimeout(Duration.ofSeconds(command.activityHeartbeatSeconds()))
            .setCancellationType(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED)
            .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
            .build();
    }

    private void validateSelectedReadyNodes(List<Integer> ready, List<Integer> selected) {
        Set<Integer> legal = new LinkedHashSet<>(ready);
        if (selected == null || selected.isEmpty() || !legal.containsAll(selected)) {
            throw invariantViolation(
                "Model arbitration selected nodes outside the Ready wave");
        }
    }

    private void validatePreparedWave(List<Integer> selected,
                                      PlanStepPreparationResult prepared) {
        List<Integer> preparedIds = prepared == null ? List.of() : prepared.steps().stream()
            .map(PreparedPlanStep::stepId).distinct().sorted().toList();
        List<Integer> selectedIds = selected == null ? List.of() : selected.stream()
            .distinct().sorted().toList();
        if (!preparedIds.equals(selectedIds)) {
            throw invariantViolation(
                "Step preparation output does not match the admitted Ready nodes");
        }
    }

    private void validateContinuationProgress(PlanExecutionContinuation previous,
                                              PlanExecutionContinuation next) {
        if (next == null || !previous.sessionId().equals(next.sessionId())) {
            throw invariantViolation("Node persistence changed the plan session identity");
        }
        if (next.decisionCount() <= previous.decisionCount()
            || next.remainingStepIds().size() >= previous.remainingStepIds().size()) {
            throw invariantViolation("Node persistence returned a non-progressing continuation");
        }
        if (!previous.remainingStepIds().containsAll(next.remainingStepIds())) {
            throw invariantViolation("Node persistence introduced unknown remaining nodes");
        }
    }

    private TemporalPlanExecutionResult terminal(
        String status, PlanExecutionContinuation state,
        List<InterpretationPlanRuntime.StepExecution> executions,
        String finalAnswer, String reason) {
        return new TemporalPlanExecutionResult(status, state, executions, finalAnswer, reason);
    }

    private String firstText(String primary, String fallback) {
        return primary == null || primary.isBlank() ? fallback : primary;
    }

    private ApplicationFailure invariantViolation(String message) {
        return ApplicationFailure.newNonRetryableFailure(
            message, "PLAN_EXECUTION_INVARIANT_VIOLATION");
    }
}
