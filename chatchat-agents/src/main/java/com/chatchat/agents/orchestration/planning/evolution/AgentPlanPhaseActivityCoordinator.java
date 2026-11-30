package com.chatchat.agents.orchestration.planning.evolution;

import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanOptimizer;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.runtime.plan.execution.DeterministicPlanDagStateMachine;
import com.chatchat.agents.runtime.plan.execution.LocalPlanDagControlPort;
import com.chatchat.agents.runtime.plan.execution.PlanExecutionContinuation;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationResult;
import com.chatchat.agents.runtime.plan.execution.PlanNodePersistenceCommand;
import com.chatchat.agents.runtime.plan.execution.PlanNodePersistenceResult;
import com.chatchat.agents.runtime.plan.execution.PlanStepPreparationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanStepPreparationResult;
import com.chatchat.agents.runtime.plan.execution.PlanStepFinalizationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionPort;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionReceipt;
import com.chatchat.agents.runtime.plan.execution.PreparedPlanStep;
import com.chatchat.agents.runtime.plan.execution.DeferredPlanToolExecutionException;
import com.chatchat.agents.runtime.store.AgentRunStore;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Business implementation behind the three fine-grained plan Activities. */
public final class AgentPlanPhaseActivityCoordinator {
    private final ToolRegistry toolRegistry;
    private final ToolRuntimeService toolRuntimeService;
    private final AgentRunStore runStore;
    private final Operations operations;

    public AgentPlanPhaseActivityCoordinator(ToolRegistry toolRegistry,
                                             ToolRuntimeService toolRuntimeService,
                                             AgentRunStore runStore,
                                             Operations operations) {
        this.toolRegistry = toolRegistry;
        this.toolRuntimeService = toolRuntimeService;
        this.runStore = runStore;
        this.operations = operations;
    }

    public PlanModelArbitrationResult arbitrate(PlanModelArbitrationCommand command) {
        // Keep the registered Temporal Activity name for durable histories.
        // The validated plan and successful receipts now determine the wave.
        return new InterpretationPlanRuntime(toolRuntimeService, null, runStore, null)
            .admitReadyWave(command);
    }

    public PlanStepPreparationResult prepare(PlanStepPreparationCommand command) {
        List<PreparedPlanStep> steps = command.selectedStepIds().stream()
            .map(stepId -> advance(command.continuation(), command.parameterOverrides(), stepId, List.of(), false))
            .toList();
        return new PlanStepPreparationResult(steps);
    }

    public PreparedPlanStep finalizeStep(PlanStepFinalizationCommand command) {
        boolean ordered = PlanStepFinalizationCommand.ORDERED_RECEIPTS_SCHEMA_VERSION.equals(command.schemaVersion());
        if (!ordered && !PlanStepFinalizationCommand.SCHEMA_VERSION.equals(command.schemaVersion())) {
            throw new IllegalArgumentException("Unknown step finalization contract");
        }
        return advance(command.continuation(), command.parameterOverrides(),
            command.stepId(), command.receipts(), ordered);
    }

    private PreparedPlanStep advance(PlanExecutionContinuation state,
                                     Map<Integer, Map<String, Object>> parameterOverrides,
                                     int stepId,
                                     List<PlanToolExecutionReceipt> receipts,
                                     boolean orderedReceipts) {
        Map<String, Object> context = state.context();
        String query = text(context.get("query"));
        InterpretationPlan executablePlan = applyOverrides(
            state.plan(), parameterOverrides);
        InterpretationPlanRuntime.ExecutionRequest request = new InterpretationPlanRuntime.ExecutionRequest(
            executablePlan, toolRegistry, strings(context.get("allowedTools")),
            text(context.get("tenantId")), text(context.get("requestId")),
            text(context.get("conversationId")), text(context.get("userId")),
            map(context.get("attributes")));
        var replay = orderedReceipts ? new PlanToolReceiptReplay(stepId, receipts) : null;
        PlanToolExecutionPort replayPort = replay != null ? replay : toolCommand -> receipts.stream()
            .filter(receipt -> receipt.command().idempotencyKey().equals(toolCommand.idempotencyKey()))
            .map(PlanToolExecutionReceipt::execution)
            .findFirst()
            .orElseThrow(() -> new DeferredPlanToolExecutionException(toolCommand));
        InterpretationPlanRuntime runtime = new InterpretationPlanRuntime(
            toolRuntimeService, new InterpretationPlanValidator(),
            new InterpretationPlanOptimizer(toolRegistry), runStore,
            review -> operations.review(query, text(context.get("modelName")), request, review),
            null,
            enrichment -> operations.enrich(query, enrichment),
            replayPort, new LocalPlanDagControlPort());
        runtime.setJournalWritesEnabled(false);
        try {
            List<InterpretationPlanRuntime.StepExecution> results = runtime.executeAdmittedWave(
                request, List.of(stepId), state.completedSteps(),
                state.sessionId() + ":decision:" + (state.decisionCount() + 1));
            if (replay != null) replay.requireConsumed();
            if (results.size() != 1) {
                throw new IllegalStateException("Prepared step did not produce exactly one result");
            }
            InterpretationPlanRuntime.StepExecution result = results.get(0);
            return new PreparedPlanStep(result.stepId(), result.actionType(), result.toolName(),
                null, 1, 1L, false, "not_applicable", result, result.metadata());
        } catch (DeferredPlanToolExecutionException deferred) {
            if (replay != null) replay.requireConsumed();
            InterpretationPlan.Step definition = executablePlan.steps().stream()
                .filter(step -> Objects.equals(step.id(), stepId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown prepared step " + stepId));
            return new PreparedPlanStep(stepId, definition.actionType(), definition.toolName(),
                deferred.command(), 1, 300L, false,
                "external tool calls are not assumed idempotent", null,
                Map.of("phase", "AWAITING_TOOL_CHILD", "receiptCount", receipts.size()));
        }
    }

    public PlanNodePersistenceResult persist(PlanNodePersistenceCommand command) {
        if (PlanNodePersistenceCommand.CHECKPOINT_SCHEMA_VERSION.equals(command.schemaVersion())) {
            return persistCheckpoint(command);
        }
        if (!PlanNodePersistenceCommand.SCHEMA_VERSION.equals(command.schemaVersion())) {
            throw new IllegalArgumentException("Unknown plan persistence contract");
        }
        return persistHistoricalWave(command);
    }

    private PlanNodePersistenceResult persistCheckpoint(PlanNodePersistenceCommand command) {
        PlanExecutionContinuation current = command.continuation();
        if (command.workflowRevision() != (long) current.decisionCount() + 1) {
            throw new IllegalArgumentException("Plan wave belongs to a different continuation revision");
        }
        var machine = new DeterministicPlanDagStateMachine();
        var graph = machine.compile(current.plan());
        var completedIds = current.completedSteps().stream()
            .filter(InterpretationPlanRuntime.StepExecution::success)
            .map(InterpretationPlanRuntime.StepExecution::stepId).toList();
        Set<Integer> ready = Set.copyOf(machine.ready(graph, current.remainingStepIds(), completedIds));
        Map<Integer, InterpretationPlanRuntime.StepExecution> wave = new LinkedHashMap<>();
        for (var receipt : command.waveResults()) {
            if (receipt.stepId() == null || !ready.contains(receipt.stepId())
                    || wave.putIfAbsent(receipt.stepId(), receipt) != null) {
                throw new IllegalArgumentException("Wave returned a duplicate or non-ready node receipt");
            }
        }
        if (wave.isEmpty()) {
            throw new IllegalArgumentException("Wave must have at least one receipt");
        }
        var barrier = machine.decideBarrier(wave.values().stream()
            .map(receipt -> new DeterministicPlanDagStateMachine.NodeOutcome(receipt.stepId(), receipt.success()))
            .toList(), "COMMIT_INDEPENDENT".equals(command.barrierAction()));
        if (!barrier.action().equals(command.barrierAction())) {
            throw new IllegalArgumentException("Wave receipts do not match the barrier action");
        }

        Set<Integer> remaining = new LinkedHashSet<>(current.remainingStepIds());
        remaining.removeAll(wave.keySet());
        Set<Integer> failed = new LinkedHashSet<>(current.failedStepIds());
        failed.addAll(barrier.failedStepIds());
        Set<Integer> skipped = new LinkedHashSet<>(current.skippedStepIds());
        skipped.addAll(barrier.rejectStepIds());
        Set<Integer> unavailable = new LinkedHashSet<>(failed);
        unavailable.addAll(barrier.rejectStepIds());
        var blocked = machine.descendants(graph, unavailable);
        remaining.stream().filter(blocked::contains).forEach(skipped::add);
        remaining.removeAll(skipped);

        var completed = new ArrayList<>(current.completedSteps());
        Map<String, Object> nextContext = new LinkedHashMap<>(current.context());
        var attempts = attemptHistory(nextContext.get("stepAttemptHistory"));
        for (var receipt : wave.values()) {
            boolean rejected = barrier.rejectStepIds().contains(receipt.stepId());
            if (!rejected) completed.add(receipt);
            var attempt = new LinkedHashMap<>(attemptRecord(receipt, attempts.size() + 1, false));
            attempt.put("workflowRevision", command.workflowRevision());
            attempt.put("disposition", rejected ? "REJECTED_AT_BARRIER" : receipt.success() ? "COMMITTED" : "FAILED");
            attempts.add(java.util.Collections.unmodifiableMap(attempt));
        }
        nextContext.put("stepAttemptHistory", List.copyOf(attempts));

        var next = new PlanExecutionContinuation(current.schemaVersion(), current.sessionId(), current.plan(),
            List.copyOf(remaining), completed, List.copyOf(skipped), List.copyOf(failed),
            current.decisionCount() + 1, nextContext);
        String status;
        if ("REJECT_WAVE".equals(barrier.action())) {
            status = "FAILED";
        } else if (!remaining.isEmpty()) {
            status = "RUNNING";
        } else if (failed.isEmpty()) {
            status = "COMPLETED";
        } else {
            boolean hasSuccess = completed.stream().anyMatch(InterpretationPlanRuntime.StepExecution::success);
            status = hasSuccess ? "PARTIAL_SUCCESS" : "FAILED";
        }
        return new PlanNodePersistenceResult(next, status);
    }

    // Existing Workflow histories can still have an in-flight v1 Activity.
    private PlanNodePersistenceResult persistHistoricalWave(PlanNodePersistenceCommand command) {
        PlanExecutionContinuation current = command.continuation();
        Map<String, Object> nextContext = new LinkedHashMap<>(current.context());
        List<Map<String, Object>> attemptHistory = attemptHistory(nextContext.get("stepAttemptHistory"));
        Map<Integer, InterpretationPlanRuntime.StepExecution> completed = current.completedSteps()
            .stream().filter(Objects::nonNull).filter(step -> step.stepId() != null)
            .collect(Collectors.toMap(InterpretationPlanRuntime.StepExecution::stepId, step -> step,
                (left, right) -> right, LinkedHashMap::new));
        command.waveResults().stream().filter(Objects::nonNull)
            .filter(step -> step.stepId() != null)
            .forEach(step -> {
                InterpretationPlanRuntime.StepExecution previous = completed.put(step.stepId(), step);
                if (previous != null) {
                    attemptHistory.add(attemptRecord(previous, attemptHistory.size() + 1, true));
                }
                attemptHistory.add(attemptRecord(step, attemptHistory.size() + 1, false));
            });
        Set<Integer> remaining = new LinkedHashSet<>(current.remainingStepIds());
        command.waveResults().stream().filter(Objects::nonNull)
            .map(InterpretationPlanRuntime.StepExecution::stepId)
            .filter(Objects::nonNull).forEach(remaining::remove);
        Set<Integer> failed = new LinkedHashSet<>(current.failedStepIds());
        command.waveResults().stream().filter(Objects::nonNull)
            .filter(step -> !step.success()).map(InterpretationPlanRuntime.StepExecution::stepId)
            .filter(Objects::nonNull).forEach(failed::add);
        command.waveResults().stream().filter(Objects::nonNull)
            .filter(InterpretationPlanRuntime.StepExecution::success)
            .map(InterpretationPlanRuntime.StepExecution::stepId)
            .filter(Objects::nonNull).forEach(failed::remove);
        nextContext.put("stepAttemptHistory", List.copyOf(attemptHistory));
        PlanExecutionContinuation next = new PlanExecutionContinuation(
            current.schemaVersion(), current.sessionId(), current.plan(),
            new ArrayList<>(remaining), new ArrayList<>(completed.values()),
            current.skippedStepIds(), new ArrayList<>(failed),
            current.decisionCount() + 1, nextContext);
        String status = failed.isEmpty()
            ? (remaining.isEmpty() ? "COMPLETED" : "RUNNING") : "FAILED";
        return new PlanNodePersistenceResult(next, status);
    }

    private List<Map<String, Object>> attemptHistory(Object raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (raw instanceof Collection<?> values) {
            values.stream().filter(Map.class::isInstance)
                .map(this::map).forEach(result::add);
        }
        return result;
    }

    private Map<String, Object> attemptRecord(InterpretationPlanRuntime.StepExecution step,
                                               int sequence, boolean superseded) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("sequence", sequence);
        value.put("stepId", step.stepId());
        value.put("actionType", step.actionType());
        value.put("toolName", step.toolName());
        value.put("success", step.success());
        value.put("superseded", superseded);
        value.put("metadata", step.metadata());
        return java.util.Collections.unmodifiableMap(value);
    }

    private InterpretationPlan applyOverrides(
        InterpretationPlan source, Map<Integer, Map<String, Object>> overrides) {
        if (source == null || overrides == null || overrides.isEmpty()) return source;
        List<InterpretationPlan.Step> steps = source.steps().stream().map(step -> {
            Map<String, Object> override = overrides.get(step.id());
            if (override == null || override.isEmpty()) return step;
            Map<String, Object> input = new LinkedHashMap<>(step.input());
            input.putAll(override);
            return new InterpretationPlan.Step(step.id(), step.actionType(), step.toolName(),
                input, step.dependsOn(), step.outputContract(), step.validation());
        }).toList();
        InterpretationPlan.Plan plan = source.plan();
        return new InterpretationPlan(source.version(), source.intent(), source.context(),
            new InterpretationPlan.Plan(steps, plan.edgeContracts(), plan.dependencyContracts(),
                plan.bindings(), plan.stability(), plan.diagnosticProfile(),
                plan.conditionalEdges(), plan.branchGroups()),
            source.executionPolicy(), source.review());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map) : new LinkedHashMap<>();
    }

    private List<String> strings(Object value) {
        if (!(value instanceof Collection<?> values)) return List.of();
        return values.stream().filter(Objects::nonNull).map(String::valueOf)
            .filter(text -> !text.isBlank()).toList();
    }

    private String text(Object value) { return value == null ? null : String.valueOf(value); }

    public interface Operations {
        Map<String, Object> enrich(String query,
                                   InterpretationPlanRuntime.StepInputEnrichmentRequest request);

        default InterpretationPlanRuntime.StepReview review(String query, String modelName,
                InterpretationPlanRuntime.ExecutionRequest execution, InterpretationPlanRuntime.StepReviewRequest request) {
            return InterpretationPlanRuntime.requireClineToolResultSelection(request);
        }
    }
}
