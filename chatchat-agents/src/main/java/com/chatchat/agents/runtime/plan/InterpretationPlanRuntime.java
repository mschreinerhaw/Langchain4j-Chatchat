package com.chatchat.agents.runtime.plan;

import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.StageQueryProjection;
import com.chatchat.common.tool.ToolDataType;

import com.chatchat.agents.runtime.plan.persistence.NodeAttemptStore;
import com.chatchat.agents.runtime.plan.persistence.PlanStepCheckpoint;
import com.chatchat.agents.runtime.plan.persistence.PlanCheckpointCoordinator;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationResult;
import com.chatchat.agents.runtime.plan.execution.LocalPlanToolExecutionPort;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionCommand;
import com.chatchat.agents.runtime.plan.execution.DeferredPlanToolExecutionException;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionPort;
import com.chatchat.agents.runtime.plan.execution.DeterministicPlanDagStateMachine;
import com.chatchat.agents.runtime.plan.execution.LocalPlanDagControlPort;
import com.chatchat.agents.runtime.plan.execution.PlanDagControlPort;
import com.chatchat.agents.runtime.plan.execution.PlanDagDecisionGuard;
import com.chatchat.agents.runtime.plan.diagnostic.DiagnosticRun;
import com.chatchat.agents.runtime.plan.diagnostic.DiagnosticRunStateMachine;
import com.chatchat.agents.runtime.plan.diagnostic.DiagnosticTemplateMatcher;
import com.chatchat.agents.runtime.plan.selection.EvidenceBasedAssetCandidateEvaluator;
import com.chatchat.agents.runtime.plan.selection.EvidenceBasedTemplateCandidateEvaluator;
import com.chatchat.agents.runtime.plan.selection.RetrievalQualityGate;
import com.chatchat.agents.runtime.plan.protocol.ToolProtocolPayloadNavigator;
import com.chatchat.agents.runtime.plan.protocol.PlanStepInputCompiler;
import com.chatchat.agents.runtime.plan.contract.PlanEdgeContractValidator;
import com.chatchat.agents.runtime.plan.review.LocalToolResultReviewer;
import com.chatchat.agents.runtime.plan.review.ToolResultFactInspector;

import com.chatchat.agents.evidence.normalization.EvidenceType;

import com.chatchat.agents.evidence.execution.EvidenceExecutionLock;
import com.chatchat.agents.evidence.execution.EvidenceLockGraph;
import com.chatchat.agents.runtime.evidence.DiagnosticEvidenceNormalizer;
import com.chatchat.agents.runtime.observation.AgentObservation;
import com.chatchat.agents.runtime.event.AgentRunEvent;
import com.chatchat.agents.runtime.event.AgentRunEventType;
import com.chatchat.agents.runtime.run.AgentRunStep;
import com.chatchat.agents.runtime.store.AgentRunStore;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;
import com.chatchat.agents.runtime.tool.ToolRuntimeRequest;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.common.runtime.workflow.AbstractRuntimeWorkflow;
import com.chatchat.agents.runtime.batch.ToolCallBatchSchema;
import com.chatchat.agents.runtime.batch.ToolCallBatchResult;
import com.chatchat.agents.runtime.batch.ToolCallResult;
import com.chatchat.agents.runtime.toolcall.ContextualToolArgumentResolver;
import com.chatchat.agents.runtime.toolcall.ToolArgumentCompiler;
import com.chatchat.agents.runtime.toolcall.ToolInputSchemaResolver;
import com.chatchat.agents.runtime.toolcall.TemplateInvocationBridge;
import com.chatchat.agents.runtime.toolcall.TemplateExecutionContractSelector;
import com.chatchat.agents.protocol.AgentProtocolCatalog;
import com.chatchat.common.mcp.contract.McpTemplateBindingEvidence;
import com.chatchat.common.mcp.audit.McpContractAuditReport;
import com.chatchat.common.knowledge.template.matching.BusinessTemplateRequirementMatchingEvent;
import com.chatchat.common.knowledge.template.matching.TemplateMatchAnalysis;
import com.chatchat.agents.routing.McpToolRouter;
import com.chatchat.agents.orchestration.retrieval.McpArgumentBindingFieldPolicy;
import com.chatchat.common.tool.ToolOutput;
import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.tool.ToolLogSummarizer;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.time.Instant;
import java.util.UUID;

/**
 * Executes validated InterpretationPlan DAGs against the MCP tool runtime.
 */
@Slf4j
public class InterpretationPlanRuntime extends AbstractRuntimeWorkflow<InterpretationPlanRuntime.ExecutionRequest, InterpretationPlanRuntime.ExecutionResult> {

    private final PlanExecutionGovernor executionGovernor = new PlanExecutionGovernor();
    private final DeterministicPlanDagStateMachine dagStateMachine =
        new DeterministicPlanDagStateMachine();
    private final PlanDagDecisionGuard dagDecisionGuard = new PlanDagDecisionGuard();
    private final PlanCheckpointCoordinator checkpointCoordinator = new PlanCheckpointCoordinator();

    @Override
    public String workflowId() {
        return "interpretation-plan-runtime";
    }

    public static final String ACQUIRE_BEFORE_PARAMETER_REUSE = "acquireBeforeParameterReuse";

    private static final String AGENT_RUN_ID_ATTRIBUTE = "__agentRunId";
    private static final String ORIGINAL_USER_QUERY_ATTRIBUTE = "originalUserQuery";
    private static final String AGENT_RUNTIME_ENVIRONMENT_ATTRIBUTE = "agentRuntimeEnvironment";
    private static final String MODEL_RETRIEVAL_GATE_KEY = "__modelRetrievalQualityGate";
    private static final String CONTEXT_PARAMETER_RECOVERY_KEY = "__runtimeContextParameterRecovery";
    private static final EvidenceBasedTemplateCandidateEvaluator TEMPLATE_CANDIDATE_EVALUATOR =
        new EvidenceBasedTemplateCandidateEvaluator();
    private static final EvidenceBasedAssetCandidateEvaluator ASSET_CANDIDATE_EVALUATOR =
        new EvidenceBasedAssetCandidateEvaluator();
    private static final Pattern BINDING_PLACEHOLDER_PATTERN = Pattern.compile(
        "\\{\\{\\s*bindings\\.([A-Za-z0-9_.\\-\\[\\]]+)\\s*}}"
    );
    private static final ObjectMapper RESULT_OBJECT_MAPPER = new ObjectMapper();
    private static final ToolArgumentCompiler TOOL_ARGUMENT_COMPILER = new ToolArgumentCompiler();
    private static final ToolInputSchemaResolver TOOL_INPUT_SCHEMA_RESOLVER = new ToolInputSchemaResolver();
    private static final String RUNTIME_WORKER_ID = "worker-" + UUID.randomUUID();
    private static final long DEFAULT_NODE_LEASE_MS = 30_000L;
    /**
     * Template discovery is a candidate-recall stage. A planner-provided limit of one
     * prevents semantic review from seeing complementary templates for multi-part requests.
     */
    private static final int MIN_TEMPLATE_DISCOVERY_CANDIDATE_LIMIT = 10;
    private static final ScheduledExecutorService LEASE_HEARTBEATS = Executors.newScheduledThreadPool(1, runnable -> {
        Thread thread = new Thread(runnable, "dag-node-lease-heartbeat");
        thread.setDaemon(true);
        return thread;
    });
    private static final ContextualToolArgumentResolver CONTEXT_ARGUMENT_RESOLVER =
        new ContextualToolArgumentResolver();
    private static final TemplateInvocationBridge TEMPLATE_INVOCATION_BRIDGE =
        new TemplateInvocationBridge();
    private static final TemplateExecutionContractSelector TEMPLATE_CONTRACT_SELECTOR =
        new TemplateExecutionContractSelector();
    private static final DiagnosticEvidenceNormalizer DIAGNOSTIC_EVIDENCE_NORMALIZER =
        new DiagnosticEvidenceNormalizer();
    private static final DiagnosticTemplateMatcher DIAGNOSTIC_TEMPLATE_MATCHER =
        new DiagnosticTemplateMatcher();
    private static final ToolProtocolPayloadNavigator TOOL_PAYLOAD_NAVIGATOR =
        new ToolProtocolPayloadNavigator();
    private static final PlanEdgeContractValidator EDGE_CONTRACT_VALIDATOR =
        new PlanEdgeContractValidator(TOOL_PAYLOAD_NAVIGATOR);
    private static final ToolResultFactInspector TOOL_RESULT_FACTS =
        new ToolResultFactInspector(TOOL_PAYLOAD_NAVIGATOR);
    private static final LocalToolResultReviewer LOCAL_TOOL_RESULT_REVIEWER =
        new LocalToolResultReviewer(TOOL_RESULT_FACTS);
    private static final PlanStepInputCompiler STEP_INPUT_COMPILER = new PlanStepInputCompiler();
    private final PlanToolExecutionPort toolExecutionPort;
    private final ToolRuntimeService toolRuntimeService;
    private final PlanDagControlPort dagControlPort;
    private final InterpretationPlanValidator validator;
    private final InterpretationPlanOptimizer optimizer;
    private final AgentRunStore runStore;
    private final StepResultReviewer stepResultReviewer;
    private final DagExecutionController dagExecutionController;
    private final StepInputEnricher stepInputEnricher;
    private NodeAttemptStore nodeAttemptStore;
    private java.util.function.Function<List<StepExecution>,Map<String,Object>> finalEvidenceCheck;

    public void setFinalEvidenceCheck(java.util.function.Function<List<StepExecution>,Map<String,Object>> check) {
        this.finalEvidenceCheck = check;
    }
    private boolean journalWritesEnabled = true;
    private final McpToolRouter mcpToolRouter = new McpToolRouter();

    public InterpretationPlanRuntime(ToolRuntimeService toolRuntimeService,
                                     InterpretationPlanValidator validator,
                                     DagExecutionController dagExecutionController) {
        this(toolRuntimeService, validator, new InterpretationPlanOptimizer(), null, null, dagExecutionController);
    }

    public InterpretationPlanRuntime(ToolRuntimeService toolRuntimeService,
                                     InterpretationPlanValidator validator,
                                     AgentRunStore runStore,
                                     DagExecutionController dagExecutionController) {
        this(toolRuntimeService, validator, new InterpretationPlanOptimizer(), runStore, null, dagExecutionController);
    }

    public InterpretationPlanRuntime(ToolRuntimeService toolRuntimeService,
                                     InterpretationPlanValidator validator,
                                     AgentRunStore runStore,
                                     StepResultReviewer stepResultReviewer,
                                     DagExecutionController dagExecutionController) {
        this(toolRuntimeService, validator, new InterpretationPlanOptimizer(), runStore, stepResultReviewer, dagExecutionController);
    }

    public InterpretationPlanRuntime(ToolRuntimeService toolRuntimeService,
                                     InterpretationPlanValidator validator,
                                     AgentRunStore runStore,
                                     StepResultReviewer stepResultReviewer,
                                     DagExecutionController dagExecutionController,
                                     StepInputEnricher stepInputEnricher) {
        this(toolRuntimeService, validator, new InterpretationPlanOptimizer(), runStore,
            stepResultReviewer, dagExecutionController, stepInputEnricher);
    }

    public InterpretationPlanRuntime(ToolRuntimeService toolRuntimeService,
                                     InterpretationPlanValidator validator,
                                     InterpretationPlanOptimizer optimizer,
                                     DagExecutionController dagExecutionController) {
        this(toolRuntimeService, validator, optimizer, null, null, dagExecutionController);
    }

    public InterpretationPlanRuntime(ToolRuntimeService toolRuntimeService,
                                     InterpretationPlanValidator validator,
                                     InterpretationPlanOptimizer optimizer,
                                     AgentRunStore runStore,
                                     StepResultReviewer stepResultReviewer,
                                     DagExecutionController dagExecutionController) {
        this(toolRuntimeService, validator, optimizer, runStore, stepResultReviewer,
            dagExecutionController, null);
    }

    public InterpretationPlanRuntime(ToolRuntimeService toolRuntimeService,
                                     InterpretationPlanValidator validator,
                                     InterpretationPlanOptimizer optimizer,
                                     AgentRunStore runStore,
                                     StepResultReviewer stepResultReviewer,
                                     DagExecutionController dagExecutionController,
                                     StepInputEnricher stepInputEnricher) {
        this(toolRuntimeService, validator, optimizer, runStore, stepResultReviewer,
            dagExecutionController, stepInputEnricher, null);
    }

    public InterpretationPlanRuntime(ToolRuntimeService toolRuntimeService,
                                     InterpretationPlanValidator validator,
                                     InterpretationPlanOptimizer optimizer,
                                     AgentRunStore runStore,
                                     StepResultReviewer stepResultReviewer,
                                     DagExecutionController dagExecutionController,
                                     StepInputEnricher stepInputEnricher,
                                     PlanToolExecutionPort toolExecutionPort) {
        this(toolRuntimeService, validator, optimizer, runStore, stepResultReviewer,
            dagExecutionController, stepInputEnricher, toolExecutionPort, null);
    }

    public InterpretationPlanRuntime(ToolRuntimeService toolRuntimeService,
                                     InterpretationPlanValidator validator,
                                     InterpretationPlanOptimizer optimizer,
                                     AgentRunStore runStore,
                                     StepResultReviewer stepResultReviewer,
                                     DagExecutionController dagExecutionController,
                                     StepInputEnricher stepInputEnricher,
                                     PlanToolExecutionPort toolExecutionPort,
                                     PlanDagControlPort dagControlPort) {
        this.toolRuntimeService = toolRuntimeService;
        this.toolExecutionPort = toolExecutionPort == null
            ? new LocalPlanToolExecutionPort(toolRuntimeService) : toolExecutionPort;
        this.dagControlPort = dagControlPort == null
            ? new LocalPlanDagControlPort() : dagControlPort;
        this.validator = validator == null ? new InterpretationPlanValidator() : validator;
        this.optimizer = optimizer == null ? new InterpretationPlanOptimizer() : optimizer;
        this.runStore = runStore;
        this.stepResultReviewer = stepResultReviewer;
        this.dagExecutionController = dagExecutionController;
        this.stepInputEnricher = stepInputEnricher;
    }

    public void setNodeAttemptStore(NodeAttemptStore nodeAttemptStore) {
        this.nodeAttemptStore = nodeAttemptStore;
    }

    /** Disables speculative journal writes while a workflow Activity prepares or replays a step. */
    public void setJournalWritesEnabled(boolean journalWritesEnabled) {
        this.journalWritesEnabled = journalWritesEnabled;
    }

    /**
     * Executes the plan as a DAG.
     *
     * @param request the execution request
     * @return the execution result
     */
    @Override
    protected ExecutionResult doExecute(ExecutionRequest request) {
        long startedAt = System.currentTimeMillis();
        if (request == null || request.plan() == null) {
            return ExecutionResult.failed("INVALID_REQUEST", "Execution request and plan are required", List.of(), Map.of(), null, 0L);
        }
        Object authoritativeWorkflowDag = request.attributes() == null
            ? null : request.attributes().get("authoritativeWorkflowDag");
        String authoritativeWorkflowTaskId = request.attributes() == null
            ? null : stringValue(request.attributes().get("authoritativeWorkflowTaskId"));
        InterpretationPlanOptimizer.OptimizationResult optimization = optimizer.optimize(
            request.plan(), authoritativeWorkflowDag);
        InterpretationPlan optimizedPlan = optimization.plan() == null ? request.plan() : optimization.plan();
        Object agentWorkflow = request.attributes() == null ? null : request.attributes().get("mcpWorkflow");
        InterpretationPlan executablePlan = AgentWorkflowApprovalPolicy.apply(optimizedPlan, agentWorkflow);
        LinkedHashSet<String> effectiveAllowedTools = new LinkedHashSet<>(safeList(request.allowedTools()));
        effectiveAllowedTools.addAll(optimizer.runtimeCompanionTools(executablePlan));
        ExecutionRequest governedRequest = request.withPlanAttributesAndAllowedTools(
            executablePlan, request.attributes(), List.copyOf(effectiveAllowedTools));
        String executionTraceId = executionTraceId(request, startedAt);
        InterpretationPlanValidator.ValidationResult validation = validator.validate(
            executablePlan,
            request.toolRegistry(),
            effectiveAllowedTools,
            authoritativeWorkflowDag,
            authoritativeWorkflowTaskId
        );
        Map<String, Object> executableAttributes = attributesWithProtocol(request.attributes(), executionTraceId);
        List<String> workflowApprovedTools = AgentWorkflowApprovalPolicy.approvedTools(agentWorkflow);
        if (!workflowApprovedTools.isEmpty()) {
            executableAttributes.put("workflowPolicyApprovedTools", workflowApprovedTools);
        }
        executableAttributes.put("dagRepair", optimization.repairResult().auditMetadata());
        executableAttributes.put("dagRepairValidationState", validation.valid() ? "ACCEPTED" : "REJECTED");
        ExecutionRequest validatedRequest = governedRequest.withPlanAndAttributes(
            executablePlan,
            executableAttributes
        );
        if (!validation.valid()) {
            return withDiagnosticRun(ExecutionResult.failed(
                "INVALID_PLAN",
                validation.errors().stream().map(InterpretationPlanValidator.ValidationIssue::message).collect(Collectors.joining("; ")),
                List.of(),
                Map.of("validationIssues", validation.issues()),
                null,
                elapsed(startedAt)
            ), validatedRequest, planStepIds(executablePlan));
        }
        if (validation.approvalRequired()) {
            return withDiagnosticRun(ExecutionResult.approvalRequired(
                validation.approvalRequests(),
                List.of(),
                Map.of("validationIssues", validation.issues()),
                elapsed(startedAt)
            ), validatedRequest, planStepIds(executablePlan));
        }
        Map<String, Object> resourcePreflight = preflightPlanResources(
            executablePlan, request.plan(), governedRequest);
        executableAttributes.put("planResourcePreflight", resourcePreflight);
        ExecutionRequest executableRequest = validatedRequest.withPlanAndAttributes(executablePlan, executableAttributes);
        if (!Boolean.TRUE.equals(resourcePreflight.get("valid"))) {
            return withDiagnosticRun(ExecutionResult.failed(
                "RESOURCE_PREFLIGHT_FAILED",
                "Runtime resource preflight rejected the plan before step execution",
                List.of(),
                Map.of("planResourcePreflight", resourcePreflight),
                null,
                elapsed(startedAt)
            ), executableRequest, planStepIds(executablePlan));
        }
        Map<Integer, InterpretationPlan.Step> stepsById = executablePlan.steps().stream()
            .filter(step -> step != null && step.id() != null)
            .collect(Collectors.toMap(
                InterpretationPlan.Step::id,
                step -> step,
                (left, ignored) -> left,
                LinkedHashMap::new
            ));
        Map<Integer, StepExecution> completed = new LinkedHashMap<>();
        Set<Integer> remaining = new LinkedHashSet<>(stepsById.keySet());
        Set<Integer> requiredPlanStepIds = requiredPlanStepIds(executablePlan, executableRequest);
        List<StepExecution> executions = new ArrayList<>();
        String runId = runId(executableRequest);
        Set<Integer> reusedPlanStepIds = seedReusableStepExecutions(
            executableRequest, stepsById, completed, executions);
        CheckpointRecovery checkpointRecovery = seedPersistedStepCheckpoints(
            runId, executableRequest, stepsById, completed);
        reusedPlanStepIds.addAll(checkpointRecovery.stepIds());
        var stageReview = AgentStageReview.current();
        if (stageReview != null) {
            checkpointRecovery.stepIds().stream().map(completed::get).filter(Objects::nonNull)
                .forEach(step -> publishQueryStageResult(stageReview, executableRequest, step));
        }
        List<StepExecution> toleratedFailures = new ArrayList<>();
        Set<Integer> failureRegionSkippedStepIds = new LinkedHashSet<>();
        Set<Integer> semanticBranchSkippedStepIds = new LinkedHashSet<>();
        String finalAnswer = completed.values().stream()
            .map(StepExecution::finalAnswer)
            .filter(value -> value != null && !value.isBlank())
            .reduce((ignored, value) -> value)
            .orElse(null);
        int decisionCount = 0;
        int llmDecisionCount = 0;

        String dagControlSessionId = firstText(executableRequest.tenantId(), "default")
            + "::" + planExecutionScope(executableRequest) + "::dag-control";
        try (PlanDagControlPort.Session dagControl = dagControlPort.open(
            new PlanDagControlPort.SessionCommand(
                PlanDagControlPort.SessionCommand.SCHEMA_VERSION,
                dagControlSessionId,
                dagStateMachine.compile(executablePlan)))) {
        while (!remaining.isEmpty()) {
            Optional<PlanExecutionGovernor.Violation> budgetViolation = executionGovernor.check(
                executablePlan, startedAt, executions.size(), executableRequest.attributes());
            if (budgetViolation.isPresent()) {
                PlanExecutionGovernor.Violation violation = budgetViolation.get();
                return withDiagnosticRun(ExecutionResult.failed(
                    violation.code(), violation.message(), executions, violation.metadata(), finalAnswer,
                    elapsed(startedAt)), executableRequest, remaining);
            }
            InterpretationPlanEventState eventState = !"NONE".equals(checkpointRecovery.status())
                ? new InterpretationPlanEventState(Set.of(), Set.of(), Set.of(), Set.of(), Set.of())
                : eventState(runId, completed.keySet(), executableRequest);
            Set<Integer> storedCompletedStepIds = new LinkedHashSet<>(completed.keySet());
            storedCompletedStepIds.addAll(eventState.completedStepIds());
            List<StepExecution> hydratedExecutions = hydrateCompletedExecutionsFromEvents(
                runId, storedCompletedStepIds, completed, stepsById, executableRequest);
            for (StepExecution hydrated : hydratedExecutions) {
                if (hydrated.finalAnswer() != null && !hydrated.finalAnswer().isBlank()) {
                    finalAnswer = hydrated.finalAnswer();
                }
            }
            Set<Integer> completedStepIds = new LinkedHashSet<>(completed.keySet());
            remaining.removeAll(completedStepIds);
            if (remaining.isEmpty()) {
                break;
            }
            int currentDecisionCount = ++decisionCount;
            DagDecision decision = deterministicEvidenceRecoveryDecision(
                executablePlan,
                remaining,
                stepsById,
                completed,
                executableRequest,
                currentDecisionCount,
                executionTraceId
            );
            PlanDagControlPort.Snapshot dagSnapshot = dagControl.synchronize(
                new PlanDagControlPort.StateCommand(
                    new ArrayList<>(remaining),
                    new ArrayList<>(completedStepIds),
                    new ArrayList<>(semanticBranchSkippedStepIds),
                    toleratedFailures.stream().map(StepExecution::stepId).toList()));
            List<Integer> readyStepIds = dagSnapshot.readyStepIds();
            SemanticBranch semanticBranch = semanticBranch(executablePlan, readyStepIds);
            String decisionPurpose = "DETERMINISTIC_SCHEDULING";
            if (decision == null) {
                decision = deterministicReadyDecision(
                    executablePlan,
                    readyStepIds,
                    stepsById,
                    completed,
                    semanticBranch,
                    currentDecisionCount,
                    executionTraceId
                );
            }
            if (decision == null) {
                decisionPurpose = semanticBranch.required()
                    ? "SEMANTIC_BRANCH_ARBITRATION" : "TEMPLATE_PARAMETER_BINDING";
                List<Integer> legalCandidateStepIds = semanticBranch.required()
                    ? semanticBranch.candidateStepIds()
                    : readyStepIds.stream()
                        .filter(stepId -> requiresModelTemplateParameterProtocol(stepsById.get(stepId), executablePlan, completed))
                        .toList();
                if (legalCandidateStepIds.isEmpty()) {
                    decision = DagDecision.rewritePlan(
                        "Runtime found no Ready nodes while unfinished DAG nodes remain; repair is required."
                    );
                    decisionPurpose = "DAG_REPAIR";
                } else if (dagExecutionController == null) {
                    return withDiagnosticRun(ExecutionResult.failed(
                        "DAG_CONTROLLER_REQUIRED",
                        "LLM arbitration is required for Ready nodes " + legalCandidateStepIds,
                        executions,
                        Map.of(
                            "readyStepIds", legalCandidateStepIds,
                            "decisionPurpose", decisionPurpose,
                            "remainingStepIds", new ArrayList<>(remaining)
                        ),
                        finalAnswer,
                        elapsed(startedAt)
                    ), executableRequest, remaining);
                } else {
                    llmDecisionCount++;
                    decision = dagExecutionController.decide(new DagDecisionRequest(
                        executablePlan,
                        new LinkedHashSet<>(remaining),
                        new LinkedHashSet<>(legalCandidateStepIds),
                        Map.copyOf(completed),
                        List.copyOf(executions),
                        completedStepIds,
                        currentDecisionCount,
                        InterpretationExecutionProtocol.VERSION,
                        executionTraceId,
                        finalAnswer,
                        decisionPurpose
                    ));
                }
            }
            List<Integer> legalReadyList = semanticBranch.required()
                && "SEMANTIC_BRANCH_ARBITRATION".equals(decisionPurpose)
                ? semanticBranch.candidateStepIds()
                : "TEMPLATE_PARAMETER_BINDING".equals(decisionPurpose)
                    ? readyStepIds.stream()
                        .filter(stepId -> requiresModelTemplateParameterProtocol(stepsById.get(stepId), executablePlan, completed))
                        .toList()
                    : readyStepIds;
            Set<Integer> legalReadyStepIds = new LinkedHashSet<>(legalReadyList);
            PlanDagDecisionGuard.DecisionValidation decisionValidation = dagDecisionGuard.validate(
                decision, executablePlan, remaining, stepsById, completedStepIds, legalReadyStepIds);
            if (decisionValidation.valid()
                && semanticBranch.required()
                && "SEMANTIC_BRANCH_ARBITRATION".equals(decisionPurpose)
                && !Set.of("abort", "rewrite_plan").contains(decisionValidation.action())
                && decisionValidation.steps().size() != 1) {
                decisionValidation = PlanDagDecisionGuard.DecisionValidation.invalid(
                    "DAG_DECISION_REJECTED",
                    "Semantic branch arbitration must select exactly one Ready candidate from "
                        + semanticBranch.candidateStepIds()
                );
            }
            recordControllerDecision(
                executableRequest,
                executionTraceId,
                currentDecisionCount,
                decision,
                decisionValidation,
                remaining,
                completedStepIds
            );
            if (!decisionValidation.valid()) {
                return withDiagnosticRun(ExecutionResult.failed(
                    decisionValidation.status(),
                    decisionValidation.message(),
                    executions,
                    Map.of(
                        "protocolVersion", InterpretationExecutionProtocol.VERSION,
                        "executionTraceId", executionTraceId,
                        "remainingStepIds", new ArrayList<>(remaining),
                        "completedStepIds", new ArrayList<>(completedStepIds),
                        "decisionCount", currentDecisionCount,
                        "controllerDecision", decision == null ? Map.of() : decisionMetadata(decision),
                        "guardResult", dagDecisionGuard.metadata(decisionValidation)
                    ),
                    finalAnswer,
                    elapsed(startedAt)
                ), executableRequest, remaining);
            }
            if ("abort".equals(decisionValidation.action())) {
                return withDiagnosticRun(ExecutionResult.failed(
                    "DAG_ABORTED",
                    decision.reason() == null || decision.reason().isBlank() ? "LLM DAG controller aborted execution" : decision.reason(),
                    executions,
                    Map.of(
                        "protocolVersion", InterpretationExecutionProtocol.VERSION,
                        "executionTraceId", executionTraceId,
                        "remainingStepIds", new ArrayList<>(remaining),
                        "completedStepIds", new ArrayList<>(completedStepIds),
                        "decisionCount", currentDecisionCount,
                        "controllerDecision", decisionMetadata(decision),
                        "guardResult", dagDecisionGuard.metadata(decisionValidation)
                    ),
                    firstText(decision.finalAnswer(), finalAnswer),
                    elapsed(startedAt)
                ), executableRequest, remaining);
            }
            if ("rewrite_plan".equals(decisionValidation.action())) {
                return withDiagnosticRun(ExecutionResult.failed(
                    "DAG_REWRITE_REQUESTED",
                    decision.reason() == null || decision.reason().isBlank() ? "LLM DAG controller requested plan rewrite" : decision.reason(),
                    executions,
                    Map.of(
                        "protocolVersion", InterpretationExecutionProtocol.VERSION,
                        "executionTraceId", executionTraceId,
                        "remainingStepIds", new ArrayList<>(remaining),
                        "completedStepIds", new ArrayList<>(completedStepIds),
                        "decisionCount", currentDecisionCount,
                        "controllerDecision", decisionMetadata(decision),
                        "guardResult", dagDecisionGuard.metadata(decisionValidation)
                    ),
                    firstText(decision.finalAnswer(), finalAnswer),
                    elapsed(startedAt)
                ), executableRequest, remaining);
            }
            List<InterpretationPlan.Step> selected = applyDecisionParameterProtocols(
                decisionValidation.steps(),
                decision
            );
            if (finalEvidenceCheck != null && selected.stream().anyMatch(InterpretationPlan.Step::finalAnswerAction)) {
                var supply = finalEvidenceCheck.apply(List.copyOf(completed.values()));
                if (!Boolean.TRUE.equals(supply.get("deliveryComplete"))) {
                    return withDiagnosticRun(ExecutionResult.failed("BUSINESS_EVIDENCE_BLOCKED",
                        "Business data unavailable before final_answer: " + supply.get("status"),
                        executions, Map.of("executionTraceId", executionTraceId, "dataSupply", supply,
                            "protocolVersion", InterpretationExecutionProtocol.VERSION), null, elapsed(startedAt)),
                        executableRequest, remaining);
                }
            }
            if (semanticBranch.required() && "SEMANTIC_BRANCH_ARBITRATION".equals(decisionPurpose)) {
                Set<Integer> selectedStepIds = selected.stream()
                    .map(InterpretationPlan.Step::id)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
                Set<Integer> skipped = new LinkedHashSet<>(semanticBranch.candidateStepIds());
                skipped.removeAll(selectedStepIds);
                remaining.removeAll(skipped);
                semanticBranchSkippedStepIds.addAll(skipped);
                log.info("InterpretationPlan semantic branch resolved: traceId={}, targetStepId={}, selectedStepIds={}, skippedStepIds={}",
                    executionTraceId, semanticBranch.targetStepId(), selectedStepIds, skipped);
            }
            String executionEpoch = executionTraceId + ":epoch:" + currentDecisionCount;
            List<StepExecution> waveResults = executeWave(
                selected, executableRequest, completed, executionEpoch);
            for (StepExecution execution : waveResults) {
                executions.add(execution);
                completed.put(execution.stepId(), execution);
                remaining.remove(execution.stepId());
            }
            StepExecution contractFailure = validateEdgeContracts(
                executablePlan, waveResults, completed, executableRequest);
            if (contractFailure != null) {
                waveResults = rejectPreparedWave(waveResults, executableRequest, executionEpoch,
                    "edge contract validation failed");
                replaceWaveResults(executions, completed, waveResults);
                executions.add(contractFailure);
                return withDiagnosticRun(ExecutionResult.failed(
                    "EDGE_CONTRACT_FAILED",
                    contractFailure.errorMessage(),
                    executions,
                    Map.of(
                        "failedStepId", contractFailure.stepId(),
                        "optimizationPasses", optimization.appliedPasses()
                    ),
                    finalAnswer,
                    elapsed(startedAt)
                ), executableRequest, remaining);
            }
            StepExecution preBarrierFailure = waveResults.stream()
                .filter(step -> !step.success())
                .findFirst()
                .orElse(null);
            boolean independentCommitAllowed = preBarrierFailure != null && (
                dagGovernanceBoolean(executableRequest, "execution", "continueIndependentBranches", true)
                    || waveResults.stream().filter(step -> !step.success())
                    .anyMatch(step -> "continue_with_partial_evidence".equals(
                        dependencyFailurePolicy(executablePlan, step.stepId()))));
            DeterministicPlanDagStateMachine.BarrierDecision barrierDecision =
                dagControl.decideBarrier(
                    waveResults.stream()
                        .map(step -> new DeterministicPlanDagStateMachine.NodeOutcome(
                            step.stepId(), step.success()))
                        .toList(),
                    independentCommitAllowed);
            if (preBarrierFailure != null) {
                if ("COMMIT_INDEPENDENT".equals(barrierDecision.action())) {
                    List<StepExecution> prepared = waveResults.stream().filter(StepExecution::success).toList();
                    List<StepExecution> committedPrepared = commitPreparedWave(
                        prepared, executableRequest, executionEpoch);
                    Map<Integer, StepExecution> committedByStep = committedPrepared.stream()
                        .collect(Collectors.toMap(StepExecution::stepId, value -> value));
                    waveResults = waveResults.stream()
                        .map(step -> committedByStep.getOrDefault(step.stepId(), step))
                        .toList();
                } else {
                    waveResults = rejectPreparedWave(waveResults, executableRequest, executionEpoch,
                        "required node failed before commit barrier");
                }
            } else {
                waveResults = commitPreparedWave(waveResults, executableRequest, executionEpoch);
            }
            replaceWaveResults(executions, completed, waveResults);
            for (StepExecution committedExecution : waveResults) {
                boolean committedEvidence = nodeAttemptStore == null
                    || Boolean.TRUE.equals(committedExecution.metadata().get("committedEvidence"));
                if (committedEvidence && committedExecution.success()
                    && committedExecution.finalAnswer() != null
                    && !committedExecution.finalAnswer().isBlank()) {
                    finalAnswer = committedExecution.finalAnswer();
                }
            }
            persistSuccessfulStepCheckpoints(runId, executableRequest, stepsById, completed, waveResults);
            if (stageReview != null) {
                for (var step : waveResults) {
                    publishQueryStageResult(stageReview, executableRequest, step);
                }
            }
            StepExecution continuation = templateDiscoveryContinuation(waveResults);
            if (continuation != null) {
                Map<String, Object> continuationMetadata = new LinkedHashMap<>();
                continuationMetadata.put("protocolVersion", InterpretationExecutionProtocol.VERSION);
                continuationMetadata.put("executionTraceId", executionTraceId);
                continuationMetadata.put("failedStepId", continuation.stepId());
                continuationMetadata.put("remainingStepIds", new ArrayList<>(remaining));
                continuationMetadata.put("completedStepIds", new ArrayList<>(completed.keySet()));
                continuationMetadata.put("templateDiscoveryContinuationRequired", true);
                copyMetadataValue(continuation.metadata(), continuationMetadata,
                    "templateDiscoveryRetryInputChanges");
                copyMetadataValue(continuation.metadata(), continuationMetadata,
                    "templateCoverageDecision");
                copyMetadataValue(continuation.metadata(), continuationMetadata,
                    "templateRetrievalOutcome");
                copyMetadataValue(continuation.metadata(), continuationMetadata,
                    "runtimeSelectedTemplateIds");
                log.info("InterpretationPlan paused dependent execution for bounded template discovery continuation: "
                        + "traceId={}, discoveryStepId={}, retryInputChanges={}, remainingStepIds={}",
                    executionTraceId, continuation.stepId(),
                    continuationMetadata.get("templateDiscoveryRetryInputChanges"),
                    new ArrayList<>(remaining));
                return withDiagnosticRun(ExecutionResult.failed(
                    "DAG_REWRITE_REQUESTED",
                    "Template discovery coverage is incomplete; request the next candidate page before dependent execution",
                    executions,
                    continuationMetadata,
                    finalAnswer,
                    elapsed(startedAt)
                ), executableRequest, remaining);
            }
            StepExecution failed = waveResults.stream()
                .filter(step -> !step.success())
                .findFirst()
                .orElse(null);
            recordStateUpdate(executableRequest, completed, remaining, waveResults, failed);
            if (failed != null) {
                String failurePolicy = dependencyFailurePolicy(executablePlan, failed.stepId());
                // The approved DAG cannot repair a rejected local asset proposal. Keep its
                // diagnostic and block dependent requests without rerunning the whole plan.
                boolean rejectedAssetProposal = isAssetDiscoveryExecution(failed)
                    && "CLINE_CONFIRMATION_FAILED".equals(failed.metadata().get("candidateSelectionErrorCode"));
                if ("replan".equals(failurePolicy) && !rejectedAssetProposal) {
                    return withDiagnosticRun(ExecutionResult.failed(
                        "DAG_REWRITE_REQUESTED", failed.errorMessage(), executions,
                        Map.of("failedStepId", failed.stepId(), "failedTool", failed.toolName(),
                            "dependencyFailurePolicy", "replan",
                            "dependencyRecoveryRequired", true,
                            "remainingStepIds", new ArrayList<>(remaining)),
                        finalAnswer, elapsed(startedAt)), executableRequest, remaining);
                }
                boolean recoverableReviewedBatch = hasRecoverableReviewedTemplateBatchDownstream(
                    executablePlan, failed.stepId(), completed);
                if ("continue_with_partial_evidence".equals(failurePolicy) || recoverableReviewedBatch) {
                    toleratedFailures.add(failed);
                    log.warn("InterpretationPlan continuing after step failure under dependency policy: "
                            + "traceId={}, stepId={}, tool={}, policy={}, reviewedBatchRecovery={}, remainingStepIds={}, error={}",
                        executionTraceId, failed.stepId(), failed.toolName(), failurePolicy, recoverableReviewedBatch,
                        new ArrayList<>(remaining), failed.errorMessage());
                    continue;
                }
                if (dagGovernanceBoolean(executableRequest, "execution",
                    "continueIndependentBranches", true)) {
                    Set<Integer> failedStepIds = waveResults.stream()
                        .filter(step -> step != null && !step.success() && step.stepId() != null)
                        .map(StepExecution::stepId)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                    Set<Integer> blockedRegion = descendantStepIds(executablePlan, failedStepIds);
                    blockedRegion.retainAll(remaining);
                    Set<Integer> independentRemaining = new LinkedHashSet<>(remaining);
                    independentRemaining.removeAll(blockedRegion);
                    if (!independentRemaining.isEmpty()) {
                        remaining.removeAll(blockedRegion);
                        failureRegionSkippedStepIds.addAll(blockedRegion);
                        waveResults.stream()
                            .filter(step -> step != null && !step.success())
                            .forEach(toleratedFailures::add);
                        log.warn("InterpretationPlan isolated failed DAG region and continued independent branches: "
                                + "traceId={}, failedStepIds={}, skippedDescendantStepIds={}, independentStepIds={}",
                            executionTraceId, failedStepIds, blockedRegion, independentRemaining);
                        continue;
                    }
                }
                String failureStatus = failed.errorMessage() != null
                    && failed.errorMessage().startsWith(
                        DiagnosticRunStateMachine.FailureCode.STEP_OUTPUT_CONTRACT_FAILED.wireValue() + ":")
                    ? DiagnosticRunStateMachine.FailureCode.STEP_OUTPUT_CONTRACT_FAILED.wireValue()
                    : "STEP_FAILED";
                return withDiagnosticRun(ExecutionResult.failed(
                    failureStatus,
                    failed.errorMessage(),
                    executions,
                    Map.of(
                        "failedStepId", failed.stepId(),
                        "failedTool", failed.toolName(),
                        "optimizationPasses", optimization.appliedPasses()
                    ),
                    finalAnswer,
                    elapsed(startedAt)
                ), executableRequest, remaining);
            }
        }

        dagControl.synchronize(new PlanDagControlPort.StateCommand(
            new ArrayList<>(remaining),
            new ArrayList<>(completed.keySet()),
            new ArrayList<>(semanticBranchSkippedStepIds),
            toleratedFailures.stream().map(StepExecution::stepId).toList()));

        if (executions.isEmpty() && completed.isEmpty() && !stepsById.isEmpty()) {
            log.warn("InterpretationPlan made no execution progress: traceId={}, attempt={}, scope={}, plannedStepIds={}",
                executionTraceId, workflowExecutionAttempt(executableRequest),
                planExecutionScope(executableRequest), new ArrayList<>(stepsById.keySet()));
            return withDiagnosticRun(ExecutionResult.failed(
                "DAG_NO_PROGRESS",
                "Validated InterpretationPlan completed without executing or restoring any current-scope step",
                List.of(),
                Map.of(
                    "protocolVersion", InterpretationExecutionProtocol.VERSION,
                    "executionTraceId", executionTraceId,
                    "workflowExecutionAttempt", workflowExecutionAttempt(executableRequest),
                    "planExecutionScope", planExecutionScope(executableRequest),
                    "requiredPlanStepIds", new ArrayList<>(requiredPlanStepIds),
                    "decisionCount", decisionCount
                ),
                finalAnswer,
                elapsed(startedAt)
            ), executableRequest, remaining);
        }

        var templateGaps = executions.stream()
            .flatMap(step -> step.metadata().get("missingTemplateData") instanceof List<?> gaps
                ? gaps.stream() : java.util.stream.Stream.empty()).toList();
        boolean partialEvidence = !toleratedFailures.isEmpty() || !templateGaps.isEmpty();
        String completionStatus = partialEvidence ? "completed_with_partial_evidence" : "completed";
        return withDiagnosticRun(new ExecutionResult(
            completionStatus,
            true,
            false,
            null,
            finalAnswer,
            executions,
            mapOf(
                "protocolVersion", InterpretationExecutionProtocol.VERSION,
                "executionTraceId", executionTraceId,
                "workflowExecutionAttempt", workflowExecutionAttempt(executableRequest),
                "planExecutionScope", planExecutionScope(executableRequest),
                "stepCount", executions.size(),
                "requiredPlanStepIds", new ArrayList<>(requiredPlanStepIds),
                "completedPlanStepIds", new ArrayList<>(completed.keySet()),
                "reusedPlanStepIds", new ArrayList<>(reusedPlanStepIds),
                "recoveryStatus", checkpointRecovery.status(),
                "resumedPlanStepIds", new ArrayList<>(checkpointRecovery.stepIds()),
                "resumeToken", checkpointRecovery.resumeToken(),
                "recoveryAttemptIds", new ArrayList<>(checkpointRecovery.attemptIds()),
                "recoveryRejectedReason", checkpointRecovery.rejectedReason(),
                "remainingPlanStepIds", new ArrayList<>(remaining),
                "parallel", dagDecisionGuard.allowsParallel(executablePlan),
                "decisionCount", decisionCount,
                "llmDagController", llmDecisionCount > 0,
                "llmDagDecisionCount", llmDecisionCount,
                "optimizationPasses", optimization.appliedPasses(),
                "continuedFailureStepIds", toleratedFailures.stream().map(StepExecution::stepId).toList(),
                "failureRegionSkippedStepIds", new ArrayList<>(failureRegionSkippedStepIds),
                "semanticBranchSkippedStepIds", new ArrayList<>(semanticBranchSkippedStepIds),
                "missingTemplateData", templateGaps,
                "partialEvidence", partialEvidence
            ),
            elapsed(startedAt)
        ), executableRequest, remaining);
        }
    }

    private Set<Integer> seedReusableStepExecutions(ExecutionRequest request,
                                                    Map<Integer, InterpretationPlan.Step> stepsById,
                                                    Map<Integer, StepExecution> completed,
                                                    List<StepExecution> executions) {
        return checkpointCoordinator.seedReusable(request, stepsById, completed, executions);
    }

    private CheckpointRecovery seedPersistedStepCheckpoints(String runId,
                                                            ExecutionRequest request,
                                                            Map<Integer, InterpretationPlan.Step> stepsById,
                                                            Map<Integer, StepExecution> completed) {
        PlanCheckpointCoordinator.Recovery recovery = checkpointCoordinator.recover(
            runId, request, stepsById, completed, runStore, nodeAttemptStore, checkpointSupport());
        return new CheckpointRecovery(recovery.status(), recovery.resumeToken(), recovery.stepIds(),
            recovery.attemptIds(), recovery.rejectedReason());
    }

    private String recoveryToken(ExecutionRequest request,
                                 Map<Integer, PlanStepCheckpoint> checkpoints,
                                 Set<Integer> stepIds,
                                 Set<String> attemptIds) {
        Map<Integer, String> checkpointFingerprints = new LinkedHashMap<>();
        stepIds.stream().sorted().forEach(stepId -> {
            PlanStepCheckpoint checkpoint = checkpoints.get(stepId);
            if (checkpoint != null) {
                checkpointFingerprints.put(stepId, checkpoint.checkpointFingerprint());
            }
        });
        return "resume.v1." + sha256(mapOf(
            "runId", runId(request),
            "planExecutionScope", planExecutionScope(request),
            "workflowExecutionAttempt", normalizedWorkflowExecutionAttempt(workflowExecutionAttempt(request)),
            "checkpointFingerprints", checkpointFingerprints,
            "attemptIds", attemptIds.stream().sorted().toList()
        ));
    }

    private record CheckpointRecovery(String status,
                                      String resumeToken,
                                      Set<Integer> stepIds,
                                      Set<String> attemptIds,
                                      String rejectedReason) {
        private static CheckpointRecovery none() {
            return new CheckpointRecovery("NONE", null, Set.of(), Set.of(), null);
        }

        private static CheckpointRecovery rejected(String reason) {
            return new CheckpointRecovery("REJECTED", null, Set.of(), Set.of(), reason);
        }
    }

    private boolean validCheckpoint(PlanStepCheckpoint checkpoint,
                                    InterpretationPlan.Step step,
                                    Map<Integer, StepExecution> completed,
                                    ExecutionRequest request) {
        try {
            if (checkpoint == null || step == null || checkpoint.materializedResult() == null) {
                return false;
            }
            for (Integer dependencyId : step.dependsOn() == null ? List.<Integer>of() : step.dependsOn()) {
                if (!completed.containsKey(dependencyId)) {
                    return false;
                }
            }
            Map<String, String> expectedIdentity = checkpointIdentityFingerprints(
                step, request, completed, null);
            if (!checkpoint.materializedResult().success()
                || !PlanStepCheckpoint.SCHEMA_VERSION.equals(checkpoint.schemaVersion())
                || !checkpoint.committed()
                || !Objects.equals(checkpoint.planExecutionScope(), planExecutionScope(request))
                || !Objects.equals(checkpoint.workflowExecutionAttempt(),
                    normalizedWorkflowExecutionAttempt(workflowExecutionAttempt(request)))
                || !Objects.equals(step.id(), checkpoint.stepId())
                || !Objects.equals(stepFingerprint(step), checkpoint.definitionFingerprint())
                || !Objects.equals(expectedIdentity, checkpoint.identityFingerprints())
                || !Objects.equals(sha256(expectedIdentity), checkpoint.checkpointFingerprint())
                || !Objects.equals(resultFingerprint(checkpoint.materializedResult()), checkpoint.resultFingerprint())) {
                return false;
            }
            for (Integer dependencyId : step.dependsOn() == null ? List.<Integer>of() : step.dependsOn()) {
                StepExecution dependency = completed.get(dependencyId);
                String expected = checkpoint.dependencyResultFingerprints().get(dependencyId);
                if (dependency == null || expected == null
                    || !Objects.equals(expected, resultFingerprint(dependency))) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("Ignored unreadable plan checkpoint. stepId={} error={}",
                step == null ? null : step.id(), ex.getMessage());
            return false;
        }
    }

    private void persistSuccessfulStepCheckpoints(String runId,
                                                  ExecutionRequest request,
                                                  Map<Integer, InterpretationPlan.Step> stepsById,
                                                  Map<Integer, StepExecution> completed,
                                                  List<StepExecution> waveResults) {
        checkpointCoordinator.persist(runId, request, stepsById, completed, waveResults,
            runStore, journalWritesEnabled, checkpointSupport());
    }

    private PlanCheckpointCoordinator.Support checkpointSupport() {
        return new PlanCheckpointCoordinator.Support() {
            public boolean validCheckpoint(PlanStepCheckpoint checkpoint, InterpretationPlan.Step step,
                                           Map<Integer, StepExecution> completed, ExecutionRequest request) {
                return InterpretationPlanRuntime.this.validCheckpoint(checkpoint, step, completed, request);
            }
            public String recoveryToken(ExecutionRequest request, Map<Integer, PlanStepCheckpoint> checkpoints,
                                        Set<Integer> stepIds, Set<String> attemptIds) {
                return InterpretationPlanRuntime.this.recoveryToken(request, checkpoints, stepIds, attemptIds);
            }
            public Map<String, String> identityFingerprints(InterpretationPlan.Step step, ExecutionRequest request,
                                                            Map<Integer, StepExecution> completed,
                                                            StepExecution materializedExecution) {
                return checkpointIdentityFingerprints(step, request, completed, materializedExecution);
            }
            public String resultFingerprint(StepExecution execution) { return InterpretationPlanRuntime.this.resultFingerprint(execution); }
            public String stepFingerprint(InterpretationPlan.Step step) { return InterpretationPlanRuntime.this.stepFingerprint(step); }
            public String fingerprint(Object value) { return sha256(value); }
            public String planExecutionScope(ExecutionRequest request) { return InterpretationPlanRuntime.this.planExecutionScope(request); }
            public String workflowExecutionAttempt(ExecutionRequest request) {
                return normalizedWorkflowExecutionAttempt(InterpretationPlanRuntime.this.workflowExecutionAttempt(request));
            }
        };
    }

    private String stepFingerprint(InterpretationPlan.Step step) {
        return sha256(step);
    }

    private Map<String, String> checkpointIdentityFingerprints(InterpretationPlan.Step step,
                                                               ExecutionRequest request,
                                                               Map<Integer, StepExecution> completed,
                                                               StepExecution materializedExecution) {
        Map<Integer, String> dependencyFingerprints = new LinkedHashMap<>();
        if (step != null) {
            for (Integer dependencyId : step.dependsOn() == null ? List.<Integer>of() : step.dependsOn()) {
                StepExecution dependency = completed == null ? null : completed.get(dependencyId);
                if (dependency != null && dependency.success()) {
                    dependencyFingerprints.put(dependencyId, resultFingerprint(dependency));
                }
            }
        }
        Map<String, String> identity = new LinkedHashMap<>();
        identity.put("planVersion", sha256(request == null || request.plan() == null
            ? null : request.plan().version()));
        identity.put("nodeDefinition", stepFingerprint(step));
        identity.put("actualInput", sha256(checkpointActualInput(
            step, request, completed, materializedExecution)));
        identity.put("dependencyResults", sha256(dependencyFingerprints));
        identity.put("toolContract", sha256(checkpointToolContract(step, request)));
        identity.put("modelConfig", checkpointContextFingerprint(
            request, "checkpointModelConfigFingerprint", "checkpointModelConfig",
            List.of("modelName", "modelProvider", "modelConfigVersion", "modelTemperature",
                "modelTopP", "modelSeed", "modelEndpointId", "modelImplementation")));
        identity.put("governanceContract", sha256(dagGovernanceContract(request)));
        identity.put("executionEnvironment", checkpointContextFingerprint(
            request, "checkpointExecutionEnvironmentFingerprint", "checkpointExecutionEnvironment",
            List.of("env", "environment", "runtimeProfile", "deploymentId", "region", "timezone",
                "applicationVersion", "runtimeVersion")));
        return Map.copyOf(identity);
    }

    private Object checkpointActualInput(InterpretationPlan.Step step,
                                         ExecutionRequest request,
                                         Map<Integer, StepExecution> completed,
                                         StepExecution materializedExecution) {
        if (materializedExecution != null && materializedExecution.metadata() != null
            && materializedExecution.metadata().get("resolvedInput") != null) {
            return materializedExecution.metadata().get("resolvedInput");
        }
        if (step == null || !step.mcpToolAction()) {
            return step == null || step.input() == null ? Map.of() : step.input();
        }
        Map<String, Object> resolved = new LinkedHashMap<>(resolvedStepInput(
            step, request, completed == null ? Map.of() : completed));
        resolved.remove(CONTEXT_PARAMETER_RECOVERY_KEY);
        resolved.remove(MODEL_RETRIEVAL_GATE_KEY);
        return resolved;
    }

    private Object checkpointToolContract(InterpretationPlan.Step step, ExecutionRequest request) {
        if (step == null || !step.mcpToolAction()) {
            return Map.of("actionType", step == null ? null : step.actionType());
        }
        ToolMetadata metadata = request == null || request.toolRegistry() == null
            ? null : request.toolRegistry().getToolMetadata(step.toolName());
        return mapOf(
            "toolName", step.toolName(),
            "metadata", metadata,
            "allowed", request == null ? List.of() : safeList(request.allowedTools())
        );
    }

    private String checkpointContextFingerprint(ExecutionRequest request,
                                                String fingerprintAttribute,
                                                String objectAttribute,
                                                List<String> fallbackKeys) {
        Map<String, Object> attributes = request == null || request.attributes() == null
            ? Map.of() : request.attributes();
        Object pinnedFingerprint = attributes.get(fingerprintAttribute);
        if (pinnedFingerprint != null && !String.valueOf(pinnedFingerprint).isBlank()) {
            return String.valueOf(pinnedFingerprint).trim();
        }
        Object explicit = attributes.get(objectAttribute);
        if (explicit != null) {
            return sha256(explicit);
        }
        Map<String, Object> selected = new LinkedHashMap<>();
        for (String key : fallbackKeys) {
            if (attributes.containsKey(key)) {
                selected.put(key, attributes.get(key));
            }
        }
        if ("checkpointExecutionEnvironment".equals(objectAttribute)) {
            selected.putIfAbsent("javaVersion", System.getProperty("java.version"));
            selected.putIfAbsent("osName", System.getProperty("os.name"));
            selected.putIfAbsent("osArch", System.getProperty("os.arch"));
        }
        return sha256(selected);
    }

    private String resultFingerprint(StepExecution execution) {
        if (execution == null) {
            return null;
        }
        return sha256(mapOf(
            "stepId", execution.stepId(),
            "actionType", execution.actionType(),
            "toolName", execution.toolName(),
            "output", execution.output(),
            "finalAnswer", execution.finalAnswer()
        ));
    }

    private String sha256(Object value) {
        try {
            Object normalized = normalizeFingerprintValue(value);
            byte[] serialized = RESULT_OBJECT_MAPPER.writeValueAsBytes(normalized);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(serialized);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to fingerprint plan checkpoint value", ex);
        }
    }

    private Object normalizeFingerprintValue(Object value) {
        Object generic = RESULT_OBJECT_MAPPER.convertValue(value, Object.class);
        return sortFingerprintValue(generic);
    }

    private Object sortFingerprintValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new java.util.TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), sortFingerprintValue(item)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(this::sortFingerprintValue).toList();
        }
        return value;
    }

    private String dependencyFailurePolicy(InterpretationPlan plan, Integer failedStepId) {
        if (plan == null || plan.plan() == null || failedStepId == null
            || plan.plan().dependencyContracts() == null) {
            return "stop";
        }
        List<String> policies = plan.plan().dependencyContracts().stream()
            .filter(Objects::nonNull)
            .filter(contract -> failedStepId.equals(contract.from()))
            .map(InterpretationPlan.DependencyContract::onFailure)
            .filter(Objects::nonNull)
            .map(value -> value.trim().toLowerCase(Locale.ROOT))
            .filter(value -> !value.isBlank())
            .toList();
        if (policies.contains("stop")) return "stop";
        if (policies.contains("replan")) return "replan";
        return !policies.isEmpty()
            && policies.stream().allMatch("continue_with_partial_evidence"::equals)
            ? "continue_with_partial_evidence"
            : "stop";
    }

    /**
     * Resolves the plan nodes that provide mandatory evidence. Supporting/reasoning nodes are
     * intentionally excluded unless the plan explicitly marks their validation as required.
     * Tool identity is compared through the Runtime semantic-name protocol, never by a
     * business-specific tool list.
     */
    private Set<Integer> requiredPlanStepIds(InterpretationPlan plan, ExecutionRequest request) {
        if (plan == null || plan.steps() == null || plan.steps().isEmpty()) {
            return Set.of();
        }
        Set<String> mandatoryToolKeys = new LinkedHashSet<>();
        Object configured = request == null || request.attributes() == null
            ? null : request.attributes().get("mandatoryTools");
        if (configured instanceof Iterable<?> values) {
            for (Object value : values) {
                String key = toolSemanticKey(value == null ? null : String.valueOf(value));
                if (!key.isBlank()) mandatoryToolKeys.add(key);
            }
        }
        Set<Integer> required = new LinkedHashSet<>();
        for (InterpretationPlan.Step step : plan.steps()) {
            if (step == null || step.id() == null || step.finalAnswerAction()) continue;
            boolean explicitlyRequired = step.validation() != null
                && Boolean.TRUE.equals(step.validation().required());
            String toolKey = toolSemanticKey(step.toolName());
            boolean mandatoryProvider = !toolKey.isBlank() && mandatoryToolKeys.stream()
                .anyMatch(requiredKey -> requiredKey.equals(toolKey)
                    || requiredKey.endsWith("_" + toolKey)
                    || toolKey.endsWith("_" + requiredKey));
            if (explicitlyRequired || mandatoryProvider) {
                required.add(step.id());
            }
        }
        if (plan.plan() != null && plan.plan().diagnosticProfile() != null
            && plan.plan().diagnosticProfile().checks() != null) {
            plan.plan().diagnosticProfile().checks().stream()
                .filter(Objects::nonNull)
                .filter(check -> Boolean.TRUE.equals(check.required()))
                .flatMap(check -> check.stepIds().stream())
                .filter(Objects::nonNull)
                .forEach(required::add);
        }
        return Collections.unmodifiableSet(required);
    }

    private ExecutionResult withDiagnosticRun(ExecutionResult result,
                                              ExecutionRequest request,
                                              Set<Integer> remainingStepIds) {
        if (result == null || request == null || request.plan() == null) {
            return result;
        }
        Map<String, Object> metadata = new LinkedHashMap<>(result.metadata() == null ? Map.of() : result.metadata());
        if (!metadata.containsKey("resumeToken") || metadata.get("resumeToken") == null) {
            Map<Integer, InterpretationPlan.Step> recoverySteps = request.plan().steps().stream()
                .filter(step -> step != null && step.id() != null)
                .collect(Collectors.toMap(
                    InterpretationPlan.Step::id, step -> step, (left, ignored) -> left, LinkedHashMap::new));
            CheckpointRecovery recoverable = seedPersistedStepCheckpoints(
                runId(request), request, recoverySteps, new LinkedHashMap<>());
            if (!recoverable.stepIds().isEmpty()) {
                metadata.put("recoveryStatus", "AVAILABLE");
                metadata.put("resumeToken", recoverable.resumeToken());
                metadata.put("resumedPlanStepIds", new ArrayList<>(recoverable.stepIds()));
                metadata.put("recoveryAttemptIds", new ArrayList<>(recoverable.attemptIds()));
            }
        }
        Object resourcePreflight = request.attributes() == null
            ? null : request.attributes().get("planResourcePreflight");
        if (resourcePreflight != null) {
            metadata.put("planResourcePreflight", resourcePreflight);
        }
        Map<String, Object> governance = dagGovernanceContract(request);
        if (!governance.isEmpty()) {
            metadata.put("dagGovernanceContract", governance);
            metadata.put("dagGovernanceContractId", governance.get("contractId"));
            metadata.put("dagGovernanceContractVersion", governance.get("contractVersion"));
            metadata.put("dagGovernanceContractChecksum", governance.get("checksumSha256"));
        }
        DiagnosticRun diagnosticRun = DiagnosticRun.evaluate(
            request.plan(),
            result.steps(),
            remainingStepIds,
            evidenceIteration(request),
            result.status(),
            result.success()
        );
        if (diagnosticRun == null) {
            return new ExecutionResult(
                result.status(), result.success(), result.approvalRequired(), result.errorMessage(),
                result.finalAnswer(), result.steps(), metadata, result.durationMs()
            );
        }
        metadata.put("diagnosticRun", diagnosticRun);
        metadata.put("diagnosticCoverage", diagnosticRun.coverage());
        metadata.put("diagnosticAssessment", diagnosticRun.assessment());
        metadata.put("diagnosticConfidence", diagnosticRun.confidenceEngine());
        metadata.put("diagnosticState", diagnosticRun.state());
        metadata.put("diagnosticOutcome", diagnosticRun.outcome());
        if (diagnosticRun.failureCode() != null) {
            metadata.put("diagnosticFailureCode", diagnosticRun.failureCode());
        }
        if (diagnosticRun.recoveryAction() != null) {
            metadata.put("diagnosticRecoveryAction", diagnosticRun.recoveryAction());
        }
        return new ExecutionResult(
            result.status(),
            result.success(),
            result.approvalRequired(),
            result.errorMessage(),
            result.finalAnswer(),
            result.steps(),
            metadata,
            result.durationMs()
        );
    }

    private Set<Integer> descendantStepIds(InterpretationPlan plan, Set<Integer> rootStepIds) {
        return new LinkedHashSet<>(dagStateMachine.descendants(
            dagStateMachine.compile(plan), rootStepIds));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> dagGovernanceContract(ExecutionRequest request) {
        if (request == null || request.attributes() == null) {
            return Map.of();
        }
        Object value = request.attributes().get(DagGovernanceContractProvider.CONTRACT_ATTRIBUTE);
        if (!(value instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, Object> contract = new LinkedHashMap<>();
        raw.forEach((key, item) -> {
            if (key != null) {
                contract.put(String.valueOf(key), item);
            }
        });
        return Map.copyOf(contract);
    }

    private String dagGovernanceContractVersion(ExecutionRequest request) {
        Object version = dagGovernanceContract(request).get("contractVersion");
        return version == null || String.valueOf(version).isBlank()
            ? DagGovernanceContractProvider.INITIAL_VERSION
            : String.valueOf(version);
    }

    private boolean dagGovernanceBoolean(ExecutionRequest request,
                                         String section,
                                         String key,
                                         boolean fallback) {
        Object rules = dagGovernanceContract(request).get("rules");
        Object sectionValue = rules instanceof Map<?, ?> ruleMap ? ruleMap.get(section) : null;
        Object value = sectionValue instanceof Map<?, ?> sectionMap ? sectionMap.get(key) : null;
        return value instanceof Boolean configured ? configured : fallback;
    }

    private Set<Integer> planStepIds(InterpretationPlan plan) {
        if (plan == null) {
            return Set.of();
        }
        return plan.steps().stream()
            .filter(step -> step != null && step.id() != null)
            .map(InterpretationPlan.Step::id)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private List<Integer> readyStepIds(Set<Integer> remaining,
                                       Map<Integer, InterpretationPlan.Step> stepsById,
                                       Set<Integer> completedStepIds) {
        if (stepsById == null || stepsById.isEmpty()) {
            return List.of();
        }
        return dagStateMachine.ready(
            dagStateMachine.compileSteps(stepsById.values()), remaining, completedStepIds);
    }

    private SemanticBranch semanticBranch(InterpretationPlan plan, List<Integer> readyStepIds) {
        if (plan == null || plan.plan() == null || readyStepIds == null || readyStepIds.size() < 2) {
            return SemanticBranch.none();
        }
        Set<Integer> ready = new LinkedHashSet<>(readyStepIds);
        if (plan.plan().branchGroups() != null) {
            SemanticBranch declared = plan.plan().branchGroups().stream()
                .filter(Objects::nonNull)
                .filter(group -> group.candidateStepIds() != null)
                .map(group -> new SemanticBranch(
                    group.targetStepId(),
                    group.candidateStepIds().stream()
                        .filter(ready::contains)
                        .distinct()
                        .sorted()
                        .toList(),
                    "exclusive".equalsIgnoreCase(group.mode())
                ))
                .filter(branch -> branch.required() && branch.candidateStepIds().size() > 1)
                .sorted(java.util.Comparator.comparing(SemanticBranch::targetStepId,
                    java.util.Comparator.nullsLast(Integer::compareTo)))
                .findFirst()
                .orElse(null);
            if (declared != null) {
                return declared;
            }
        }
        // Backward compatibility for plans persisted before branch_groups became first-class.
        if (plan.plan().dependencyContracts() == null) {
            return SemanticBranch.none();
        }
        Map<Integer, List<Integer>> optionalSourcesByTarget = new LinkedHashMap<>();
        for (InterpretationPlan.DependencyContract contract : plan.plan().dependencyContracts()) {
            if (contract == null || !Boolean.FALSE.equals(contract.required())
                || contract.condition() == null || contract.condition().isBlank()
                || contract.from() == null || contract.to() == null || !ready.contains(contract.from())) {
                continue;
            }
            optionalSourcesByTarget.computeIfAbsent(contract.to(), ignored -> new ArrayList<>())
                .add(contract.from());
        }
        return optionalSourcesByTarget.entrySet().stream()
            .map(entry -> new SemanticBranch(
                entry.getKey(),
                entry.getValue().stream().distinct().sorted().toList(),
                entry.getValue().stream().distinct().count() > 1
            ))
            .filter(SemanticBranch::required)
            .sorted(java.util.Comparator.comparing(SemanticBranch::targetStepId))
            .findFirst()
            .orElseGet(SemanticBranch::none);
    }

    /** Admits a Temporal wave using the same deterministic eligibility rules as local execution. */
    public PlanModelArbitrationResult admitReadyWave(PlanModelArbitrationCommand command) {
        var state = command.continuation();
        Map<Integer, StepExecution> completed = new LinkedHashMap<>();
        state.completedSteps().stream().filter(StepExecution::success)
            .filter(step -> step.stepId() != null)
            .forEach(step -> completed.put(step.stepId(), step));
        List<Integer> ready = dagStateMachine.ready(dagStateMachine.compile(state.plan()),
            state.remainingStepIds(), completed.keySet());
        if (ready.isEmpty() || !ready.equals(command.readyStepIds())) {
            return new PlanModelArbitrationResult("abort", List.of(), Map.of(), null, "DAG_READY_WAVE_MISMATCH");
        }
        Set<Integer> awaitingDecision = new LinkedHashSet<>();
        for (var group : state.plan().plan().branchGroups()) {
            if ("exclusive".equalsIgnoreCase(group.mode())) {
                awaitingDecision.add(group.targetStepId());
                awaitingDecision.addAll(group.candidateStepIds());
            }
        }
        // Legacy plans expressed exclusive choices as conditional optional dependencies.
        Map<Integer, Set<Integer>> legacyCandidates = new LinkedHashMap<>();
        for (var contract : state.plan().plan().dependencyContracts()) {
            if (Boolean.FALSE.equals(contract.required()) && contract.condition() != null
                    && !contract.condition().isBlank()) {
                legacyCandidates.computeIfAbsent(contract.to(), ignored -> new LinkedHashSet<>()).add(contract.from());
            }
        }
        legacyCandidates.forEach((target, candidates) -> {
            if (candidates.size() > 1) {
                awaitingDecision.add(target);
                awaitingDecision.addAll(candidates);
            }
        });
        List<Integer> deterministic = ready.stream().filter(id -> !awaitingDecision.contains(id)).toList();
        Map<Integer, InterpretationPlan.Step> steps = state.plan().steps().stream()
            .collect(Collectors.toMap(InterpretationPlan.Step::id, step -> step));
        DagDecision decision = deterministicReadyDecision(state.plan(), deterministic, steps, completed,
            SemanticBranch.none(), state.decisionCount(), state.sessionId());
        if (decision == null) {
            return new PlanModelArbitrationResult(
                "abort", List.of(), Map.of(), null, "CLINE_DAG_ARBITRATION_REQUIRED");
        }
        if ("final_answer".equals(decision.action()) && state.remainingStepIds().size() != 1) {
            return new PlanModelArbitrationResult("abort", List.of(), Map.of(), null, "DAG_FINAL_ANSWER_NOT_LAST");
        }
        return new PlanModelArbitrationResult(decision.action(), decision.stepIds(),
            Map.of(), decision.finalAnswer(), decision.reason());
    }

    private DagDecision deterministicReadyDecision(InterpretationPlan plan,
                                                    List<Integer> readyStepIds,
                                                    Map<Integer, InterpretationPlan.Step> stepsById,
                                                    Map<Integer, StepExecution> completed,
                                                    SemanticBranch semanticBranch,
                                                    int decisionCount,
                                                    String executionTraceId) {
        if (readyStepIds == null || readyStepIds.isEmpty() || stepsById == null || stepsById.isEmpty()) {
            return null;
        }
        Set<Integer> semanticCandidates = semanticBranch == null
            ? Set.of() : new LinkedHashSet<>(semanticBranch.candidateStepIds());
        List<Integer> deterministicStepIds = readyStepIds.stream()
            .map(stepsById::get)
            .filter(Objects::nonNull)
            .filter(step -> !semanticCandidates.contains(step.id()))
            .filter(step -> semanticBranch == null || !semanticBranch.required()
                || !Objects.equals(step.id(), semanticBranch.targetStepId()))
            .filter(step -> !step.finalAnswerAction() || readyStepIds.size() == 1)
            .filter(step -> !requiresModelTemplateParameterProtocol(step, plan, completed))
            .map(InterpretationPlan.Step::id)
            .toList();
        if (deterministicStepIds.isEmpty()) {
            return null;
        }
        List<Integer> selected = dagDecisionGuard.allowsParallel(plan)
            ? deterministicStepIds : List.of(deterministicStepIds.get(0));
        InterpretationPlan.Step onlyStep = selected.size() == 1 ? stepsById.get(selected.get(0)) : null;
        String action = onlyStep != null && onlyStep.finalAnswerAction()
            ? "final_answer"
            : selected.size() > 1 ? "execute_parallel_steps" : "execute_step";
                log.info("InterpretationPlan Ready-node scheduling: traceId={}, decisionCount={}, action={}, readyStepIds={}, selectedStepIds={}",
            executionTraceId, decisionCount, action, readyStepIds, selected);
        return new DagDecision(
            InterpretationExecutionProtocol.VERSION,
            action,
            selected,
            "Java Runtime selected Ready node(s) deterministically.",
            null,
            mapOf(
                "runtimeDeterministicScheduling", true,
                "readyStepIds", readyStepIds,
                "decisionCount", decisionCount,
                "executionTraceId", executionTraceId
            )
        );
    }

    /**
     * Gives an evidence-backed recovery action precedence over unrelated downstream
     * work. The decision is derived only from the review contract, published tool
     * availability and a material input change; it contains no capability-specific
     * or business-specific rules.
     */
    private DagDecision deterministicEvidenceRecoveryDecision(
        InterpretationPlan plan,
        Set<Integer> remaining,
        Map<Integer, InterpretationPlan.Step> stepsById,
        Map<Integer, StepExecution> completed,
        ExecutionRequest request,
        int decisionCount,
        String executionTraceId
    ) {
        if (plan == null || plan.executionPolicy() == null
            || Integer.valueOf(0).equals(plan.executionPolicy().maxRewriteTimes())
            || completed == null || completed.isEmpty()) {
            return null;
        }
        Set<String> remainingTools = remaining == null ? Set.of() : remaining.stream()
            .map(stepsById::get)
            .filter(Objects::nonNull)
            .filter(InterpretationPlan.Step::mcpToolAction)
            .map(InterpretationPlan.Step::toolName)
            .map(this::toolSemanticKey)
            .filter(value -> !value.isBlank())
            .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> allowedTools = safeList(request == null ? null : request.allowedTools()).stream()
            .map(this::toolSemanticKey)
            .filter(value -> !value.isBlank())
            .collect(Collectors.toCollection(LinkedHashSet::new));
        List<StepExecution> completedInReverseOrder = new ArrayList<>(completed.values());
        java.util.Collections.reverse(completedInReverseOrder);
        Set<String> laterCompletedTools = new LinkedHashSet<>();
        for (StepExecution execution : completedInReverseOrder) {
            if (execution == null) {
                continue;
            }
            Map<String, Object> metadata = execution.metadata() == null
                ? Map.of() : execution.metadata();
            Map<String, Object> evaluation = asStringMap(metadata.get("evidenceEvaluation"));
            boolean expansionRequested = Boolean.TRUE.equals(booleanValue(firstPresent(
                metadata, "shouldExpandQuery", "should_expand_query")))
                || Boolean.TRUE.equals(booleanValue(firstPresent(
                    evaluation, "shouldExpandQuery", "should_expand_query")));
            if (!execution.success() || !expansionRequested
                || !(metadata.get("nextActions") instanceof Iterable<?> actions)) {
                laterCompletedTools.add(toolSemanticKey(execution.toolName()));
                continue;
            }
            for (Object item : actions) {
                Map<String, Object> action = asStringMap(item);
                String requestedTool = stringValue(firstPresent(
                    action, "tool", "toolName", "tool_name"));
                String semanticTool = toolSemanticKey(requestedTool);
                Map<String, Object> inputChanges = asStringMap(firstPresent(
                    action, "input_changes", "inputChanges",
                    "retry_input_changes", "retryInputChanges"));
                if (semanticTool.isBlank() || inputChanges.isEmpty()
                    || laterCompletedTools.contains(semanticTool)
                    || !validRecoveryActionContract(action, request, execution)
                    || (!allowedTools.isEmpty() && !allowedTools.contains(semanticTool))
                    || remainingTools.contains(semanticTool)) {
                    continue;
                }
                log.info("InterpretationPlan prioritized evidence recovery before downstream execution: "
                        + "traceId={}, decisionCount={}, sourceStepId={}, recoveryTool={}, remainingStepIds={}",
                    executionTraceId, decisionCount, execution.stepId(), requestedTool,
                    remaining == null ? List.of() : new ArrayList<>(remaining));
                return new DagDecision(
                    InterpretationExecutionProtocol.VERSION,
                    "rewrite_plan",
                    List.of(),
                    "A completed partial-evidence step supplied an available recovery tool with a material input revision; "
                        + "Runtime must replan before executing unrelated downstream steps.",
                    null,
                    mapOf(
                        "runtimeDeterministicEvidenceRecovery", true,
                        "sourceStepId", execution.stepId(),
                        "recoveryTool", requestedTool,
                        "inputChanges", inputChanges,
                        "decisionCount", decisionCount,
                        "executionTraceId", executionTraceId
                    )
                );
            }
            laterCompletedTools.add(toolSemanticKey(execution.toolName()));
        }
        return null;
    }

    private List<StepExecution> executeWave(List<InterpretationPlan.Step> ready,
                                            ExecutionRequest request,
                                            Map<Integer, StepExecution> completed,
                                            String executionEpoch) {
        if (ready.size() == 1 || !dagDecisionGuard.allowsParallel(request.plan())) {
            return ready.stream()
                .map(step -> executeStep(step, request, completed, executionEpoch))
                .toList();
        }
        List<CompletableFuture<StepExecution>> futures = ready.stream()
            .map(step -> CompletableFuture.supplyAsync(() -> executeStep(step, request, completed, executionEpoch)))
            .toList();
        return futures.stream().map(CompletableFuture::join).toList();
    }

    /**
     * Executes exactly the Ready nodes already admitted by an external deterministic Workflow.
     * Planning and DAG progression remain outside this method; node preparation, parameter
     * binding, template batching and evidence review continue to use the mature runtime logic.
     */
    public List<StepExecution> executeAdmittedWave(ExecutionRequest request,
                                                   List<Integer> admittedStepIds,
                                                   List<StepExecution> completedSteps,
                                                   String executionEpoch) {
        Objects.requireNonNull(request, "request");
        Set<Integer> admitted = admittedStepIds == null ? Set.of()
            : admittedStepIds.stream().filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (admitted.isEmpty()) {
            return List.of();
        }
        Map<Integer, InterpretationPlan.Step> definitions = request.plan().steps().stream()
            .filter(Objects::nonNull)
            .filter(step -> step.id() != null)
            .collect(Collectors.toMap(InterpretationPlan.Step::id, step -> step));
        if (!definitions.keySet().containsAll(admitted)) {
            throw new IllegalArgumentException("Admitted wave contains unknown plan step ids");
        }
        Map<Integer, StepExecution> completed = new LinkedHashMap<>();
        if (completedSteps != null) {
            completedSteps.stream().filter(Objects::nonNull)
                .filter(step -> step.stepId() != null)
                .forEach(step -> completed.put(step.stepId(), step));
        }
        List<InterpretationPlan.Step> selected = admitted.stream().sorted()
            .map(definitions::get).toList();
        return executeWave(selected, request, completed,
            firstText(executionEpoch, executionTraceId(request) + ":external-wave"));
    }

    private StepExecution executeStep(InterpretationPlan.Step step,
                                      ExecutionRequest request,
                                      Map<Integer, StepExecution> completed,
                                      String executionEpoch) {
        if (nodeAttemptStore == null) {
            return executeStepBody(step, request, completed);
        }
        NodeAttemptStore.AttemptSnapshot attempt = nodeAttemptStore.create(
            new NodeAttemptStore.AttemptCommand(
                request.tenantId(), runId(request), executionTraceId(request), request.plan().version(),
                step.id(), stepFingerprint(step), sha256(step.input()), Map.of(
                    "actionType", firstText(step.actionType(), "unknown"),
                    "toolName", firstText(step.toolName(), ""),
                    "executionEpoch", executionEpoch
                )
            )
        );
        try {
            attempt = transitionAttempt(attempt, NodeAttemptStore.State.READY, "dependencies committed", Map.of());
            NodeAttemptStore.LeaseSnapshot lease = null;
            ScheduledFuture<?> heartbeat = null;
            if (nodeAttemptStore.supportsLeases()) {
                String workerId = request.attributes() == null
                    ? RUNTIME_WORKER_ID : firstText(stringValue(request.attributes().get("workerId")), RUNTIME_WORKER_ID);
                long leaseMs = longAttribute(request.attributes(), "nodeLeaseMs", DEFAULT_NODE_LEASE_MS);
                lease = nodeAttemptStore.acquireLease(request.tenantId(), attempt.attemptId(), workerId,
                    Instant.now(), leaseMs);
                NodeAttemptStore.LeaseSnapshot ownedLease = lease;
                heartbeat = LEASE_HEARTBEATS.scheduleAtFixedRate(() -> {
                    try {
                        nodeAttemptStore.heartbeat(request.tenantId(), ownedLease.attemptId(), ownedLease.workerId(),
                            ownedLease.leaseToken(), Instant.now(), leaseMs);
                    } catch (RuntimeException ex) {
                        log.warn("DAG node lease heartbeat rejected. attemptId={} workerId={} error={}",
                            ownedLease.attemptId(), ownedLease.workerId(), ex.getMessage());
                    }
                }, Math.max(250L, leaseMs / 3), Math.max(250L, leaseMs / 3), TimeUnit.MILLISECONDS);
            }
            attempt = transitionAttempt(attempt, NodeAttemptStore.State.RUNNING, "node execution started", Map.of());
            StepExecution execution;
            try {
                execution = executeStepBody(step, request, completed);
            } finally {
                if (heartbeat != null) {
                    heartbeat.cancel(false);
                }
            }
            if (!execution.success()) {
                attempt = transitionAttempt(attempt, NodeAttemptStore.State.FAILED,
                    firstText(execution.errorMessage(), "node execution failed"), Map.of());
                return withAttemptMetadata(execution, attempt, NodeAttemptStore.State.FAILED);
            }
            if (lease != null) {
                nodeAttemptStore.heartbeat(request.tenantId(), lease.attemptId(), lease.workerId(),
                    lease.leaseToken(), Instant.now(), longAttribute(request.attributes(), "nodeLeaseMs", DEFAULT_NODE_LEASE_MS));
            }
            attempt = transitionAttempt(attempt, NodeAttemptStore.State.PREPARED,
                "node result validated; awaiting commit barrier", mapOf(
                    "resultFingerprint", resultFingerprint(execution),
                    "executionEpoch", executionEpoch
                ));
            return withAttemptMetadata(execution, attempt, NodeAttemptStore.State.PREPARED);
        } catch (RuntimeException ex) {
            log.error("DAG node attempt persistence failed. traceId={} stepId={} tool={} errorType={} error={}",
                executionTraceId(request), step.id(), step.toolName(), ex.getClass().getName(),
                ex.getMessage(), ex);
            try {
                if (attempt != null && !attempt.state().terminal()) {
                    transitionAttempt(attempt, NodeAttemptStore.State.FAILED,
                        firstText(ex.getMessage(), ex.getClass().getSimpleName()), Map.of());
                }
            } catch (RuntimeException persistenceFailure) {
                ex.addSuppressed(persistenceFailure);
            }
            return new StepExecution(
                step.id(), step.actionType(), step.toolName(), false, null,
                "NODE_ATTEMPT_PERSISTENCE_FAILED: " + firstText(ex.getMessage(), ex.getClass().getSimpleName()),
                null, null, 0L, Map.of("nodeAttemptState", "FAILED")
            );
        }
    }

    private long longAttribute(Map<String, Object> attributes, String name, long fallback) {
        if (attributes == null || attributes.get(name) == null) {
            return fallback;
        }
        try {
            return Math.max(1000L, Long.parseLong(String.valueOf(attributes.get(name))));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private NodeAttemptStore.AttemptSnapshot transitionAttempt(NodeAttemptStore.AttemptSnapshot attempt,
                                                               NodeAttemptStore.State target,
                                                               String reason,
                                                               Map<String, Object> metadata) {
        return nodeAttemptStore.transition(
            attempt.tenantId(), attempt.attemptId(), attempt.state(), target, reason, metadata);
    }

    private StepExecution withAttemptMetadata(StepExecution execution,
                                              NodeAttemptStore.AttemptSnapshot attempt,
                                              NodeAttemptStore.State state) {
        Map<String, Object> metadata = new LinkedHashMap<>(execution.metadata());
        metadata.put("nodeAttemptId", attempt.attemptId());
        metadata.put("nodeAttemptNumber", attempt.attemptNumber());
        metadata.put("nodeAttemptState", state.name());
        metadata.put("nodeAttemptRevision", attempt.revision());
        metadata.entrySet().removeIf(entry -> entry.getKey() == null || entry.getValue() == null);
        return execution.withMetadata(Map.copyOf(metadata), execution.durationMs());
    }

    private List<StepExecution> commitPreparedWave(List<StepExecution> waveResults,
                                                   ExecutionRequest request,
                                                   String executionEpoch) {
        if (nodeAttemptStore == null || waveResults == null || waveResults.isEmpty()) {
            return waveResults;
        }
        List<String> attemptIds = waveResults.stream()
            .map(step -> stringValue(step.metadata().get("nodeAttemptId")))
            .filter(value -> value != null && !value.isBlank())
            .toList();
        if (attemptIds.size() != waveResults.size()) {
            return rejectPreparedWave(waveResults, request, executionEpoch,
                "commit barrier is missing a required Attempt identity");
        }
        try {
            NodeAttemptStore.BarrierResult barrier = nodeAttemptStore.commitBarrier(
                new NodeAttemptStore.BarrierCommand(
                    request.tenantId(), runId(request), executionEpoch, attemptIds,
                    Map.of("requiredNodeCount", waveResults.size())
                )
            );
            if (barrier == null || !barrier.committed() || barrier.attempts().size() != waveResults.size()) {
                throw new IllegalStateException("Commit barrier did not commit every required node");
            }
            Map<String, NodeAttemptStore.AttemptSnapshot> committed = barrier.attempts().stream()
                .collect(Collectors.toMap(NodeAttemptStore.AttemptSnapshot::attemptId, value -> value));
            return waveResults.stream().map(execution -> {
                String attemptId = stringValue(execution.metadata().get("nodeAttemptId"));
                NodeAttemptStore.AttemptSnapshot snapshot = committed.get(attemptId);
                if (snapshot == null || snapshot.state() != NodeAttemptStore.State.COMMITTED) {
                    throw new IllegalStateException("Commit barrier returned an incomplete Attempt set");
                }
                Map<String, Object> metadata = new LinkedHashMap<>(execution.metadata());
                metadata.put("nodeAttemptState", NodeAttemptStore.State.COMMITTED.name());
                metadata.put("nodeAttemptRevision", snapshot.revision());
                metadata.put("executionEpoch", executionEpoch);
                metadata.put("commitBarrier", "SATISFIED");
                metadata.put("committedEvidence", true);
                return execution.withMetadata(Map.copyOf(metadata), execution.durationMs());
            }).toList();
        } catch (RuntimeException ex) {
            log.error("DAG commit barrier failed. traceId={} epoch={} attemptIds={} error={}",
                executionTraceId(request), executionEpoch, attemptIds, ex.getMessage());
            return rejectPreparedWave(waveResults, request, executionEpoch,
                "commit barrier failed: " + firstText(ex.getMessage(), ex.getClass().getSimpleName()));
        }
    }

    private List<StepExecution> rejectPreparedWave(List<StepExecution> waveResults,
                                                   ExecutionRequest request,
                                                   String executionEpoch,
                                                   String reason) {
        if (waveResults == null || waveResults.isEmpty()) {
            return List.of();
        }
        return waveResults.stream().map(execution -> {
            if (!execution.success() || nodeAttemptStore == null
                || !NodeAttemptStore.State.PREPARED.name().equals(
                    stringValue(execution.metadata().get("nodeAttemptState")))) {
                return execution;
            }
            String attemptId = stringValue(execution.metadata().get("nodeAttemptId"));
            long revision = longValue(execution.metadata().get("nodeAttemptRevision"), 0L);
            try {
                NodeAttemptStore.AttemptSnapshot failed = nodeAttemptStore.transition(
                    request.tenantId(), attemptId, NodeAttemptStore.State.PREPARED,
                    NodeAttemptStore.State.FAILED, reason, Map.of(
                        "executionEpoch", executionEpoch,
                        "commitBarrier", "REJECTED"
                    ));
                revision = failed.revision();
            } catch (RuntimeException ex) {
                log.error("Failed to reject prepared node Attempt. attemptId={} epoch={} error={}",
                    attemptId, executionEpoch, ex.getMessage());
            }
            Map<String, Object> metadata = new LinkedHashMap<>(execution.metadata());
            metadata.put("nodeAttemptState", NodeAttemptStore.State.FAILED.name());
            metadata.put("nodeAttemptRevision", revision);
            metadata.put("executionEpoch", executionEpoch);
            metadata.put("commitBarrier", "REJECTED");
            metadata.put("committedEvidence", false);
            metadata.put("discardedResultFingerprint", resultFingerprint(execution));
            return new StepExecution(
                execution.stepId(), execution.actionType(), execution.toolName(), false,
                null, "COMMIT_BARRIER_REJECTED: " + reason, null, null,
                execution.durationMs(), Map.copyOf(metadata)
            );
        }).toList();
    }

    private void replaceWaveResults(List<StepExecution> executions,
                                    Map<Integer, StepExecution> completed,
                                    List<StepExecution> waveResults) {
        if (waveResults == null) {
            return;
        }
        for (StepExecution replacement : waveResults) {
            completed.put(replacement.stepId(), replacement);
            for (int index = executions.size() - 1; index >= 0; index--) {
                if (Objects.equals(executions.get(index).stepId(), replacement.stepId())) {
                    executions.set(index, replacement);
                    break;
                }
            }
        }
    }

    private ToolRuntimeExecution executePlanTool(InterpretationPlan.Step step,
                                                 ExecutionRequest request,
                                                 String invocationRole,
                                                 ToolRuntimeRequest toolRequest) {
        String role = firstText(invocationRole, "PRIMARY");
        String invocationFingerprint = sha256(mapOf(
            "schemaVersion", PlanToolExecutionCommand.SCHEMA_VERSION,
            "planExecutionScope", planExecutionScope(request),
            "workflowExecutionAttempt", workflowExecutionAttempt(request),
            "stepId", step == null ? null : step.id(),
            "invocationRole", role,
            "toolName", toolRequest == null ? null : toolRequest.getToolName(),
            "parameters", toolRequest == null || toolRequest.getToolInput() == null
                ? Map.of() : toolRequest.getToolInput().getParameters()
        ));
        String stableRunId = firstText(
            runId(request), firstText(request == null ? null : request.requestId(), "unscoped"));
        String idempotencyKey = stableRunId + ":" + planExecutionScope(request)
            + ":step:" + (step == null ? "unknown" : step.id())
            + ":" + role.toLowerCase(Locale.ROOT) + ":" + invocationFingerprint;
        Map<String, Object> attributes = new LinkedHashMap<>(
            toolRequest.getAttributes() == null ? Map.of() : toolRequest.getAttributes());
        attributes.put("planToolExecutionSchemaVersion", PlanToolExecutionCommand.SCHEMA_VERSION);
        attributes.put("planToolInvocationRole", role);
        attributes.put("planToolStepId", step == null ? null : step.id());
        attributes.put("planToolInvocationFingerprint", invocationFingerprint);
        attributes.put("planToolIdempotencyKey", idempotencyKey);
        attributes.put("planExecutionScope", planExecutionScope(request));
        attributes.put("workflowExecutionAttempt", workflowExecutionAttempt(request));
        // Existing protocol attributes may deliberately carry null to represent an unresolved
        // optional binding. Preserve that semantic while still preventing adapter mutation.
        toolRequest.setAttributes(Collections.unmodifiableMap(new LinkedHashMap<>(attributes)));
        return toolExecutionPort.execute(new PlanToolExecutionCommand(
            PlanToolExecutionCommand.SCHEMA_VERSION,
            stableRunId,
            planExecutionScope(request),
            normalizedWorkflowExecutionAttempt(workflowExecutionAttempt(request)),
            step == null ? null : step.id(),
            role,
            invocationFingerprint,
            idempotencyKey,
            toolRequest
        ));
    }

    private StepExecution templateDiscoveryContinuation(List<StepExecution> executions) {
        if (executions == null) return null;
        return executions.stream()
            .filter(Objects::nonNull)
            .filter(StepExecution::success)
            .filter(execution -> execution.metadata() != null)
            .filter(execution -> Boolean.TRUE.equals(
                execution.metadata().get("templateDiscoveryContinuationRequired")))
            .findFirst()
            .orElse(null);
    }

    private void copyMetadataValue(Map<String, Object> source,
                                   Map<String, Object> target,
                                   String key) {
        if (source != null && source.get(key) != null) {
            target.put(key, source.get(key));
        }
    }

    private Map<String, Object> preflightPlanResources(InterpretationPlan plan,
                                                       InterpretationPlan sourcePlan,
                                                       ExecutionRequest request) {
        Map<String, Object> snapshots = new LinkedHashMap<>();
        List<Map<String, Object>> audits = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();
        boolean deferred = false;
        boolean registryRefreshed = false;
        List<InterpretationPlan.Step> resourceSteps = plan == null
            ? List.of()
            : plan.steps().stream()
                .filter(Objects::nonNull)
                .filter(InterpretationPlan.Step::mcpToolAction)
                .toList();
        if (!resourceSteps.isEmpty()) {
            try {
                registryRefreshed = toolRuntimeService != null
                    && toolRuntimeService.refreshMcpContractsForPlanPreflight();
            } catch (RuntimeException refreshFailure) {
                failures.add(mapOf(
                    "errorCode", "MCP_PREFLIGHT_REFRESH_FAILED",
                    "message", firstText(refreshFailure.getMessage(), refreshFailure.getClass().getSimpleName())
                ));
            }
        }
        for (InterpretationPlan.Step step : resourceSteps) {
            if (step.id() == null) continue;
            ToolMetadata metadata = request == null || request.toolRegistry() == null
                ? null : request.toolRegistry().getToolMetadata(step.toolName());
            if (metadata == null) {
                failures.add(mapOf("stepId", step.id(), "toolName", step.toolName(),
                    "errorCode", "RESOURCE_TOOL_CONTRACT_MISSING"));
                continue;
            }
            Map<String, Object> snapshot = toolContractSnapshot(step.toolName(), metadata);
            snapshots.put(String.valueOf(step.id()), snapshot);
            String templateId = sourcePlan == null ? null : sourcePlan.steps().stream()
                .filter(candidate -> candidate != null && Objects.equals(candidate.id(), step.id()))
                .findFirst()
                .map(candidate -> canonicalTemplateId(firstValueAtAnyPath(candidate.input(),
                    "$.templateId", "$.template_id", "$.template")))
                .orElse(null);
            McpContractAuditReport audit = toolRuntimeService == null ? null
                : toolRuntimeService.preflightMcpContract(step.toolName(), templateId);
            if (audit == null) {
                deferred = true;
                audits.add(mapOf("stepId", step.id(), "toolName", step.toolName(),
                    "status", "DEFERRED_NON_MCP_OR_KERNEL_UNAVAILABLE", "snapshot", snapshot));
            } else {
                audits.add(mapOf("stepId", step.id(), "toolName", step.toolName(),
                    "templateId", templateId, "status", audit.compliant() ? "PASSED" : "REJECTED",
                    "audit", audit, "snapshot", snapshot));
                if (!audit.compliant()) {
                    failures.add(mapOf("stepId", step.id(), "toolName", step.toolName(),
                        "templateId", templateId, "errorCode", "MCP_CONTRACT_PREFLIGHT_FAILED",
                        "findingCodes", audit.findings().stream().map(finding -> finding.code()).distinct().toList()));
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", "plan_resource_preflight.v1");
        result.put("valid", failures.isEmpty());
        result.put("status", failures.isEmpty() ? (deferred ? "PASSED_WITH_DEFERRED_LOCAL_CHECKS" : "PASSED") : "REJECTED");
        result.put("snapshottedAt", Instant.now().toString());
        result.put("registryRefreshBarrierApplied", registryRefreshed);
        result.put("snapshots", snapshots);
        result.put("audits", audits);
        result.put("failures", failures);
        return Map.copyOf(result);
    }

    private Map<String, Object> toolContractSnapshot(String toolName, ToolMetadata metadata) {
        Map<String, Object> extra = metadata == null || metadata.getMetadata() == null
            ? Map.of() : metadata.getMetadata();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("toolName", toolName);
        putSnapshotValue(snapshot, "serviceId", extra.get("serviceId"));
        // Cross-layer pinning may use only identifiers published by both ToolRegistry and
        // McpToolDescriptor. The local ToolMetadata version/fingerprint remains guarded by
        // validatePinnedResourceSnapshot and must not masquerade as a child-template version.
        // These values cross the ToolRegistry/McpToolDescriptor boundary, so they must
        // remain in the workflow-contract namespace. Generic contractVersion/contentHash
        // fields describe different resources and are intentionally not interchangeable.
        putSnapshotValue(snapshot, "toolContractVersion", extra.get("workflowContractVersion"));
        putSnapshotValue(snapshot, "toolContractHash", extra.get("workflowContractChecksum"));
        snapshot.put("contractFingerprint", sha256(mapOf(
            "toolName", toolName,
            "version", metadata == null ? null : metadata.getVersion(),
            "parameters", metadata == null ? List.of() : metadata.getParameters(),
            "governance", metadata == null ? Map.of() : mapOf(
                "riskLevel", metadata.getRiskLevel(), "operationType", metadata.getOperationType(),
                "runtimeLevel", metadata.getRuntimeLevel(), "confirmation", metadata.getConfirmation()),
            "metadata", extra
        )));
        return Map.copyOf(snapshot);
    }

    private void putSnapshotValue(Map<String, Object> target, String key, Object value) {
        if (value != null && !String.valueOf(value).isBlank()) target.put(key, String.valueOf(value).trim());
    }

    private void validatePinnedResourceSnapshot(InterpretationPlan.Step step, ExecutionRequest request) {
        if (step == null || request == null || request.toolRegistry() == null) return;
        Map<String, Object> preflight = asStringMap(request.attributes().get("planResourcePreflight"));
        Map<String, Object> expected = asStringMap(asStringMap(preflight.get("snapshots")).get(String.valueOf(step.id())));
        if (expected.isEmpty()) return;
        ToolMetadata currentMetadata = request.toolRegistry().getToolMetadata(step.toolName());
        Map<String, Object> current = currentMetadata == null ? Map.of()
            : toolContractSnapshot(step.toolName(), currentMetadata);
        if (!Objects.equals(expected.get("contractFingerprint"), current.get("contractFingerprint"))) {
            throw new IllegalStateException("RESOURCE_VERSION_MISMATCH: MCP tool/template contract changed after "
                + "plan preflight for step " + step.id() + " tool " + step.toolName());
        }
    }

    @SuppressWarnings("unchecked")
    private void attachPinnedTemplateSnapshot(InterpretationPlan.Step step,
                                              ExecutionRequest request,
                                              Map<String, Object> input) {
        if (step == null || input == null || !isTemplateExecutionTool(step.toolName())) return;
        Map<String, Object> preflight = asStringMap(request.attributes().get("planResourcePreflight"));
        Map<String, Object> snapshot = asStringMap(
            asStringMap(preflight.get("snapshots")).get(String.valueOf(step.id())));
        attachPinnedTemplateSnapshot(input, snapshot);
        Object callsValue = firstPresent(input, "calls", "toolCalls", "tool_calls");
        if (callsValue instanceof List<?> calls) {
            for (Object callValue : calls) {
                if (!(callValue instanceof Map<?, ?> rawCall)) continue;
                Object arguments = firstPresent((Map<String, Object>) rawCall, "arguments", "input");
                if (arguments instanceof Map<?, ?> rawArguments) {
                    attachPinnedTemplateSnapshot((Map<String, Object>) rawArguments, snapshot);
                }
            }
        }
    }

    private void attachPinnedTemplateSnapshot(Map<String, Object> input, Map<String, Object> snapshot) {
        McpTemplateBindingEvidence.ParseResult parsed = McpTemplateBindingEvidence.parse(
            input.get(McpTemplateBindingEvidence.CONTEXT_KEY));
        if (parsed.invalidReason() != null) {
            throw new IllegalStateException("CONTEXT_PROPAGATION_FAILED: " + parsed.invalidReason());
        }
        if (parsed.evidence().isEmpty()) {
            // Discovery/review may legitimately resolve the template later. The explicit skip
            // marker remains diagnostic evidence; only malformed propagated evidence fails here.
            return;
        }
        McpTemplateBindingEvidence binding = parsed.evidence().orElseThrow();
        String assetId = canonicalTemplateId(firstValueAtAnyPath(input,
            "$.assetId", "$.asset_id", "$.executionContext.assetId", "$.mcpExecutionContext.assetId"));
        McpTemplateBindingEvidence pinned = binding.withToolSnapshot(
            assetId,
            stringValue(snapshot.get("toolContractVersion")),
            stringValue(snapshot.get("toolContractHash"))
        );
        input.put(McpTemplateBindingEvidence.CONTEXT_KEY, pinned.toMap());
    }

    private StepExecution executeStepBody(InterpretationPlan.Step step,
                                          ExecutionRequest request,
                                          Map<Integer, StepExecution> completed) {
        long startedAt = System.currentTimeMillis();
        recordPlanStep(request, step, completed);
        if (step.mcpToolAction()) {
            try {
                validatePinnedResourceSnapshot(step, request);
                assertReviewedTemplateBranchMayExecute(step, request.plan(), completed);
                Map<String, Object> resolvedInput = resolvedStepInput(step, request, completed);
                applyBoundDocumentScope(step, request, resolvedInput);
                Map<String, Object> contextParameterRecovery = new LinkedHashMap<>(
                    asStringMap(resolvedInput.remove(CONTEXT_PARAMETER_RECOVERY_KEY)));
                boolean templateCompletenessRepairApplied = false;
                boolean acquireBeforeReuse = false;
                List<String> templateCompletenessRepairIds = List.of();
                List<Map<String, Object>> templatePreflightTerminalRepairs = List.of();
                Map<String, Object> retrievalGate = new LinkedHashMap<>(
                    asStringMap(resolvedInput.remove(MODEL_RETRIEVAL_GATE_KEY))
                );
                McpToolRouter.RoutingDecision routingDecision = mcpToolRouter.route(
                    step.toolName(),
                    resolvedInput,
                    safeList(request.allowedTools()),
                    request.tenantId(),
                    List.of(),
                    request.toolRegistry() == null ? null : request.toolRegistry().getWorkflowRole(step.toolName()),
                    request.toolRegistry() == null ? null : request.toolRegistry().getToolMetadata(step.toolName())
                );
                if (routingDecision.routed() && !routingDecision.allowed()) {
                    throw new IllegalStateException(routingDecision.errorCode() + ": " + routingDecision.reason());
                }
                String executionToolName = routingDecision.routed() && routingDecision.resolvedToolName() != null
                    ? routingDecision.resolvedToolName()
                    : step.toolName();
                List<String> allowedTools = new ArrayList<>(safeList(request.allowedTools()));
                TemplateExecutorInvocation templateInvocation = diagnosticBatchInvocation(
                    step, request.plan(), completed, resolvedInput, allowedTools, request.toolRegistry()
                );
                if (templateInvocation == null) {
                    templateInvocation = reviewedTemplateBatchInvocation(
                        step, request.plan(), completed, resolvedInput, allowedTools, request.toolRegistry()
                    );
                }
                if (templateInvocation == null) {
                    templateInvocation = templateExecutorInvocation(
                        step,
                        completed,
                        resolvedInput,
                        allowedTools
                    );
                }
                if (templateInvocation != null) {
                    executionToolName = templateInvocation.toolName();
                    resolvedInput = templateInvocation.arguments();
                    retrievalGate = Map.of();
                    if (batchToolInput(resolvedInput)) {
                        templateCompletenessRepairIds = reviewedSelectedTemplateIds(
                            reviewedTemplateSelectionExecution(step, request.plan(), completed));
                        templateCompletenessRepairApplied = templateCompletenessRepairIds.size() >= 2
                            && !declaresBatchTransport(step.input());
                        acquireBeforeReuse = canAcquireBeforeReuse(step, request, completed, executionToolName, resolvedInput);
                        if (!acquireBeforeReuse) {
                            bridgeBatchTemplateInvocations(step, request, completed, resolvedInput);
                            templatePreflightTerminalRepairs = templatePreflightRepairs(resolvedInput);
                        }
                    }
                }
                attachPinnedTemplateSnapshot(step, request, resolvedInput);
                assertNoUnresolvedBindingPlaceholders(resolvedInput);
                log.info("InterpretationPlan step resolved input: traceId={}, stepId={}, tool={}, inputKeys={}",
                    executionTraceId(request),
                    step.id(),
                    executionToolName,
                    resolvedInput.keySet());
                Map<String, Object> stepAttributes = new LinkedHashMap<>(
                    attributesForStep(request, step, completed, resolvedInput, routingDecision));
                stepAttributes.put("dagDependencyIsolation", true);
                stepAttributes.remove("runtimeRequiredPublicationBatch");
                if (batchToolInput(resolvedInput)
                    && runtimeOwnedTemplateBatch(step, request.plan(), completed)) {
                    stepAttributes.put("runtimeOwnedTemplateBatch", true);
                    StepExecution publication = reviewedTemplateSelectionExecution(step, request.plan(), completed);
                    if (templateInvocation != null && publishedSupply(publication)
                            && Boolean.TRUE.equals(firstValueAtAnyPath(publication.output(),
                                "$.publicationScope.completeSupply", "$.data.publicationScope.completeSupply"))) {
                        stepAttributes.put("runtimeRequiredPublicationBatch", true);
                    }
                    if ("PARALLEL_READ_ONLY".equals(String.valueOf(
                        resolvedInput.get("executionMode")))) {
                        stepAttributes.put("runtimeParallelReadOnlyBatchAuthorized", true);
                    }
                }
                if (!templatePreflightTerminalRepairs.isEmpty()) {
                    stepAttributes.put("runtimeOwnedTemplatePreflight", true);
                }
                var toolRequest = ToolRuntimeRequest.builder()
                    .toolName(executionToolName)
                    .runtimeMode("interpretation_plan")
                    .requestId(request.requestId())
                    .conversationId(request.conversationId())
                    .tenantId(request.tenantId())
                    .userId(request.userId())
                    .allowedTools(allowedTools)
                    .toolInput(ToolInput.builder()
                        .requestId(request.requestId())
                        .conversationId(request.conversationId())
                        .userId(request.userId())
                        .parameters(resolvedInput)
                        .build())
                    .attributes(stepAttributes)
                    .build();
                ToolRuntimeExecution execution;
                if (acquireBeforeReuse) {
                    execution = acquireTemplateBatchInOrder(step, request, completed, toolRequest);
                    templatePreflightTerminalRepairs = templatePreflightRepairs(resolvedInput);
                } else {
                    execution = executePlanTool(step, request, "PRIMARY", toolRequest);
                }
                RetrievalQualityGate.Evaluation enhancedQuality = retrievalGate.isEmpty()
                    ? null
                    : RetrievalQualityGate.evaluate(
                        execution == null ? null : execution.output(),
                        retrievalGate
                    );
                RetrievalQualityGate.Evaluation originalQuality = null;
                boolean originalSelected = false;
                if (enhancedQuality != null && !enhancedQuality.sufficient()) {
                    Map<String, Object> originalInput = restoreOriginalRetrievalArguments(
                        resolvedInput, retrievalGate
                    );
                    if (equivalentTemplateRetrievalRequest(executionToolName, resolvedInput, originalInput)) {
                        originalQuality = enhancedQuality;
                        log.info("Retrieval quality gate skipped duplicate fallback traceId={} stepId={} tool={}",
                            executionTraceId(request), step.id(), executionToolName);
                    } else {
                        ToolRuntimeExecution originalExecution = executePlanTool(
                            step, request, "RETRIEVAL_FALLBACK", ToolRuntimeRequest.builder()
                            .toolName(executionToolName)
                            .runtimeMode("interpretation_plan_retrieval_gate_fallback")
                            .requestId(request.requestId())
                            .conversationId(request.conversationId())
                            .tenantId(request.tenantId())
                            .userId(request.userId())
                            .allowedTools(allowedTools)
                            .toolInput(ToolInput.builder()
                                .requestId(request.requestId())
                                .conversationId(request.conversationId())
                                .userId(request.userId())
                                .parameters(originalInput)
                                .build())
                            .attributes(attributesForStep(request, step, completed, originalInput, routingDecision))
                            .build());
                        originalQuality = RetrievalQualityGate.evaluate(
                            originalExecution == null ? null : originalExecution.output(),
                            retrievalGate
                        );
                        originalSelected = RetrievalQualityGate.preferFallback(enhancedQuality, originalQuality);
                        if (originalSelected) {
                            execution = originalExecution;
                            resolvedInput = originalInput;
                        }
                    }
                    log.info("Retrieval quality gate evaluated traceId={} stepId={} tool={} enhancedCount={} originalCount={} selected={}",
                        executionTraceId(request), step.id(), executionToolName,
                        enhancedQuality.resultCount(), originalQuality.resultCount(),
                        originalSelected ? "original" : "enhanced");
                }
                boolean success = execution != null && execution.output() != null && execution.output().isSuccess();
                log.info("InterpretationPlan step tool completed: traceId={}, stepId={}, tool={}, success={}, durationMs={}, errorType={}, outputType={}",
                    executionTraceId(request),
                    step.id(),
                    executionToolName,
                    success,
                    elapsed(startedAt),
                    execution == null || execution.output() == null ? null : execution.output().getExceptionType(),
                    execution == null || execution.output() == null || execution.output().getData()==null ? null : execution.output().getData().getClass().getSimpleName());
                Object rawOutput = execution == null || execution.output() == null
                    ? null
                    : execution.output().getData();
                var parameterGaps = templatePreflightTerminalRepairs.stream()
                    .filter(item -> Set.of("TEMPLATE_PARAMETERS_UNAVAILABLE", "TEMPLATE_PARAMETER_PROTOCOL_REQUIRED",
                        "TEMPLATE_PARAMETER_PROTOCOL_INCOMPLETE").contains(item.get("errorCode"))).toList();
                // An entirely unbound batch has no remote evidence. Preserve its terminal child receipts
                // and let independent acquisitions proceed, just as with a partially successful batch.
                boolean onlyParameterGaps = !parameterGaps.isEmpty() && rawOutput instanceof ToolCallBatchResult batch
                    && batch.summary() != null && batch.summary().total() == parameterGaps.size()
                    && batch.summary().blocked() == parameterGaps.size() && batch.summary().remoteToolInvocations() == 0;
                Object normalizedOutput = DIAGNOSTIC_EVIDENCE_NORMALIZER.normalize(rawOutput);
                Map<String, Object> stepMetadata = new LinkedHashMap<>();
                stepMetadata.put("resolvedInput", new LinkedHashMap<>(resolvedInput));
                if (!parameterGaps.isEmpty()) {
                    stepMetadata.put("missingTemplateData", parameterGaps);
                    stepMetadata.put("partialEvidence", true);
                }
                if (templateCompletenessRepairApplied) {
                    Map<String, Object> repairEvent = Map.of(
                        "contractVersion", dagGovernanceContractVersion(request),
                        "eventKind", "DAG_REPAIR",
                        "eventState", "APPLIED",
                        "repairCode", "TEMPLATE_SET_COMPLETENESS_RESTORED",
                        "stepId", step.id(),
                        "admittedTemplateIds", templateCompletenessRepairIds,
                        "compiledCallCount", templateCompletenessRepairIds.size(),
                        "stopOnFailure", false
                    );
                    stepMetadata.put("eventKind", "DAG_REPAIR");
                    stepMetadata.put("eventState", "APPLIED");
                    stepMetadata.put("repairAttempt", 1);
                    stepMetadata.put("repairEvent", repairEvent);
                    stepMetadata.put("runtimeTemplateCompletenessRepair", repairEvent);
                }
                if (!templatePreflightTerminalRepairs.isEmpty()) {
                    Map<String, Object> repairEvent = Map.of(
                        "contractVersion", dagGovernanceContractVersion(request),
                        "eventKind", "DAG_REPAIR",
                        "eventState", "APPLIED",
                        "repairCode", "TEMPLATE_BATCH_TERMINAL_COVERAGE_APPLIED",
                        "stepId", step.id(),
                        "blockedTemplateCount", templatePreflightTerminalRepairs.size(),
                        "blockedTemplates", templatePreflightTerminalRepairs,
                        "remainingCallsContinued", true
                    );
                    stepMetadata.put("eventKind", "DAG_REPAIR");
                    stepMetadata.put("eventState", "APPLIED");
                    stepMetadata.put("repairAttempt", 1);
                    stepMetadata.put("repairEvent", repairEvent);
                    stepMetadata.put("runtimeTemplatePreflightRepairs",
                        templatePreflightTerminalRepairs);
                }
                if (!contextParameterRecovery.isEmpty()) {
                    Map<String, Object> repairEvent = new LinkedHashMap<>(contextParameterRecovery);
                    repairEvent.put("contractVersion", dagGovernanceContractVersion(request));
                    repairEvent.put("eventKind", "DAG_REPAIR");
                    repairEvent.put("eventState", "APPLIED");
                    repairEvent.put("repairCode", "CONTEXT_PARAMETER_EVIDENCE_APPLIED");
                    repairEvent.put("stepId", step.id());
                    stepMetadata.put("eventKind", "DAG_REPAIR");
                    stepMetadata.put("eventState", "APPLIED");
                    stepMetadata.put("repairAttempt", 1);
                    stepMetadata.put("repairEvent", Map.copyOf(repairEvent));
                    stepMetadata.put("contextParameterRecovery", Map.copyOf(contextParameterRecovery));
                }
                if (enhancedQuality != null) {
                    stepMetadata.put("retrievalQualityGate", RetrievalQualityGate.report(
                        enhancedQuality, originalQuality, originalSelected
                    ));
                }
                if (normalizedOutput != rawOutput) {
                    stepMetadata.put("diagnosticEvidenceNormalized", true);
                    stepMetadata.put("diagnosticEvidenceContractVersion",
                        DiagnosticEvidenceNormalizer.CONTRACT_VERSION);
                    stepMetadata.put("rawOutputType", rawOutput.getClass().getSimpleName());
                }
                // Review/binding payloads may legitimately omit optional values. Map.copyOf
                // rejects nulls and previously converted a successful template binding into an
                // opaque pre-execution failure (NullPointerException with no message).
                stepMetadata.entrySet().removeIf(entry -> entry.getKey() == null || entry.getValue() == null);
                StepExecution result = new StepExecution(
                    step.id(),
                    step.actionType(),
                    executionToolName,
                    success || onlyParameterGaps,
                    normalizedOutput,
                    execution == null || execution.output() == null ? "Tool returned no execution" : execution.output().getErrorMessage(),
                    execution,
                    null,
                    elapsed(startedAt),
                    Map.copyOf(stepMetadata)
                );
                if (result.success() && !onlyParameterGaps) {
                    result = reviewToolResult(request, step, result, completed, startedAt);
                    result = validateStepOutput(request.plan(), step, result, completed, request);
                }
                recordPlanObservation(request, result, execution == null ? null : execution.output());
                return result;
            } catch (MissingPublishedTemplateParameters gap) {
                var metadata = Map.<String, Object>of("templateId", gap.templateId, "reasonCode",
                    "TEMPLATE_PARAMETERS_UNAVAILABLE", "missingParameters", gap.fields);
                var blocked = new ToolCallResult("template-" + step.id(),
                    step.toolName(), gap.templateId, null, "BLOCKED", elapsed(startedAt), null, null, metadata);
                var batch = new ToolCallBatchResult("template-" + step.id(), "SEQUENTIAL", null, null, "FAILED",
                    new ToolCallBatchResult.Summary(1, 0, 0, 1, 0, 0), List.of(blocked));
                var result = new StepExecution(step.id(), step.actionType(), step.toolName(), true, batch,
                    null, null, null, elapsed(startedAt), Map.of("missingTemplateData", List.of(metadata), "partialEvidence", true,
                        "resolvedInput", step.input()));
                recordPlanObservation(request, result, null);
                return result;
            } catch (DeferredPlanToolExecutionException deferred) {
                throw deferred;
            } catch (RuntimeException ex) {
                log.warn("InterpretationPlan step failed before tool execution: traceId={}, stepId={}, tool={}, errorType={}, error={}",
                    executionTraceId(request),
                    step.id(),
                    step.toolName(),
                    ex.getClass().getName(),
                    ex.getMessage(),
                    ex);
                StepExecution result = new StepExecution(
                    step.id(),
                    step.actionType(),
                    step.toolName(),
                    false,
                    null,
                    ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(),
                    null,
                    null,
                    elapsed(startedAt)
                );
                recordPlanObservation(request, result, null);
                return result;
            }
        }
        if (step.finalAnswerAction()) {
            StepExecution result = new StepExecution(
                step.id(),
                step.actionType(),
                step.toolName(),
                true,
                step.input(),
                null,
                null,
                stringValue(firstPresent(step.input(), "answer", "response", "text", "result")),
                elapsed(startedAt)
            );
            result = validateStepOutput(request.plan(), step, result, completed, request);
            recordPlanObservation(request, result, null);
            return result;
        }
        StepExecution result = new StepExecution(
            step.id(),
            step.actionType(),
            step.toolName(),
            true,
            step.input(),
            null,
            null,
            null,
            elapsed(startedAt)
        );
        result = validateStepOutput(request.plan(), step, result, completed, request);
        recordPlanObservation(request, result, null);
        return result;
    }

    private void publishQueryStageResult(AgentStageReview.Session review, ExecutionRequest request, StepExecution step) {
        ToolRuntimeExecution execution = step.toolExecution();
        if (execution != null && "confirmation_required".equals(execution.outcome())) return;
        String section = "acquired-" + step.stepId();
        String attempt = normalizedWorkflowExecutionAttempt(workflowExecutionAttempt(request));
        if (!"0".equals(attempt)) section += "-attempt-" + attempt;
        if (step.metadata().containsKey("missingTemplateData") && execution == null) {
            review.publish(AgentStageReview.Stage.EXPLORE, section + "-missing", "此查询缺少必要参数，已跳过。");
            return;
        }
        if (execution == null) return;
        var batch = templateAcquisitionReceipt(execution);
        boolean visible = visibleQuery(execution.metadata());
        if (batch == null && !visible) return;
        String fallbackTitle = "第 " + step.stepId() + " 项查询";
        String title = visible ? firstText(execution.metadata().getTitle(), fallbackTitle) : fallbackTitle;
        boolean committed = step.success() && (nodeAttemptStore == null
            || Boolean.TRUE.equals(step.metadata().get("committedEvidence")));
        if (!committed) {
            if (!visible) return;
            if (isAssetDiscoveryExecution(step) && "TARGET_NOT_FOUND".equals(step.metadata().get("candidateSelectionErrorCode"))) {
                Integer count = integerValue(step.metadata().get("authorizedAssetCount"));
                String catalog = count != null && count >= 0 ? "已查询 " + count + " 个授权资产" : "已查询授权资产";
                review.publish(AgentStageReview.Stage.EXPLORE, section + "-false", "「" + title + "」"
                    + catalog + "，未匹配到本轮目标，未执行依赖该资产的取数。请核对资产名称及当前助手的授权范围。");
                return;
            }
            review.publish(AgentStageReview.Stage.EXPLORE, section + "-false", "「" + title + "」未返回可用结果。");
            return;
        }
        if (batch != null) {
            if (request.toolRegistry() == null) return;
            for (int index = 0; index < batch.results().size(); index++) {
                var child = batch.results().get(index);
                ToolMetadata tool = request.toolRegistry().getToolMetadata(child.toolName());
                if (tool == null && !Objects.equals(child.toolName(), child.normalizedToolName())) {
                    tool = request.toolRegistry().getToolMetadata(child.normalizedToolName());
                }
                if (!visibleQuery(tool)) continue;
                String childTitle = firstText(child.assetDisplayName(), firstText(tool.getTitle(), title));
                String childSection = section + "-call-" + index;
                if ("SUCCESS".equalsIgnoreCase(child.status()) && child.evidenceUsable()) {
                    publishQueryPreview(review, childSection, childTitle, tool, child.output(), null);
                } else {
                    review.publish(AgentStageReview.Stage.EXPLORE, childSection + "-unavailable",
                        "「" + childTitle + "」未返回可用结果。");
                }
            }
        } else {
            publishQueryPreview(review, section, title, execution.metadata(), step.output(), execution.output());
        }
    }

    private boolean visibleQuery(ToolMetadata tool) {
        return readOperation(tool) && tool.isUserVisible()
            && !ToolDataType.ACTION_EXECUTION.name().equalsIgnoreCase(ToolDataType.declared(tool));
    }

    private void publishQueryPreview(AgentStageReview.Session review, String section, String title,
                                     ToolMetadata tool, Object data, ToolOutput output) {
        boolean documents = ToolDataType.DOCUMENT_SEARCH.name().equalsIgnoreCase(ToolDataType.declared(tool))
            || output != null && output.getMetadata() != null && "DOCUMENT".equalsIgnoreCase(Objects.toString(
                output.getMetadata().get(com.chatchat.common.mcp.service.McpServiceResult.RESULT_KIND_KEY), ""));
        var results = StageQueryProjection.project(title, data, documents);
        if (results.isEmpty()) {
            review.publish(AgentStageReview.Stage.EXPLORE, section + "-true",
                "「" + title + "」已返回，本次没有可预览的记录。");
        }
        for (int index = 0; index < results.size(); index++) {
            review.publishQueryResult(section + "-data-" + index, results.get(index));
        }
    }

    private StepExecution validateStepOutput(InterpretationPlan plan,
                                             InterpretationPlan.Step step,
                                             StepExecution execution,
                                             Map<Integer, StepExecution> completed,
                                             ExecutionRequest request) {
        if (step == null || execution == null || !execution.success()) {
            return execution;
        }
        List<String> violations = new ArrayList<>();
        InterpretationPlan.OutputContract outputContract = step.outputContract();
        if (outputContract != null && outputContract.type() != null && !outputContract.type().isBlank()) {
            String expectedType = outputContract.type().trim().toLowerCase(Locale.ROOT);
            if (!matchesOutputContractType(expectedType, execution.output())) {
                violations.add("output_contract expected " + expectedType + " but was "
                    + outputTypeName(execution.output()));
            }
        }
        InterpretationPlan.Validation validation = step.validation();
        boolean required = validation != null && Boolean.TRUE.equals(validation.required());
        String rule = validation == null || validation.rule() == null
            ? ""
            : validation.rule().trim().toLowerCase(Locale.ROOT);
        if (required && execution.output() == null) {
            violations.add("validation.required output is missing");
        }
        if ("non_empty".equals(rule) && isEmptyOutput(execution.output())) {
            violations.add("validation.non_empty output is empty");
        }
        if ("confidence_threshold".equals(rule)) {
            Double actual = outputConfidence(execution.output());
            double threshold = validation.threshold() == null ? 0.0 : validation.threshold();
            if (actual == null || actual < threshold) {
                violations.add("validation.confidence_threshold expected >= " + threshold
                    + " but was " + (actual == null ? "missing" : actual));
            }
        }
        List<Map<String, Object>> deterministicContractRepairs = new ArrayList<>();
        if (plan != null && plan.plan() != null && plan.plan().edgeContracts() != null) {
            Map<Integer, StepExecution> validationState = new LinkedHashMap<>(
                completed == null ? Map.of() : completed);
            if (step.id() != null) {
                validationState.put(step.id(), execution);
            }
            for (InterpretationPlan.EdgeContract contract : plan.plan().edgeContracts()) {
                if (contract == null || !Objects.equals(step.id(), contract.from())) {
                    continue;
                }
                if (EDGE_CONTRACT_VALIDATOR.indexedEdgeTargetsFinalAnswer(plan, contract)) {
                    continue;
                }
                if (runtimeOwnsDiagnosticTemplateTransport(
                    plan, contract.from(), contract.to(), contract.field(), validationState
                )) {
                    continue;
                }
                Object outputValue = EDGE_CONTRACT_VALIDATOR.contractValue(
                    execution, contract.field(), edgeContractSemantics());
                PlanEdgeContractValidator.ContractCheck check = EDGE_CONTRACT_VALIDATOR.check(
                    contract, execution, request, edgeContractSemantics());
                if (!check.success()) {
                    violations.add(check.message());
                } else if (outputValue == null && EDGE_CONTRACT_VALIDATOR.environmentContractField(contract.field())
                    && EDGE_CONTRACT_VALIDATOR.environmentContractValue(
                        execution, request, contract.from(), edgeContractSemantics()) != null) {
                    deterministicContractRepairs.add(Map.of(
                        "repairCode", "AGENT_ENVIRONMENT_CONTEXT_APPLIED",
                        "field", contract.field(),
                        "value", EDGE_CONTRACT_VALIDATOR.environmentContractValue(
                            execution, request, contract.from(), edgeContractSemantics()),
                        "sourceStepId", contract.from(),
                        "targetStepId", contract.to()
                    ));
                }
            }
        }
        if (violations.isEmpty()) {
            if (!deterministicContractRepairs.isEmpty()) {
                Map<String, Object> metadata = new LinkedHashMap<>(execution.metadata());
                Map<String, Object> repairEvent = Map.of(
                    "contractVersion", dagGovernanceContractVersion(request),
                    "eventKind", "DAG_REPAIR",
                    "eventState", "APPLIED",
                    "repairCode", "AGENT_ENVIRONMENT_CONTEXT_APPLIED",
                    "stepId", step.id(),
                    "repairs", List.copyOf(deterministicContractRepairs)
                );
                metadata.put("eventKind", "DAG_REPAIR");
                metadata.put("eventState", "APPLIED");
                metadata.put("repairAttempt", 1);
                metadata.put("repairEvent", repairEvent);
                metadata.put("deterministicContractRepairs", List.copyOf(deterministicContractRepairs));
                return execution.withMetadata(metadata, execution.durationMs());
            }
            return execution;
        }
        Map<String, Object> metadata = new LinkedHashMap<>(
            execution.metadata() == null ? Map.of() : execution.metadata()
        );
        metadata.put("outputContractValidated", true);
        metadata.put("outputContractSatisfied", false);
        metadata.put("outputContractViolations", List.copyOf(violations));
        metadata.put("repairable", true);
        metadata.put("repairAction",
            DiagnosticRunStateMachine.RecoveryAction.REWRITE_PLAN.wireValue());
        return new StepExecution(
            execution.stepId(),
            execution.actionType(),
            execution.toolName(),
            false,
            execution.output(),
            DiagnosticRunStateMachine.FailureCode.STEP_OUTPUT_CONTRACT_FAILED.message(
                String.join("; ", violations)),
            execution.toolExecution(),
            execution.finalAnswer(),
            execution.durationMs(),
            Map.copyOf(metadata)
        );
    }

    private boolean matchesOutputContractType(String expectedType, Object output) {
        if (output == null) {
            return false;
        }
        return switch (expectedType) {
            case "object", "map" -> output instanceof Map<?, ?>;
            case "array", "list" -> output instanceof Iterable<?> || output.getClass().isArray();
            case "string" -> output instanceof CharSequence || output instanceof Character;
            case "number" -> output instanceof Number;
            case "integer" -> output instanceof Byte
                || output instanceof Short
                || output instanceof Integer
                || output instanceof Long
                || output instanceof java.math.BigInteger;
            case "boolean" -> output instanceof Boolean;
            case "json" -> output instanceof Map<?, ?> || output instanceof List<?>;
            // Structured tool results are rendered as JSON text when they are supplied to
            // the model. Keep the original value for evidence/citation extraction, but
            // treat JSON-compatible containers as satisfying a textual consumption
            // contract instead of rejecting successful MCP calls solely by Java type.
            case "text" -> output instanceof CharSequence
                || output instanceof Map<?, ?>
                || output instanceof Iterable<?>
                || output.getClass().isArray();
            case "table" -> output instanceof Iterable<?> || output instanceof Map<?, ?>
                || output.getClass().isArray();
            case "stream" -> output instanceof Iterable<?>
                || output instanceof java.util.stream.BaseStream<?, ?>;
            default -> false;
        };
    }

    private String outputTypeName(Object output) {
        return output == null ? "missing" : output.getClass().getSimpleName();
    }

    private boolean isEmptyOutput(Object output) {
        if (output == null) {
            return true;
        }
        if (output instanceof CharSequence text) {
            return text.toString().isBlank();
        }
        if (output instanceof Map<?, ?> map) {
            return map.isEmpty();
        }
        if (output instanceof java.util.Collection<?> collection) {
            return collection.isEmpty();
        }
        if (output.getClass().isArray()) {
            return java.lang.reflect.Array.getLength(output) == 0;
        }
        return false;
    }

    private Double outputConfidence(Object output) {
        if (!(output instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Object> values = new LinkedHashMap<>();
        map.forEach((key, value) -> {
            if (key != null) {
                values.put(String.valueOf(key), value);
            }
        });
        Object value = firstPresent(values, "confidence", "score", "probability");
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return value == null ? null : Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void recordPlanStep(ExecutionRequest request,
                                InterpretationPlan.Step step,
                                Map<Integer, StepExecution> completed) {
        String runId = runId(request);
        if (!journalWritesEnabled || runStore == null || runId == null || runId.isBlank()
            || step == null || step.id() == null) {
            return;
        }
        Map<String, Object> executionPlan = new LinkedHashMap<>();
        executionPlan.put("workflow", "interpretation_plan");
        executionPlan.put("protocolVersion", InterpretationExecutionProtocol.VERSION);
        executionPlan.put("executionTraceId", executionTraceId(request));
        executionPlan.put("workflowExecutionAttempt", workflowExecutionAttempt(request));
        executionPlan.put("planExecutionScope", planExecutionScope(request));
        executionPlan.put("evidenceIteration", evidenceIteration(request));
        executionPlan.put("interpretationPlanStepId", step.id());
        executionPlan.put("actionType", step.actionType());
        executionPlan.put("tool", step.toolName());
        executionPlan.put("dependsOn", step.dependsOn() == null ? List.of() : step.dependsOn());
        executionPlan.put("completedPlanStepIds", new ArrayList<>(completed.keySet()));
        runStore.recordStep(runId, AgentRunStep.builder()
            .step(step.id())
            .action(step.actionType())
            .toolName(step.toolName())
            .resolvedToolName(step.toolName())
            .reason("InterpretationPlan step " + step.id())
            .executionPlan(executionPlan)
            .plannedAt(System.currentTimeMillis())
            .observationCount(completed.size())
            .build());
    }

    private void recordPlanObservation(ExecutionRequest request,
                                       StepExecution step,
                                       ToolOutput output) {
        String runId = runId(request);
        if (!journalWritesEnabled || runStore == null || runId == null || runId.isBlank()
            || step == null || step.stepId() == null) {
            return;
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("structuredRuntimeObservation", true);
        metadata.put("workflow", "interpretation_plan");
        metadata.put("protocolVersion", InterpretationExecutionProtocol.VERSION);
        metadata.put("executionTraceId", executionTraceId(request));
        metadata.put("workflowExecutionAttempt", workflowExecutionAttempt(request));
        metadata.put("planExecutionScope", planExecutionScope(request));
        metadata.put("evidenceIteration", evidenceIteration(request));
        metadata.put("lifecyclePhase", "observation");
        metadata.put("interpretationPlanStepId", step.stepId());
        metadata.put("evidenceId", evidenceId(request, step));
        metadata.put("interpretationPlanActionType", step.actionType());
        metadata.put("toolName", step.toolName());
        InterpretationPlan.Step definition = request.plan().steps().stream()
            .filter(candidate -> candidate != null && Objects.equals(candidate.id(), step.stepId()))
            .findFirst()
            .orElse(null);
        if (definition != null) {
            metadata.put("planStepDefinitionFingerprint", stepFingerprint(definition));
        }
        metadata.put("success", step.success());
        metadata.put("durationMs", step.durationMs());
        metadata.put("type", step.success() ? "tool" : "tool_failure");
        if (step.errorMessage() != null && !step.errorMessage().isBlank()) {
            metadata.put("errorMessage", step.errorMessage());
        }
        metadata.putAll(step.metadata() == null ? Map.of() : step.metadata());
        if (step.output() != null) {
            metadata.put("stepOutput", step.output());
        }
        if (output != null && output.getExecutionTimeMs() != null) {
            metadata.put("toolExecutionTimeMs", output.getExecutionTimeMs());
        }
        runStore.recordObservation(runId, AgentObservation.builder()
            .type(step.success() ? "tool" : "tool_failure")
            .source(step.toolName() == null || step.toolName().isBlank() ? step.actionType() : step.toolName())
            .content(planStepObservation(step))
            .metadata(metadata)
            .build());
    }

    private Object workflowExecutionAttempt(ExecutionRequest request) {
        return request == null || request.attributes() == null
            ? 0
            : request.attributes().getOrDefault("workflowExecutionAttempt", 0);
    }

    /** Stable task/plan-attempt key used to isolate rewritten DAG state and evidence. */
    private String planExecutionScope(ExecutionRequest request) {
        String taskId = runId(request);
        if (taskId == null || taskId.isBlank()) {
            taskId = request == null || request.requestId() == null || request.requestId().isBlank()
                ? "unscoped"
                : request.requestId();
        }
        return taskId + "::attempt:" + String.valueOf(workflowExecutionAttempt(request));
    }

    private int evidenceIteration(ExecutionRequest request) {
        Object value = workflowExecutionAttempt(request);
        if (value instanceof Number number) {
            return Math.max(1, number.intValue() + 1);
        }
        String text = String.valueOf(value);
        int separator = text.indexOf('.');
        if (separator > 0) {
            text = text.substring(0, separator);
        }
        try {
            return Math.max(1, Integer.parseInt(text) + 1);
        } catch (NumberFormatException ignored) {
            return 1;
        }
    }

    private String evidenceId(ExecutionRequest request, StepExecution step) {
        return "iteration:" + evidenceIteration(request)
            + ":step:" + step.stepId()
            + ":tool:" + (step.toolName() == null ? step.actionType() : step.toolName());
    }

    private void recordStateUpdate(ExecutionRequest request,
                                   Map<Integer, StepExecution> completed,
                                   Set<Integer> remaining,
                                   List<StepExecution> waveResults,
                                   StepExecution failed) {
        String runId = runId(request);
        if (!journalWritesEnabled || runStore == null || runId == null || runId.isBlank()) {
            return;
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("structuredRuntimeObservation", true);
        metadata.put("workflow", "interpretation_plan");
        metadata.put("protocolVersion", InterpretationExecutionProtocol.VERSION);
        metadata.put("executionTraceId", executionTraceId(request));
        metadata.put("workflowExecutionAttempt", workflowExecutionAttempt(request));
        metadata.put("planExecutionScope", planExecutionScope(request));
        metadata.put("lifecyclePhase", "state_update");
        metadata.put("completedPlanStepIds", new ArrayList<>(completed.keySet()));
        metadata.put("remainingPlanStepIds", new ArrayList<>(remaining));
        metadata.put("waveStepIds", waveResults == null ? List.of() : waveResults.stream()
            .map(StepExecution::stepId)
            .toList());
        metadata.put("failedStepId", failed == null ? null : failed.stepId());
        runStore.recordObservation(runId, AgentObservation.builder()
            .type(failed == null ? "state_update" : "state_update_failed")
            .source("interpretation_plan_state")
            .content(failed == null
                ? "InterpretationPlan state updated after completed wave."
                : "InterpretationPlan state updated after failed wave.")
            .metadata(metadata)
            .build());
    }

    private String planStepObservation(StepExecution step) {
        String name = step.toolName() == null || step.toolName().isBlank() ? step.actionType() : step.toolName();
        if (step.success()) {
            return "InterpretationPlan step " + step.stepId() + " " + name + " completed.";
        }
        return "InterpretationPlan step " + step.stepId() + " " + name + " failed: "
            + (step.errorMessage() == null || step.errorMessage().isBlank() ? "unknown error" : step.errorMessage());
    }

    private InterpretationPlanEventState eventState(String runId,
                                                    Set<Integer> fallbackCompletedStepIds,
                                                    ExecutionRequest request) {
        if (runStore == null || runId == null || runId.isBlank()) {
            return new InterpretationPlanEventState(
                fallbackCompletedStepIds == null ? Set.of() : new LinkedHashSet<>(fallbackCompletedStepIds),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of()
            );
        }
        return InterpretationPlanEventState.from(
            runStore.events(runId), fallbackCompletedStepIds,
            workflowExecutionAttempt(request), planExecutionScope(request));
    }

    private Map<String, Object> attributesForStep(ExecutionRequest request,
                                                  InterpretationPlan.Step step,
                                                  Map<Integer, StepExecution> completed,
                                                  Map<String, Object> resolvedInput,
                                                  McpToolRouter.RoutingDecision routingDecision) {
        Map<String, Object> attributes = new LinkedHashMap<>(request.attributes() == null ? Map.of() : request.attributes());
        attributes.put("interpretationPlanVersion", request.plan().version());
        attributes.put("interpretationPlanStepId", step.id());
        attributes.put("interpretationPlanActionType", step.actionType());
        attributes.put("planExecutionScope", planExecutionScope(request));
        Map<String, Object> executionPlan = new LinkedHashMap<>();
        executionPlan.put("workflow", "interpretation_plan");
        executionPlan.put("intent", request.plan().intent() == null ? "" : request.plan().intent().goal());
        executionPlan.put("tool", routingDecision != null && routingDecision.resolvedToolName() != null
            ? routingDecision.resolvedToolName()
            : step.toolName());
        executionPlan.put("requestedTool", step.toolName());
        // Intent risk is model-authored context, never the authoritative tool execution classification.
        executionPlan.put("intentRiskLevel", request.plan().intent() == null ? "low" : request.plan().intent().riskLevel());
        executionPlan.put("parameters", resolvedInput == null ? Map.of() : resolvedInput);
        executionPlan.put("reason", "InterpretationPlan step " + step.id());
        if (routingDecision != null && routingDecision.routed()) {
            executionPlan.put("toolRouter", routingDecision.metadata());
            attributes.put("toolRouterDecision", routingDecision.metadata());
        }
        attributes.put("executionPlan", executionPlan);
        appendWorkflowTargetContinuity(attributes, request.plan(), step, completed);
        appendDiagnosticBatchAttributes(attributes, request.plan(), step, completed, resolvedInput);
        attributes.put("completedPlanStepIds", new ArrayList<>(completed.keySet()));
        Set<String> completedToolSet = new LinkedHashSet<>();
        Object priorCompletedTools = attributes.get("workflowCompletedTools");
        if (priorCompletedTools instanceof List<?> list) {
            list.stream()
                .filter(Objects::nonNull)
                .map(String::valueOf)
                .filter(tool -> !tool.isBlank())
                .forEach(completedToolSet::add);
        }
        completed.values().stream()
            .filter(this::terminalToolExecutionSucceeded)
            .map(StepExecution::toolName)
            .filter(tool -> tool != null && !tool.isBlank())
            .forEach(completedToolSet::add);
        List<String> completedTools = new ArrayList<>(completedToolSet);
        attributes.put("workflowCompletedTools", completedTools);
        attributes.put("completedTools", completedTools);
        return attributes;
    }

    private void appendWorkflowTargetContinuity(Map<String, Object> attributes,
                                                InterpretationPlan plan,
                                                InterpretationPlan.Step step,
                                                Map<Integer, StepExecution> completed) {
        if (attributes == null || plan == null || step == null || completed == null || completed.isEmpty()) {
            return;
        }
        Map<Integer, InterpretationPlan.Step> stepsById = plan.steps().stream()
            .filter(candidate -> candidate != null && candidate.id() != null)
            .collect(Collectors.toMap(
                InterpretationPlan.Step::id,
                candidate -> candidate,
                (left, ignored) -> left,
                LinkedHashMap::new
            ));
        LinkedHashSet<Integer> ancestors = new LinkedHashSet<>();
        collectAncestorStepIds(step, stepsById, ancestors);
        for (Integer ancestorId : ancestors) {
            StepExecution execution = completed.get(ancestorId);
            if (!terminalToolExecutionSucceeded(execution)) {
                continue;
            }
            String targetRef = workflowTargetRef(asStringMap(execution.metadata().get("resolvedInput")));
            if (targetRef == null || targetRef.isBlank()) {
                continue;
            }
            Map<String, Object> workflowContext = new LinkedHashMap<>(
                asStringMap(attributes.get("workflowContext"))
            );
            workflowContext.putIfAbsent("workflowTargetRef", targetRef);
            attributes.put("workflowContext", workflowContext);
            return;
        }
    }

    private void collectAncestorStepIds(InterpretationPlan.Step step,
                                        Map<Integer, InterpretationPlan.Step> stepsById,
                                        LinkedHashSet<Integer> ancestors) {
        for (Integer dependencyId : safeIntegerList(step == null ? null : step.dependsOn())) {
            if (dependencyId == null || ancestors.contains(dependencyId)) {
                continue;
            }
            InterpretationPlan.Step dependency = stepsById.get(dependencyId);
            if (dependency != null) {
                collectAncestorStepIds(dependency, stepsById, ancestors);
            }
            ancestors.add(dependencyId);
        }
    }

    private String workflowTargetRef(Map<String, Object> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        for (String key : List.of(
            "workflowTargetRef", "targetAssetId", "targetAssetName",
            "assetId", "assetName", "databaseAssetId", "databaseAssetName"
        )) {
            String value = stringValue(values.get(key));
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        for (String nestedKey : List.of(
            "executionContext", "execution_context", "filters", "target",
            "defaultDataAsset", "mcpExecutionContext", "workflowContext"
        )) {
            String nested = workflowTargetRef(asStringMap(values.get(nestedKey)));
            if (nested != null && !nested.isBlank()) {
                return nested;
            }
        }
        return null;
    }

    private boolean terminalToolExecutionSucceeded(StepExecution execution) {
        if (execution == null) {
            return false;
        }
        if (execution.success() && "asset_discovery".equals(execution.metadata().get("localFactCheckEvidenceType"))) {
            return true;
        }
        return execution.toolExecution() != null
            && execution.toolExecution().output() != null
            && execution.toolExecution().output().isSuccess();
    }

    private void appendDiagnosticBatchAttributes(
        Map<String, Object> attributes,
        InterpretationPlan plan,
        InterpretationPlan.Step step,
        Map<Integer, StepExecution> completed,
        Map<String, Object> resolvedInput
    ) {
        if (attributes == null || plan == null || plan.plan() == null
            || plan.plan().diagnosticProfile() == null || step == null || step.id() == null
            || !batchToolInput(resolvedInput)) {
            return;
        }
        List<String> declared = (plan.plan().diagnosticProfile().checks() == null
            ? List.<InterpretationPlan.DiagnosticCheck>of()
            : plan.plan().diagnosticProfile().checks()).stream()
            .filter(Objects::nonNull)
            .filter(check -> !Boolean.FALSE.equals(check.required()))
            .filter(check -> check.stepIds() != null && check.stepIds().contains(step.id()))
            .map(InterpretationPlan.DiagnosticCheck::checkId)
            .filter(Objects::nonNull)
            .toList();
        Object rawCalls = firstPresent(resolvedInput, "calls", "toolCalls", "tool_calls");
        List<String> compiled = new ArrayList<>();
        if (rawCalls instanceof Iterable<?> calls) {
            for (Object value : calls) {
                if (value instanceof Map<?, ?> call) {
                    Object id = call.containsKey("callId") ? call.get("callId")
                        : call.containsKey("call_id") ? call.get("call_id")
                        : call.get("id");
                    if (id != null && !String.valueOf(id).isBlank()) {
                        compiled.add(String.valueOf(id));
                    }
                }
            }
        }
        if (!compiled.isEmpty() && !declared.containsAll(compiled)) {
            attributes.remove("diagnosticRunId");
            attributes.remove("diagnosticDeclaredCheckIds");
            attributes.remove("diagnosticDeclaredCheckCount");
            attributes.remove("diagnosticCompiledCallCount");
            attributes.remove("diagnosticMissingAuthorizedCheckIds");
            attributes.put("diagnosticBatchMappingIgnored", true);
            attributes.put("diagnosticBatchMappingReason",
                "Compiled call identifiers are governed template executions rather than diagnostic check identifiers");
            return;
        }
        List<String> missing = declared.stream().filter(id -> !compiled.contains(id)).toList();
        attributes.put("diagnosticRunId", firstText(
            stringValue(attributes.get(AGENT_RUN_ID_ATTRIBUTE)),
            stringValue(attributes.get("__agentRunId"))
        ));
        attributes.put("diagnosticDeclaredCheckIds", declared);
        attributes.put("diagnosticDeclaredCheckCount", declared.size());
        attributes.put("diagnosticCompiledCallCount", compiled.size());
        attributes.put("diagnosticMissingAuthorizedCheckIds", missing);
        appendDiagnosticTemplateAssetAuthorization(attributes, completed, resolvedInput);
    }

    /**
     * Carries the discovery-owned template-to-asset relationship into ToolRuntime without
     * exposing it as model/tool input. HTTP diagnostics legitimately span several endpoint
     * assets, while every child must still execute against the exact asset published for its
     * template. The same contract also strengthens single-asset SQL/SSH batches.
     */
    private void appendDiagnosticTemplateAssetAuthorization(
        Map<String, Object> attributes,
        Map<Integer, StepExecution> completed,
        Map<String, Object> resolvedInput
    ) {
        if (attributes == null || completed == null || completed.isEmpty()
            || !batchToolInput(resolvedInput)) {
            return;
        }
        boolean governedDiscoveryAvailable = completed.values().stream()
            .anyMatch(execution -> execution != null && execution.success()
                && isTemplateDiscoveryExecution(execution));
        if (!governedDiscoveryAvailable) {
            return;
        }
        String discoveryAssetId = stringValue(
            firstCompletedTemplateAssetExecutionContext(completed).get("assetId"));
        Map<String, String> authorization = new LinkedHashMap<>();
        Object rawCalls = firstPresent(resolvedInput, "calls", "toolCalls", "tool_calls");
        if (rawCalls instanceof Iterable<?> calls) {
            for (Object value : calls) {
                if (!(value instanceof Map<?, ?> rawCall)) {
                    continue;
                }
                Map<String, Object> call = asStringMap(rawCall);
                Object rawArguments = firstPresent(call, "arguments", "input", "parameters");
                if (!(rawArguments instanceof Map<?, ?> arguments)) {
                    continue;
                }
                String templateId = stringValue(firstPresent(asStringMap(arguments),
                    "templateId", "template_id", "templateCode", "template_code", "template"));
                if (templateId == null) {
                    continue;
                }
                Map<String, Object> template = completedTemplateMetadata(completed, templateId);
                String assetId = firstText(templateAssetId(template), discoveryAssetId);
                if (assetId != null) {
                    authorization.put(templateId, assetId);
                }
            }
        }
        attributes.put("diagnosticTemplateAssetAuthorizationRequired", true);
        attributes.put("diagnosticAuthorizedTemplateAssets", authorization);
    }

    public static StepReview requireClineToolResultSelection(StepReviewRequest request) {
        return StepReview.rejected("CLINE_TOOL_RESULT_REVIEW_UNAVAILABLE",
            Map.of("toolResultReviewUnavailable", true, "completionRequiresCline", true));
    }

    private StepExecution reviewToolResult(ExecutionRequest request,
                                           InterpretationPlan.Step step,
                                           StepExecution execution,
                                           Map<Integer, StepExecution> completed,
                                           long startedAt) {
        if (execution != null
            && execution.toolExecution() != null
            && execution.toolExecution().audit() != null
            && Boolean.TRUE.equals(execution.toolExecution().audit().get("batchExecution"))) {
            Map<String, Object> batchMetadata = new LinkedHashMap<>(execution.metadata());
            batchMetadata.put("toolResultReviewSkipped", true);
            batchMetadata.put("toolResultReviewSkipReason",
                "ordered batch children were independently validated and audited by ToolRuntimeService");
            batchMetadata.put("batchExecution", true);
            return execution.withMetadata(batchMetadata, elapsed(startedAt));
        }
        StepExecution evidenceReviewExecution = executionWithResolvedEvidence(execution);
        StepReview localReview = localToolResultReview(step, evidenceReviewExecution);
        Map<String, Object> metadata = new LinkedHashMap<>(execution.metadata());
        if (evidenceReviewExecution != execution) {
            metadata.put("externalizedEvidenceResolvedForReview", true);
        }
        if (localReview != null) {
            metadata.put("toolResultReviewEnabled", stepResultReviewer != null);
            metadata.put("localDecisionPhase", "fact_check");
            metadata.put("localFactCheckSatisfied", localReview.satisfied());
            metadata.put("localFactCheckReason", localReview.reason());
            metadata.putAll(localReview.metadata() == null ? Map.of() : localReview.metadata());
            if (localReview.satisfied()
                && "template_discovery".equals(metadata.get("localFactCheckEvidenceType"))
                && isBoundTemplateScope(evidenceReviewExecution.output())) {
                if (!isCompleteFixedBindingTemplateSet(evidenceReviewExecution.output())) {
                    metadata.put("toolResultReviewSatisfied", false);
                    metadata.put("semanticCandidateReviewSatisfied", false);
                    metadata.put("semanticCandidateReviewError", "TEMPLATE_BINDING_INCOMPLETE");
                    return new StepExecution(
                        execution.stepId(), execution.actionType(), execution.toolName(), false,
                        execution.output(),
                        "Tool result rejected: one or more templates in the fixed child binding are unavailable or unauthorized.",
                        execution.toolExecution(), execution.finalAnswer(), elapsed(startedAt), metadata
                    );
                }
            }
            if (localReview.satisfied() && stepResultReviewer == null) {
                return execution.withMetadata(metadata, elapsed(startedAt));
            }
            if (localReview.satisfied() && shouldSkipModelReviewAfterLocalFactCheck(request, step, metadata)) {
                metadata.put("toolResultReviewSkipped", true);
                metadata.put("toolResultReviewSkipReason", "deterministic discovery fact check accepted non-empty structured results");
                return execution.withMetadata(metadata, elapsed(startedAt));
            }
            if (localReview.satisfied()) {
                execution = execution.withMetadata(metadata, elapsed(startedAt));
            }
        }
        if (localReview != null && !localReview.satisfied()) {
            return new StepExecution(
                execution.stepId(),
                execution.actionType(),
                execution.toolName(),
                false,
                execution.output(),
                "Tool result rejected by local fact check: " + localReview.reason(),
                execution.toolExecution(),
                execution.finalAnswer(),
                elapsed(startedAt),
                metadata
            );
        }
        if (stepResultReviewer == null) {
            return execution;
        }
        int maxAttempts = toolResultReviewMaxAttempts(request);
        StepReview lastReview = null;
        metadata.put("toolResultReviewEnabled", true);
        metadata.putIfAbsent("localDecisionPhase", "fact_check");
        metadata.put("toolResultReviewMaxAttempts", maxAttempts);
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            metadata.remove("toolResultReviewUnavailable");
            metadata.remove("toolResultReviewException");
            metadata.remove("toolResultReviewSkipped");
            try {
                lastReview = stepResultReviewer.review(new StepReviewRequest(
                    request.plan(),
                    step,
                    evidenceReviewExecution.withMetadata(metadata, elapsed(startedAt)),
                    Map.copyOf(completed),
                    attempt,
                    maxAttempts,
                    runId(request)
                ));
            } catch (java.util.concurrent.CancellationException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                lastReview = StepReview.rejected(
                    ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(),
                    Map.of("toolResultReviewException", ex.getClass().getName(),
                        "toolResultReviewUnavailable", true)
                );
            }
            if (lastReview != null) {
                metadata.put("toolResultReviewSatisfied", lastReview.satisfied());
                metadata.put("toolResultReviewReason", lastReview.reason());
                metadata.put("toolResultReviewAttempts", attempt);
                metadata.putAll(lastReview.metadata() == null ? Map.of() : lastReview.metadata());
                if (!lastReview.satisfied() && localReview != null && localReview.satisfied()
                    && Boolean.TRUE.equals(metadata.get("toolResultReviewUnavailable"))
                    && !isSemanticCandidateDiscovery(execution.toolName())) {
                    metadata.put("toolResultReviewSkipped", true);
                    metadata.put("toolResultReviewSatisfied", true);
                    metadata.put("toolResultReviewReason",
                        "Model reviewer was unavailable; preserving the deterministically fact-checked tool result.");
                    return execution.withMetadata(metadata, elapsed(startedAt));
                }
                appendTemplateExecutionReviewContract(execution, lastReview, metadata);
                if (lastReview.satisfied()) {
                    Object reviewMode = lastReview.metadata().get("toolResultReviewMode");
                    var selectionSource = com.chatchat.agents.runtime.plan.review.CanonicalAssetReferenceReviewer.MODE.equals(reviewMode)
                        || "CLINE_TEMPLATE_PARAMETERS".equals(reviewMode) ? evidenceReviewExecution : execution;
                    execution = applyRuntimeAssetSelection(selectionSource, lastReview, metadata, startedAt);
                    execution = applyRuntimeTemplateSelection(
                        execution, lastReview, metadata, startedAt, request, completed);
                    String selectionError = semanticCandidateSelectionError(execution, metadata);
            if (selectionError != null && supplementalDiscovery(request)) {
                metadata.put("discoveryMatchStatus", "NO_MATCH");
                metadata.put("discoveryMatchReason", selectionError);
                metadata.put("semanticCandidateReviewSatisfied", false);
                metadata.put("templateDiscoveryContinuationRequired", false);
                metadata.put("stepFulfillmentStatus", "SUPPLEMENTAL_UNAVAILABLE");
                metadata.put("toolResultReviewPartialAccepted", true);
                return execution.withMetadata(metadata, elapsed(startedAt));
            }
                    if (selectionError != null) {
                        metadata.put("semanticCandidateReviewSatisfied", false);
                        metadata.put("semanticCandidateReviewError", selectionError);
                        return new StepExecution(
                            execution.stepId(), execution.actionType(), execution.toolName(), false,
                            execution.output(), "Data supply selection could not be completed: " + selectionError,
                            execution.toolExecution(), execution.finalAnswer(), elapsed(startedAt), metadata
                        );
                    }
                    if (isSemanticCandidateDiscovery(execution.toolName())) {
                        metadata.put("semanticCandidateReviewSatisfied", true);
                    }
                    Map<String, Object> lock = executionLock(step, lastReview);
                    if (!lock.isEmpty()) {
                        metadata.put("executionLock", lock);
                    }
                    return execution.withMetadata(metadata, elapsed(startedAt));
                }
                if (reviewContradictsLocalFacts(lastReview, metadata)
                    && !isSemanticCandidateDiscovery(execution.toolName())) {
                    metadata.put("toolResultReviewContradictedLocalFacts", true);
                    metadata.put("toolResultReviewContradictionReason", lastReview.reason());
                    metadata.put("toolResultReviewSatisfied", true);
                    metadata.put("toolResultReviewReason",
                        "Reviewer rejection contradicted deterministic tool facts; continuing with fact-checked result.");
                    return execution.withMetadata(metadata, elapsed(startedAt));
                }
            }
        }
        String reason = lastReview == null || lastReview.reason() == null || lastReview.reason().isBlank()
            ? "Tool result did not satisfy the plan step after model review."
            : lastReview.reason();
        if (isSemanticCandidateDiscovery(execution.toolName())) {
            if (lastReview != null) {
                execution = applyRuntimeAssetSelection(execution, lastReview, metadata, startedAt);
                execution = applyRuntimeTemplateSelection(
                    execution, lastReview, metadata, startedAt, request, completed);
            }
            String selectionError = semanticCandidateSelectionError(execution, metadata);
            if (selectionError != null && supplementalDiscovery(request)) {
                metadata.put("discoveryMatchStatus", "NO_MATCH");
                metadata.put("discoveryMatchReason", selectionError);
                metadata.put("semanticCandidateReviewSatisfied", false);
                metadata.put("templateDiscoveryContinuationRequired", false);
                metadata.put("stepFulfillmentStatus", "SUPPLEMENTAL_UNAVAILABLE");
                metadata.put("toolResultReviewPartialAccepted", true);
                return execution.withMetadata(metadata, elapsed(startedAt));
            }
            if (selectionError != null) {
                metadata.put("semanticCandidateReviewSatisfied", false);
                metadata.put("semanticCandidateReviewError", selectionError);
                return new StepExecution(
                    execution.stepId(), execution.actionType(), execution.toolName(), false,
                    execution.output(), "Data supply selection could not be completed: " + selectionError,
                    execution.toolExecution(), execution.finalAnswer(), elapsed(startedAt), metadata
                );
            }
            // The reviewer may mark the cumulative request incomplete while still
            // explicitly admitting candidates for this discovery step. Preserve that
            // distinction: selected candidates may continue, but the evidence gap stays
            // visible to final synthesis and later retrieval iterations.
            metadata.put("semanticCandidateReviewSatisfied", true);
            metadata.put("toolResultReviewPartialAccepted", true);
            metadata.put("toolResultReviewPartialReason", reason);
            metadata.put("partialEvidence", true);
            metadata.put("evidenceSufficiency", "INSUFFICIENT");
            metadata.put("stepFulfillmentStatus", "PARTIAL");
            return execution.withMetadata(metadata, elapsed(startedAt));
        }
        if (shouldPreservePartialToolResult(execution)
            || reviewRequestsEvidenceRecovery(lastReview)) {
            metadata.put("toolResultReviewPartialAccepted", true);
            metadata.put("toolResultReviewPartialReason", reason);
            metadata.put("toolResultReviewReason",
                "Tool returned structured data and is preserved for final synthesis with limitations: " + reason);
            metadata.put("partialEvidence", true);
            metadata.put("toolExecutionStatus", "SUCCEEDED");
            metadata.put("evidenceSufficiency", "INSUFFICIENT");
            metadata.put("stepFulfillmentStatus", "PARTIAL");
            metadata.put("modelReviewExecutionStatusOverridePrevented", true);
            log.info("InterpretationPlan preserved successful tool execution with partial evidence: "
                    + "traceId={} stepId={} tool={} evidenceSufficiency=INSUFFICIENT reason={}",
                executionTraceId(request), execution.stepId(), execution.toolName(), reason);
            if (isTemplateDiscoveryExecution(execution) && lastReview != null) {
                execution = applyRuntimeTemplateSelection(
                    execution, lastReview, metadata, startedAt, request, completed);
            }
            if (isAssetDiscoveryExecution(execution) && lastReview != null) {
                execution = applyRuntimeAssetSelection(execution, lastReview, metadata, startedAt);
            }
            return execution.withMetadata(metadata, elapsed(startedAt));
        }
        return new StepExecution(
            execution.stepId(),
            execution.actionType(),
            execution.toolName(),
            false,
            execution.output(),
            "Tool result rejected by model review: " + reason,
            execution.toolExecution(),
            execution.finalAnswer(),
            elapsed(startedAt),
            metadata
        );
    }

    private boolean isBoundTemplateScope(Object output) {
        Object mode = firstValueAtAnyPath(output,
            "$.scopeMode",
            "$.scope_mode",
            "$.selectionMode",
            "$.selection_mode",
            "$.data.scopeMode",
            "$.data.selectionMode",
            "$.structuredContent.scopeMode",
            "$.structuredContent.selectionMode",
            "$.result.scopeMode",
            "$.result.selectionMode",
            "$.payload.scopeMode",
            "$.payload.selectionMode");
        return mode != null && "FIXED_BINDING".equalsIgnoreCase(String.valueOf(mode).trim());
    }

    private boolean isCompleteFixedBindingTemplateSet(Object output) {
        Object complete = firstValueAtAnyPath(output,
            "$.bindingComplete",
            "$.binding_complete",
            "$.data.bindingComplete",
            "$.structuredContent.bindingComplete",
            "$.result.bindingComplete",
            "$.payload.bindingComplete");
        return Boolean.TRUE.equals(booleanValue(complete));
    }

    private StepExecution executionWithResolvedEvidence(StepExecution execution) {
        if (execution == null || execution.output() == null) {
            return execution;
        }
        if (execution.toolExecution() == null || execution.toolExecution().output() == null) {
            return execution;
        }
        Object resolved = toolExecutionPort.resolveOutputForEvidenceReview(execution.toolExecution().output());
        if (resolved == null || resolved == execution.output()) {
            return execution;
        }
        return new StepExecution(
            execution.stepId(),
            execution.actionType(),
            execution.toolName(),
            execution.success(),
            resolved,
            execution.errorMessage(),
            execution.toolExecution(),
            execution.finalAnswer(),
            execution.durationMs(),
            execution.metadata()
        );
    }

    private void appendTemplateExecutionReviewContract(StepExecution execution,
                                                       StepReview review,
                                                       Map<String, Object> metadata) {
        if (execution == null || review == null || metadata == null
            || !isTemplateExecutionTool(execution.toolName())) {
            return;
        }
        List<String> missingParameters = stringValues(review.metadata().get("missingParameters"));
        Map<String, Object> retryInputChanges = asStringMap(review.metadata().get("retryInputChanges"));
        boolean reselectTemplate = Boolean.TRUE.equals(
            booleanValue(review.metadata().get("templateReselectionRequired")));
        metadata.put("templateExecutionReview", Map.of(
            "schemaVersion", "template_execution_satisfaction.v1",
            "satisfied", review.satisfied(),
            "missingParameters", missingParameters,
            "retryInputChanges", retryInputChanges,
            "templateReselectionRequired", reselectTemplate,
            "retryPolicy", "ONE_REPAIRED_PLAN_EXECUTION",
            "unchangedRetryForbidden", true
        ));
        metadata.put("templateExecutionRetryRequested", !review.satisfied());
        metadata.put("templateExecutionRetryLimit", 1);
        metadata.put("templateExecutionMissingParameters", missingParameters);
        metadata.put("templateExecutionRetryInputChanges", retryInputChanges);
        metadata.put("templateReselectionRequired", reselectTemplate);
    }

    private StepExecution applyRuntimeTemplateSelection(StepExecution execution,
                                                        StepReview review,
                                                        Map<String, Object> metadata,
                                                        long startedAt,
                                                        ExecutionRequest request,
                                                        Map<Integer, StepExecution> completed) {
        if (execution == null || review == null || !isTemplateDiscoveryExecution(execution)) {
            return execution;
        }
        Map<String, Object> reviewMetadata = new LinkedHashMap<>(review.metadata());
        String originalQuestion = originalUserQuery(request);
        if (originalQuestion != null) reviewMetadata.put("originalUserQuestion", originalQuestion);
        reviewMetadata.put("templateRequirementAnalysisContext",
            templateRequirementAnalysisContext(request, execution, completed));
        reviewMetadata.put("toolResultReviewReason", review.reason());
        reviewMetadata.entrySet().removeIf(entry -> entry.getKey() == null || entry.getValue() == null);
        EvidenceBasedTemplateCandidateEvaluator.Evaluation evaluation =
            TEMPLATE_CANDIDATE_EVALUATOR.evaluate(execution.output(), Map.copyOf(reviewMetadata));
        metadata.put("runtimeTemplateSelectionApplied", evaluation.applied());
        metadata.put("runtimeTemplateCandidateCount", evaluation.candidateCount());
        metadata.put("runtimeTemplateSelectedCount", evaluation.selectedCount());
        metadata.put("runtimeSelectedTemplateIds", evaluation.selectedIds());
        metadata.put("runtimeTemplateCandidateEvaluations", evaluation.candidateEvaluations());
        metadata.put("runtimeTemplateSelectionReason", evaluation.reason());
        log.info("InterpretationPlan runtime template selection: traceId={}, candidateCount={}, "
                + "selectedCount={}, selectedTemplateIds={}, applied={}, reason={}",
            runId(request), evaluation.candidateCount(), evaluation.selectedCount(),
            evaluation.selectedIds(), evaluation.applied(), evaluation.reason());
        if (!evaluation.templateMatchAnalysis().isEmpty()) {
            metadata.put(TemplateMatchAnalysis.ANALYSIS_CONTEXT_KEY, evaluation.templateMatchAnalysis());
            String coverageDecision = stringValue(
                evaluation.templateMatchAnalysis().get("coverageDecision"));
            String retrievalOutcome = stringValue(
                evaluation.templateMatchAnalysis().get("retrievalOutcome"));
            if (coverageDecision != null) metadata.put("templateCoverageDecision", coverageDecision);
            if (retrievalOutcome != null) metadata.put("templateRetrievalOutcome", retrievalOutcome);
            Map<String, Object> pageRef = asStringMap(
                evaluation.templateMatchAnalysis().get("pageRef"));
            String nextCursor = stringValue(pageRef.get("nextCursor"));
            boolean continueRetrieval = "PAGE_EXHAUSTED_HAS_MORE".equals(retrievalOutcome)
                && nextCursor != null && !supplementalDiscovery(request);
            metadata.put("templateDiscoveryContinuationRequired", continueRetrieval);
            if (continueRetrieval) {
                metadata.put("templateDiscoveryRetryInputChanges", Map.of("cursor", nextCursor));
                metadata.put("templateReselectionRequired", true);
            }
            metadata.put("templateDiscoveryTerminal", !continueRetrieval
                && evaluation.selectedIds().isEmpty());
            recordTemplateRequirementMatchingEvent(request, evaluation.templateMatchAnalysis());
        }
        if (!evaluation.applied()) {
            return execution;
        }
        return new StepExecution(
            execution.stepId(),
            execution.actionType(),
            execution.toolName(),
            execution.success(),
            evaluation.output(),
            execution.errorMessage(),
            execution.toolExecution(),
            execution.finalAnswer(),
            elapsed(startedAt),
            metadata
        );
    }

    /** Emits the semantic planning event at the point where matching is completed, before data requests. */
    private void recordTemplateRequirementMatchingEvent(
        ExecutionRequest request, Map<String, Object> templateMatchAnalysis
    ) {
        String runId = runId(request);
        if (!journalWritesEnabled || runStore == null || runId == null || runId.isBlank()
            || templateMatchAnalysis == null || templateMatchAnalysis.isEmpty()) {
            return;
        }
        String fingerprint = sha256(templateMatchAnalysis);
        // agent_execution_event.event_id is a 64-character persistence key.
        // Hash the semantic identity instead of embedding an unbounded run id;
        // repeated publication of the same matching result remains idempotent.
        String eventIdentity = sha256(Map.of(
            "runId", runId,
            "eventType", AgentRunEventType.BUSINESS_TEMPLATE_REQUIREMENT_MATCHING.name(),
            "payloadFingerprint", fingerprint
        ));
        String eventId = "template-match:"
            + eventIdentity.substring(0, Math.min(49, eventIdentity.length()));
        BusinessTemplateRequirementMatchingEvent event =
            new BusinessTemplateRequirementMatchingEvent(eventId, runId, 0L, templateMatchAnalysis);
        runStore.recordEvent(runId, new AgentRunEvent(
            event.eventId(), runId,
            AgentRunEventType.BUSINESS_TEMPLATE_REQUIREMENT_MATCHING,
            event.occurredAt(), "Business template requirement matching completed",
            event.payload()));
    }

    /** Bounded, non-executable context used by semantic template admission and later Workers. */
    private Map<String, Object> templateRequirementAnalysisContext(
        ExecutionRequest request,
        StepExecution current,
        Map<Integer, StepExecution> completed
    ) {
        Map<String, Object> context = new LinkedHashMap<>();
        if (request != null && request.plan() != null) {
            context.put("planIntent", request.plan().intent());
        }
        if (current != null) {
            Map<String, Object> discovery = new LinkedHashMap<>();
            if (current.stepId() != null) discovery.put("stepId", current.stepId());
            discovery.put("toolName", firstText(current.toolName(), "unknown"));
            discovery.put("returnedCandidateCount", templateCandidates(current.output()).size());
            context.put("candidateDiscovery", Map.copyOf(discovery));
        }
        List<Map<String, Object>> priorEvidence = new ArrayList<>();
        if (completed != null) {
            completed.values().stream()
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(item -> item.stepId() == null ? 0 : item.stepId()))
                .limit(12)
                .forEach(item -> {
                    Map<String, Object> projection = new LinkedHashMap<>();
                    if (item.stepId() != null) projection.put("stepId", item.stepId());
                    projection.put("toolName", firstText(item.toolName(), item.actionType()));
                    projection.put("success", item.success());
                    Object analysisContext = firstValueAtAnyPath(item.output(),
                        "$.analysisContext", "$.analysis_context", "$.data.analysisContext",
                        "$.result.analysisContext", "$.structuredContent.analysisContext");
                    if (analysisContext != null) projection.put("analysisContext", analysisContext);
                    if (item.output() instanceof Map<?, ?> outputMap) {
                        projection.put("returnedFields", outputMap.keySet().stream()
                            .filter(Objects::nonNull).map(String::valueOf).limit(50).toList());
                    }
                    Object returnedCount = firstValueAtAnyPath(item.output(),
                        "$.returnedCount", "$.totalCount", "$.count", "$.data.returnedCount");
                    if (returnedCount != null) projection.put("returnedCount", returnedCount);
                    priorEvidence.add(Map.copyOf(projection));
                });
        }
        context.put("completedEvidence", List.copyOf(priorEvidence));
        context.put("contextRole", "TEMPLATE_REQUIREMENT_ADMISSION_INPUT");
        return Map.copyOf(context);
    }

    private boolean isAssetDiscoveryExecution(StepExecution execution) {
        return execution != null && TOOL_PAYLOAD_NAVIGATOR.discoveryRole(execution.output(),
            isAssetDiscoveryTool(execution.toolName()) ? ToolWorkflowRole.ASSET_DISCOVERY
                : isTemplateDiscoveryTool(execution.toolName()) ? ToolWorkflowRole.TEMPLATE_DISCOVERY : null)
            == ToolWorkflowRole.ASSET_DISCOVERY;
    }

    private boolean isTemplateDiscoveryExecution(StepExecution execution) {
        return execution != null && TOOL_PAYLOAD_NAVIGATOR.discoveryRole(execution.output(),
            isAssetDiscoveryTool(execution.toolName()) ? ToolWorkflowRole.ASSET_DISCOVERY
                : isTemplateDiscoveryTool(execution.toolName()) ? ToolWorkflowRole.TEMPLATE_DISCOVERY : null)
            == ToolWorkflowRole.TEMPLATE_DISCOVERY;
    }

    private boolean isSemanticCandidateDiscovery(String toolName) {
        return isAssetDiscoveryTool(toolName) || isTemplateDiscoveryTool(toolName);
    }

    private boolean supplementalDiscovery(ExecutionRequest request) {
        return DiscoveryEvidencePolicy.enabled(request.attributes())
            && DiscoveryEvidencePolicy.supplemental(request.plan(), request.allowedTools(),
                request.attributes(), request.toolRegistry());
    }

    private String semanticCandidateSelectionError(StepExecution execution,
                                                   Map<String, Object> metadata) {
        if (execution == null || metadata == null) {
            return null;
        }
        boolean validatedSelection = isAssetDiscoveryExecution(execution)
            ? Boolean.TRUE.equals(metadata.get("runtimeAssetSelectionApplied"))
                && integerValue(metadata.get("runtimeAssetSelectedCount")) != null
                && integerValue(metadata.get("runtimeAssetSelectedCount")) > 0
            : Boolean.TRUE.equals(metadata.get("runtimeTemplateSelectionApplied"))
                && integerValue(metadata.get("runtimeTemplateSelectedCount")) != null
                && integerValue(metadata.get("runtimeTemplateSelectedCount")) > 0;
        if ("NEEDS_INPUT".equals(metadata.get("candidateSelectionStatus"))) return "MODEL_INPUT_REQUIRED";
        String protocolError=stringValue(metadata.get("candidateSelectionErrorCode"));
        if(protocolError!=null) return protocolError+": "+stringValue(metadata.get("candidateSelectionError"));
        if (validatedSelection) return null;
        String parameterStatus=stringValue(metadata.get("runtimeTemplateSelectionReason"));
        if(parameterStatus!=null&&parameterStatus.startsWith("TEMPLATE_PARAMETERS_REQUIRED")) return parameterStatus;
        if ((isAssetDiscoveryExecution(execution) || isTemplateDiscoveryExecution(execution))
            && Boolean.TRUE.equals(metadata.get("toolResultReviewUnavailable"))) {
            return "MODEL_SELECTION_UNAVAILABLE: no completed model selection is available; MCP discovery success is unchanged";
        }
        if (isAssetDiscoveryExecution(execution)) {
            if (!Boolean.TRUE.equals(metadata.get("runtimeAssetSelectionApplied"))) {
                return "the model did not select an asset id from the returned candidate set";
            }
            Integer selected = integerValue(metadata.get("runtimeAssetSelectedCount"));
            if (selected == null || selected < 1) {
                return "MODEL_SELECTED_NO_ASSET";
            }
        }
        if (isTemplateDiscoveryExecution(execution)) {
            if (!Boolean.TRUE.equals(metadata.get("runtimeTemplateSelectionApplied"))) {
                return "the model did not select a template id from the returned candidate set";
            }
            Integer selected = integerValue(metadata.get("runtimeTemplateSelectedCount"));
            if (selected == null || selected < 1) {
                return "MODEL_SELECTED_NO_TEMPLATE";
            }
        }
        return null;
    }


    private boolean requiresModelTemplateParameterProtocol(InterpretationPlan.Step step,
                                                            InterpretationPlan plan,
                                                            Map<Integer, StepExecution> completed) {
        if (step == null || !step.mcpToolAction() || !isTemplateExecutionTool(step.toolName())
            || completed == null || completed.isEmpty()) {
            return false;
        }
        if (stepInputEnricher != null) {
            var selection = reviewedTemplateSelectionExecution(step, plan, completed);
            if (executionTimeParameterBinding(selection) && !reviewedSelectedTemplateIds(selection).isEmpty()) return false;
        }
        String templateId = canonicalTemplateId(firstValueAtAnyPath(step.input(),
            "$.templateId", "$.template", "$.template_id"));
        if (templateId == null) {
            templateId = uniqueCompletedTemplateForExecutor(step.toolName(), completed);
        }
        if (templateId == null) {
            templateId = uniqueCompletedTemplateId(completed);
        }
        if (templateId == null) {
            return false;
        }
        Map<String, Object> template = completedTemplateMetadata(completed, templateId);
        return requiredTemplateParameters(template).stream()
            .anyMatch(name -> !templateParameterHasDefault(template, name));
    }

    @SuppressWarnings("unchecked")
    private String uniqueCompletedTemplateId(Map<Integer, StepExecution> completed) {
        Set<String> templateIds = new LinkedHashSet<>();
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isTemplateDiscoveryExecution(execution)) {
                continue;
            }
            for (Object item : templateCandidates(execution.output())) {
                if (!(item instanceof Map<?, ?> raw)) {
                    continue;
                }
                String templateId = canonicalTemplateId(new LinkedHashMap<>((Map<String, Object>) raw));
                if (templateId != null) {
                    templateIds.add(templateId);
                }
            }
        }
        return templateIds.size() == 1 ? templateIds.iterator().next() : null;
    }

    @SuppressWarnings("unchecked")
    private List<InterpretationPlan.Step> applyDecisionParameterProtocols(List<InterpretationPlan.Step> selected,
                                                                          DagDecision decision) {
        if (selected == null || selected.isEmpty() || decision == null || decision.metadata() == null) {
            return selected == null ? List.of() : selected;
        }
        Object value = decision.metadata().get("parameterProtocols");
        if (!(value instanceof Iterable<?> protocols)) {
            return selected;
        }
        Map<Integer, Map<String, Object>> byStep = new LinkedHashMap<>();
        for (Object item : protocols) {
            if (!(item instanceof Map<?, ?> raw)) {
                continue;
            }
            Map<String, Object> protocol = new LinkedHashMap<>((Map<String, Object>) raw);
            Integer stepId = integerValue(firstMapValue(protocol, "step_id", "stepId"));
            if (stepId != null) {
                byStep.put(stepId, protocol);
            }
        }
        return selected.stream().map(step -> {
            Map<String, Object> protocol = step == null ? null : byStep.get(step.id());
            if (protocol == null) {
                return step;
            }
            Map<String, Object> input = new LinkedHashMap<>(step.input() == null ? Map.of() : step.input());
            input.put("parameterProtocol", protocol);
            return new InterpretationPlan.Step(step.id(), step.actionType(), step.toolName(), input,
                step.dependsOn(), step.outputContract(), step.validation());
        }).toList();
    }

    private boolean shouldSkipModelReviewAfterLocalFactCheck(ExecutionRequest request,
                                                              InterpretationPlan.Step step,
                                                              Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return false;
        }
        if (!Boolean.TRUE.equals(metadata.get("localFactCheckHasEvidence"))) {
            return false;
        }
        String evidenceType = stringValue(metadata.get("localFactCheckEvidenceType"));
        if ("asset_discovery".equals(evidenceType)) {
            // Structural success only proves that routing candidates exist. It cannot
            // prove that even a single returned asset is the target requested by the
            // user. Semantic admission therefore always belongs to the model reviewer.
            return false;
        }
        if ("template_discovery".equals(evidenceType)) {
            // A template can be structurally executable and still describe the wrong
            // database, capability, or business intent. Never bypass semantic review.
            return false;
        }
        // The local check only accepts a successful, non-empty typed result. Once
        // that contract is satisfied, semantic completeness belongs to the final
        // evidence synthesis. Re-reviewing every accepted result with an LLM turns
        // ordinary evidence gaps into latency and retry loops. Candidate discovery
        // is the sole exception because ambiguous candidates still need selection.
        return evidenceType != null && !evidenceType.isBlank();
    }

    // Retained for compatibility with focused contract tests and legacy reflective
    // diagnostics that only evaluate the local fact-check metadata.
    private boolean shouldSkipModelReviewAfterLocalFactCheck(Map<String, Object> metadata) {
        return shouldSkipModelReviewAfterLocalFactCheck(null, null, metadata);
    }

    private boolean authoritativeWorkflowGoverns(ExecutionRequest request,
                                                   InterpretationPlan.Step step) {
        if (request == null || request.attributes() == null || step == null
            || step.toolName() == null || step.toolName().isBlank()) {
            return false;
        }
        Object rawDag = request.attributes().get("authoritativeWorkflowDag");
        if (!(rawDag instanceof Collection<?> nodes) || nodes.isEmpty()) {
            return false;
        }
        String stepTool = toolSemanticKey(step.toolName());
        for (Object rawNode : nodes) {
            if (!(rawNode instanceof Map<?, ?> node)) {
                continue;
            }
            Object configured = firstMapValue(node, "tool", "toolName");
            if (configured != null && stepTool.equals(toolSemanticKey(String.valueOf(configured)))) {
                return true;
            }
        }
        return false;
    }

    private boolean shouldPreservePartialToolResult(StepExecution execution) {
        if (execution == null || !execution.success() || execution.output() == null) {
            return false;
        }
        return hasStructuredToolEvidence(execution.output(), 0);
    }

    private boolean reviewRequestsEvidenceRecovery(StepReview review) {
        if (review == null || review.metadata() == null || review.metadata().isEmpty()) {
            return false;
        }
        Map<String, Object> metadata = review.metadata();
        Map<String, Object> evaluation = asStringMap(metadata.get("evidenceEvaluation"));
        boolean expansionRequested = Boolean.TRUE.equals(booleanValue(firstPresent(
            metadata, "shouldExpandQuery", "should_expand_query")))
            || Boolean.TRUE.equals(booleanValue(firstPresent(
                evaluation, "shouldExpandQuery", "should_expand_query")));
        if (!expansionRequested
            || !(metadata.get("nextActions") instanceof Iterable<?> actions)) {
            return false;
        }
        for (Object item : actions) {
            Map<String, Object> action = asStringMap(item);
            String requestedTool = stringValue(firstPresent(
                action, "tool", "toolName", "tool_name"));
            Map<String, Object> inputChanges = asStringMap(firstPresent(
                action, "input_changes", "inputChanges",
                "retry_input_changes", "retryInputChanges"));
            if (requestedTool != null && !requestedTool.isBlank() && !inputChanges.isEmpty()
                && validRecoveryActionContract(action)) {
                return true;
            }
        }
        return false;
    }

    private boolean validRecoveryActionContract(Map<String, Object> action) {
        if (action == null || action.isEmpty()) {
            return false;
        }
        Map<String, Object> scopeBasis = asStringMap(firstPresent(
            action, "scope_basis", "scopeBasis"));
        Map<String, Object> capabilityBasis = asStringMap(firstPresent(
            action, "capability_basis", "capabilityBasis"));
        List<String> expectedEvidenceTypes = stringValues(firstPresent(
            action, "expected_evidence_types", "expectedEvidenceTypes"));
        String scopeSource = stringValue(firstPresent(scopeBasis, "source"));
        String scopeReference = stringValue(firstPresent(
            scopeBasis, "reference", "quote", "path"));
        String capabilitySource = stringValue(firstPresent(capabilityBasis, "source"));
        String capabilityReference = stringValue(firstPresent(
            capabilityBasis, "reference", "quote", "path"));
        return Set.of("user_query", "tool_result").contains(normalize(scopeSource))
            && scopeReference != null && !scopeReference.isBlank()
            && Set.of("tool_result", "tool_metadata").contains(normalize(capabilitySource))
            && capabilityReference != null && !capabilityReference.isBlank()
            && !expectedEvidenceTypes.isEmpty();
    }

    private boolean validRecoveryActionContract(Map<String, Object> action,
                                                ExecutionRequest request,
                                                StepExecution execution) {
        if (!validRecoveryActionContract(action)) {
            return false;
        }
        Map<String, Object> scopeBasis = asStringMap(firstPresent(
            action, "scope_basis", "scopeBasis"));
        Map<String, Object> capabilityBasis = asStringMap(firstPresent(
            action, "capability_basis", "capabilityBasis"));
        String scopeSource = normalize(stringValue(firstPresent(scopeBasis, "source")));
        String scopeReference = stringValue(firstPresent(
            scopeBasis, "reference", "quote", "path"));
        String capabilitySource = normalize(stringValue(firstPresent(
            capabilityBasis, "source")));
        String capabilityReference = stringValue(firstPresent(
            capabilityBasis, "reference", "quote", "path"));
        boolean scopeGrounded = "user_query".equals(scopeSource)
            ? containsIgnoreCase(originalUserQuery(request), scopeReference)
            : evidenceReferenceExists(execution == null ? null : execution.output(), scopeReference);
        boolean capabilityGrounded;
        if ("tool_result".equals(capabilitySource)) {
            capabilityGrounded = evidenceReferenceExists(
                execution == null ? null : execution.output(), capabilityReference);
        } else {
            String requestedTool = stringValue(firstPresent(
                action, "tool", "toolName", "tool_name"));
            ToolMetadata metadata = request == null || request.toolRegistry() == null
                ? null : request.toolRegistry().getToolMetadata(requestedTool);
            String declaredCapability = metadata == null ? null : String.join(" ",
                safeString(metadata.getId()), safeString(metadata.getTitle()),
                safeString(metadata.getDescription()), safeString(metadata.getCategory()),
                safeString(metadata.getOutputType()), String.valueOf(metadata.getCategories()));
            capabilityGrounded = containsIgnoreCase(declaredCapability, capabilityReference);
        }
        return scopeGrounded && capabilityGrounded;
    }

    private boolean evidenceReferenceExists(Object evidence, String reference) {
        if (evidence == null || reference == null || reference.isBlank()) {
            return false;
        }
        if (reference.startsWith("$.")) {
            return firstValueAtAnyPath(evidence, reference) != null;
        }
        return containsIgnoreCase(String.valueOf(evidence), reference);
    }

    private boolean containsIgnoreCase(String value, String expected) {
        return value != null && expected != null && !expected.isBlank()
            && value.toLowerCase(Locale.ROOT).contains(expected.toLowerCase(Locale.ROOT));
    }

    private String safeString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private boolean hasStructuredToolEvidence(Object output, int depth) {
        return TOOL_RESULT_FACTS.hasStructuredEvidence(output);
    }

    StepReview localToolResultReview(InterpretationPlan.Step step, StepExecution execution) {
        LocalToolResultReviewer.Review review = LOCAL_TOOL_RESULT_REVIEWER.review(
            step, execution, localToolRoles(execution));
        return review == null ? null : new StepReview(
            review.satisfied(), review.reason(), review.metadata());
    }

    private LocalToolResultReviewer.ToolRoles localToolRoles(StepExecution execution) {
        return new LocalToolResultReviewer.ToolRoles() {
            public boolean isWebSearch(String name) { return isWebSearchTool(name); }
            public boolean isAssetDiscovery(String name) { return isAssetDiscoveryExecution(execution); }
            public boolean isTemplateDiscovery(String name) { return isTemplateDiscoveryExecution(execution); }
            public boolean isEnterpriseMetadataSearch(String name) { return isEnterpriseMetadataSearchTool(name); }
            public boolean isSqlMetadataSearch(String name) { return isSqlMetadataSearchTool(name); }
            public boolean isSqlQueryExecute(String name) { return isSqlQueryExecuteTool(name); }
        };
    }

    private String discoveryResultCode(Object output, int depth) {
        if (output == null || depth > 6) {
            return null;
        }
        Object normalized = normalizeToolProtocolPayload(output);
        if (normalized != output) {
            return discoveryResultCode(normalized, depth + 1);
        }
        if (!(output instanceof Map<?, ?> map)) {
            return null;
        }
        Object direct = firstMapValue(map, "resultCode", "result_code", "code");
        if (direct != null && !String.valueOf(direct).isBlank()) {
            return String.valueOf(direct).trim();
        }
        for (String key : List.of(
            "retrievalReview", "retrieval_review", "structuredContent", "structured_content",
            "routingProjection", "preview", "data", "result", "payload", "body", "output"
        )) {
            String nested = discoveryResultCode(firstMapValue(map, key), depth + 1);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private boolean reviewContradictsLocalFacts(StepReview review, Map<String, Object> metadata) {
        if (review == null || review.satisfied() || metadata == null || metadata.isEmpty()) {
            return false;
        }
        String reason = review.reason() == null ? "" : review.reason().toLowerCase(Locale.ROOT);
        if (reason.isBlank()) {
            return false;
        }
        Integer assetCount = integerValue(metadata.get("assetDiscoveryReturnedCount"));
        if (assetCount != null && assetCount > 0 && mentionsNoAssetEvidence(reason)) {
            return true;
        }
        Integer templateCount = integerValue(metadata.get("templateDiscoveryReturnedCount"));
        if (templateCount != null && templateCount > 0 && mentionsNoTemplateEvidence(reason)) {
            return true;
        }
        Integer enterpriseFieldCount = integerValue(metadata.get("enterpriseMetadataProcessedFieldCount"));
        if (enterpriseFieldCount != null && enterpriseFieldCount > 0
            && mentionsNoEnterpriseMetadataEvidence(reason)) {
            return true;
        }
        Integer columnCount = integerValue(metadata.get("sqlMetadataColumnCount"));
        return columnCount != null && columnCount > 0 && mentionsNoSqlMetadataEvidence(reason);
    }

    private boolean mentionsNoAssetEvidence(String reason) {
        return containsAny(reason,
            "zero result", "0 result", "returned zero", "returned 0", "no asset", "no matching asset",
            "assets=[]", "returned no asset",
            "\u67e5\u8be2\u52300", "\u8fd4\u56de0", "0\u4e2a\u5339\u914d\u8d44\u4ea7",
            "\u6ca1\u6709\u8d44\u4ea7", "\u65e0\u8d44\u4ea7", "\u672a\u8fd4\u56de\u8d44\u4ea7",
            "\u65e0\u6cd5\u5339\u914d\u53ef\u7528\u7684 sql \u6570\u636e\u6e90"
        );
    }

    private boolean mentionsNoTemplateEvidence(String reason) {
        return containsAny(reason,
            "zero template", "0 template", "no template", "returned no template", "templates=[]",
            "\u6ca1\u6709\u6a21\u677f", "\u65e0\u6a21\u677f", "\u672a\u8fd4\u56de\u6a21\u677f"
        );
    }

    private boolean mentionsNoSqlMetadataEvidence(String reason) {
        return containsAny(reason,
            "no metadata", "no column", "returned no row", "rowcount=0", "row count 0", "rows=[]",
            "\u6ca1\u6709\u5143\u6570\u636e", "\u65e0\u5143\u6570\u636e",
            "\u672a\u8fd4\u56de\u5b57\u6bb5", "\u6ca1\u6709\u5b57\u6bb5",
            "\u6ca1\u6709\u4efb\u4f55\u5173\u4e8e\u8be5\u8868", "\u672a\u8fd4\u56de\u4efb\u4f55\u5173\u4e8e\u8be5\u8868"
        );
    }

    private boolean mentionsNoEnterpriseMetadataEvidence(String reason) {
        return mentionsNoSqlMetadataEvidence(reason) || containsAny(reason,
            "no standard field", "no enterprise metadata", "standard fields were not returned",
            "\u6ca1\u6709\u6807\u51c6\u5b57\u6bb5", "\u672a\u8fd4\u56de\u6807\u51c6\u5b57\u6bb5",
            "\u65e0\u4f01\u4e1a\u5143\u6570\u636e", "\u4f01\u4e1a\u5143\u6570\u636e\u672a\u8fd4\u56de"
        );
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> enterpriseMetadataResult(Object output, int depth) {
        if (output == null || depth > 8) {
            return Map.of();
        }
        Object normalized = normalizeToolProtocolPayload(output);
        if (normalized != output) {
            return enterpriseMetadataResult(normalized, depth + 1);
        }
        if (!(output instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, Object> map = new LinkedHashMap<>((Map<String, Object>) raw);
        String schemaVersion = stringValue(map.get("schemaVersion"));
        if ("enterprise_metadata_field_discovery.v1".equals(schemaVersion)) {
            return map;
        }
        for (String key : List.of("structuredContent", "structured_content", "data", "result", "payload", "body", "output")) {
            Map<String, Object> nested = enterpriseMetadataResult(map.get(key), depth + 1);
            if (!nested.isEmpty()) {
                return nested;
            }
        }
        return Map.of();
    }

    private int firstPositiveInteger(Object... values) {
        if (values == null) {
            return 0;
        }
        for (Object value : values) {
            Integer parsed = integerValue(value);
            if (parsed != null && parsed > 0) {
                return parsed;
            }
        }
        return 0;
    }

    private int collectionSize(Object value) {
        if (value instanceof java.util.Collection<?> collection) {
            return collection.size();
        }
        if (value instanceof Map<?, ?> map) {
            return map.size();
        }
        return 0;
    }

    private boolean containsAny(String text, String... tokens) {
        if (text == null || tokens == null) {
            return false;
        }
        for (String token : tokens) {
            if (token != null && !token.isBlank() && text.contains(token.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private int sqlColumnMetadataCount(Object output) {
        return sqlColumnMetadataCount(output, 0);
    }

    private int sqlColumnMetadataCount(Object output, int depth) {
        if (output == null || depth > 8) {
            return 0;
        }
        Object normalized = normalizeToolProtocolPayload(output);
        if (normalized != output) {
            return sqlColumnMetadataCount(normalized, depth + 1);
        }
        if (output instanceof List<?> list) {
            return looksLikeColumnMetadataRows(list) ? list.size() : 0;
        }
        if (!(output instanceof Map<?, ?> map)) {
            return 0;
        }

        Object rows = firstMapValue(map, "rows", "dataRows", "data_rows");
        if (rows instanceof List<?> rowList && looksLikeColumnMetadataRows(rowList)) {
            return rowList.size();
        }
        int metadataSearchColumnCount = metadataSearchColumnCount(map);
        if (metadataSearchColumnCount > 0) {
            return metadataSearchColumnCount;
        }
        Integer rowCount = integerValue(firstMapValue(map, "rowCount", "row_count", "returnedCount", "returned_count"));
        Object columns = firstMapValue(map, "columns");
        if (rowCount != null && rowCount > 0 && looksLikeColumnMetadataColumns(columns)) {
            return rowCount;
        }
        for (String key : List.of("structuredContent", "structured_content", "data", "result", "payload", "body", "output")) {
            Object nested = firstMapValue(map, key);
            int nestedCount = sqlColumnMetadataCount(nested, depth + 1);
            if (nestedCount > 0) {
                return nestedCount;
            }
        }
        Object content = firstMapValue(map, "content");
        if (content instanceof List<?> list) {
            for (Object item : list) {
                Object text = item instanceof Map<?, ?> itemMap ? firstMapValue(itemMap, "text", "content", "data") : item;
                int nestedCount = sqlColumnMetadataCount(text, depth + 1);
                if (nestedCount > 0) {
                    return nestedCount;
                }
            }
        }
        return 0;
    }

    private int metadataSearchColumnCount(Map<?, ?> map) {
        Object results = firstMapValue(map, "results", "items", "records");
        if (results instanceof List<?> resultList) {
            for (Object item : resultList) {
                if (!(item instanceof Map<?, ?> itemMap)) {
                    continue;
                }
                int count = metadataSearchColumnCount(itemMap);
                if (count > 0) {
                    return count;
                }
            }
        }
        Object columns = firstMapValue(map, "columns");
        if (columns instanceof List<?> columnList && looksLikeMetadataSearchColumns(columnList)) {
            return columnList.size();
        }
        Integer columnCount = integerValue(firstMapValue(map, "columnCount", "column_count"));
        return columnCount == null ? 0 : Math.max(0, columnCount);
    }

    private boolean looksLikeMetadataSearchColumns(List<?> columns) {
        if (columns == null || columns.isEmpty()) {
            return false;
        }
        return columns.stream().anyMatch(column -> {
            if (!(column instanceof Map<?, ?> map)) {
                return false;
            }
            return firstMapValue(map, "name", "columnName", "column_name", "COLUMN_NAME") != null
                && firstMapValue(map, "columnType", "dataType", "type", "column_type", "COLUMN_TYPE", "DATA_TYPE", "data_type") != null;
        });
    }

    private boolean looksLikeColumnMetadataRows(List<?> rows) {
        if (rows == null || rows.isEmpty()) {
            return false;
        }
        return rows.stream().anyMatch(row -> {
            if (!(row instanceof Map<?, ?> map)) {
                return false;
            }
            return firstMapValue(map, "COLUMN_NAME", "column_name") != null
                && firstMapValue(map, "COLUMN_TYPE", "column_type", "DATA_TYPE", "data_type") != null;
        });
    }

    private boolean looksLikeColumnMetadataColumns(Object columns) {
        if (!(columns instanceof List<?> list) || list.isEmpty()) {
            return false;
        }
        Set<String> normalizedColumns = list.stream()
            .filter(item -> item != null)
            .map(item -> String.valueOf(item).trim().toLowerCase(Locale.ROOT))
            .collect(Collectors.toSet());
        return normalizedColumns.contains("column_name")
            && (normalizedColumns.contains("column_type") || normalizedColumns.contains("data_type"));
    }

    private int discoveredAssetCount(Object output, String listKey) {
        return discoveredAssetCount(output, listKey, 0);
    }

    private int discoveredAssetCount(Object output, String listKey, int depth) {
        if (output == null || depth > 6) {
            return 0;
        }
        Object normalized = normalizeToolProtocolPayload(output);
        if (normalized != output) {
            return discoveredAssetCount(normalized, listKey, depth + 1);
        }
        if (!(output instanceof Map<?, ?> map)) {
            return output instanceof List<?> list ? list.size() : 0;
        }
        int explicit = discoveryValueCount(firstMapValue(map, listKey), listKey);
        if (explicit > 0) {
            return explicit;
        }
        for (String key : List.of("selectedAsset", "selected_asset", "selected", "asset", "template")) {
            int selected = discoveryValueCount(firstMapValue(map, key), listKey);
            if (selected > 0) {
                return selected;
            }
        }
        if ("templates".equals(listKey)) {
            int nestedTemplates = associatedTemplateCount(map, depth + 1);
            if (nestedTemplates > 0) {
                return nestedTemplates;
            }
        }
        Integer returnedCount = integerValue(firstMapValue(map, "returnedCount", "returned_count", "count"));
        if (returnedCount != null) {
            return Math.max(0, returnedCount);
        }
        Object explicitValue = firstMapValue(map, listKey);
        if (explicitValue != null) {
            int nestedExplicit = discoveredAssetCount(explicitValue, listKey, depth + 1);
            if (nestedExplicit > 0) {
                return nestedExplicit;
            }
        }
        for (String key : List.of("routingProjection", "preview", "structuredContent", "structured_content",
            "data", "result", "payload", "body", "output")) {
            Object nested = firstMapValue(map, key);
            if (nested != null) {
                int nestedCount = discoveredAssetCount(nested, listKey, depth + 1);
                if (nestedCount > 0) {
                    return nestedCount;
                }
            }
        }
        Object content = firstMapValue(map, "content");
        if (content instanceof List<?> list) {
            for (Object item : list) {
                Object text = item instanceof Map<?, ?> itemMap ? firstMapValue(itemMap, "text", "content", "data") : item;
                int nestedCount = discoveredAssetCount(text, listKey, depth + 1);
                if (nestedCount > 0) {
                    return nestedCount;
                }
            }
        }
        return 0;
    }

    private int associatedTemplateCount(Object value, int depth) {
        if (value == null || depth > 6) {
            return 0;
        }
        Object normalized = normalizeToolProtocolPayload(value);
        if (normalized != value) {
            return associatedTemplateCount(normalized, depth + 1);
        }
        if (value instanceof List<?> list) {
            return list.stream()
                .mapToInt(item -> associatedTemplateCount(item, depth + 1))
                .sum();
        }
        if (!(value instanceof Map<?, ?> map)) {
            return 0;
        }
        for (String key : List.of("associatedTemplates", "associated_templates", "sqlTemplates", "sql_templates")) {
            int count = discoveryValueCount(firstMapValue(map, key), "templates");
            if (count > 0) {
                return count;
            }
        }
        for (String key : List.of("results", "items", "hits", "candidates", "data", "result", "payload")) {
            int count = associatedTemplateCount(firstMapValue(map, key), depth + 1);
            if (count > 0) {
                return count;
            }
        }
        return 0;
    }

    private Object normalizeToolProtocolPayload(Object output) {
        return TOOL_PAYLOAD_NAVIGATOR.normalize(output);
    }

    private int listSize(Object value) {
        return value instanceof List<?> list ? list.size() : 0;
    }

    private int discoveryValueCount(Object value, String listKey) {
        if (value == null) {
            return 0;
        }
        if (value instanceof List<?> list) {
            long count = list.stream()
                .filter(item -> looksLikeDiscoveryItem(item, listKey))
                .count();
            return Math.toIntExact(Math.min(Integer.MAX_VALUE, count));
        }
        if (looksLikeDiscoveryItem(value, listKey)) {
            return 1;
        }
        return 0;
    }

    private boolean looksLikeDiscoveryItem(Object value, String listKey) {
        if (value == null) {
            return false;
        }
        if ("assets".equals(listKey)) {
            return looksLikeAssetDiscoveryItem(value);
        }
        if ("templates".equals(listKey)) {
            return looksLikeTemplateDiscoveryItem(value);
        }
        return value instanceof Map<?, ?> map && !map.isEmpty();
    }

    private boolean looksLikeAssetDiscoveryItem(Object value) {
        if (!(value instanceof Map<?, ?> map) || map.isEmpty()) {
            return false;
        }
        Object nestedAsset = firstMapValue(map, "asset", "datasource", "target");
        if (nestedAsset instanceof Map<?, ?> nestedMap && looksLikeAssetDiscoveryItem(nestedMap)) {
            return true;
        }
        return firstMapValue(map, "name", "assetName", "asset_name", "displayName", "toolName", "tool_name", "id") != null
            && firstMapValue(map, "environment", "env", "databaseType", "database_type", "toolName", "tool_name", "id") != null;
    }

    private boolean looksLikeTemplateDiscoveryItem(Object value) {
        if (!(value instanceof Map<?, ?> map) || map.isEmpty()) {
            return false;
        }
        return firstMapValue(map, "templateId", "template_id", "id", "code", "name") != null
            && firstMapValue(map, "parameterSchema", "parameter_schema", "scope", "targetLevel", "target_level",
                "databaseType", "database_type", "templateId", "template_id", "id") != null;
    }

    private int toolResultReviewMaxAttempts(ExecutionRequest request) {
        Object configured = request == null || request.attributes() == null
            ? null
            : request.attributes().get("toolResultReviewMaxAttempts");
        if (configured instanceof Number number) {
            return Math.max(1, Math.min(3, number.intValue()));
        }
        if (configured != null) {
            try {
                return Math.max(1, Math.min(3, Integer.parseInt(String.valueOf(configured))));
            } catch (NumberFormatException ignored) {
                return 3;
            }
        }
        return 1;
    }

    private Map<String, Object> executionLock(InterpretationPlan.Step step, StepReview review) {
        if (review == null || review.metadata() == null || !review.metadata().containsKey("evidenceEvaluation")) {
            return Map.of();
        }
        EvidenceExecutionLock lock = EvidenceExecutionLock.fromReview(
            step == null ? null : step.id(),
            step == null ? "" : step.toolName(),
            review.reason(),
            review.metadata()
        );
        EvidenceLockGraph lockGraph = EvidenceLockGraph.fromReview(
            step == null ? null : step.id(),
            step == null ? "" : step.toolName(),
            review.metadata(),
            lock
        );
        Map<String, Object> value = new LinkedHashMap<>(lock.toMetadata());
        value.put("lockGraph", lockGraph.toMetadata());
        value.put("reviewSatisfied", review.satisfied());
        return value;
    }

    private List<StepExecution> hydrateCompletedExecutionsFromEvents(String runId,
                                                                     Set<Integer> completedStepIds,
                                                                     Map<Integer, StepExecution> completed,
                                                                     Map<Integer, InterpretationPlan.Step> plannedSteps,
                                                                     ExecutionRequest request) {
        if (runStore == null || runId == null || runId.isBlank()
            || completedStepIds == null || completedStepIds.isEmpty() || completed == null
            || plannedSteps == null || plannedSteps.isEmpty()) {
            return List.of();
        }
        Map<Integer, AgentObservation> rawObservations = rawObservationsByStep(runId, request);
        Map<Integer, PlanStepCheckpoint> checkpoints = persistedCheckpointMap(runId);
        List<StepExecution> hydrated = new ArrayList<>();
        for (AgentRunEvent event : runStore.events(runId)) {
            if (event == null || event.type() != AgentRunEventType.OBSERVATION_RECORDED) {
                continue;
            }
            Map<String, Object> payload = asStringMap(event.payload());
            Map<String, Object> eventMetadata = asStringMap(payload.get("metadata"));
            if (!samePlanExecutionScope(eventMetadata, request)) {
                continue;
            }
            Integer stepId = integerValue(firstPresent(
                eventMetadata, "interpretationPlanStepId", "workflowStepId", "stepId"));
            if (stepId == null || !completedStepIds.contains(stepId) || completed.containsKey(stepId)) {
                continue;
            }
            AgentObservation rawObservation = rawObservations.get(stepId);
            Map<String, Object> metadata = rawObservation == null
                ? eventMetadata
                : new LinkedHashMap<>(rawObservation.metadata());
            if (!Boolean.TRUE.equals(booleanValue(firstPresent(metadata, "success", "toolSuccess")))) {
                continue;
            }
            String actionType = stringValue(firstPresent(
                metadata, "interpretationPlanActionType", "actionType"));
            String toolName = stringValue(firstPresent(metadata, "toolName", "source"));
            String storedDefinitionFingerprint = stringValue(firstPresent(
                metadata, "planStepDefinitionFingerprint", "definitionFingerprint"));
            InterpretationPlan.Step plannedStep = plannedSteps.get(stepId);
            if (!matchesStoredStepIdentity(
                plannedStep, actionType, toolName, storedDefinitionFingerprint)) {
                log.info("Ignored stale completed plan step after rewrite stepId={} storedAction={} "
                        + "storedTool={} plannedAction={} plannedTool={}",
                    stepId,
                    actionType,
                    toolName,
                    plannedStep == null ? null : plannedStep.actionType(),
                    plannedStep == null ? null : plannedStep.toolName());
                continue;
            }
            PlanStepCheckpoint checkpoint = checkpoints.get(stepId);
            if (checkpoint != null && !validCheckpoint(checkpoint, plannedStep, completed, request)) {
                log.info("Ignored stale completed plan step because its checkpoint dependency chain changed. "
                        + "runId={} stepId={}", runId, stepId);
                continue;
            }
            Object output = outputFromObservationMetadata(metadata);
            String finalAnswer = finalAnswerFromHydratedObservation(actionType, output, metadata);
            StepExecution execution = new StepExecution(
                stepId,
                actionType,
                toolName,
                true,
                output,
                null,
                null,
                finalAnswer,
                longValue(metadata.get("durationMs"), 0L),
                Map.of(
                    "hydratedFromRunStoreObservation", true,
                    "hydratedFromRawObservation", rawObservation != null
                )
            );
            completed.put(stepId, execution);
            hydrated.add(execution);
        }
        return List.copyOf(hydrated);
    }

    private Map<Integer, PlanStepCheckpoint> persistedCheckpointMap(String runId) {
        if (runStore == null || runId == null || runId.isBlank()) {
            return Map.of();
        }
        try {
            return runStore.planStepCheckpoints(runId).stream()
                .filter(Objects::nonNull)
                .filter(checkpoint -> checkpoint.stepId() != null)
                .collect(Collectors.toMap(
                    PlanStepCheckpoint::stepId,
                    checkpoint -> checkpoint,
                    (left, right) -> left.updatedAt() >= right.updatedAt() ? left : right,
                    LinkedHashMap::new
                ));
        } catch (RuntimeException ex) {
            log.warn("Failed to read plan checkpoints while hydrating observations. runId={} error={}",
                runId, ex.getMessage());
            return Map.of();
        }
    }

    private boolean matchesStoredStepIdentity(InterpretationPlan.Step plannedStep,
                                              String storedActionType,
                                              String storedToolName,
                                              String storedDefinitionFingerprint) {
        if (plannedStep == null || storedActionType == null
            || !storedActionType.equals(plannedStep.actionType())) {
            return false;
        }
        if (storedDefinitionFingerprint != null && !storedDefinitionFingerprint.isBlank()
            && !Objects.equals(storedDefinitionFingerprint, stepFingerprint(plannedStep))) {
            return false;
        }
        // A final answer belongs to the current plan revision. Reusing a terminal event from
        // an earlier revision can make Runtime report success without executing the current
        // final step, which is then correctly rejected by the workflow completion guard.
        if (plannedStep.finalAnswerAction()) {
            return false;
        }
        if (!"mcp_tool".equals(plannedStep.actionType())) {
            return true;
        }
        return !toolSemanticKey(storedToolName).isBlank()
            && toolSemanticKey(storedToolName).equals(toolSemanticKey(plannedStep.toolName()));
    }

    private Object outputFromObservationMetadata(Map<String, Object> metadata) {
        Object documentId = firstPresent(metadata, "stepOutputDocumentId", "step_output_document_id");
        if (documentId != null && runStore != null) {
            Object external = runStore.evidence(String.valueOf(documentId)).orElse(null);
            if (external != null) {
                return parseStoredOutput(external);
            }
        }
        Object stored = firstPresent(metadata, "stepOutput", "output", "data", "stepOutputPreview");
        return parseStoredOutput(stored);
    }

    private Object parseStoredOutput(Object stored) {
        if (stored == null) {
            return null;
        }
        if (!(stored instanceof String text)) {
            return stored;
        }
        String trimmed = text.trim();
        if (trimmed.isBlank()) {
            return null;
        }
        try {
            return RESULT_OBJECT_MAPPER.readValue(trimmed, Object.class);
        } catch (Exception ignored) {
            return trimmed;
        }
    }

    private String finalAnswerFromHydratedObservation(String actionType,
                                                      Object output,
                                                      Map<String, Object> metadata) {
        if (!"final_answer".equals(actionType)) {
            return null;
        }
        Object answer = output instanceof Map<?, ?> map
            ? firstPresent(asStringMap(map), "answer", "response", "text", "result")
            : null;
        if (answer == null) {
            answer = firstPresent(metadata, "finalAnswer", "final_answer", "answer");
        }
        return answer == null || String.valueOf(answer).isBlank() ? null : String.valueOf(answer);
    }

    private Map<Integer, AgentObservation> rawObservationsByStep(String runId, ExecutionRequest request) {
        if (runStore == null || runId == null || runId.isBlank()) {
            return Map.of();
        }
        Map<Integer, AgentObservation> observations = new LinkedHashMap<>();
        for (AgentObservation observation : runStore.observations(runId)) {
            if (observation == null || observation.metadata() == null) {
                continue;
            }
            if (!samePlanExecutionScope(observation.metadata(), request)) {
                continue;
            }
            Integer stepId = integerValue(firstPresent(
                observation.metadata(), "interpretationPlanStepId", "workflowStepId", "stepId"));
            if (stepId != null) {
                observations.put(stepId, observation);
            }
        }
        return observations;
    }

    private boolean sameWorkflowExecutionAttempt(Object storedAttempt, Object currentAttempt) {
        return normalizedWorkflowExecutionAttempt(storedAttempt)
            .equals(normalizedWorkflowExecutionAttempt(currentAttempt));
    }

    private String normalizedWorkflowExecutionAttempt(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return "0";
        }
        if (value instanceof Number number) {
            return String.valueOf(number.longValue());
        }
        return String.valueOf(value).trim();
    }

    private Map<String, Object> resolvedStepInput(InterpretationPlan.Step step,
                                                  ExecutionRequest request,
                                                  Map<Integer, StepExecution> completed) {
        return STEP_INPUT_COMPILER.compile(step, request, completed, new StepInputCompilationOperations());
    }

    private final class StepInputCompilationOperations implements PlanStepInputCompiler.Operations {
        public void applyBindings(InterpretationPlan.Step s, InterpretationPlan p, Map<Integer, StepExecution> c, Map<String, Object> i, ExecutionRequest r) { InterpretationPlanRuntime.this.applyBindings(s, p, c, i, r); }
        public boolean batchToolInput(Map<String, Object> i) { return InterpretationPlanRuntime.this.batchToolInput(i); }
        public boolean runtimeOwnedTemplateBatch(InterpretationPlan.Step s, InterpretationPlan p, Map<Integer, StepExecution> c) { return InterpretationPlanRuntime.this.runtimeOwnedTemplateBatch(s, p, c); }
        public void bridgeBatchTemplateInvocations(InterpretationPlan.Step s, ExecutionRequest r, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.bridgeBatchTemplateInvocations(s, r, c, i); }
        public void establishRuntimeTemplateBinding(InterpretationPlan.Step s, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.establishRuntimeTemplateBinding(s, c, i); }
        public void normalizeModelInvocationEnvelope(InterpretationPlan.Step s, Map<String, Object> i) { InterpretationPlanRuntime.this.normalizeModelInvocationEnvelope(s, i); }
        public void normalizeWebSearchInput(InterpretationPlan.Step s, ExecutionRequest r, Map<String, Object> i) { InterpretationPlanRuntime.this.normalizeWebSearchInput(s, r, i); }
        public void applyPublishedInputAdapterContract(InterpretationPlan.Step s, ExecutionRequest r, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.applyPublishedInputAdapterContract(s, r, c, i); }
        public Map<String, Object> applyStepInputEnricher(InterpretationPlan.Step s, ExecutionRequest r, Map<Integer, StepExecution> c, Map<String, Object> i) { return InterpretationPlanRuntime.this.applyStepInputEnricher(s, r, c, i); }
        public void normalizeDiscoveryRoutingInput(InterpretationPlan.Step s, ExecutionRequest r, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.normalizeDiscoveryRoutingInput(s, r, c, i); }
        public void compileDirectToolArguments(InterpretationPlan.Step s, ExecutionRequest r, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.compileDirectToolArguments(s, r, c, i); }
        public void hydrateExecutionContextFromCompletedAssets(InterpretationPlan.Step s, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.hydrateExecutionContextFromCompletedAssets(s, c, i); }
        public void normalizeSqlExecutionContext(InterpretationPlan.Step s, Map<String, Object> i) { InterpretationPlanRuntime.this.normalizeSqlExecutionContext(s, i); }
        public Map<Integer, StepExecution> resolveTemplateContractFromMcp(InterpretationPlan.Step s, ExecutionRequest r, Map<Integer, StepExecution> c, Map<String, Object> i) { return InterpretationPlanRuntime.this.resolveTemplateContractFromMcp(s, r, c, i); }
        public void bridgeTemplateInvocation(InterpretationPlan.Step s, ExecutionRequest r, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.bridgeTemplateInvocation(s, r, c, i); }
        public void validateTemplateExecutionArgumentContract(InterpretationPlan.Step s, Map<String, Object> i) { InterpretationPlanRuntime.this.validateTemplateExecutionArgumentContract(s, i); }
        public void hydrateExecutionContextFromTemplateMetadata(InterpretationPlan.Step s, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.hydrateExecutionContextFromTemplateMetadata(s, c, i); }
        public void hydrateSqlMetadataParametersFromMetadataSearch(InterpretationPlan.Step s, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.hydrateSqlMetadataParametersFromMetadataSearch(s, c, i); }
        public void repairTableScopedSqlTemplate(InterpretationPlan.Step s, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.repairTableScopedSqlTemplate(s, c, i); }
        public void enforceAgentRuntimeEnvironment(InterpretationPlan.Step s, ExecutionRequest r, Map<String, Object> i) { InterpretationPlanRuntime.this.enforceAgentRuntimeEnvironment(s, r, i); }
        public void validateRequiredExecutionTemplate(InterpretationPlan.Step s, Map<String, Object> i, Map<Integer, StepExecution> c) { InterpretationPlanRuntime.this.validateRequiredExecutionTemplate(s, i, c); }
        public void enforceCanonicalAssetContinuity(InterpretationPlan.Step s, Map<Integer, StepExecution> c, Map<String, Object> i) { InterpretationPlanRuntime.this.enforceCanonicalAssetContinuity(s, c, i); }
        public String runtimeParameterProtocolMarker() { return "runtimeParameterProtocolApplied"; }
        public String modelRetrievalGateKey() { return MODEL_RETRIEVAL_GATE_KEY; }
        public boolean isCrawlerTool(String name) { return InterpretationPlanRuntime.this.isCrawlerTool(name); }
        public List<String> selectedUrlsFromCompletedWebSearch(Map<Integer, StepExecution> c) { return InterpretationPlanRuntime.this.selectedUrlsFromCompletedWebSearch(c); }
        public boolean hasNonBlankUrl(Map<String, Object> i) { return hasNonBlank(i, "url", "href", "sourceUrl", "source_url"); }
    }

    private Map<String, Object> applyStepInputEnricher(InterpretationPlan.Step step,
                                                       ExecutionRequest request,
                                                       Map<Integer, StepExecution> completed,
                                                       Map<String, Object> input) {
        if (stepInputEnricher == null || step == null || input == null) {
            return Map.of();
        }
        if (TOOL_PAYLOAD_NAVIGATOR.discoveryRole(input, workflowRole(step.toolName(), request))
            == ToolWorkflowRole.TEMPLATE_DISCOVERY && input.get("cursor") instanceof String cursor
            && !cursor.isBlank()) {
            // A publisher cursor binds an already executed query. Rewriting its search
            // terms here invalidates that binding and cannot improve this page request.
            return Map.of();
        }
        Map<String, Object> enriched = stepInputEnricher.enrich(new StepInputEnrichmentRequest(
            step,
            java.util.Collections.unmodifiableMap(new LinkedHashMap<>(input)),
            completed == null ? Map.of() : Map.copyOf(completed),
            request
        ));
        if (enriched == null) {
            return Map.of();
        }
        Map<String, Object> gate = new LinkedHashMap<>(
            asStringMap(enriched.remove(MODEL_RETRIEVAL_GATE_KEY))
        );
        input.clear();
        input.putAll(enriched);
        return gate;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> restoreOriginalRetrievalArguments(Map<String, Object> enhanced,
                                                                  Map<String, Object> gate) {
        Map<String, Object> restored = deepMutableMap(enhanced);
        Map<String, Object> originalValues = asStringMap(gate.get("originalValues"));
        for (Map.Entry<String, Object> entry : originalValues.entrySet()) {
            putNestedValue(restored, entry.getKey(), entry.getValue());
        }
        for (String path : stringValues(gate.get("originallyAbsentPaths"))) {
            removeNestedValue(restored, path);
        }
        return restored;
    }

    private boolean equivalentTemplateRetrievalRequest(String toolName,
                                                       Map<String, Object> enhanced,
                                                       Map<String, Object> original) {
        String normalizedTool = toolName == null ? "" : toolName.toLowerCase(java.util.Locale.ROOT);
        if (!(normalizedTool.contains("template_query") || normalizedTool.contains("template_search"))
            || enhanced == null || original == null
            || !(enhanced.get("filters") instanceof Map<?, ?>)
            || !(original.get("filters") instanceof Map<?, ?>)) {
            return false;
        }
        for (String key : List.of("filters", "limit", "targetKind", "assetType", "finalDecision")) {
            if (!Objects.equals(enhanced.get(key), original.get(key))) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> deepMutableMap(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (source == null) {
            return result;
        }
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> map) {
                value = deepMutableMap((Map<String, Object>) map);
            }
            result.put(entry.getKey(), value);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private void putNestedValue(Map<String, Object> root, String path, Object value) {
        String[] segments = path.split("\\.");
        Map<String, Object> current = root;
        for (int index = 0; index < segments.length - 1; index++) {
            Object nested = current.get(segments[index]);
            Map<String, Object> next = nested instanceof Map<?, ?>
                ? deepMutableMap((Map<String, Object>) nested)
                : new LinkedHashMap<>();
            current.put(segments[index], next);
            current = next;
        }
        current.put(segments[segments.length - 1], value);
    }

    @SuppressWarnings("unchecked")
    private void removeNestedValue(Map<String, Object> root, String path) {
        String[] segments = path.split("\\.");
        Map<String, Object> current = root;
        for (int index = 0; index < segments.length - 1; index++) {
            Object nested = current.get(segments[index]);
            if (!(nested instanceof Map<?, ?> map)) {
                return;
            }
            current = (Map<String, Object>) map;
        }
        current.remove(segments[segments.length - 1]);
    }

    private boolean canAcquireBeforeReuse(InterpretationPlan.Step step, ExecutionRequest request,
            Map<Integer, StepExecution> completed, String tool, Map<String, Object> input) {
        if (!Boolean.TRUE.equals(request.attributes().get(ACQUIRE_BEFORE_PARAMETER_REUSE))
                || request.attributes().containsKey("harnessToolRequestId")
                || !(input.get("calls") instanceof List<?> calls) || calls.size() < 2
                || runtimeOwnedDiagnosticBatch(step, request.plan())
                || request.toolRegistry() == null || !readOnlyTemplateExecutor(request, tool)) return false;
        var selection = reviewedTemplateSelectionExecution(step, request.plan(), completed);
        if (!executionTimeParameterBinding(selection)) return false;
        var runnable = calls.stream().map(this::asStringMap)
            .filter(call -> !call.containsKey("preflightErrorCode")).toList();
        if (!runnable.stream().allMatch(call ->
                readOnlyTemplateExecutor(request, firstText(stringValue(call.get("toolName")), tool)))) return false;
        var context = templateParameterEvidenceContext(request, completed);
        return runnable.stream().anyMatch(call -> {
            var arguments = asStringMap(call.get("arguments"));
            String templateId = canonicalTemplateId(arguments.get("templateId"));
            return templateId != null && firstMapValue(arguments, "parameterProtocol", "parameter_protocol") == null
                && !pendingTemplateParameters(templateId, templateMetadataById(selection.output(), templateId),
                    arguments, context).isEmpty();
        });
    }

    private boolean readOnlyTemplateExecutor(ExecutionRequest request, String tool) {
        return readOperation(request.toolRegistry().getToolMetadata(tool));
    }

    private boolean readOperation(ToolMetadata metadata) {
        return metadata != null && Set.of("read", "read_sql").contains(
            Objects.toString(metadata.getOperationType(), "").toLowerCase(Locale.ROOT));
    }

    private List<Map<String, Object>> templatePreflightRepairs(Map<String, Object> input) {
        if (!(input.get("calls") instanceof List<?> calls)) return List.of();
        return calls.stream().map(this::asStringMap).filter(call -> call.get("preflightErrorCode") != null)
            .map(call -> Map.<String, Object>of(
                "templateId", firstText(stringValue(asStringMap(call.get("arguments")).get("templateId")), stringValue(call.get("callId"))),
                "terminalStatus", "BLOCKED", "errorCode", String.valueOf(call.get("preflightErrorCode")),
                "reason", firstText(stringValue(call.get("preflightMessage")), "Runtime preflight blocked unsafe invocation")))
            .toList();
    }

    private ToolRuntimeExecution acquireTemplateBatchInOrder(InterpretationPlan.Step step, ExecutionRequest request,
            Map<Integer, StepExecution> completed, ToolRuntimeRequest batchRequest) {
        var input = batchRequest.getToolInput().getParameters();
        var calls = (List<?>) input.get("calls");
        var effective = new ArrayList<Map<String, Object>>();
        var receipts = new ArrayList<ToolCallResult>();
        var reuse = new TemplateParameterReuse();
        ToolRuntimeExecution last = null;
        String startedAt = null;
        String completedAt = null;
        int invocations = 0;
        for (int index = 0; index < calls.size(); index++) {
            var call = asStringMap(calls.get(index));
            reuse.begin();
            var prepared = prepareTemplateAcquisition(step, request, completed, input, call, reuse);
            String role = "TEMPLATE_ACQUISITION_" + (index + 1);
            last = executePlanTool(step, request, role, templateAcquisitionRequest(batchRequest, prepared));
            var result = templateAcquisitionReceipt(last);
            if (result == null || result.results().size() != 1) {
                return last; // Surface an outer policy decision or malformed receipt immediately.
            }
            invocations += result.summary().remoteToolInvocations();
            if (startedAt == null) startedAt = result.startedAt();
            var child = result.results().get(0);
            var preparedCall = asStringMap(((List<?>) prepared.get("calls")).get(0));
            // Only a remote argument rejection can add information. Preflight already used the full question.
            String parameterError = preparedCall.containsKey("preflightErrorCode")
                ? null : templateAcquisitionParameterError(child);
            if (parameterError != null) {
                reuse.retry(parameterError);
                var corrected = prepareTemplateAcquisition(step, request, completed, input, call, reuse);
                var originalArguments = asStringMap(preparedCall.get("arguments")).get("parameters");
                var correctedCall = asStringMap(((List<?>) corrected.get("calls")).get(0));
                Object correctedArguments = asStringMap(correctedCall.get("arguments")).get("parameters");
                if (reuse.requestedThisCall && (correctedCall.containsKey("preflightErrorCode")
                        || !Objects.equals(originalArguments, correctedArguments))) {
                    var retried = executePlanTool(step, request, role + "_PARAMETER_RETRY",
                        templateAcquisitionRequest(batchRequest, corrected));
                    var retry = templateAcquisitionReceipt(retried);
                    if (retry == null || retry.results().size() != 1) {
                        return retried;
                    }
                    invocations += retry.summary().remoteToolInvocations();
                    prepared = corrected;
                    result = retry;
                    child = retry.results().get(0);
                    last = retried;
                } else {
                    reuse.clearCapture();
                }
            }
            if ("SUCCESS".equalsIgnoreCase(child.status())) reuse.accept();
            completedAt = result.completedAt();
            effective.add(asStringMap(((List<?>) prepared.get("calls")).get(0)));
            receipts.add(child.withSequence(receipts.size() + 1));
        }
        input.put("calls", effective);
        return combineTemplateAcquisitions(last, batchRequest, receipts, startedAt, completedAt, invocations);
    }

    private Map<String, Object> prepareTemplateAcquisition(InterpretationPlan.Step step, ExecutionRequest request,
            Map<Integer, StepExecution> completed, Map<String, Object> input, Map<String, Object> call,
            TemplateParameterReuse reuse) {
        var prepared = new LinkedHashMap<>(input);
        prepared.put("calls", List.of(call));
        prepared.put("executionMode", "SEQUENTIAL");
        bridgeBatchTemplateInvocations(step, request, completed, prepared, reuse);
        return prepared;
    }

    private ToolRuntimeRequest templateAcquisitionRequest(ToolRuntimeRequest source, Map<String, Object> parameters) {
        var attributes = new LinkedHashMap<>(source.getAttributes());
        attributes.put("runtimeOwnedTemplatePreflight", true);
        var input = source.getToolInput();
        return ToolRuntimeRequest.builder().toolName(source.getToolName()).runtimeMode(source.getRuntimeMode())
            .requestId(source.getRequestId()).conversationId(source.getConversationId()).tenantId(source.getTenantId())
            .userId(source.getUserId()).allowedTools(source.getAllowedTools()).attributes(attributes)
            .toolInput(ToolInput.builder().requestId(input.getRequestId()).conversationId(input.getConversationId())
                .userId(input.getUserId()).context(input.getContext()).parameters(parameters).build()).build();
    }

    private ToolCallBatchResult templateAcquisitionReceipt(ToolRuntimeExecution execution) {
        Object data = execution == null || execution.output() == null ? null : execution.output().getData();
        if (data instanceof ToolCallBatchResult batch) return batch;
        // Temporal transports ToolOutput.data as a generic object.
        if (data instanceof Map<?, ?> payload && payload.get("batchId") instanceof String
                && payload.get("summary") instanceof Map<?, ?> && payload.get("results") instanceof List<?>) {
            return RESULT_OBJECT_MAPPER.convertValue(payload, ToolCallBatchResult.class);
        }
        return null;
    }

    private String templateAcquisitionParameterError(ToolCallResult child) {
        var error = child.error();
        if (error == null || "SUCCESS".equalsIgnoreCase(child.status())) return null;
        String code = stringValue(error.get("code"));
        var parameterErrors = Set.of("INVALID_TOOL_ARGUMENTS", "REQUIRED_PARAMETER_MISSING", "PARAMETER_REQUIRED",
            "TEMPLATE_PARAMETER_PROTOCOL_REQUIRED", "TEMPLATE_PARAMETER_PROTOCOL_INCOMPLETE");
        if (code != null && parameterErrors.contains(code)) return code;
        // Some MCP publishers wrap a structured argument error in a generic exception.
        if (!Set.of("IllegalArgumentException", "TOOL_FAILED").contains(Objects.toString(code, ""))) return null;
        String message = stringValue(error.get("message"));
        int separator = message == null ? -1 : message.indexOf(':');
        if (separator <= 0) return null;
        String prefix = message.substring(0, separator).strip();
        return parameterErrors.contains(prefix) ? prefix : null;
    }

    private ToolRuntimeExecution combineTemplateAcquisitions(ToolRuntimeExecution last, ToolRuntimeRequest request,
            List<ToolCallResult> results, String startedAt, String completedAt, int invocations) {
        int success = 0;
        int blocked = 0;
        int skipped = 0;
        for (var result : results) {
            switch (Objects.toString(result.status(), "")) {
                case "SUCCESS" -> success++;
                case "BLOCKED" -> blocked++;
                case "NOT_EXECUTED" -> skipped++;
                default -> { }
            }
        }
        int failed = results.size() - success - blocked - skipped;
        String status = success == results.size() ? "SUCCESS" : success > 0 ? "PARTIAL_SUCCESS" : "FAILED";
        var policy = asStringMap(request.getAttributes().get("resultHandlingPolicy"));
        boolean summarize = !Boolean.TRUE.equals(firstMapValue(policy, "failRunWhenAnyChildFails", "fail_run_when_any_child_fails"))
            && !Boolean.FALSE.equals(firstMapValue(policy, "continueOnPartialSuccess", "continue_on_partial_success"));
        boolean successful = success == results.size() || summarize && success > 0;
        var input = request.getToolInput().getParameters();
        var summary = new ToolCallBatchResult.Summary(results.size(), success, failed, blocked, skipped, invocations);
        var counts = new ToolCallBatchResult.Cardinality(results.size(), results.size(),
            (int) results.stream().filter(ToolCallResult::invoked).count(), results.size());
        var batch = new ToolCallBatchResult(stringValue(input.get("batchId")), "SEQUENTIAL", startedAt, completedAt,
            status, counts, summary, results);
        var metadata = new LinkedHashMap<>(last.output().getMetadata());
        metadata.put("executionStatus", status);
        metadata.put("outcome", status.toLowerCase(Locale.ROOT));
        metadata.put("remoteToolInvocationCount", invocations);
        metadata.put("declaredCheckCount", counts.declaredCheckCount());
        metadata.put("compiledCallCount", counts.compiledCallCount());
        metadata.put("executedCallCount", counts.executedCallCount());
        metadata.put("resultCount", counts.resultCount());
        var output = ToolOutput.builder().success(successful).data(batch).metadata(metadata)
            .message("Tool call batch completed with status " + status)
            .errorMessage(successful ? null : "Tool call batch completed with status " + status)
            .exceptionType(successful ? null : status).build();
        var trace = com.chatchat.common.interaction.InteractionToolTrace.builder().toolName(request.getToolName())
            .success(successful).input(input).output(output.getMessage()).errorMessage(output.getErrorMessage())
            .runtimeMetadata(metadata).build();
        return new ToolRuntimeExecution(output, last.metadata(), trace, status.toLowerCase(Locale.ROOT), metadata);
    }

    private final class TemplateParameterReuse {
        private final Map<Map<String, Object>, Map<String, Object>> verified = new LinkedHashMap<>();
        private final Set<Map<String, Object>> unresolved = new LinkedHashSet<>();
        private final Set<Map<String, Object>> conflicting = new LinkedHashSet<>();
        private Map<Map<String, Object>, Map<String, Object>> captured = Map.of();
        private boolean requestedThisCall;
        private boolean retrying;
        private String feedback;

        private void begin() {
            retrying = false;
            feedback = null;
            requestedThisCall = false;
            clearCapture();
        }

        private void retry(String code) {
            begin();
            retrying = true;
            feedback = code;
        }

        private void clearCapture() {
            captured = Map.of();
        }

        private void accept() {
            captured.forEach((field, argument) -> {
                if (conflicting.contains(field)) return;
                var previous = verified.putIfAbsent(field, argument);
                if (previous != null && !Objects.equals(previous.get("value"), argument.get("value"))) {
                    verified.remove(field);
                    conflicting.add(field);
                }
            });
        }

        private Map<String, Object> availableFor(Map<String, Object> schema) {
            if (retrying) return Map.of();
            var available = new LinkedHashMap<String, Object>();
            asStringMap(schema.get("properties")).forEach((name, field) -> {
                if (!userEditableTemplateParameter(name, asStringMap(field))) return;
                var value = verified.get(reusableParameterContract(schema, name, field));
                if (value != null) available.put(name, value);
            });
            return available;
        }

        private void capture(Map<String, Object> schema, Map<String, TemplateInvocationBridge.ParameterEvidence> parameters) {
            var fields = asStringMap(schema.get("properties"));
            var evidence = new LinkedHashMap<Map<String, Object>, Map<String, Object>>();
            parameters.forEach((name, source) -> {
                if (!TemplateInvocationBridge.USER_QUERY_SOURCE.equals(source.source())
                        || !(source.reference().get("quote") instanceof String quote) || !fields.containsKey(name)
                        || !userEditableTemplateParameter(name, asStringMap(fields.get(name)))) return;
                var reference = new LinkedHashMap<String, Object>();
                reference.put("quote", quote);
                if ("model".equals(source.reference().get("interpretation"))) reference.put("interpretation", "model");
                evidence.put(reusableParameterContract(schema, name, fields.get(name)),
                    Map.of("source", source.source(), "value", source.verifiedValue(), "evidence", reference));
            });
            captured = evidence;
        }
    }

    private Map<String, Object> reusableParameterContract(Map<String, Object> schema, String name, Object field) {
        var property = new LinkedHashMap<>(asStringMap(field));
        for (String key : List.of("default", "defaultValue", "default_value", "example", "examples")) property.remove(key);
        var contract = new LinkedHashMap<>(Map.<String, Object>of("name", name, "property", property));
        for (String key : List.of("$defs", "definitions")) {
            if (schema.containsKey(key)) contract.put(key, schema.get(key));
        }
        return contract;
    }

    private boolean batchToolInput(Map<String, Object> input) {
        if (input == null) {
            return false;
        }
        Object rawCalls = firstPresent(input, "calls", "toolCalls", "tool_calls");
        return rawCalls instanceof List<?> calls && !calls.isEmpty();
    }

    private boolean runtimeOwnedDiagnosticBatch(InterpretationPlan.Step step,
                                                InterpretationPlan plan) {
        if (step == null || step.id() == null || plan == null || plan.plan() == null
            || plan.plan().diagnosticProfile() == null
            || plan.plan().diagnosticProfile().checks() == null) {
            return false;
        }
        long requiredChecks = plan.plan().diagnosticProfile().checks().stream()
            .filter(Objects::nonNull)
            .filter(check -> !Boolean.FALSE.equals(check.required()))
            .filter(check -> check.stepIds() != null && check.stepIds().contains(step.id()))
            .count();
        return requiredChecks >= 2;
    }

    private boolean runtimeOwnedTemplateBatch(InterpretationPlan.Step step,
                                              InterpretationPlan plan,
                                              Map<Integer, StepExecution> completed) {
        return runtimeOwnedDiagnosticBatch(step, plan)
            || runtimeOwnedReviewedTemplateBatch(step, plan, completed);
    }

    private boolean publishedSupply(StepExecution selection) {
        return selection != null && Boolean.TRUE.equals(selection.metadata().get("publishedDataSupply"));
    }

    private boolean executionTimeParameterBinding(StepExecution selection) {
        return publishedSupply(selection) || selection != null
            && "CLINE_TEMPLATE_SELECTION".equals(selection.metadata().get("toolResultReviewMode"));
    }

    private boolean runtimeOwnedReviewedTemplateBatch(InterpretationPlan.Step step,
                                                       InterpretationPlan plan,
                                                       Map<Integer, StepExecution> completed) {
        if (step == null || !isTemplateExecutionTool(step.toolName())) {
            return false;
        }
        StepExecution selection = reviewedTemplateSelectionExecution(step, plan, completed);
        return publishedSupply(selection) && !reviewedSelectedTemplateIds(selection).isEmpty()
            || reviewedSelectedTemplateIds(selection).size() >= 2
            || (!reviewedSelectedTemplateIds(selection).isEmpty()
                && runtimeSelectedAssetContexts(workflowAncestorExecutions(step, plan, completed)).size() > 1)
            || reviewedInvocationCount(selection == null ? null : selection.output(), 0) >= 2;
    }

    @SuppressWarnings("unchecked")
    private int reviewedInvocationCount(Object value, int depth) {
        if (value == null || depth > 8) return 0;
        if (value instanceof Iterable<?> iterable) {
            int count = 0;
            for (Object item : iterable) count += reviewedInvocationCount(item, depth + 1);
            return count;
        }
        if (!(value instanceof Map<?, ?> raw)) return 0;
        Map<String, Object> map = new LinkedHashMap<>((Map<String, Object>) raw);
        Object selection = map.get("runtimeTemplateSelection");
        if (selection instanceof Map<?, ?> rawSelection) {
            Object reviewed = new LinkedHashMap<>((Map<String, Object>) rawSelection)
                .get("reviewedInvocations");
            if (reviewed instanceof Collection<?> collection) return collection.size();
        }
        int count = 0;
        for (Object nested : map.values()) count += reviewedInvocationCount(nested, depth + 1);
        return count;
    }

    private List<Map<String, Object>> reviewedTemplateInvocations(Object value) {
        List<Map<String, Object>> result = new ArrayList<>();
        collectReviewedTemplateInvocations(value, result, 0);
        return result.size() <= ToolCallBatchSchema.DEFAULT_MAX_CALLS
            ? List.copyOf(result) : List.of();
    }

    @SuppressWarnings("unchecked")
    private void collectReviewedTemplateInvocations(Object value,
                                                     List<Map<String, Object>> result,
                                                     int depth) {
        if (value == null || depth > 8) return;
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) collectReviewedTemplateInvocations(item, result, depth + 1);
            return;
        }
        if (!(value instanceof Map<?, ?> raw)) return;
        Map<String, Object> map = new LinkedHashMap<>((Map<String, Object>) raw);
        Object selection = map.get("runtimeTemplateSelection");
        if (selection instanceof Map<?, ?> rawSelection) {
            Object reviewed = new LinkedHashMap<>((Map<String, Object>) rawSelection)
                .get("reviewedInvocations");
            if (reviewed instanceof Iterable<?> iterable) {
                for (Object item : iterable) {
                    if (item instanceof Map<?, ?> rawInvocation) {
                        result.add(new LinkedHashMap<>((Map<String, Object>) rawInvocation));
                    }
                }
            }
            return;
        }
        for (Object nested : map.values()) collectReviewedTemplateInvocations(nested, result, depth + 1);
    }

    private String boundedReviewedCallId(String bindingId, int ordinal) {
        String normalized = bindingId == null ? "" : bindingId.trim()
            .replaceAll("[^A-Za-z0-9._:-]", "-");
        if (normalized.isBlank()) return "template-binding-" + ordinal;
        String value = "template-binding-" + ordinal + "-" + normalized;
        return value.length() <= 128 ? value : value.substring(0, 128);
    }

    private boolean declaresBatchTransport(Map<String, Object> input) {
        return input != null && (input.containsKey("calls")
            || input.containsKey("toolCalls") || input.containsKey("tool_calls"));
    }

    /**
     * Applies the same Runtime-owned discovery and parameter-evidence contract to every child of
     * a model-produced batch. A batch is only a transport optimization; it must not bypass the
     * scalar template invocation bridge.
     */
    @SuppressWarnings("unchecked")
    private void bridgeBatchTemplateInvocations(InterpretationPlan.Step step,
                                                ExecutionRequest request,
                                                Map<Integer, StepExecution> completed,
                                                Map<String, Object> input) {
        bridgeBatchTemplateInvocations(step, request, completed, input, null);
    }

    @SuppressWarnings("unchecked")
    private void bridgeBatchTemplateInvocations(InterpretationPlan.Step step, ExecutionRequest request,
            Map<Integer, StepExecution> completed, Map<String, Object> input, TemplateParameterReuse acquisitionReuse) {
        boolean governedDiscoveryAvailable = completed != null && completed.values().stream()
            .anyMatch(execution -> execution != null && execution.success()
                && isTemplateDiscoveryExecution(execution));
        if (!governedDiscoveryAvailable) {
            return;
        }
        Object rawCalls = firstPresent(input, "calls", "toolCalls", "tool_calls");
        if (!(rawCalls instanceof List<?> calls)) {
            return;
        }
        StepExecution selection = reviewedTemplateSelectionExecution(step, request == null ? null : request.plan(), completed);
        List<Map<String, Object>> bridgedCalls = new ArrayList<>();
        var proposals = new LinkedHashMap<Map<String, Object>, Map<String, Object>>();
        boolean batchPreflight = acquisitionReuse == null;
        var reuse = batchPreflight ? new TemplateParameterReuse() : acquisitionReuse;
        var unresolvedContracts = reuse.unresolved;
        var evidenceContext = templateParameterEvidenceContext(request, completed);
        for (int index = 0; index < calls.size(); index++) {
            if (!(calls.get(index) instanceof Map<?, ?> rawCall)) {
                throw new IllegalStateException("TEMPLATE_BATCH_CONTRACT_FAILED: call " + index
                    + " must be an object");
            }
            Map<String, Object> call = new LinkedHashMap<>((Map<String, Object>) rawCall);
            String preflightErrorCode = stringValue(firstMapValue(
                call, "preflightErrorCode", "preflight_error_code"));
            if (preflightErrorCode != null && !preflightErrorCode.isBlank()) {
                bridgedCalls.add(call);
                log.info("InterpretationPlan retained terminal preflight result for Runtime-owned "
                        + "batch child: stepId={}, callIndex={}, callId={}, errorCode={}",
                    step == null ? null : step.id(), index,
                    firstMapValue(call, "callId", "call_id"), preflightErrorCode);
                continue;
            }
            Object rawArguments = firstMapValue(call, "arguments", "input");
            if (!(rawArguments instanceof Map<?, ?> argumentMap)) {
                throw new IllegalStateException("TEMPLATE_BATCH_CONTRACT_FAILED: call " + index
                    + " arguments must be an object");
            }
            Map<String, Object> arguments = new LinkedHashMap<>((Map<String, Object>) argumentMap);
            String childTool = firstText(
                stringValue(firstMapValue(call, "toolName", "tool_name")),
                step == null ? null : step.toolName()
            );
            String templateId = canonicalTemplateId(firstValueAtAnyPath(arguments,
                "$.templateId", "$.template", "$.template_id"));
            if (templateId == null) {
                throw new IllegalStateException("TEMPLATE_BATCH_CONTRACT_FAILED: call " + index
                    + " has no Runtime-bound template id");
            }
            Map<String, Object> templateMetadata = publishedSupply(selection)
                ? templateMetadataById(selection.output(), templateId) : completedTemplateMetadata(completed, templateId);
            if (templateMetadata.isEmpty()) {
                throw new IllegalStateException("TEMPLATE_BATCH_CONTRACT_FAILED: call " + index
                    + " template " + templateId + " was not returned by completed discovery");
            }
            Object rawProtocol = firstMapValue(arguments, "parameterProtocol", "parameter_protocol");
            Map<String, Object> protocol = rawProtocol instanceof Map<?, ?> map
                ? new LinkedHashMap<>((Map<String, Object>) map)
                : null;
            TemplateInvocationBridge.BridgeResult bridged;
            try {
                boolean supplementary = false;
                if (protocol == null && executionTimeParameterBinding(selection)) {
                    var schema = templateParameterSchema(templateMetadata);
                    var reused = reuse.availableFor(schema);
                    var known = TEMPLATE_INVOCATION_BRIDGE.groundedTemplateParameters(templateId, templateMetadata,
                        asStringMap(arguments.get("parameters")), evidenceContext);
                    var reusedArguments = new LinkedHashMap<>(reused);
                    reusedArguments.keySet().removeAll(known.keySet());
                    var covered = new LinkedHashSet<>(known.keySet());
                    covered.addAll(reusedArguments.keySet());
                    // A previous extraction covers only matching field contracts. Optional
                    // fields with defaults still need the user's scope on a new template.
                    var needed = new LinkedHashSet<>(unboundTemplateParameterCandidates(schema, Map.of()));
                    needed.addAll(missingRequiredTemplateParameters(templateMetadata, Map.of("parameters", known)));
                    if (!reuse.retrying) needed.removeAll(covered);
                    var missing = new LinkedHashSet<String>();
                    var fields = asStringMap(schema.get("properties"));
                    if (!reuse.retrying) {
                        // The extractor receives the same original question for every template in this step.
                        // Reuse only explicit misses for identical fields. Grounded values take precedence.
                        needed.stream().filter(name -> unresolvedContracts.contains(
                            reusableParameterContract(schema, name, fields.get(name)))).forEach(missing::add);
                        needed.removeAll(missing);
                    }
                    if (!needed.isEmpty()) {
                        var descriptor = parameterDescriptor(templateId, schema, needed);
                        reuse.requestedThisCall = true;
                        if (reuse.retrying) {
                            var retryDescriptor = new LinkedHashMap<>(descriptor);
                            retryDescriptor.put("parameterFeedback", reuse.feedback);
                            descriptor = retryDescriptor;
                        }
                        protocol = proposals.computeIfAbsent(descriptor, candidate -> scopedParameterProtocol(
                            requestTemplateParameters(step, request, completed, candidate), templateId, step.id()));
                        if (protocol.isEmpty()) {
                            call.put("preflightErrorCode", "TEMPLATE_PARAMETERS_UNAVAILABLE");
                            call.put("preflightMessage", "Required parameters were unavailable for the published template");
                            bridgedCalls.add(call);
                            continue;
                        }
                        if (!reuse.retrying
                                && TemplateInvocationBridge.PROTOCOL_VERSION.equals(protocol.get("protocol_version"))) {
                            var supplied = asStringMap(protocol.get("arguments"));
                            stringValues(protocol.get("unresolved_parameters")).stream()
                                .filter(name -> needed.contains(name) && !supplied.containsKey(name))
                                .map(name -> reusableParameterContract(schema, name, fields.get(name)))
                                .forEach(unresolvedContracts::add);
                        }
                    }
                    if (!reusedArguments.isEmpty() || !missing.isEmpty()) {
                        var combined = new LinkedHashMap<>(reusedArguments);
                        var merged = new LinkedHashMap<String,Object>();
                        if (protocol != null) {
                            merged.putAll(protocol);
                            combined.putAll(asStringMap(protocol.get("arguments")));
                            missing.addAll(stringValues(protocol.get("unresolved_parameters")));
                        } else {
                            merged.put("protocol_version", TemplateInvocationBridge.PROTOCOL_VERSION);
                            merged.put("template_id", templateId);
                            merged.put("step_id", step.id());
                        }
                        merged.put("arguments", combined);
                        merged.put("unresolved_parameters", List.copyOf(missing));
                        protocol = merged;
                    }
                    supplementary = protocol != null;
                }
                var bridgeRequest = new TemplateInvocationBridge.BridgeRequest(
                    childTool, step == null ? null : step.id(), templateId, templateMetadata, arguments, protocol,
                    requiresTemplateParameterProtocol(request), true, evidenceContext);
                bridged = supplementary ? TEMPLATE_INVOCATION_BRIDGE.prepareSupplemented(bridgeRequest)
                    : TEMPLATE_INVOCATION_BRIDGE.prepare(bridgeRequest);
            } catch (TemplateInvocationBridge.TemplateBridgeException ex) {
                if (!runtimeOwnedTemplateBatch(step, request == null ? null : request.plan(), completed)) {
                    throw ex;
                }
                if (executionTimeParameterBinding(selection) && !reuse.retrying && !ex.verifiedUserParameters().isEmpty()) {
                    // A missing field blocks this invocation, while other fields have already
                    // passed local validation and can be checked against the next template.
                    reuse.capture(templateParameterSchema(templateMetadata), ex.verifiedUserParameters());
                    reuse.accept();
                }
                call.put("preflightErrorCode", ex.code());
                call.put("preflightMessage", ex.getMessage());
                bridgedCalls.add(call);
                continue;
            }
            if (executionTimeParameterBinding(selection) && !rejectedTemplateOverrides(bridged).isEmpty()) {
                call.put("preflightErrorCode", "TEMPLATE_PARAMETERS_UNAVAILABLE");
                call.put("preflightMessage", "A supplied template override did not pass evidence or type validation");
                bridgedCalls.add(call);
                continue;
            }
            if (executionTimeParameterBinding(selection)) {
                reuse.capture(templateParameterSchema(templateMetadata), bridged.parameterEvidence());
                if (batchPreflight) reuse.accept();
            }
            Map<String, Object> childInput = new LinkedHashMap<>(bridged.executorInput());
            childInput.remove(TemplateInvocationBridge.APPLIED_MARKER);
            if ("ssh_host".equals(templateMetadata.get("assetType"))) {
                applyTemplateExecutionContext(childInput, templateMetadata);
            }
            putRuntimeTemplateBinding(
                childInput,
                templateId,
                firstText(childTool, step == null ? null : step.toolName()),
                "reviewed_template_discovery_batch"
            );
            call.put("arguments", childInput);
            call.remove("input");
            bridgedCalls.add(call);
            log.info("InterpretationPlan template bridge validated batch child stepId={} callIndex={} "
                    + "tool={} templateId={} parameterKeys={} modelProtocolApplied={} protocolTrace={}",
                step == null ? null : step.id(), index, childTool, templateId,
                bridged.parameters().keySet(), bridged.modelProtocolApplied(), bridged.protocolTrace());
        }
        if (bridgedCalls.isEmpty()) {
            throw new IllegalStateException(
                "TEMPLATE_BATCH_PARAMETER_AUDIT_FAILED: no authorized call retained "
                    + "after Runtime parameter evidence validation");
        }
        input.put("calls", bridgedCalls);
        input.remove("toolCalls");
        input.remove("tool_calls");
    }

    /**
     * Applies a tool-published, declarative dependency-evidence adapter contract.
     * Runtime only transports successful declared dependency outputs; it does not
     * inspect tool names, result schemas, fields, or business semantics.
     */
    private void applyPublishedInputAdapterContract(InterpretationPlan.Step step,
                                                    ExecutionRequest request,
                                                    Map<Integer, StepExecution> completed,
                                                    Map<String, Object> input) {
        if (step == null || request == null || request.toolRegistry() == null
            || completed == null || completed.isEmpty() || input == null) {
            return;
        }
        ToolMetadata metadata = request.toolRegistry().getToolMetadata(step.toolName());
        if (metadata == null || metadata.getMetadata() == null) {
            return;
        }
        Map<String, Object> mcpMeta = asStringMap(metadata.getMetadata().get("mcpToolMeta"));
        Map<String, Object> contract = asStringMap(mcpMeta.get("inputAdapterContract"));
        if (!AgentProtocolCatalog.RUNTIME_DEPENDENCY_EVIDENCE.equals(
            stringValue(contract.get("contractVersion")))) {
            return;
        }
        String parameter = stringValue(contract.get("dependencyEvidenceParameter"));
        if (parameter == null || parameter.isBlank() || input.containsKey(parameter)) {
            return;
        }
        List<Map<String, Object>> evidence = new ArrayList<>();
        for (Integer dependencyId : safeIntegerList(step.dependsOn())) {
            StepExecution execution = completed.get(dependencyId);
            if (execution == null || !execution.success() || execution.output() == null) {
                continue;
            }
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("stepId", execution.stepId());
            envelope.put("actionType", execution.actionType());
            if (execution.toolName() != null && !execution.toolName().isBlank()) {
                envelope.put("toolName", execution.toolName());
            }
            envelope.put("output", execution.output());
            evidence.add(Map.copyOf(envelope));
        }
        if (evidence.isEmpty()) {
            return;
        }
        input.put(parameter, List.copyOf(evidence));
        log.info("InterpretationPlan applied published input adapter contract stepId={} tool={} contractVersion={} dependencyEvidenceCount={}",
            step.id(), step.toolName(), contract.get("contractVersion"), evidence.size());
    }

    private void normalizeWebSearchInput(InterpretationPlan.Step step,
                                         ExecutionRequest request,
                                         Map<String, Object> input) {
        if (step == null || input == null || !isWebSearchTool(step.toolName())) {
            return;
        }
        if (!hasNonBlank(input, "query")) {
            String query = originalUserQuery(request);
            if (query == null || query.isBlank()) {
                query = stringValues(input.get("queries")).stream()
                    .filter(value -> value != null && !value.isBlank())
                    .collect(Collectors.joining(" "));
            }
            if (query == null || query.isBlank()) {
                query = planGoalSearchText(request == null ? null : request.plan());
            }
            if (query != null && !query.isBlank()) {
                input.put("query", query.trim());
            }
        }
        if (!input.containsKey("num_results")) {
            Object resultLimit = firstPresent(input, "max_results", "maxResults", "limit");
            input.put("num_results", resultLimit == null ? 10 : resultLimit);
        }
        input.remove("queries");
        input.remove("max_results");
        input.remove("maxResults");
    }

    @SuppressWarnings("unchecked")
    private void normalizeModelInvocationEnvelope(InterpretationPlan.Step step, Map<String, Object> input) {
        if (step == null || input == null) {
            return;
        }
        Object parameterProtocol = firstMapValue(input, "parameterProtocol", "parameter_protocol");
        if (parameterProtocol != null
            && (!isTemplateExecutionTool(step.toolName()) || !(parameterProtocol instanceof Map<?, ?>))) {
            throw new IllegalStateException("TEMPLATE_PARAMETER_PROTOCOL_INVALID: parameter protocol must be an "
                + "object attached to a template execution step");
        }
        Object toolCallValue = firstMapValue(input, "toolCall", "tool_call");
        if (toolCallValue instanceof Map<?, ?> rawToolCall) {
            Map<String, Object> toolCall = new LinkedHashMap<>((Map<String, Object>) rawToolCall);
            String selectedTool = stringValue(firstMapValue(toolCall, "toolName", "tool_name"));
            if (selectedTool != null && !sameToolName(selectedTool, step.toolName())) {
                throw new IllegalStateException("TOOL_CALL_CONTRACT_FAILED: toolCall.toolName " + selectedTool
                    + " does not match the planned workflow tool " + step.toolName());
            }
            Object action = firstMapValue(toolCall, "action", "capability");
            if (isTemplateExecutionTool(step.toolName())) {
                Object templateRef = firstMapValue(toolCall,
                    "templateRef", "template_ref", "templateId", "template_id", "template");
                if (templateRef == null && action != null && !isGenericTemplateExecutionAction(action)) {
                    // Some legacy plans put a concrete template id in action. Generic verbs such
                    // as "execute" are operation names, however, and must never cross the MCP
                    // boundary as a template id.
                    templateRef = action;
                }
                if (templateRef != null) {
                    input.put("templateId", templateRef);
                }
            } else if (action != null) {
                input.put("action", action);
            }
            Object parameters = firstMapValue(toolCall, "parameters", "arguments");
            if (parameters instanceof Map<?, ?> map && !isTemplateExecutionTool(step.toolName())) {
                map.forEach((key, item) -> input.put(String.valueOf(key), item));
            } else if (parameters != null) {
                input.put("parameters", parameters);
            }
            Object contextValue = toolCall.get("context");
            if (contextValue instanceof Map<?, ?> context) {
                Object target = firstMapValue(context, "target", "executionContext", "execution_context");
                if (target != null) {
                    input.put("executionContext", target);
                }
                Object purpose = firstMapValue(context, "purpose", "reason");
                if (purpose != null && !String.valueOf(purpose).isBlank()) {
                    input.put("purpose", String.valueOf(purpose).trim());
                }
            }
            input.remove("toolCall");
            input.remove("tool_call");
        }
        if (!isTemplateExecutionTool(step.toolName())) {
            return;
        }
        Object value = firstMapValue(input, "invocation", "modelInvocation", "model_invocation");
        if (!(value instanceof Map<?, ?> raw)) {
            enforceRuntimeTemplateBinding(step, input);
            return;
        }
        Map<String, Object> invocation = new LinkedHashMap<>((Map<String, Object>) raw);
        Object templateRef = firstMapValue(invocation, "templateRef", "template_ref", "templateId", "template");
        if (templateRef != null) {
            input.put("templateId", templateRef);
        }
        Object arguments = firstMapValue(invocation, "arguments", "parameters", "params");
        if (arguments instanceof Map<?, ?> map) {
            input.put("parameters", new LinkedHashMap<>((Map<String, Object>) map));
        } else if (arguments != null) {
            input.put("parameters", arguments);
        }
        Object target = firstMapValue(invocation, "target", "executionContext", "execution_context");
        if (target != null) {
            input.put("executionContext", target);
        }
        Object intent = firstMapValue(invocation, "intent", "purpose", "goal");
        if (intent != null && !String.valueOf(intent).isBlank()) {
            input.putIfAbsent("purpose", String.valueOf(intent).trim());
        }
        input.remove("invocation");
        input.remove("modelInvocation");
        input.remove("model_invocation");
        enforceRuntimeTemplateBinding(step, input);
    }

    private boolean isGenericTemplateExecutionAction(Object value) {
        if (value == null) {
            return false;
        }
        String normalized = String.valueOf(value).trim().toLowerCase(Locale.ROOT)
            .replace('-', '_').replace(' ', '_');
        return Set.of(
            "execute", "run", "invoke", "call",
            "execute_template", "run_template", "invoke_template", "template_execute"
        ).contains(normalized);
    }

    @SuppressWarnings("unchecked")
    private void bridgeTemplateInvocation(InterpretationPlan.Step step,
                                          ExecutionRequest request,
                                          Map<Integer, StepExecution> completed,
                                          Map<String, Object> input) {
        if (step == null || input == null || !isTemplateExecutionTool(step.toolName())) {
            return;
        }
        String templateId = runtimeOwnedTemplateId(input);
        boolean runtimeTemplateAuthoritative = templateId != null;
        if (templateId == null) {
            templateId = canonicalTemplateId(firstValueAtAnyPath(input,
                "$.templateId", "$.template", "$.template_id"));
        }
        if (templateId == null) {
            templateId = uniqueCompletedTemplateForExecutor(step.toolName(), completed);
        }
        Map<String, Object> templateMetadata = templateId == null
            ? Map.of() : completedTemplateMetadata(completed, templateId);
        boolean supplementary = false;
        var evidenceContext = templateParameterEvidenceContext(request, completed);
        if (runtimeTemplateAuthoritative && request != null) {
            StepExecution reviewed = reviewedTemplateSelectionExecution(step, request.plan(), completed);
            if (reviewedSelectedTemplateIds(reviewed).contains(templateId)) {
                Map<String, Object> verifiedProtocol = ReviewedTemplateParameterProtocol.bind(reviewed, templateId, step.id());
                if (!verifiedProtocol.isEmpty()) {
                    input.put("parameterProtocol", verifiedProtocol);
                } else if (executionTimeParameterBinding(reviewed)) {
                    templateMetadata = templateMetadataById(reviewed.output(), templateId);
                    var descriptor = pendingTemplateParameters(templateId, templateMetadata, input, evidenceContext);
                    if (!descriptor.isEmpty()) {
                        var proposal = scopedParameterProtocol(requestTemplateParameters(step, request, completed,
                            descriptor), templateId, step.id());
                        var fields = asStringMap(asStringMap(descriptor.get("parameterSchema")).get("properties"));
                        if (proposal.isEmpty()) throw new MissingPublishedTemplateParameters(templateId, List.copyOf(fields.keySet()));
                        input.put("parameterProtocol", proposal);
                        supplementary = true;
                    }
                } else if ("CLINE_TEMPLATE_PARAMETERS".equals(reviewed.metadata().get("toolResultReviewMode"))) {
                    throw new IllegalStateException("TEMPLATE_PARAMETER_PROTOCOL_REQUIRED: Cline proposal is missing for the selected template");
                }
            }
        }
        Object rawProtocol = firstMapValue(input, "parameterProtocol", "parameter_protocol");
        Map<String, Object> protocol = rawProtocol instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : null;
        var bridgeRequest = new TemplateInvocationBridge.BridgeRequest(step.toolName(), step.id(), templateId,
            templateMetadata, input, protocol, requiresTemplateParameterProtocol(request), runtimeTemplateAuthoritative,
            evidenceContext);
        TemplateInvocationBridge.BridgeResult bridged;
        try {
            bridged = supplementary ? TEMPLATE_INVOCATION_BRIDGE.prepareSupplemented(bridgeRequest)
                : TEMPLATE_INVOCATION_BRIDGE.prepare(bridgeRequest);
        } catch (TemplateInvocationBridge.TemplateBridgeException failure) {
            if (!supplementary) throw failure;
            throw new MissingPublishedTemplateParameters(templateId,
                failure.validationErrors().stream().map(ToolArgumentCompiler.ValidationError::field).toList());
        }
        if (supplementary) {
            var rejected = rejectedTemplateOverrides(bridged);
            if (!rejected.isEmpty()) throw new MissingPublishedTemplateParameters(templateId, rejected);
        }
        input.clear();
        input.putAll(bridged.executorInput());
        boolean diagnosticBatchPending = diagnosticBatchPending(step, request == null ? null : request.plan());
        log.info("InterpretationPlan template bridge validated scalar input stepId={} tool={} templateId={} "
                + "diagnosticBatchPending={} parameterKeys={} modelProtocolApplied={} "
                + "parameterEvidenceFields={} protocolTrace={} repairCodes={}",
            step.id(),
            step.toolName(),
            bridged.templateId(),
            diagnosticBatchPending,
            bridged.parameters().keySet(),
            bridged.modelProtocolApplied(),
            bridged.parameterEvidence().keySet(),
            bridged.protocolTrace(),
            bridged.repairs().stream().map(repair->repair.field()+":"+repair.repairCode()).toList());
    }

    private boolean diagnosticBatchPending(InterpretationPlan.Step step, InterpretationPlan plan) {
        if (step == null || step.id() == null || plan == null || plan.plan() == null
            || plan.plan().diagnosticProfile() == null
            || plan.plan().diagnosticProfile().checks() == null) {
            return false;
        }
        return plan.plan().diagnosticProfile().checks().stream()
            .filter(Objects::nonNull)
            .filter(check -> !Boolean.FALSE.equals(check.required()))
            .filter(check -> check.stepIds() != null && check.stepIds().contains(step.id()))
            .limit(2)
            .count() >= 2;
    }

    private TemplateInvocationBridge.EvidenceContext templateParameterEvidenceContext(
        ExecutionRequest request,
        Map<Integer, StepExecution> completed
    ) {
        Map<Integer, Object> completedOutputs = new LinkedHashMap<>();
        if (completed != null) {
            completed.forEach((stepId, execution) -> {
                if (stepId != null && execution != null && execution.success() && execution.output() != null) {
                    completedOutputs.put(stepId, execution.output());
                }
            });
        }
        return new TemplateInvocationBridge.EvidenceContext(
            originalUserQuery(request),
            completedOutputs
        );
    }

    private void compileDirectToolArguments(InterpretationPlan.Step step,
                                            ExecutionRequest request,
                                            Map<Integer, StepExecution> completed,
                                            Map<String, Object> input) {
        if (step == null || request == null || input == null || isTemplateExecutionTool(step.toolName())
            || request.toolRegistry() == null) {
            return;
        }
        ToolMetadata metadata = request.toolRegistry().getToolMetadata(step.toolName());
        if (metadata == null) {
            return;
        }
        Map<String, Object> schema = TOOL_INPUT_SCHEMA_RESOLVER.resolve(metadata);
        if (schema.isEmpty()) {
            return;
        }
        // Discovery trace and schema version are runtime-owned protocol fields. Seed them before
        // validating the published MCP schema so required protocol fields are not incorrectly
        // reported as missing merely because the model is intentionally not responsible for them.
        if (isRoutingDiscoveryTool(step.toolName())) {
            input.putIfAbsent("filtersSchemaVersion", AgentProtocolCatalog.TARGET_FILTERS);
            input.putIfAbsent("trace", routingTraceForStep(step, request));
        }
        Map<String, Object> semantic = new LinkedHashMap<>(input);
        semantic.remove("purpose");
        Map<String, Object> publishedProperties = asStringMap(schema.get("properties"));
        Object bridgeContext = firstMapValue(semantic, "executionContext", "mcpExecutionContext");
        if (publishedProperties.containsKey("filters") && publishedProperties.containsKey("query")
            && bridgeContext instanceof Map<?, ?> && !semantic.containsKey("filters")) {
            semantic.put("filters", bridgeContext);
            semantic.remove("executionContext");
            semantic.remove("mcpExecutionContext");
            String query = originalUserQuery(request);
            if (!hasNonBlank(semantic, "query") && query != null && !query.isBlank()) {
                semantic.put("query", query);
            }
        }
        List<String> promotedEnvelopes = promotePublishedSchemaArguments(semantic, schema);
        Map<Integer, Object> completedOutputs = new LinkedHashMap<>();
        if (completed != null) {
            completed.forEach((stepId, execution) -> {
                if (stepId != null && execution != null && execution.success()
                    && execution.output() != null) {
                    completedOutputs.put(stepId, execution.output());
                }
            });
        }
        ContextualToolArgumentResolver.Resolution contextual = CONTEXT_ARGUMENT_RESOLVER.resolve(
            new ContextualToolArgumentResolver.Request(
                semantic, schema, originalUserQuery(request), completedOutputs));
        semantic.clear();
        semantic.putAll(contextual.arguments());
        Map<String, Object> publishedMeta = asStringMap(metadata.getMetadata() == null
            ? null : metadata.getMetadata().get("mcpToolMeta"));
        boolean configuredTemplate = "template-capability.v1".equals(publishedMeta.get("schemaVersion"))
            && Boolean.TRUE.equals(publishedMeta.get("templateCapability"))
            && Objects.equals(step.input().get(com.chatchat.common.tool.TemplateToolNames.EXPECTED_RELEASE),
                publishedMeta.get("reviewedTemplateRelease"))
            && publishedMeta.get("reviewedTemplateRelease") instanceof String;
        // Legacy fixed-scope query publishers can require a plain query without a filters envelope.
        if (com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.fixedScope(metadata).isPresent()
                && publishedProperties.containsKey("query") && stringValues(schema.get("required")).contains("query")
                && !hasNonBlank(semantic,"query") && !semantic.containsKey("cursor")) {
            String original=originalUserQuery(request);
            if(original!=null && !original.isBlank()) semantic.put("query",original);
        }
        ToolArgumentCompiler.CompilationResult compilation = TOOL_ARGUMENT_COMPILER.compile(semantic, schema);
        if (configuredTemplate && (compilation.valid() || compilation.validationErrors().stream()
                .allMatch(error -> "REQUIRED_PARAMETER_MISSING".equals(error.errorCode())))) {
            var fields = new LinkedHashSet<>(unboundTemplateParameterCandidates(schema, semantic));
            compilation.validationErrors().forEach(error -> fields.add(error.field()));
            if (!fields.isEmpty()) {
                resolveDirectPublishedParameters(step, request, completed, semantic, schema, publishedMeta, List.copyOf(fields));
                compilation = TOOL_ARGUMENT_COMPILER.compile(semantic, schema);
            }
        }
        if (Boolean.TRUE.equals(publishedMeta.get("templateCapability"))
            && "sql_result.v1".equals(publishedMeta.get("resultSchemaRef"))) {
            Map<String, Object> dateSchema = asStringMap(metadata.getMetadata().get("inputSchema"));
            if (!(dateSchema.get("properties") instanceof Map<?, ?>)
                && dateSchema.get("anyOf") instanceof List<?> alternatives) {
                dateSchema = alternatives.stream().filter(Map.class::isInstance).map(this::asStringMap)
                    .filter(candidate -> candidate.get("properties") instanceof Map<?, ?> fields
                        && !fields.containsKey("calls")).findFirst().orElse(schema);
            }
            new com.chatchat.agents.runtime.toolcall.RequiredTemporalArgumentGrounding().validate(
                semantic, dateSchema, originalUserQuery(request), completedOutputs);
        }
        if (!compilation.valid()) {
            throw new IllegalStateException(compilation.structuredError(step.toolName(), stringValue(input.get("action"))));
        }
        input.clear();
        input.putAll(compilation.parameters());
        if (contextual.applied()) {
            input.put(CONTEXT_PARAMETER_RECOVERY_KEY, Map.of(
                "recoveredArguments", contextual.recovered(),
                "unresolvedRequiredFields", contextual.unresolvedRequiredFields(),
                "modelCandidatesVerified", contextual.recovered().stream()
                    .filter(ContextualToolArgumentResolver.RecoveredArgument::modelProposed).count()
            ));
            log.info("InterpretationPlan recovered direct-tool parameters from verified context: "
                    + "stepId={}, tool={}, recovered={}, unresolved={}",
                step.id(), step.toolName(), contextual.recovered().size(), contextual.unresolvedRequiredFields());
        }
        if (!compilation.repairs().isEmpty() || !promotedEnvelopes.isEmpty()) {
            log.info("InterpretationPlan compiled direct tool semantic arguments stepId={} tool={} promotedEnvelopes={} repairs={} compiledKeys={}",
                step.id(), step.toolName(), promotedEnvelopes, compilation.repairs().stream().map(repair->repair.field()+":"+repair.repairCode()).toList(), input.keySet());
        }
    }

    /**
     * Repairs a common model envelope mismatch without knowing any business tool names.
     * When a direct tool does not publish a model-created object wrapper itself, nested
     * values matching that tool's published JSON Schema are promoted. Top-level values
     * always win and unknown nested values are still discarded by
     * {@link ToolArgumentCompiler}.
     */
    private List<String> promotePublishedSchemaArguments(Map<String, Object> semantic,
                                                         Map<String, Object> schema) {
        if (semantic == null || semantic.isEmpty() || schema == null
            || !(schema.get("properties") instanceof Map<?, ?> rawProperties)) {
            return List.of();
        }
        Map<String, String> publishedSources = new LinkedHashMap<>();
        for (Map.Entry<?, ?> propertyEntry : rawProperties.entrySet()) {
            if (propertyEntry.getKey() == null) {
                continue;
            }
            String propertyName = String.valueOf(propertyEntry.getKey());
            publishedSources.putIfAbsent(canonicalParameterKey(propertyName), propertyName);
            Map<String, Object> property = asStringMap(propertyEntry.getValue());
            for (String source : stringValues(property.get("aliases"))) {
                publishedSources.putIfAbsent(canonicalParameterKey(source), propertyName);
            }
            for (String source : stringValues(property.get("acceptedSources"))) {
                publishedSources.putIfAbsent(canonicalParameterKey(source), propertyName);
            }
        }
        Set<String> publishedFields = rawProperties.keySet().stream()
            .filter(Objects::nonNull)
            .map(String::valueOf)
            .map(this::canonicalParameterKey)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        List<String> promoted = new ArrayList<>();
        for (Map.Entry<String, Object> candidate : new ArrayList<>(semantic.entrySet())) {
            String wrapper = candidate.getKey();
            if (publishedFields.contains(canonicalParameterKey(wrapper))
                || !(candidate.getValue() instanceof Map<?, ?> nested)) {
                continue;
            }
            Set<String> topLevelFields = semantic.keySet().stream()
                .filter(key -> !Objects.equals(key, wrapper))
                .map(this::canonicalParameterKey)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            boolean schemaFieldFound = false;
            for (Map.Entry<?, ?> nestedEntry : nested.entrySet()) {
                if (nestedEntry.getKey() == null || nestedEntry.getValue() == null) {
                    continue;
                }
                String nestedKey = String.valueOf(nestedEntry.getKey());
                String canonicalNestedKey = canonicalParameterKey(nestedKey);
                String targetField = publishedSources.get(canonicalNestedKey);
                if (targetField == null) {
                    continue;
                }
                schemaFieldFound = true;
                String canonicalTarget = canonicalParameterKey(targetField);
                if (topLevelFields.add(canonicalTarget)) {
                    semantic.put(targetField, nestedEntry.getValue());
                }
            }
            if (schemaFieldFound) {
                semantic.remove(wrapper);
                promoted.add(wrapper);
            }
        }
        return List.copyOf(promoted);
    }

    private void copyIfPresent(Map<String, Object> source, Map<String, Object> target, String... keys) {
        for (String key : keys) {
            if (source.containsKey(key)) {
                target.put(key, source.get(key));
            }
        }
    }

    private Map<Integer, StepExecution> resolveTemplateContractFromMcp(InterpretationPlan.Step step,
                                                                       ExecutionRequest request,
                                                                       Map<Integer, StepExecution> completed,
                                                                       Map<String, Object> input) {
        if (step == null || request == null || input == null || !isTemplateExecutionTool(step.toolName())) {
            return completed;
        }
        String templateHint = canonicalTemplateId(firstValueAtAnyPath(input,
            "$.templateId", "$.template", "$.template_id"));
        if (templateHint != null && !completedTemplateMetadata(completed, templateHint).isEmpty()) {
            return completed;
        }
        if (templateHint == null && uniqueCompletedTemplateForExecutor(step.toolName(), completed) != null) {
            return completed;
        }
        String discoveryTool = templateContractDiscoveryTool(step.toolName(), request.allowedTools());
        if (discoveryTool == null) {
            return completed;
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        Object context = firstMapValue(input, "executionContext", "mcpExecutionContext");
        if (context instanceof Map<?, ?> map) {
            copyNonBlank(map, filters, "assetName", "asset_name", "env", "environment", "databaseType", "dbType");
        }
        String intent = stringValue(firstMapValue(input, "purpose", "intent", "reason"));
        if (intent != null && !intent.isBlank()) {
            filters.put("intent", intent);
        }
        if (templateHint != null) {
            filters.put("templateId", templateHint);
            filters.putIfAbsent("intent", templateHint);
        }
        String targetKind = semanticPolicy().discoveryTargetKind(step.toolName());
        if (targetKind == null) {
            throw new IllegalStateException("TEMPLATE_CONTRACT_RESOLUTION_FAILED: no published discovery target kind");
        }
        Map<String, Object> discoveryInput = new LinkedHashMap<>();
        discoveryInput.put("candidates", List.of(Map.of("targetKind", targetKind, "confidence", 1.0)));
        discoveryInput.put("finalDecision", targetKind);
        discoveryInput.put("filters", filters);
        discoveryInput.put("limit", 10);
        discoveryInput.put("trace", Map.of(
            "schemaVersion", AgentProtocolCatalog.RUNTIME_ARGUMENT_RESOLUTION,
            "source", "interpretation_plan_runtime",
            "requestId", request.requestId(),
            "stepId", step.id()
        ));
        log.info("InterpretationPlan resolving template argument contract through MCP: traceId={}, stepId={}, executor={}, discoveryTool={}, templateHint={}, filterKeys={}",
            executionTraceId(request), step.id(), step.toolName(), discoveryTool, templateHint, filters.keySet());
        ToolRuntimeExecution resolution = executePlanTool(
            step, request, "TEMPLATE_CONTRACT_RESOLUTION", ToolRuntimeRequest.builder()
            .toolName(discoveryTool)
            .runtimeMode("interpretation_plan_argument_resolution")
            .requestId(request.requestId())
            .conversationId(request.conversationId())
            .tenantId(request.tenantId())
            .userId(request.userId())
            .allowedTools(new ArrayList<>(safeList(request.allowedTools())))
            .toolInput(ToolInput.builder()
                .requestId(request.requestId())
                .conversationId(request.conversationId())
                .userId(request.userId())
                .parameters(discoveryInput)
                .build())
            .attributes(Map.of(
                "argumentResolution", true,
                "executorTool", step.toolName(),
                "interpretationPlanStepId", step.id()
            ))
            .build());
        if (resolution == null || resolution.output() == null || !resolution.output().isSuccess()) {
            throw new IllegalStateException("TEMPLATE_CONTRACT_RESOLUTION_FAILED: MCP contract query failed for "
                + step.toolName() + ": " + (resolution == null || resolution.output() == null
                ? "no result" : resolution.output().getErrorMessage()));
        }
        Map<String, Object> selected = selectResolvedTemplate(resolution.output().getData(), templateHint, step.toolName());
        if (selected.isEmpty()) {
            throw new IllegalStateException("TEMPLATE_CONTRACT_RESOLUTION_FAILED: no matching executable template "
                + "was returned for " + (templateHint == null ? step.toolName() : templateHint));
        }
        String resolvedTemplateId = canonicalTemplateId(selected);
        input.put("templateId", resolvedTemplateId);
        input.put("template", resolvedTemplateId);
        Map<Integer, StepExecution> contextWithResolution = new LinkedHashMap<>(completed == null ? Map.of() : completed);
        contextWithResolution.put(Integer.MIN_VALUE + (step.id() == null ? 0 : step.id()), new StepExecution(
            Integer.MIN_VALUE + (step.id() == null ? 0 : step.id()),
            "runtime_contract_resolution",
            discoveryTool,
            true,
            Map.of("templates", List.of(selected)),
            null,
            resolution,
            null,
            0L
        ));
        log.info("InterpretationPlan template argument contract resolved: traceId={}, stepId={}, executor={}, discoveryTool={}, templateId={}",
            executionTraceId(request), step.id(), step.toolName(), discoveryTool, resolvedTemplateId);
        return contextWithResolution;
    }

    private String templateContractDiscoveryTool(String executorTool, List<String> allowedTools) {
        return semanticPolicy().relatedDiscoveryTool(executorTool, allowedTools);
    }

    private int structuredObservationCount(Object output, int depth) {
        if (output == null || depth > 8) return 0;
        Object normalized = normalizeToolProtocolPayload(output);
        if (normalized != output) return structuredObservationCount(normalized, depth + 1);
        if (!(output instanceof Map<?, ?> map)) return 0;
        Integer count = integerValue(firstMapValue(map, "structuredObservationCount", "structured_observation_count"));
        if (count != null && count > 0) return count;
        Object datasets = firstMapValue(map, "structuredData", "structured_data");
        if (datasets instanceof List<?> values) {
            int total = 0;
            for (Object value : values) {
                if (value instanceof Map<?, ?> dataset) {
                    Integer datasetCount = integerValue(firstMapValue(dataset, "count", "rowCount", "row_count"));
                    if (datasetCount != null && datasetCount > 0) total += datasetCount;
                }
            }
            if (total > 0) return total;
        }
        for (String key : List.of("structuredContent", "structured_content", "data", "result", "payload", "output")) {
            int nested = structuredObservationCount(firstMapValue(map, key), depth + 1);
            if (nested > 0) return nested;
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> selectResolvedTemplate(Object output, String templateHint, String executorTool) {
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (Object candidate : templateCandidates(output)) {
            if (candidate instanceof Map<?, ?> map) {
                candidates.add(new LinkedHashMap<>((Map<String, Object>) map));
            }
        }
        TemplateExecutionContractSelector.Selection selection = TEMPLATE_CONTRACT_SELECTOR.select(
            candidates, templateHint, executorTool, templateDiscoveryExecutor(output));
        if (!selection.selected()) {
            log.warn("InterpretationPlan rejected discovered template execution contract: executor={}, "
                    + "templateHint={}, code={}, reason={}, executableCandidateCount={}, rejections={}",
                executorTool, templateHint, selection.code(), selection.reason(),
                selection.executableCandidateCount(), selection.rejections());
            throw new IllegalStateException("TEMPLATE_CONTRACT_RESOLUTION_FAILED: "
                + selection.code() + ": " + selection.reason());
        }
        return selection.template();
    }

    private String templateDiscoveryExecutor(Object output) {
        if (!(output instanceof Map<?, ?> raw)) return null;
        @SuppressWarnings("unchecked")
        Map<String, Object> result = new LinkedHashMap<>((Map<String, Object>) raw);
        for (Object value : new Object[] {
            firstValueAtAnyPath(result, "$.executionTool"),
            firstValueAtAnyPath(result, "$.execution_tool"),
            firstValueAtAnyPath(result, "$.execution.toolName"),
            firstValueAtAnyPath(result, "$.execution.executorTool"),
            firstValueAtAnyPath(result, "$.routingProjection.executionTool"),
            firstValueAtAnyPath(result, "$.data.executionTool"),
            firstValueAtAnyPath(result, "$.structuredContent.executionTool")
        }) {
            if (value != null && !String.valueOf(value).isBlank()) return String.valueOf(value).trim();
        }
        return null;
    }

    private void copyNonBlank(Map<?, ?> source, Map<String, Object> target, String... keys) {
        for (String key : keys) {
            Object value = source.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                target.put(key, value);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void hydrateExecutionContextFromTemplateMetadata(InterpretationPlan.Step step,
                                                              Map<Integer, StepExecution> completed,
                                                              Map<String, Object> input) {
        if (step == null || input == null || completed == null || completed.isEmpty()
            || !isTemplateExecutionTool(step.toolName())) {
            return;
        }
        Object existing = firstMapValue(input, "executionContext", "mcpExecutionContext");
        Map<String, Object> executionContext = existing instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        Object templateIdValue = firstValueAtAnyPath(input, "$.templateId", "$.template", "$.template_id");
        if (templateIdValue == null || String.valueOf(templateIdValue).isBlank()) {
            return;
        }
        Map<String, Object> template = completedTemplateMetadata(completed, String.valueOf(templateIdValue));
        Object contextValue = firstValueAtAnyPath(template,
            "$.sqlExecutionBinding.executionContext",
            "$.executionBinding.executionContext",
            "$.executionContext",
            "$.execution.executionContext");
        if (!(contextValue instanceof Map<?, ?> contextMap) || contextMap.isEmpty()) {
            return;
        }
        contextMap.forEach((key, value) -> {
            if (key != null && value != null && !String.valueOf(value).isBlank()) {
                // Discovery metadata is the authorized routing contract. It must fill or
                // replace partial model context (for example env-only input) for every
                // template executor, independent of the business protocol behind it.
                executionContext.put(String.valueOf(key), value);
            }
        });
        if (!executionContext.isEmpty()) {
            input.put("executionContext", executionContext);
        }
    }

    @SuppressWarnings("unchecked")
    private TemplateExecutorInvocation templateExecutorInvocation(InterpretationPlan.Step step,
                                                                  Map<Integer, StepExecution> completed,
                                                                  Map<String, Object> input,
                                                                  List<String> allowedTools) {
        if (step == null || input == null || completed == null || completed.isEmpty()
            || isExecutionContextTool(step.toolName())) {
            return null;
        }
        Map<String, Object> template = completedTemplateMetadataByToolName(completed, step.toolName());
        if (template.isEmpty()) {
            return null;
        }
        String executor = stringValue(firstValueAtAnyPath(template,
            "$.sqlExecutionBinding.toolName",
            "$.executionBinding.toolName",
            "$.execution.executorTool",
            "$.execution.toolName",
            "$.execution.executionTool",
            "$.executionTool"));
        String executionTool = resolveExecutionToolName(executor, allowedTools);
        if (executionTool == null || executionTool.isBlank()) {
            throw new IllegalStateException("TEMPLATE_EXECUTOR_NOT_AVAILABLE: template " + step.toolName()
                + " was selected but no declared executor tool is available");
        }
        Map<String, Object> arguments = new LinkedHashMap<>(input);
        String templateId = stringValue(firstValueAtAnyPath(template,
            "$.sqlExecutionBinding.templateId",
            "$.executionBinding.templateId",
            "$.templateId",
            "$.id",
            "$.code",
            "$.template",
            "$.execution.template",
            "$.execution.callTool",
            "$.mcpToolName"));
        if (templateId != null && !templateId.isBlank()) {
            arguments.putIfAbsent("templateId", templateId);
            arguments.putIfAbsent("template", templateId);
        }
        Object existingContext = firstMapValue(arguments, "executionContext", "mcpExecutionContext");
        Map<String, Object> executionContext = existingContext instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        Object contextValue = firstValueAtAnyPath(template,
            "$.sqlExecutionBinding.executionContext",
            "$.executionBinding.executionContext",
            "$.execution.executionContext",
            "$.executionContext");
        if (contextValue instanceof Map<?, ?> contextMap) {
            contextMap.forEach((key, value) -> {
                if (key != null && value != null && !String.valueOf(value).isBlank()) {
                    executionContext.putIfAbsent(String.valueOf(key), value);
                }
            });
        }
        if (!executionContext.isEmpty()) {
            arguments.put("executionContext", executionContext);
        }
        return new TemplateExecutorInvocation(executionTool, arguments);
    }

    /**
     * Compiles a scalar executor step shared by multiple diagnostic checks into one formal,
     * sequential batch after template discovery has returned the authorized templates.
     *
     * <p>This is deliberately metadata driven: no database vendor or template code is built into
     * Runtime. Checks are matched to discovered template identifiers/capabilities and every child
     * call keeps the exact check id as its auditable call id.</p>
     */
    @SuppressWarnings("unchecked")
    private TemplateExecutorInvocation diagnosticBatchInvocation(
        InterpretationPlan.Step step,
        InterpretationPlan plan,
        Map<Integer, StepExecution> completed,
        Map<String, Object> input,
        List<String> allowedTools,
        com.chatchat.agents.tool.ToolRegistry toolRegistry
    ) {
        if (step == null || step.id() == null || plan == null || plan.plan() == null
            || plan.plan().diagnosticProfile() == null
            || completed == null || completed.isEmpty()) {
            return null;
        }
        List<InterpretationPlan.DiagnosticCheck> profileChecks =
            plan.plan().diagnosticProfile().checks() == null
                ? List.of()
                : plan.plan().diagnosticProfile().checks();
        List<InterpretationPlan.DiagnosticCheck> checks = profileChecks.stream()
            .filter(Objects::nonNull)
            .filter(check -> !Boolean.FALSE.equals(check.required()))
            .filter(check -> check.stepIds() != null && check.stepIds().contains(step.id()))
            .sorted(java.util.Comparator.comparingInt(check ->
                check.priority() == null ? Integer.MAX_VALUE : check.priority()))
            .toList();
        if (checks.size() < 2) {
            return null;
        }
        if (shouldUseReviewedTemplateBatch(step, plan, checks, completed)) {
            // A coarse diagnostic check may expand into several model-reviewed templates.
            // Preserve that authorized set instead of guessing a one-to-one semantic match.
            return null;
        }

        List<Map<String, Object>> templates = new ArrayList<>();
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isTemplateDiscoveryExecution(execution)) {
                continue;
            }
            for (Object item : templateCandidates(execution.output())) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                Map<String, Object> template = new LinkedHashMap<>((Map<String, Object>) map);
                String executor = templateExecutorTool(template);
                String resolvedExecutor = resolveExecutionToolName(executor, allowedTools);
                if (resolvedExecutor != null && batchCapable(resolvedExecutor, toolRegistry)) {
                    templates.add(template);
                }
            }
        }
        // A diagnostic profile describes evidence coverage. Compile every semantically covered
        // check and leave uncovered checks visible to DiagnosticRun so the evidence loop can
        // retrieve the gap or finish with explicit limitations. One missing producer capability
        // must not discard independent evidence that is already executable.
        if (templates.size() < checks.size()) {
            return null;
        }

        Map<String, Object> batchInput = new LinkedHashMap<>(input == null ? Map.of() : input);
        hydrateDiagnosticBatchAssetContext(completed, batchInput);
        String targetAssetId = contextText(batchInput, "assetId", "asset_id");
        if (targetAssetId == null || targetAssetId.isBlank()) {
            throw new IllegalStateException(
                "DIAGNOSTIC_CANONICAL_ASSET_ID_REQUIRED: authorized diagnostic batch compilation "
                    + "requires the canonical asset id returned by asset or template discovery");
        }
        templates.removeIf(template -> {
            String templateAssetId = templateAssetId(template);
            return templateAssetId != null && !targetAssetId.equals(templateAssetId);
        });
        if (templates.size() < checks.size()) {
            return null;
        }

        Map<Integer, Integer> templateAssignments = DIAGNOSTIC_TEMPLATE_MATCHER.assignments(
            checks,
            templates,
            DIAGNOSTIC_TEMPLATE_MATCHER.resolvedTemplateHints(step.input(), input),
            DIAGNOSTIC_TEMPLATE_MATCHER.resolvedCallContexts(step.input(), input));
        if (templateAssignments.size() != checks.size()) {
            List<String> unmatchedCheckIds = java.util.stream.IntStream.range(0, checks.size())
                .filter(index -> !templateAssignments.containsKey(index))
                .mapToObj(index -> checks.get(index).checkId())
                .filter(Objects::nonNull)
                .toList();
            Map<String, String> assignedTemplateIds = new LinkedHashMap<>();
            templateAssignments.forEach((checkIndex, templateIndex) -> {
                if (checkIndex >= 0 && checkIndex < checks.size()
                    && templateIndex >= 0 && templateIndex < templates.size()) {
                    assignedTemplateIds.put(
                        firstText(checks.get(checkIndex).checkId(), "check-" + checkIndex),
                        firstText(canonicalTemplateId(templates.get(templateIndex)),
                            "template-" + templateIndex));
                }
            });
            log.warn("Diagnostic template coverage mismatch: unmatchedCheckIds={}, "
                    + "assignedTemplateIds={}, candidateTemplateIds={}",
                unmatchedCheckIds, assignedTemplateIds,
                templates.stream().map(this::canonicalTemplateId).filter(Objects::nonNull).toList());
            log.info("Diagnostic batch will preserve covered checks and expose unmatched checks "
                    + "to the evidence-gap loop: unmatchedCheckIds={}", unmatchedCheckIds);
        }
        List<Map<String, Object>> calls = new ArrayList<>();
        String outerTool = null;
        for (int checkIndex = 0; checkIndex < checks.size(); checkIndex++) {
            InterpretationPlan.DiagnosticCheck check = checks.get(checkIndex);
            Integer matchIndex = templateAssignments.get(checkIndex);
            if (matchIndex == null) {
                continue;
            }
            Map<String, Object> template = templates.get(matchIndex);
            String templateId = canonicalTemplateId(template);
            String childTool = resolveExecutionToolName(templateExecutorTool(template), allowedTools);
            Map<String, Object> arguments = diagnosticBatchArguments(batchInput, template, templateId);
            if (templateId == null || childTool == null || !requiredTemplateParametersSatisfied(template, arguments)) {
                continue;
            }
            // Stamp the discovery-owned binding while the Runtime compiles the child call.
            // bridgeBatchTemplateInvocations normally validates and re-stamps it later, but
            // Runtime-owned batch paths may intentionally bypass that generic bridge. The
            // kernel must still receive proof that this exact template/executor pair came
            // from governed discovery, otherwise its fail-closed preflight rejects a valid
            // call as MCP_TEMPLATE_ID_NOT_DISCOVERED.
            putRuntimeTemplateBinding(arguments, templateId, childTool,
                "diagnostic_template_discovery_batch");
            if (outerTool == null) {
                outerTool = childTool;
            }
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("callId", check.checkId());
            call.put("toolName", childTool);
            call.put("arguments", arguments);
            Boolean emptyResultIsSuccess = booleanObject(firstValueAtAnyPath(template,
                "$.emptyResultIsSuccess",
                "$.resultPolicy.emptyResultIsSuccess",
                "$.evidencePolicy.emptyResultIsSuccess"));
            if (emptyResultIsSuccess != null) {
                call.put("emptyResultIsSuccess", emptyResultIsSuccess);
            }
            List<String> requiredFields = stringValues(firstValueAtAnyPath(template,
                "$.requiredFields",
                "$.required_fields",
                "$.outputSchema.required",
                "$.output_schema.required",
                "$.resultPolicy.requiredFields",
                "$.evidencePolicy.requiredFields",
                "$.qualityPolicy.requiredFields"));
            if (!requiredFields.isEmpty()) {
                call.put("requiredFields", requiredFields);
            }
            List<String> requiredMetrics = stringValues(firstValueAtAnyPath(template,
                "$.requiredMetrics",
                "$.required_metrics",
                "$.evidencePolicy.requiredMetrics",
                "$.qualityPolicy.requiredMetrics"));
            if (requiredMetrics.isEmpty()) {
                requiredMetrics = requiredFields;
            }
            if (!requiredMetrics.isEmpty()) {
                call.put("requiredMetrics", requiredMetrics);
            }
            Object purpose = firstValueAtAnyPath(template,
                "$.purpose",
                "$.diagnosticPurpose",
                "$.evidencePolicy.purpose",
                "$.qualityPolicy.purpose");
            if (purpose != null && !String.valueOf(purpose).isBlank()) {
                call.put("purpose", String.valueOf(purpose));
            }
            Boolean healthCapability = booleanObject(firstValueAtAnyPath(template,
                "$.healthCapability",
                "$.health_capability",
                "$.evidencePolicy.healthCapability",
                "$.qualityPolicy.healthCapability"));
            if (healthCapability != null) {
                call.put("healthCapability", healthCapability);
            }
            Object timeSemantics = firstValueAtAnyPath(template,
                "$.timeSemantics",
                "$.time_semantics",
                "$.evidencePolicy.timeSemantics",
                "$.qualityPolicy.timeSemantics");
            if (timeSemantics != null && !String.valueOf(timeSemantics).isBlank()) {
                call.put("timeSemantics", String.valueOf(timeSemantics));
            }
            List<String> requiresContext = stringValues(firstValueAtAnyPath(template,
                "$.requiresContext",
                "$.requires_context",
                "$.evidencePolicy.requiresContext",
                "$.qualityPolicy.requiresContext"));
            if (!requiresContext.isEmpty()) {
                call.put("requiresContext", requiresContext);
            }
            Integer freshnessMaxAgeSeconds = integerValue(firstValueAtAnyPath(template,
                "$.freshnessMaxAgeSeconds",
                "$.freshness_max_age_seconds",
                "$.evidencePolicy.freshnessMaxAgeSeconds",
                "$.qualityPolicy.freshnessMaxAgeSeconds"));
            if (freshnessMaxAgeSeconds != null && freshnessMaxAgeSeconds >= 0) {
                call.put("freshnessMaxAgeSeconds", freshnessMaxAgeSeconds);
            }
            calls.add(call);
        }
        if (calls.isEmpty() || outerTool == null) {
            return null;
        }
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("batchId", "diagnostic-step-" + step.id());
        batch.put("executionMode", "SEQUENTIAL");
        batch.put("stopOnFailure", false);
        batch.put("calls", calls);
        Set<String> compiledCheckIds = calls.stream()
            .map(call -> stringValue(call.get("callId")))
            .filter(Objects::nonNull)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        List<String> missingCheckIds = checks.stream()
            .map(InterpretationPlan.DiagnosticCheck::checkId)
            .filter(checkId -> checkId != null && !compiledCheckIds.contains(checkId))
            .toList();
        log.info("InterpretationPlan compiled final diagnostic batch: stepId={}, assetId={}, "
                + "declaredChecks={}, compiledCalls={}, callIds={}, templateIds={}, missingCheckIds={}",
            step.id(), targetAssetId, checks.size(), calls.size(),
            calls.stream().map(call -> call.get("callId")).toList(),
            calls.stream()
                .map(call -> firstValueAtAnyPath(call, "$.arguments.templateId"))
                .toList(),
            missingCheckIds);
        return new TemplateExecutorInvocation(outerTool, batch);
    }

    private boolean shouldUseReviewedTemplateBatch(
        InterpretationPlan.Step step,
        InterpretationPlan plan,
        List<InterpretationPlan.DiagnosticCheck> checks,
        Map<Integer, StepExecution> completed
    ) {
        StepExecution reviewedSelection = reviewedTemplateSelectionExecution(step, plan, completed);
        return reviewedSelection != null
            && Boolean.TRUE.equals(reviewedSelection.metadata().get("semanticCandidateReviewSatisfied"))
            && templateCandidates(reviewedSelection.output()).size()
                > (checks == null ? 0 : checks.size());
    }

    /**
     * Compiles exactly the business-requirement admission set from successful governed discovery into a Runtime-owned
     * failure-isolated batch. The plan does not have to declare batch transport: a scalar
     * {@code templates[0]} binding is upgraded here so model drift cannot silently omit the rest
     * of the discovered set. Runtime still never executes an id that is absent from MCP output.
     */
    private TemplateExecutorInvocation reviewedTemplateBatchInvocation(
        InterpretationPlan.Step step,
        InterpretationPlan plan,
        Map<Integer, StepExecution> completed,
        Map<String, Object> input,
        List<String> allowedTools,
        com.chatchat.agents.tool.ToolRegistry toolRegistry
    ) {
        if (!runtimeOwnedReviewedTemplateBatch(step, plan, completed)) {
            return null;
        }
        StepExecution reviewedSelection = reviewedTemplateSelectionExecution(step, plan, completed);
        List<String> selectedIds = reviewedSelectedTemplateIds(reviewedSelection);
        List<Map<String, Object>> selectedTemplates = selectedIds.stream()
            .map(templateId -> completedTemplateMetadata(Map.of(reviewedSelection.stepId(), reviewedSelection), templateId))
            .toList();
        List<Map<String, Object>> reviewedBindings = reviewedTemplateInvocations(
            reviewedSelection == null ? null : reviewedSelection.output());
        Set<String> reviewedCoverage = reviewedBindings.stream()
            .map(binding -> canonicalTemplateId(firstMapValue(binding,
                "templateId", "template_id", "template")))
            .filter(Objects::nonNull)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        List<Map<String, Object>> compilationBindings = reviewedBindings.size() >= 2
            && reviewedCoverage.equals(new LinkedHashSet<>(selectedIds))
            ? reviewedBindings
            : selectedIds.stream().map(templateId -> Map.<String, Object>of(
                "templateId", templateId)).toList();
        if (publishedSupply(reviewedSelection)) {
            compilationBindings = selectedIds.stream().flatMap(templateId -> {
                var bindings = reviewedBindings.stream().filter(binding -> templateId.equals(canonicalTemplateId(
                    firstMapValue(binding, "templateId", "template_id", "template")))).toList();
                return bindings.isEmpty() ? java.util.stream.Stream.of(Map.<String, Object>of("templateId", templateId))
                    : bindings.stream();
            }).toList();
        }
        compilationBindings = bindReviewedTemplatesToSelectedAssets(compilationBindings,
            runtimeSelectedAssetContexts(workflowAncestorExecutions(step, plan, completed)), reviewedSelection);
        List<InterpretationPlan.DiagnosticCheck> checks = requiredChecksForStep(step, plan);
        Map<Integer, Integer> assignments = checks.isEmpty()
            ? Map.of()
            : DIAGNOSTIC_TEMPLATE_MATCHER.assignments(
                checks,
                selectedTemplates,
                DIAGNOSTIC_TEMPLATE_MATCHER.resolvedTemplateHints(step.input(), input),
                DIAGNOSTIC_TEMPLATE_MATCHER.resolvedCallContexts(step.input(), input));
        Map<Integer, String> checkIdByTemplateIndex = new LinkedHashMap<>();
        assignments.forEach((checkIndex, templateIndex) -> {
            if (checkIndex >= 0 && checkIndex < checks.size()) {
                checkIdByTemplateIndex.put(templateIndex, checks.get(checkIndex).checkId());
            }
        });
        Map<String, Object> batchInput = new LinkedHashMap<>(input == null ? Map.of() : input);
        mergeReviewedTemplateExecutionInputChanges(reviewedSelection, step.toolName(), batchInput);
        // Reviewed-template expansion is a second diagnostic batch compiler and must apply
        // the same canonical asset hydration as the ordinary diagnostic path. Without this,
        // templates that publish an executor but omit a per-template executionContext lose
        // the asset selected by discovery (for example the innodb_status child call).
        hydrateDiagnosticBatchAssetContext(workflowAncestorExecutions(step, plan, completed), batchInput);
        List<Map<String, Object>> calls = new ArrayList<>();
        Set<String> compiledInvocationFingerprints = new LinkedHashSet<>();
        String outerTool = null;
        for (int bindingIndex = 0; bindingIndex < compilationBindings.size(); bindingIndex++) {
            Map<String, Object> reviewedBinding = compilationBindings.get(bindingIndex);
            String templateId = canonicalTemplateId(firstMapValue(reviewedBinding,
                "templateId", "template_id", "template"));
            int templateIndex = selectedIds.indexOf(templateId);
            if (templateIndex < 0) continue;
            Map<String, Object> template = selectedTemplates.get(templateIndex);
            TemplateExecutionContractSelector.Selection contractAdmission =
                TEMPLATE_CONTRACT_SELECTOR.select(
                    List.of(template), templateId, step.toolName(), step.toolName());
            String declaredExecutor = firstText(templateExecutorTool(template), step.toolName());
            String childTool = resolveExecutionToolName(declaredExecutor, allowedTools);
            Map<String, Object> arguments = diagnosticBatchArguments(batchInput, template, templateId);
            Object selectedAssetContext = reviewedBinding.get("runtimeSelectedAssetContext");
            if (selectedAssetContext instanceof Map<?, ?> boundContext) {
                Map<String, Object> context = new LinkedHashMap<>(asStringMap(arguments.get("executionContext")));
                String templateAsset = stringValue(firstValueAtAnyPath(template,
                    "$.executionBinding.executionContext.assetId", "$.sqlExecutionBinding.executionContext.assetId",
                    "$.execution.executionContext.assetId", "$.executionContext.assetId"));
                if (templateAsset != null && !Objects.equals(templateAsset, boundContext.get("assetId"))) continue;
                for (String key : List.of("assetId", "assetName", "assetDisplayName", "assetToolName", "env", "databaseRole")) context.remove(key);
                context.putAll(asStringMap(boundContext));
                arguments.put("executionContext", context);
            }
            Object reviewedArguments = firstMapValue(reviewedBinding,
                "arguments", "input", "inputChanges", "input_changes");
            if (reviewedArguments instanceof Map<?, ?> rawReviewedArguments) {
                Map<String, Object> proposed = new LinkedHashMap<>((Map<String, Object>) rawReviewedArguments);
                for (String key : List.of("parameterProtocol", "parameter_protocol", "parameters")) {
                    Object proposedValue = proposed.get(key);
                    if (proposedValue instanceof Map<?, ?> rawProtocol
                        && ("parameterProtocol".equals(key) || "parameter_protocol".equals(key))) {
                        Map<String, Object> runtimeBoundProtocol =
                            new LinkedHashMap<>((Map<String, Object>) rawProtocol);
                        // The protocol is authored while reviewing discovery, before the future
                        // execution step is scheduled. Runtime, not the model, owns this binding.
                        runtimeBoundProtocol.put("step_id", step.id());
                        arguments.put("parameterProtocol", Map.copyOf(runtimeBoundProtocol));
                    } else if (proposedValue != null) {
                        arguments.put(key, proposedValue);
                    }
                }
            }
            if (templateId != null && childTool != null) {
                putRuntimeTemplateBinding(arguments, templateId, childTool,
                    "reviewed_template_discovery_batch");
            }
            String invocationFingerprint = sha256(mapOf(
                "templateId", templateId,
                "toolName", childTool,
                "parameters", arguments.get("parameters"),
                "parameterProtocol",arguments.get("parameterProtocol"),
                "executionContext", arguments.get("executionContext")
            ));
            if (!compiledInvocationFingerprints.add(invocationFingerprint)) {
                log.info("InterpretationPlan skipped duplicate reviewed template invocation: "
                        + "stepId={}, templateId={}, bindingIndex={}",
                    step.id(), templateId, bindingIndex);
                continue;
            }
            Map<String, Object> call = new LinkedHashMap<>();
            String bindingId = stringValue(firstMapValue(reviewedBinding, "bindingId", "binding_id"));
            call.put("callId", firstText(
                bindingId == null ? null : boundedReviewedCallId(bindingId, bindingIndex + 1),
                firstText(checkIdByTemplateIndex.get(templateIndex),
                    compilationBindings.size() == selectedIds.size() ? templateId
                        : "template-binding-" + (bindingIndex + 1))));
            call.put("toolName", firstText(childTool, step.toolName()));
            call.put("arguments", arguments);
            applyTemplateEvidenceContract(call, template);
            if (template.isEmpty()) {
                call.put("preflightErrorCode", "ADMITTED_TEMPLATE_METADATA_UNAVAILABLE");
                call.put("preflightMessage", "The admitted template metadata was unavailable at execution preflight");
            } else if (!contractAdmission.selected()) {
                call.put("preflightErrorCode", contractAdmission.code());
                call.put("preflightMessage", contractAdmission.reason());
                call.put("templateContractRejections", contractAdmission.rejections());
            } else if (childTool == null || !batchCapable(childTool, toolRegistry)) {
                call.put("preflightErrorCode", "TEMPLATE_EXECUTOR_UNAVAILABLE");
                call.put("preflightMessage", "No authorized batch-capable executor was available for the admitted template");
            } else if (firstValueAtAnyPath(arguments, "$.parameterProtocol.binding_error") != null) {
                call.put("preflightErrorCode", "TEMPLATE_PARAMETER_BINDING_FAILED");
                call.put("preflightMessage", "Controlled parameter binding did not authorize this invocation");
            } else {
                List<String> missingParameters = missingRequiredTemplateParameters(template, arguments);
                if (!executionTimeParameterBinding(reviewedSelection) && !arguments.containsKey("parameterProtocol") && !missingParameters.isEmpty()) {
                    call.put("preflightErrorCode", "TEMPLATE_REQUIRED_PARAMETERS_MISSING");
                    call.put("preflightMessage", "Required template parameters are unavailable: "
                        + missingParameters);
                }
                if (outerTool == null) {
                    outerTool = childTool;
                }
            }
            calls.add(call);
        }
        if (calls.size() < (publishedSupply(reviewedSelection) ? 1 : 2)) {
            throw new IllegalStateException(
                "REVIEWED_TEMPLATE_BATCH_COMPILATION_FAILED: no complete admitted template set "
                    + "was available; admitted=" + selectedIds);
        }
        String configuredExecutor = resolveExecutionToolName(step.toolName(), allowedTools);
        if (publishedSupply(reviewedSelection) && configuredExecutor != null
                && batchCapable(configuredExecutor, toolRegistry)) outerTool = configuredExecutor;
        else outerTool = firstText(outerTool, configuredExecutor);
        if (outerTool == null || !batchCapable(outerTool, toolRegistry)) {
            throw new IllegalStateException(
                "REVIEWED_TEMPLATE_BATCH_EXECUTOR_UNAVAILABLE: no authorized batch transport exists");
        }
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("batchId", "reviewed-template-step-" + step.id());
        // Concurrency is publisher-governed capability metadata. Runtime never infers transport
        // safety from a business tool name or from a model-provided executionMode.
        batch.put("executionMode", publishedBatchExecutionMode(
            reviewedSelection == null ? null : reviewedSelection.toolName(), toolRegistry));
        batch.put("stopOnFailure", false);
        batch.put("calls", calls);
        log.info("InterpretationPlan compiled reviewed template batch with terminal preflight coverage: "
                + "stepId={}, selectedCount={}, compiledCalls={}, blockedCalls={}, templateIds={}",
            step.id(), selectedIds.size(), calls.size(),
            calls.stream().filter(call -> call.containsKey("preflightErrorCode")).count(),
            calls.stream().map(call -> call.get("callId")).toList());
        return new TemplateExecutorInvocation(outerTool, batch);
    }

    private void resolveDirectPublishedParameters(InterpretationPlan.Step step, ExecutionRequest request,
            Map<Integer, StepExecution> completed, Map<String, Object> parameters, Map<String, Object> schema,
            Map<String, Object> publication, List<String> fields) {
        String templateId = firstText(stringValue(publication.get("reviewedTemplateKey")), step.toolName());
        var declared = new LinkedHashMap<>(asStringMap(schema.get("properties")));
        declared.keySet().retainAll(fields);
        if (declared.size() != fields.size()) throw new MissingPublishedTemplateParameters(templateId, fields);
        var descriptor = parameterDescriptor(templateId, schema, declared);
        var proposal = requestTemplateParameters(step, request, completed, descriptor);
        var protocol = scopedParameterProtocol(proposal, templateId, step.id());
        if (protocol.isEmpty()) throw new MissingPublishedTemplateParameters(templateId, fields);
        try {
            var bound = TEMPLATE_INVOCATION_BRIDGE.prepare(new TemplateInvocationBridge.BridgeRequest(
                step.toolName(), step.id(), templateId, descriptor, Map.of(), protocol, false, false,
                templateParameterEvidenceContext(request, completed)));
            var rejected = rejectedTemplateOverrides(bound);
            if (!rejected.isEmpty()) throw new MissingPublishedTemplateParameters(templateId, rejected);
            parameters.putAll(bound.parameters());
        } catch (TemplateInvocationBridge.TemplateBridgeException unusable) {
            throw new MissingPublishedTemplateParameters(templateId, fields);
        }
    }

    private List<String> rejectedTemplateOverrides(TemplateInvocationBridge.BridgeResult result) {
        var rejected = new LinkedHashSet<>(stringValues(result.protocolTrace().get("unverifiedSubmittedFields")));
        result.repairs().stream().filter(repair -> "INVALID_OVERRIDE_DROPPED_DEFAULT_APPLIED".equals(repair.repairCode()))
            .map(ToolArgumentCompiler.Repair::field).forEach(rejected::add);
        return List.copyOf(rejected);
    }

    private List<String> unboundTemplateParameterCandidates(Map<String, Object> schema, Map<String, Object> parameters) {
        return asStringMap(schema.get("properties")).entrySet().stream()
            .filter(entry -> userEditableTemplateParameter(entry.getKey(), asStringMap(entry.getValue())))
            .filter(entry -> {
                var property = asStringMap(entry.getValue());
                Object fallback = firstMapValue(property, "default", "defaultValue", "default_value");
                Object bound = parameters.get(entry.getKey());
                return bound == null || String.valueOf(bound).isBlank() || Objects.equals(bound, fallback);
            })
            .map(Map.Entry::getKey).toList();
    }

    private boolean userEditableTemplateParameter(String name, Map<String, Object> property) {
        return !Set.of(com.chatchat.common.tool.TemplateToolNames.EXPECTED_RELEASE, "tenantId", "userId", "agentId")
            .contains(name) && !Boolean.TRUE.equals(property.get("readOnly"));
    }

    private Map<String, Object> scopedParameterProtocol(Map<String, Object> proposals, String templateId, Integer stepId) {
        var protocol = new LinkedHashMap<>(asStringMap(proposals.get(templateId)));
        if (protocol.isEmpty() || !templateId.equals(protocol.get("template_id"))) return Map.of();
        protocol.put("step_id", stepId);
        return Map.copyOf(protocol);
    }

    private Map<String, Object> templateParameterSchema(Map<String, Object> template) {
        return asStringMap(firstMapValue(template, "parameterSchema", "parameter_schema", "inputSchema", "schema"));
    }

    private Map<String, Object> parameterDescriptor(String templateId, Map<String, Object> schema,
            Set<String> fields) {
        var properties = new LinkedHashMap<>(asStringMap(schema.get("properties")));
        properties.keySet().retainAll(fields);
        return parameterDescriptor(templateId, schema, properties);
    }

    private Map<String, Object> pendingTemplateParameters(String templateId, Map<String, Object> template,
            Map<String, Object> arguments, TemplateInvocationBridge.EvidenceContext evidenceContext) {
        var schema = asStringMap(firstMapValue(template, "parameterSchema", "parameter_schema", "inputSchema", "schema"));
        var grounded = TEMPLATE_INVOCATION_BRIDGE.groundedTemplateParameters(templateId, template,
            asStringMap(arguments.get("parameters")), evidenceContext);
        var fields = new LinkedHashSet<>(unboundTemplateParameterCandidates(schema, grounded));
        fields.addAll(missingRequiredTemplateParameters(template, Map.of("parameters", grounded)));
        if (fields.isEmpty()) return Map.of();
        var declared = new LinkedHashMap<>(asStringMap(schema.get("properties")));
        declared.keySet().retainAll(fields);
        return parameterDescriptor(templateId, schema, declared);
    }

    private Map<String, Object> parameterDescriptor(String templateId, Map<String, Object> schema,
            Map<String, Object> properties) {
        var extractionSchema = new LinkedHashMap<String, Object>();
        extractionSchema.put("type", "object");
        extractionSchema.put("properties", properties);
        extractionSchema.put("required", stringValues(schema.get("required")).stream()
            .filter(properties::containsKey).toList());
        for (String key : List.of("$defs", "definitions")) {
            if (schema.containsKey(key)) extractionSchema.put(key, schema.get(key));
        }
        return Map.of("templateId", templateId, "parameterSchema", extractionSchema);
    }

    private Map<String, Object> requestTemplateParameters(InterpretationPlan.Step step, ExecutionRequest request,
            Map<Integer, StepExecution> completed, Map<String, Object> template) {
        if (stepInputEnricher == null) return Map.of();
        var proposals = stepInputEnricher.enrich(new StepInputEnrichmentRequest(step, Map.of(),
            completed == null ? Map.of() : completed, request, List.of(template)));
        if (proposals == null) return Map.of();
        String templateId = stringValue(template.get("templateId"));
        var proposal = asStringMap(proposals.get(templateId));
        var schema = asStringMap(template.get("parameterSchema"));
        var fields = asStringMap(schema.get("properties")).keySet();
        if (proposal.isEmpty() || !fields.containsAll(asStringMap(proposal.get("arguments")).keySet())
                || !fields.containsAll(stringValues(proposal.get("unresolved_parameters")))) return Map.of();
        return Map.of(templateId, proposal);
    }

    private void applyBoundDocumentScope(InterpretationPlan.Step step,
                                         ExecutionRequest request,
                                         Map<String, Object> input) {
        if (step == null || request == null || input == null || request.attributes() == null) {
            return;
        }
        String configuredTool = stringValue(request.attributes().get("documentSearchTool"));
        if (configuredTool == null || !configuredTool.equalsIgnoreCase(step.toolName())) {
            return;
        }
        String scopeMode = stringValue(firstPresent(request.attributes(),
            "documentScopeMode", "document_scope_mode"));
        if (!"strict".equalsIgnoreCase(scopeMode)) {
            return;
        }
        List<String> documentIds = stringValues(firstPresent(request.attributes(),
            "boundDocumentIds", "bound_document_ids"));
        List<String> documentTags = stringValues(firstPresent(request.attributes(),
            "boundDocumentTags", "bound_document_tags"));
        if (!documentIds.isEmpty()) {
            String documentIdParameter = supportedToolParameter(
                request, step.toolName(), "fileIds", "document_ids", "documentIds", "file_ids");
            input.put(documentIdParameter, documentIds);
            input.put("selectedDocumentIds", documentIds);
            input.put("documentVisibilityEnforced", true);
        }
        if (!documentTags.isEmpty()) {
            input.put("tags", documentTags);
        }
        input.put("strict_document_scope", true);
    }

    private String supportedToolParameter(ExecutionRequest request,
                                          String toolName,
                                          String fallback,
                                          String... aliases) {
        if (request != null && request.toolRegistry() != null && toolName != null) {
            ToolMetadata metadata = request.toolRegistry().getToolMetadata(toolName);
            if (metadata != null && metadata.getParameters() != null) {
                Set<String> publishedNames = metadata.getParameters().stream()
                    .filter(Objects::nonNull)
                    .map(parameter -> stringValue(parameter.getName()))
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
                List<String> candidates = new ArrayList<>();
                candidates.add(fallback);
                if (aliases != null) {
                    Collections.addAll(candidates, aliases);
                }
                for (String candidate : candidates) {
                    if (publishedNames.contains(candidate)) {
                        return candidate;
                    }
                }
            }
        }
        return fallback;
    }

    private List<InterpretationPlan.DiagnosticCheck> requiredChecksForStep(
        InterpretationPlan.Step step,
        InterpretationPlan plan
    ) {
        if (step == null || step.id() == null || plan == null || plan.plan() == null
            || plan.plan().diagnosticProfile() == null
            || plan.plan().diagnosticProfile().checks() == null) {
            return List.of();
        }
        return plan.plan().diagnosticProfile().checks().stream()
            .filter(Objects::nonNull)
            .filter(check -> !Boolean.FALSE.equals(check.required()))
            .filter(check -> check.stepIds() != null && check.stepIds().contains(step.id()))
            .sorted(java.util.Comparator.comparingInt(check ->
                check.priority() == null ? Integer.MAX_VALUE : check.priority()))
            .toList();
    }

    /**
     * Copies template-owned evidence semantics into every Runtime-generated batch call.
     * Both one-to-one diagnostic batches and larger reviewer-admitted batches must honor
     * the same relational template contract; otherwise an intentional empty health result
     * can be downgraded to missing evidence merely because a different batching path ran.
     */
    private void applyTemplateEvidenceContract(Map<String, Object> call,
                                               Map<String, Object> template) {
        Boolean emptyResultIsSuccess = booleanObject(firstValueAtAnyPath(template,
            "$.emptyResultIsSuccess",
            "$.resultPolicy.emptyResultIsSuccess",
            "$.evidencePolicy.emptyResultIsSuccess"));
        if (emptyResultIsSuccess != null) {
            call.put("emptyResultIsSuccess", emptyResultIsSuccess);
        }
        List<String> requiredFields = stringValues(firstValueAtAnyPath(template,
            "$.requiredFields", "$.required_fields", "$.outputSchema.required",
            "$.output_schema.required", "$.resultPolicy.requiredFields",
            "$.evidencePolicy.requiredFields", "$.qualityPolicy.requiredFields"));
        if (!requiredFields.isEmpty()) {
            call.put("requiredFields", requiredFields);
        }
        List<String> requiredMetrics = stringValues(firstValueAtAnyPath(template,
            "$.requiredMetrics", "$.required_metrics", "$.evidencePolicy.requiredMetrics",
            "$.qualityPolicy.requiredMetrics"));
        if (requiredMetrics.isEmpty()) {
            requiredMetrics = requiredFields;
        }
        if (!requiredMetrics.isEmpty()) {
            call.put("requiredMetrics", requiredMetrics);
        }
        Object purpose = firstValueAtAnyPath(template,
            "$.purpose", "$.diagnosticPurpose", "$.evidencePolicy.purpose",
            "$.qualityPolicy.purpose");
        if (purpose != null && !String.valueOf(purpose).isBlank()) {
            call.put("purpose", String.valueOf(purpose));
        }
        Boolean healthCapability = booleanObject(firstValueAtAnyPath(template,
            "$.healthCapability", "$.health_capability", "$.evidencePolicy.healthCapability",
            "$.qualityPolicy.healthCapability"));
        if (healthCapability != null) {
            call.put("healthCapability", healthCapability);
        }
        Object timeSemantics = firstValueAtAnyPath(template,
            "$.timeSemantics", "$.time_semantics", "$.evidencePolicy.timeSemantics",
            "$.qualityPolicy.timeSemantics");
        if (timeSemantics != null && !String.valueOf(timeSemantics).isBlank()) {
            call.put("timeSemantics", String.valueOf(timeSemantics));
        }
        List<String> requiresContext = stringValues(firstValueAtAnyPath(template,
            "$.requiresContext", "$.requires_context", "$.evidencePolicy.requiresContext",
            "$.qualityPolicy.requiresContext"));
        if (!requiresContext.isEmpty()) {
            call.put("requiresContext", requiresContext);
        }
        Integer freshnessMaxAgeSeconds = integerValue(firstValueAtAnyPath(template,
            "$.freshnessMaxAgeSeconds", "$.freshness_max_age_seconds",
            "$.evidencePolicy.freshnessMaxAgeSeconds",
            "$.qualityPolicy.freshnessMaxAgeSeconds"));
        if (freshnessMaxAgeSeconds != null && freshnessMaxAgeSeconds >= 0) {
            call.put("freshnessMaxAgeSeconds", freshnessMaxAgeSeconds);
        }
    }

    private boolean batchCapable(String toolName,
                                 com.chatchat.agents.tool.ToolRegistry toolRegistry) {
        ToolMetadata metadata = toolName == null || toolRegistry == null
            ? null : toolRegistry.getToolMetadata(toolName);
        return ToolCallBatchSchema.supports(toolName, metadata);
    }

    private String publishedBatchExecutionMode(
        String toolName,
        com.chatchat.agents.tool.ToolRegistry toolRegistry
    ) {
        ToolMetadata metadata = toolName == null || toolRegistry == null
            ? null : toolRegistry.getToolMetadata(toolName);
        if (metadata == null || !"read".equalsIgnoreCase(metadata.getOperationType())) {
            return "SEQUENTIAL";
        }
        Object declared = metadata.getMetadata() == null
            ? null : metadata.getMetadata().get("batchExecutionMode");
        if (declared == null && metadata.getInputPolicy() != null) {
            declared = metadata.getInputPolicy().get("batchExecutionMode");
        }
        return "PARALLEL_READ_ONLY".equalsIgnoreCase(String.valueOf(declared))
            ? "PARALLEL_READ_ONLY" : "SEQUENTIAL";
    }

    private List<String> reviewedSelectedTemplateIds(Map<Integer, StepExecution> completed) {
        return reviewedSelectedTemplateIds(reviewedTemplateSelectionExecution(completed));
    }

    private List<String> reviewedSelectedTemplateIds(StepExecution selection) {
        if (selection == null) {
            return List.of();
        }
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        for (Object candidate : templateCandidates(selection.output())) {
            if (!(candidate instanceof Map<?, ?> rawTemplate)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> template = new LinkedHashMap<>((Map<String, Object>) rawTemplate);
            String id = canonicalTemplateId(template);
            String canonical = canonicalTemplateId(id);
            if (canonical != null) {
                selected.add(canonical);
            }
        }
        return List.copyOf(selected);
    }

    /**
     * Resolves a reviewed discovery for one execution branch. When the step directly depends on
     * discovery nodes, those dependencies form a hard branch boundary: an empty/rejected review
     * in one branch must never fall back to a successful discovery from a sibling branch.
     */
    private StepExecution reviewedTemplateSelectionExecution(InterpretationPlan.Step step,
                                                               InterpretationPlan plan,
                                                               Map<Integer, StepExecution> completed) {
        if (step == null || completed == null) {
            return reviewedTemplateSelectionExecution(completed);
        }
        Set<Integer> branchSources = directTemplateDiscoverySourceIds(step, plan);
        if (branchSources.isEmpty()) {
            return reviewedTemplateSelectionExecution(completed);
        }
        List<StepExecution> directDiscoveries = branchSources.stream()
            .map(completed::get)
            .filter(Objects::nonNull)
            .filter(StepExecution::success)
            .filter(execution -> isTemplateDiscoveryExecution(execution))
            .toList();
        if (directDiscoveries.isEmpty()) {
            boolean directlyDependsOnDiscovery = branchSources.stream()
                .map(completed::get)
                .filter(Objects::nonNull)
                .anyMatch(candidate -> isTemplateDiscoveryTool(candidate.toolName()));
            if (!directlyDependsOnDiscovery && plan != null && plan.steps() != null) {
                directlyDependsOnDiscovery = plan.steps().stream()
                    .filter(Objects::nonNull)
                    .filter(candidate -> branchSources.contains(candidate.id()))
                    .anyMatch(candidate -> isTemplateDiscoveryTool(candidate.toolName()));
            }
            return directlyDependsOnDiscovery ? null : reviewedTemplateSelectionExecution(completed);
        }
        StepExecution latest = null;
        StepExecution fixedBinding = null;
        for (StepExecution execution : directDiscoveries) {
            if (templateCandidates(execution.output()).stream()
                .filter(Map.class::isInstance)
                .map(Map.class::cast)
                .map(this::canonicalTemplateId)
                .filter(Objects::nonNull)
                .distinct()
                .limit(2)
                .count() == 0) {
                continue;
            }
            latest = execution;
            if (isBoundTemplateScope(execution.output())) {
                fixedBinding = execution;
            }
        }
        return fixedBinding == null ? latest : fixedBinding;
    }

    /**
     * A reviewed empty selection is an authoritative branch result, not an invitation to use
     * candidates from a sibling discovery. Bindings are included because optimized plans may
     * express the branch edge only as a binding and leave {@code dependsOn} empty.
     */
    private void assertReviewedTemplateBranchMayExecute(InterpretationPlan.Step step,
                                                        InterpretationPlan plan,
                                                        Map<Integer, StepExecution> completed) {
        if (step == null || !isTemplateExecutionTool(step.toolName()) || completed == null) return;
        for (Integer sourceId : directTemplateDiscoverySourceIds(step, plan)) {
            StepExecution discovery = completed.get(sourceId);
            if (discovery == null || !isTemplateDiscoveryExecution(discovery)) {
                continue;
            }
            if (!discovery.success()) {
                throw new IllegalStateException("TEMPLATE_DISCOVERY_BRANCH_UNAVAILABLE: discovery step "
                    + sourceId + " failed for execution step " + step.id());
            }
            if (!Boolean.TRUE.equals(discovery.metadata().get("semanticCandidateReviewSatisfied"))) continue;
            if (reviewedSelectedTemplateIds(discovery).isEmpty()) {
                throw new IllegalStateException("TEMPLATE_SELECTION_EMPTY: reviewed discovery step "
                    + sourceId + " authorized no template for execution step " + step.id());
            }
        }
    }

    private Set<Integer> directTemplateDiscoverySourceIds(InterpretationPlan.Step step,
                                                           InterpretationPlan plan) {
        if (step == null || step.id() == null) return Set.of();
        LinkedHashSet<Integer> sourceIds = new LinkedHashSet<>(safeIntegerList(step.dependsOn()));
        if (plan != null && plan.plan() != null && plan.plan().bindings() != null) {
            plan.plan().bindings().stream()
                .filter(Objects::nonNull)
                .filter(binding -> step.id().equals(binding.to()))
                .map(InterpretationPlan.Binding::from)
                .filter(Objects::nonNull)
                .forEach(sourceIds::add);
        }
        return Set.copyOf(sourceIds);
    }

    private StepExecution reviewedTemplateSelectionExecution(Map<Integer, StepExecution> completed) {
        if (completed == null) {
            return null;
        }
        StepExecution latest = null;
        StepExecution fixedBinding = null;
        for (StepExecution execution : completed.values()) {
            if (execution != null && execution.success() && isTemplateDiscoveryExecution(execution)
                && templateCandidates(execution.output()).stream()
                    .filter(Map.class::isInstance)
                    .map(Map.class::cast)
                    .map(this::canonicalTemplateId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .limit(2)
                    .count() >= 1) {
                latest = execution;
                if (isBoundTemplateScope(execution.output())) {
                    fixedBinding = execution;
                }
            }
        }
        return fixedBinding == null ? latest : fixedBinding;
    }

    @SuppressWarnings("unchecked")
    private void mergeReviewedTemplateExecutionInputChanges(StepExecution selection,
                                                            String executorTool,
                                                            Map<String, Object> target) {
        if (target == null) {
            return;
        }
        Object rawActions = selection == null || selection.metadata() == null
            ? null : selection.metadata().get("nextActions");
        if (rawActions instanceof Iterable<?> actions) {
            for (Object item : actions) {
                if (!(item instanceof Map<?, ?> rawAction)) {
                    continue;
                }
                Map<String, Object> action = new LinkedHashMap<>((Map<String, Object>) rawAction);
                String tool = stringValue(firstMapValue(action, "tool", "toolName", "tool_name"));
                if (tool == null || (!sameToolName(tool, executorTool)
                    && !(isTemplateExecutionTool(tool) && isTemplateExecutionTool(executorTool)))) {
                    continue;
                }
                Object rawChanges = firstMapValue(action, "input_changes", "inputChanges");
                if (!(rawChanges instanceof Map<?, ?> changes)) {
                    continue;
                }
                changes.forEach((key, value) -> {
                    if (key != null && value != null
                        && !"selected_template_ids".equals(String.valueOf(key))
                        && !"selectedTemplateIds".equals(String.valueOf(key))) {
                        target.put(String.valueOf(key), value);
                    }
                });
            }
        }
    }

    private boolean hasRecoverableReviewedTemplateBatchDownstream(InterpretationPlan plan,
                                                                   Integer failedStepId,
                                                                   Map<Integer, StepExecution> completed) {
        if (plan == null || failedStepId == null || plan.steps() == null) {
            return false;
        }
        return plan.steps().stream()
            .filter(Objects::nonNull)
            .filter(step -> safeIntegerList(step.dependsOn()).contains(failedStepId))
            .anyMatch(step -> runtimeOwnedReviewedTemplateBatch(step, plan, completed));
    }

    @SuppressWarnings("unchecked")
    private void hydrateDiagnosticBatchAssetContext(Map<Integer, StepExecution> completed,
                                                    Map<String, Object> input) {
        if (completed == null || completed.isEmpty() || input == null) {
            return;
        }
        Object existing = firstMapValue(input, "executionContext", "mcpExecutionContext");
        Map<String, Object> context = existing instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        Map<String, Object> assetDiscoveryContext = firstCompletedAssetExecutionContext(completed);
        Map<String, Object> templateDiscoveryContext =
            firstCompletedTemplateAssetExecutionContext(completed);
        String assetDiscoveryId = stringValue(assetDiscoveryContext.get("assetId"));
        String templateDiscoveryId = stringValue(templateDiscoveryContext.get("assetId"));
        if (assetDiscoveryId != null && templateDiscoveryId != null
            && !assetDiscoveryId.equals(templateDiscoveryId)) {
            throw new IllegalStateException(
                "DIAGNOSTIC_ASSET_CONTEXT_MISMATCH: asset discovery and authorized template "
                    + "discovery resolved different canonical assets");
        }
        Map<String, Object> discovered = assetDiscoveryContext.isEmpty()
            ? templateDiscoveryContext
            : assetDiscoveryContext;
        String canonicalAssetId = stringValue(discovered.get("assetId"));
        String suppliedAssetId = contextText(Map.of("executionContext", context), "assetId", "asset_id");
        if (canonicalAssetId != null && suppliedAssetId != null
            && !canonicalAssetId.equals(suppliedAssetId)) {
            throw new IllegalStateException(
                "DIAGNOSTIC_ASSET_CONTEXT_MISMATCH: planned executionContext.assetId does not "
                    + "match the canonical asset returned by discovery");
        }
        discovered.forEach((key, value) -> putIfAbsentOrPlaceholder(context, key, value));
        if (canonicalAssetId != null) {
            context.put("assetId", canonicalAssetId);
        }
        if (!context.isEmpty()) {
            input.put("executionContext", context);
        }
    }

    private Map<String, Object> firstCompletedTemplateAssetExecutionContext(
        Map<Integer, StepExecution> completed
    ) {
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isTemplateDiscoveryExecution(execution)) {
                continue;
            }
            Map<String, Object> context = templateDiscoveryAssetExecutionContext(execution.output());
            if (!context.isEmpty()) {
                return context;
            }
        }
        return Map.of();
    }

    private Map<String, Object> templateDiscoveryAssetExecutionContext(Object output) {
        output = routingCapableOutput(output);
        Object scoped = firstValueAtAnyPath(output, "$.queryIr.asset.scoped");
        if (Boolean.FALSE.equals(booleanValue(scoped))) return Map.of();
        Map<String, Object> context = new LinkedHashMap<>();
        putIfPresent(context, "assetId", firstValueAtAnyPath(output,
            "$.assetResolution.selected.id",
            "$.assetResolution.selected.assetId",
            "$.selectedAsset.id",
            "$.selectedAsset.assetId",
            "$.queryIr.asset.selected.id",
            "$.queryIr.asset.selected.assetId"));
        putIfPresent(context, "assetName", firstValueAtAnyPath(output,
            "$.assetResolution.selected.name",
            "$.assetResolution.selected.displayName",
            "$.selectedAsset.name",
            "$.selectedAsset.displayName",
            "$.queryIr.asset.selected.name",
            "$.queryIr.asset.selected.displayName",
            "$.queryIr.asset.selected.title"));
        putIfPresent(context, "assetDisplayName", firstValueAtAnyPath(output,
            "$.assetResolution.selected.displayName",
            "$.assetResolution.selected.name",
            "$.selectedAsset.displayName",
            "$.selectedAsset.name",
            "$.queryIr.asset.selected.title",
            "$.queryIr.asset.selected.displayName",
            "$.queryIr.asset.selected.name"));
        putIfPresent(context, "assetToolName", firstValueAtAnyPath(output,
            "$.assetResolution.selected.toolName",
            "$.assetResolution.selected.tool_name",
            "$.selectedAsset.toolName",
            "$.selectedAsset.tool_name",
            "$.queryIr.asset.selected.toolName",
            "$.queryIr.asset.selected.tool_name"));
        putIfPresent(context, "env", firstValueAtAnyPath(output,
            "$.assetResolution.selected.environment",
            "$.assetResolution.selected.env",
            "$.selectedAsset.environment",
            "$.selectedAsset.env",
            "$.queryIr.asset.selected.environment",
            "$.queryIr.asset.selected.env"));
        return context.containsKey("assetId") ? context : Map.of();
    }

    private void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (target != null && key != null && value != null && !String.valueOf(value).isBlank()) {
            target.put(key, String.valueOf(value));
        }
    }

    private String templateExecutorTool(Map<String, Object> template) {
        return stringValue(firstValueAtAnyPath(template,
            "$.sqlExecutionBinding.toolName",
            "$.executionBinding.toolName",
            "$.parameterContract.executionTool",
            "$.execution.executorTool",
            "$.execution.toolName",
            "$.execution.executionTool",
            "$.executionTool",
            "$.invocationExample.tool"));
    }

    private String templateAssetId(Map<String, Object> template) {
        return stringValue(firstValueAtAnyPath(template,
            "$.assetId",
            "$.asset.id",
            "$.sqlExecutionBinding.assetId",
            "$.sqlExecutionBinding.executionContext.assetId",
            "$.executionBinding.assetId",
            "$.executionBinding.executionContext.assetId",
            "$.executionContext.assetId",
            "$.execution.executionContext.assetId"));
    }

    private String contextText(Map<String, Object> input, String... keys) {
        Object context = firstMapValue(input, "executionContext", "mcpExecutionContext");
        if (context instanceof Map<?, ?> map) {
            for (String key : keys) {
                Object value = map.get(key);
                if (value != null && !String.valueOf(value).isBlank()) {
                    return String.valueOf(value);
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> diagnosticBatchArguments(
        Map<String, Object> input,
        Map<String, Object> template,
        String templateId
    ) {
        Map<String, Object> arguments = new LinkedHashMap<>(input == null ? Map.of() : input);
        for (String key : List.of(
            "calls", "toolCalls", "tool_calls", "batchId", "executionMode", "stopOnFailure",
            "templateCode", "template_code", "templateId", "template_id", "template",
            "runtimeTemplateBinding"
        )) {
            arguments.remove(key);
        }
        arguments.put("templateId", templateId);
        arguments.put("template", templateId);
        applyTemplateExecutionContext(arguments, template);
        return arguments;
    }

    @SuppressWarnings("unchecked")
    private void applyTemplateExecutionContext(Map<String, Object> arguments, Map<String, Object> template) {
        Object existingContext = firstMapValue(arguments, "executionContext", "mcpExecutionContext");
        Map<String, Object> executionContext = existingContext instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        Object templateContext = firstValueAtAnyPath(template,
            "$.sqlExecutionBinding.executionContext",
            "$.executionBinding.executionContext",
            "$.execution.executionContext",
            "$.executionContext");
        if (templateContext instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if (key != null && value != null) {
                    // The selected template's published execution binding is the
                    // authoritative routing identity for this child call. Discovery-level
                    // context may describe a different candidate from the same result set
                    // and must never override the template owner in a reviewed batch.
                    executionContext.put(String.valueOf(key), value);
                }
            });
        }
        if (!executionContext.isEmpty()) {
            arguments.put("executionContext", executionContext);
        }
    }

    private boolean requiredTemplateParametersSatisfied(
        Map<String, Object> template,
        Map<String, Object> arguments
    ) {
        return missingRequiredTemplateParameters(template, arguments).isEmpty();
    }

    private List<String> missingRequiredTemplateParameters(
        Map<String, Object> template,
        Map<String, Object> arguments
    ) {
        List<String> required = requiredTemplateParameters(template);
        Object parametersValue = arguments == null ? null : arguments.get("parameters");
        Map<?, ?> parameters = parametersValue instanceof Map<?, ?> map ? map : Map.of();
        return required.stream().filter(name -> {
            Object value = parameters.get(name);
            return (value == null || String.valueOf(value).isBlank())
                && !templateParameterHasDefault(template, name);
        }).toList();
    }

    private Boolean booleanObject(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        String normalized = String.valueOf(value).trim();
        return "true".equalsIgnoreCase(normalized) ? Boolean.TRUE
            : "false".equalsIgnoreCase(normalized) ? Boolean.FALSE
            : null;
    }

    private Map<String, Object> completedTemplateMetadataByToolName(Map<Integer, StepExecution> completed, String toolName) {
        if (completed == null || completed.isEmpty() || toolName == null || toolName.isBlank()) {
            return Map.of();
        }
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isTemplateDiscoveryExecution(execution)) {
                continue;
            }
            Map<String, Object> template = templateMetadataByToolName(execution.output(), toolName);
            if (!template.isEmpty()) {
                return template;
            }
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> templateMetadataByToolName(Object output, String toolName) {
        for (Object item : templateCandidates(output)) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> template = new LinkedHashMap<>((Map<String, Object>) map);
            if (templateNameMatches(template, toolName)) {
                return template;
            }
        }
        return Map.of();
    }

    private boolean templateNameMatches(Map<String, Object> template, String toolName) {
        if (template == null || template.isEmpty() || toolName == null || toolName.isBlank()) {
            return false;
        }
        Object[] candidates = new Object[] {
            firstValueAtAnyPath(template, "$.templateId"),
            firstValueAtAnyPath(template, "$.id"),
            firstValueAtAnyPath(template, "$.code"),
            firstValueAtAnyPath(template, "$.template"),
            firstValueAtAnyPath(template, "$.mcpToolName"),
            firstValueAtAnyPath(template, "$.toolName"),
            firstValueAtAnyPath(template, "$.execution.callTool"),
            firstValueAtAnyPath(template, "$.sqlExecutionBinding.templateId")
        };
        for (Object value : candidates) {
            if (sameToolName(value == null ? null : String.valueOf(value), toolName)) {
                return true;
            }
        }
        return false;
    }

    private String resolveExecutionToolName(String executor, List<String> allowedTools) {
        if (executor == null || executor.isBlank()) {
            return null;
        }
        if (allowedTools == null || allowedTools.isEmpty()) {
            return executor.trim();
        }
        for (String allowed : allowedTools) {
            if (executorToolNameMatches(allowed, executor)) {
                return allowed;
            }
        }
        return null;
    }

    private boolean sameToolName(String left, String right) {
        if (left == null || right == null || left.isBlank() || right.isBlank()) {
            return false;
        }
        return left.trim().equalsIgnoreCase(right.trim())
            || toolSemanticKey(left).equals(toolSemanticKey(right));
    }

    @SuppressWarnings("unchecked")
    private void normalizeSqlExecutionContext(InterpretationPlan.Step step, Map<String, Object> input) {
        if (step == null || input == null || !isSqlQueryExecuteTool(step.toolName())) {
            return;
        }
        Object existing = firstMapValue(input, "executionContext", "mcpExecutionContext");
        Map<String, Object> executionContext = existing instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        Object parametersValue = input.get("parameters");
        if (parametersValue instanceof Map<?, ?> parametersMap) {
            Map<String, Object> parameters = new LinkedHashMap<>((Map<String, Object>) parametersMap);
            removeRoutingSchemaMistakes(parameters, executionContext);
            input.put("parameters", parameters);
        }
        if (!executionContext.isEmpty()) {
            input.put("executionContext", executionContext);
        }
    }

    private void removeRoutingSchemaMistakes(Map<String, Object> parameters, Map<String, Object> executionContext) {
        if (parameters == null || parameters.isEmpty() || executionContext == null || executionContext.isEmpty()) {
            return;
        }
        Object assetName = firstNonBlankObject(
            executionContext.get("assetName"),
            executionContext.get("asset_name"),
            executionContext.get("name")
        );
        if (assetName == null || String.valueOf(assetName).isBlank()) {
            return;
        }
        for (String key : List.of("schemaName", "schema_name", "schema", "databaseName", "database_name", "database")) {
            Object value = parameters.get(key);
            if (value != null && String.valueOf(assetName).equals(String.valueOf(value))) {
                parameters.remove(key);
            }
        }
    }

    private Object firstNonBlankObject(Object... values) {
        if (values == null) {
            return null;
        }
        for (Object value : values) {
            if (value != null && !String.valueOf(value).isBlank()) {
                return value;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private void repairTableScopedSqlTemplate(InterpretationPlan.Step step,
                                              Map<Integer, StepExecution> completed,
                                              Map<String, Object> input) {
        if (step == null || input == null || !isSqlQueryExecuteTool(step.toolName())) {
            return;
        }
        Object templateIdValue = firstValueAtAnyPath(input,
            "$.templateId",
            "$.template",
            "$.template_id");
        if (templateIdValue == null || String.valueOf(templateIdValue).isBlank()) {
            return;
        }
        String templateId = String.valueOf(templateIdValue).trim();
        Map<String, Object> selectedTemplate = completedTemplateMetadata(completed, templateId);
        Object tableName = firstValueAtAnyPath(input,
            "$.parameters.table_name",
            "$.parameters.tableName",
            "$.table_name",
            "$.tableName",
            "$.executionContext.table_name",
            "$.executionContext.tableName",
            "$.parameterProtocol.arguments.tableName.value",
            "$.parameterProtocol.arguments.table_name.value",
            "$.parameter_protocol.arguments.tableName.value",
            "$.parameter_protocol.arguments.table_name.value");
        if (tableName == null || String.valueOf(tableName).isBlank()) {
            return;
        }
        if (isTableScopedSqlTemplate(templateId, selectedTemplate)) {
            return;
        }
        String repairedTemplateId = tableMetadataTemplateId(templateId, input, completed, selectedTemplate);
        if (repairedTemplateId == null) {
            throw new IllegalStateException("SQL_TEMPLATE_TARGET_SCOPE_MISMATCH: template " + templateId
                + " is not table-scoped but tableName=" + tableName
                + " was provided; planner must select a dialect-specific *_TABLE_METADATA template.");
        }
        // The replacement comes from the completed discovery receipt. The bridge
        // validates parameters against that replacement's schema and original evidence.
        input.put("templateId", repairedTemplateId);
        input.put("template", repairedTemplateId);
        putRuntimeTemplateBinding(input, repairedTemplateId, step.toolName(), "sql_table_scope_repair");
        input.put("runtimeTemplateRepair", Map.of(
            "schemaVersion", "sql_template_repair.v1",
            "fromTemplateId", templateId,
            "toTemplateId", repairedTemplateId,
            "reason", "A tableName was provided, but the selected template is database/instance scoped and cannot satisfy table-scoped metadata analysis.",
            "tableName", String.valueOf(tableName)
        ));
    }

    private boolean isTableScopedSqlTemplate(String templateId, Map<String, Object> templateMetadata) {
        Object targetLevel = firstValueAtAnyPath(templateMetadata,
            "$.semantic.targetLevel",
            "$.targetLevel",
            "$.target_level");
        if (targetLevel != null && "table".equalsIgnoreCase(String.valueOf(targetLevel).trim())) {
            return true;
        }
        if (requiresTableName(templateMetadata)) {
            Object operation = firstValueAtAnyPath(templateMetadata, "$.semantic.operation", "$.operation");
            Object category = firstValueAtAnyPath(templateMetadata, "$.category");
            if (containsText(operation, "metadata") || containsText(category, "metadata")
                || containsText(firstValueAtAnyPath(templateMetadata, "$.intentSignals"), "metadata")) {
                return true;
            }
        }
        if (templateId == null || templateId.isBlank()) {
            return false;
        }
        return semanticPolicy().isTableScopedTemplate(templateId);
    }

    private String tableMetadataTemplateId(String templateId,
                                           Map<String, Object> input,
                                           Map<Integer, StepExecution> completed,
                                           Map<String, Object> selectedTemplate) {
        String dialect = inferSqlDialect(templateId, input, selectedTemplate);
        if (dialect == null) {
            return null;
        }
        String discovered = tableMetadataTemplateFromCompleted(completed, dialect);
        if (discovered != null) {
            return discovered;
        }
        return null;
    }

    private String inferSqlDialect(String templateId, Map<String, Object> input, Map<String, Object> selectedTemplate) {
        Object configured = firstValueAtAnyPath(input,
            "$.databaseType",
            "$.dbType",
            "$.dialect",
            "$.executionContext.databaseType",
            "$.executionContext.dbType",
            "$.executionContext.dialect",
            "$.executionContext.datasource.databaseType",
            "$.executionContext.routedTarget.databaseType",
            "$.datasource.databaseType");
        String dialect = configured == null || String.valueOf(configured).isBlank()
            ? null
            : normalizeSqlDialect(String.valueOf(configured));
        if (dialect != null) {
            return dialect;
        }
        Object templateDialect = firstValueAtAnyPath(selectedTemplate,
            "$.semantic.dialect",
            "$.semantic.dialects[0]",
            "$.databaseType",
            "$.dialect");
        dialect = templateDialect == null || String.valueOf(templateDialect).isBlank()
            ? null
            : normalizeSqlDialect(String.valueOf(templateDialect));
        return dialect != null ? dialect : dialectFromTemplateId(templateId);
    }

    private String tableMetadataTemplateFromCompleted(Map<Integer, StepExecution> completed, String dialect) {
        if (completed == null || completed.isEmpty() || dialect == null || dialect.isBlank()) {
            return null;
        }
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isTemplateDiscoveryExecution(execution)) {
                continue;
            }
            Object templates = firstValueAtAnyPath(execution.output(), "$.templates", "$.data.templates");
            if (!(templates instanceof Iterable<?> iterable)) {
                continue;
            }
            for (Object item : iterable) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                Map<String, Object> template = new LinkedHashMap<>((Map<String, Object>) map);
                if (!isTableMetadataTemplate(template) || !dialectMatchesTemplate(template, dialect)) {
                    continue;
                }
                Object id = firstValueAtAnyPath(template, "$.templateId", "$.id", "$.code", "$.template");
                if (id != null && !String.valueOf(id).isBlank()) {
                    return String.valueOf(id).trim();
                }
            }
        }
        return null;
    }

    private boolean isTableMetadataTemplate(Map<String, Object> template) {
        Object operation = firstValueAtAnyPath(template, "$.semantic.operation", "$.operation");
        Object targetLevel = firstValueAtAnyPath(template, "$.semantic.targetLevel", "$.targetLevel", "$.target_level");
        if ("table".equalsIgnoreCase(String.valueOf(targetLevel))
            && containsText(operation, "metadata")) {
            return true;
        }
        return isTableScopedSqlTemplate(String.valueOf(firstValueAtAnyPath(template, "$.templateId", "$.id", "$.code")), template)
            && containsText(firstValueAtAnyPath(template, "$.category", "$.intentSignals"), "metadata");
    }

    private boolean dialectMatchesTemplate(Map<String, Object> template, String dialect) {
        Object value = firstValueAtAnyPath(template,
            "$.semantic.dialect",
            "$.semantic.dialects[0]",
            "$.databaseType",
            "$.dialect");
        String templateDialect = value == null ? null : normalizeSqlDialect(String.valueOf(value));
        return templateDialect != null && templateDialect.equals(normalizeSqlDialect(dialect));
    }

    private boolean requiresTableName(Map<String, Object> templateMetadata) {
        Object required = firstValueAtAnyPath(templateMetadata,
            "$.parameterSchema.required",
            "$.inputSchema.required",
            "$.schema.required");
        if (!(required instanceof Iterable<?> iterable)) {
            return false;
        }
        for (Object item : iterable) {
            if (item != null && "tablename".equals(String.valueOf(item).replace("_", "").toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private boolean containsText(Object value, String needle) {
        if (value == null || needle == null || needle.isBlank()) {
            return false;
        }
        String loweredNeedle = needle.toLowerCase(Locale.ROOT);
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (containsText(item, needle)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof Map<?, ?> map) {
            for (Object item : map.values()) {
                if (containsText(item, needle)) {
                    return true;
                }
            }
            return false;
        }
        return String.valueOf(value).toLowerCase(Locale.ROOT).contains(loweredNeedle);
    }

    private String dialectFromTemplateId(String templateId) {
        return semanticPolicy().dialectFromTemplateId(templateId);
    }

    private String normalizeSqlDialect(String value) {
        return semanticPolicy().normalizeDialect(value);
    }

    @SuppressWarnings("unchecked")
    private String canonicalTemplateId(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            Object nested = firstValueAtAnyPath(new LinkedHashMap<>((Map<String, Object>) map),
                "$.templateId", "$.template_id", "$.id", "$.code", "$.template",
                "$.execution.templateId", "$.execution.template",
                "$.executionBinding.templateId", "$.sqlExecutionBinding.templateId");
            return nested == value ? null : canonicalTemplateId(nested);
        }
        if (value instanceof Iterable<?> || value.getClass().isArray()) {
            return null;
        }
        if (!(value instanceof CharSequence)) {
            return null;
        }
        String text = String.valueOf(value).trim();
        if (text.isBlank()) {
            return null;
        }
        if (text.startsWith("{") || text.startsWith("[")) {
            try {
                return canonicalTemplateId(RESULT_OBJECT_MAPPER.readValue(text, Object.class));
            } catch (Exception ignored) {
                return null;
            }
        }
        return text;
    }

    private void validateTemplateExecutionArgumentContract(InterpretationPlan.Step step,
                                                           Map<String, Object> input) {
        if (step == null || input == null || !isTemplateExecutionTool(step.toolName())) {
            return;
        }
        Object templateId = input.get("templateId");
        Object template = input.get("template");
        if (!(templateId instanceof String id) || id.isBlank()
            || !(template instanceof String alias) || alias.isBlank() || !id.equals(alias)) {
            throw new IllegalStateException("TEMPLATE_ARGUMENT_CONTRACT_FAILED: templateId and template must be "
                + "the same non-empty scalar string");
        }
        if (isPlannerPlaceholder(templateId) || isPlannerPlaceholder(template)) {
            throw new IllegalStateException("TEMPLATE_ARGUMENT_CONTRACT_FAILED: unresolved template reference "
                + "cannot cross the runtime execution boundary");
        }
        Object parameters = input.get("parameters");
        if (parameters != null && !(parameters instanceof Map<?, ?>)) {
            throw new IllegalStateException("TEMPLATE_ARGUMENT_CONTRACT_FAILED: parameters must be an object "
                + "containing execution values only");
        }
        if (parameters instanceof Map<?, ?> map
            && isJsonSchemaObject(new LinkedHashMap<>((Map<String, Object>) map))) {
            throw new IllegalStateException("TEMPLATE_ARGUMENT_CONTRACT_FAILED: parameterSchema is read-only "
                + "metadata and cannot be passed as parameters");
        }
        for (String contextKey : List.of("executionContext", "mcpExecutionContext")) {
            Object context = input.get(contextKey);
            if (context != null && !(context instanceof Map<?, ?>)) {
                throw new IllegalStateException("TEMPLATE_ARGUMENT_CONTRACT_FAILED: " + contextKey
                    + " must be an object");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private String uniqueCompletedTemplateForExecutor(String toolName, Map<Integer, StepExecution> completed) {
        if (toolName == null || toolName.isBlank() || completed == null || completed.isEmpty()) {
            return null;
        }
        Set<String> templateIds = new LinkedHashSet<>();
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isTemplateDiscoveryExecution(execution)) {
                continue;
            }
            boolean discoveryExecutorMatches = templateDiscoveryExecutorMatches(execution.output(), toolName);
            for (Object item : templateCandidates(execution.output())) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                Map<String, Object> template = new LinkedHashMap<>((Map<String, Object>) map);
                if (!discoveryExecutorMatches && !templateExecutorMatches(template, toolName)) {
                    continue;
                }
                String templateId = stringValue(firstValueAtAnyPath(template,
                    "$.templateId",
                    "$.id",
                    "$.code",
                    "$.template"));
                if (templateId != null && !templateId.isBlank()) {
                    templateIds.add(templateId.trim());
                }
            }
        }
        return templateIds.size() == 1 ? templateIds.iterator().next() : null;
    }

    private boolean templateDiscoveryExecutorMatches(Object output, String toolName) {
        if (!(output instanceof Map<?, ?> raw) || toolName == null || toolName.isBlank()) {
            return false;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = new LinkedHashMap<>((Map<String, Object>) raw);
        Object[] candidates = new Object[] {
            firstValueAtAnyPath(result, "$.executionTool"),
            firstValueAtAnyPath(result, "$.execution_tool"),
            firstValueAtAnyPath(result, "$.execution.toolName"),
            firstValueAtAnyPath(result, "$.execution.executorTool"),
            firstValueAtAnyPath(result, "$.routingProjection.executionTool"),
            firstValueAtAnyPath(result, "$.data.executionTool"),
            firstValueAtAnyPath(result, "$.structuredContent.executionTool")
        };
        for (Object value : candidates) {
            if (executorToolNameMatches(value == null ? null : String.valueOf(value), toolName)) {
                return true;
            }
        }
        return false;
    }

    private boolean templateExecutorMatches(Map<String, Object> template, String toolName) {
        if (template == null || template.isEmpty() || toolName == null || toolName.isBlank()) {
            return false;
        }
        Object[] candidates = new Object[] {
            firstValueAtAnyPath(template, "$.parameterContract.executionTool"),
            firstValueAtAnyPath(template, "$.invocationExample.tool"),
            firstValueAtAnyPath(template, "$.sqlExecutionBinding.toolName"),
            firstValueAtAnyPath(template, "$.executionBinding.toolName"),
            firstValueAtAnyPath(template, "$.execution.executorTool"),
            firstValueAtAnyPath(template, "$.execution.toolName"),
            firstValueAtAnyPath(template, "$.execution.executionTool"),
            firstValueAtAnyPath(template, "$.executionTool")
        };
        for (Object value : candidates) {
            if (executorToolNameMatches(value == null ? null : String.valueOf(value), toolName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Template metadata stores a stable logical executor while an MCP transport may prepend a
     * deployment-specific namespace. Matching is limited to an underscore-delimited suffix and
     * the selected name must still be present in the request's allowed-tools list.
     */
    private boolean executorToolNameMatches(String left, String right) {
        if (sameToolName(left, right)) {
            return true;
        }
        String leftKey = toolSemanticKey(left);
        String rightKey = toolSemanticKey(right);
        return !leftKey.isBlank() && !rightKey.isBlank()
            && (leftKey.endsWith("_" + rightKey) || rightKey.endsWith("_" + leftKey));
    }

    private boolean isJsonSchemaObject(Map<String, Object> values) {
        if (values == null || values.isEmpty()) {
            return false;
        }
        Object type = values.get("type");
        return "object".equalsIgnoreCase(type == null ? "" : String.valueOf(type))
            && values.get("properties") instanceof Map<?, ?>
            && (values.get("required") == null || values.get("required") instanceof Iterable<?>);
    }

    @SuppressWarnings("unchecked")
    private void hydrateSqlMetadataParametersFromMetadataSearch(InterpretationPlan.Step step,
                                                                Map<Integer, StepExecution> completed,
                                                                Map<String, Object> input) {
        if (step == null || input == null || completed == null || completed.isEmpty()
            || !isSqlQueryExecuteTool(step.toolName())) {
            return;
        }
        Object templateIdValue = firstValueAtAnyPath(input, "$.templateId", "$.template", "$.template_id");
        String templateId = templateIdValue == null ? null : String.valueOf(templateIdValue);
        var template = completedTemplateMetadata(completed, templateId);
        if (!isTableScopedSqlTemplate(templateId, template)) return;
        var schema = asStringMap(firstMapValue(template, "parameterSchema", "parameter_schema", "inputSchema", "schema"));
        if (schema.isEmpty()) return;
        Object existing = input.get("parameters");
        Map<String, Object> parameters = existing instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        Object tableName = firstNonBlankObject(
            parameters.get("tableName"),
            parameters.get("table_name"),
            parameters.get("table")
        );
        if (tableName == null || String.valueOf(tableName).isBlank()) {
            return;
        }
        Map<String, Object> resolved = resolvedTableFromMetadataSearch(completed, String.valueOf(tableName),
            asStringMap(input.get("executionContext")));
        if (resolved.isEmpty()) {
            return;
        }
        Object database = firstNonBlankObject(resolved.get("database"), resolved.get("schema"));
        Object table = firstNonBlankObject(resolved.get("table"), tableName);
        if (database == null || String.valueOf(database).isBlank()) {
            return;
        }
        Object schemaName = firstNonBlankObject(resolved.get("schema"), database);
        for (var field : Map.of("schemaName", schemaName, "schema", schemaName,
                "databaseName", database, "database", database).entrySet()) {
            String declared = TOOL_ARGUMENT_COMPILER.declaredTemplateParameter(field.getKey(), schema);
            if (declared != null) parameters.putIfAbsent(declared, field.getValue());
        }
        var compiled = TOOL_ARGUMENT_COMPILER.compileTemplate(parameters, schema);
        if (!compiled.valid()) throw new IllegalStateException("SQL_METADATA_BINDING_INVALID: "
            + compiled.structuredError(step.toolName(), templateId));
        input.put("parameters", new LinkedHashMap<>(compiled.parameters()));
        input.put("runtimeTableResolution", Map.of(
            "schemaVersion", "runtime_table_resolution.v1",
            "source", "sql_metadata_search.results",
            "database", String.valueOf(database),
            "schema", String.valueOf(firstNonBlankObject(resolved.get("schema"), database)),
            "table", String.valueOf(table),
            "score", doubleValue(resolved.get("score"), 0.0)
        ));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resolvedTableFromMetadataSearch(Map<Integer, StepExecution> completed,
                                                               String requestedTable, Map<String, Object> scope) {
        if (completed == null || completed.isEmpty() || requestedTable == null || requestedTable.isBlank()) {
            return Map.of();
        }
        Map<String, Object> resolved = Map.of();
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isSqlMetadataSearchTool(execution.toolName())) {
                continue;
            }
            Object resolvedTables = firstValueAtAnyPath(
                execution.output(),
                "$.results",
                "$.data.results",
                "$.structuredContent.results",
                "$.data.structuredContent.results"
            );
            if (!(resolvedTables instanceof Iterable<?> iterable)) {
                continue;
            }
            for (Object item : iterable) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                Map<String, Object> candidate = metadataSearchCandidate((Map<String, Object>) map);
                Object table = candidate.get("table");
                if (table == null || !requestedTable.equalsIgnoreCase(String.valueOf(table))) continue;
                var binding = asStringMap(firstValueAtAnyPath(item, "$.sqlExecutionBinding.executionContext", "$.routingContext"));
                if (List.of("assetName", "env", "databaseType").stream().anyMatch(key ->
                    scope.get(key) != null && binding.get(key) != null
                        && !scope.get(key).toString().equalsIgnoreCase(binding.get(key).toString()))) continue;
                if (!resolved.isEmpty() && !(Objects.equals(candidate.get("database"), resolved.get("database"))
                        && Objects.equals(candidate.get("schema"), resolved.get("schema"))
                        && Objects.equals(candidate.get("table"), resolved.get("table")))) {
                    throw new IllegalStateException("SQL_METADATA_BINDING_AMBIGUOUS: more than one location for the requested table");
                }
                resolved = candidate;
            }
        }
        return resolved;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> metadataSearchCandidate(Map<String, Object> result) {
        if (result == null || result.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> candidate = new LinkedHashMap<>();
        Object location = result.get("location");
        if (location instanceof Map<?, ?> locationMap) {
            candidate.putAll((Map<String, Object>) locationMap);
        }
        Object bindingParameters = firstValueAtAnyPath(result,
            "$.sqlExecutionBinding.parameters",
            "$.binding.parameters");
        if (bindingParameters instanceof Map<?, ?> parametersMap) {
            Map<String, Object> parameters = (Map<String, Object>) parametersMap;
            putIfAbsent(candidate, "database", parameters.get("databaseName"));
            putIfAbsent(candidate, "schema", parameters.get("schemaName"));
            putIfAbsent(candidate, "table", parameters.get("tableName"));
            putIfAbsent(candidate, "tableName", parameters.get("tableName"));
        }
        putIfAbsent(candidate, "score", result.get("score"));
        return candidate;
    }

    private void putIfAbsent(Map<String, Object> values, String key, Object value) {
        if (values == null || key == null || values.containsKey(key) || value == null || String.valueOf(value).isBlank()) {
            return;
        }
        values.put(key, value);
    }

    private boolean requiresTemplateParameterProtocol(ExecutionRequest request) {
        return request != null && request.attributes() != null
            && Boolean.TRUE.equals(request.attributes().get("requireTemplateParameterProtocol"));
    }

    private void validateRequiredExecutionTemplate(InterpretationPlan.Step step,
                                                   Map<String, Object> input,
                                                   Map<Integer, StepExecution> completed) {
        if (step == null || input == null
            || (!requiresTemplateId(step.toolName())
                && !sqlExecutionDependsOnTemplateDiscovery(step, completed))) {
            return;
        }
        Object templateId = firstValueAtAnyPath(input,
            "$.template",
            "$.templateId",
            "$.template_id");
        if (templateId != null && !String.valueOf(templateId).isBlank()) {
            return;
        }
        throw new IllegalStateException("TEMPLATE_REQUIRED: " + step.toolName()
            + " must be called with template/templateId returned by the matching template_query step. "
            + "Do not retry template execution with an empty template.");
    }

    private boolean sqlExecutionDependsOnTemplateDiscovery(InterpretationPlan.Step step,
                                                           Map<Integer, StepExecution> completed) {
        if (step == null || !isSqlQueryExecuteTool(step.toolName())
            || completed == null || completed.isEmpty()) {
            return false;
        }
        return safeIntegerList(step.dependsOn()).stream()
            .map(completed::get)
            .filter(java.util.Objects::nonNull)
            .anyMatch(execution -> isTemplateDiscoveryExecution(execution));
    }

    private Map<String, Object> completedTemplateMetadata(Map<Integer, StepExecution> completed, String templateId) {
        if (completed == null || completed.isEmpty() || templateId == null || templateId.isBlank()) {
            return Map.of();
        }
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isTemplateDiscoveryExecution(execution)) {
                continue;
            }
            Map<String, Object> template = templateMetadataById(execution.output(), templateId);
            if (!template.isEmpty()) {
                return template;
            }
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> templateMetadataById(Object output, String templateId) {
        for (Object item : templateCandidates(output)) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> template = new LinkedHashMap<>((Map<String, Object>) map);
            Object id = firstValueAtAnyPath(template, "$.templateId", "$.id", "$.code", "$.template");
            if (id != null && templateId.equalsIgnoreCase(String.valueOf(id))) {
                return template;
            }
        }
        return Map.of();
    }

    private List<Object> templateCandidates(Object output) {
        List<Object> values = new ArrayList<>();
        collectTemplateCandidates(output, values, 0);
        return values;
    }

    @SuppressWarnings("unchecked")
    private void collectTemplateCandidates(Object output, List<Object> values, int depth) {
        if (output == null || values == null || depth > 8) return;
        if (output instanceof CharSequence text) {
            String json = text.toString().trim();
            if (json.startsWith("{") || json.startsWith("[")) {
                try {
                    collectTemplateCandidates(RESULT_OBJECT_MAPPER.readValue(json, Object.class), values, depth + 1);
                } catch (Exception ignored) {
                    // A text result is not an executable template contract.
                }
            }
            return;
        }
        if (!(output instanceof Map<?, ?> raw)) return;
        Map<String, Object> map = new LinkedHashMap<>((Map<String, Object>) raw);
        addIterable(values, firstMapValue(
            map, "templates", "associatedTemplates", "associated_templates", "candidates"));
        Object results = firstMapValue(map, "results", "items");
        if (results instanceof Iterable<?> iterable) {
            for (Object result : iterable) {
                addIterable(values, firstValueAtAnyPath(result,
                    "$.associatedTemplates",
                    "$.templates",
                    "$.data.associatedTemplates",
                    "$.data.templates"));
            }
        }
        for (String key : List.of(
            "structuredContent", "structured_content", "data", "result", "payload", "body", "output",
            "routingProjection", "preview"
        )) {
            collectTemplateCandidates(map.get(key), values, depth + 1);
        }
    }

    private void addIterable(List<Object> target, Object value) {
        if (target == null || !(value instanceof Iterable<?> iterable)) {
            return;
        }
        for (Object item : iterable) {
            target.add(item);
        }
    }

    private List<String> requiredTemplateParameters(Map<String, Object> template) {
        Object required = firstValueAtAnyPath(template,
            "$.parameterSchema.required",
            "$.inputSchema.required",
            "$.schema.required");
        if (!(required instanceof Iterable<?> iterable)) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Object item : iterable) {
            if (item != null && !String.valueOf(item).isBlank()) {
                values.add(String.valueOf(item));
            }
        }
        return values;
    }

    @SuppressWarnings("unchecked")
    private boolean templateParameterHasDefault(Map<String, Object> template, String parameterName) {
        if (template == null || template.isEmpty() || parameterName == null || parameterName.isBlank()) {
            return false;
        }
        Object schemaValue = firstMapValue(template, "parameterSchema", "parameter_schema", "inputSchema", "schema");
        if (!(schemaValue instanceof Map<?, ?> schema)) {
            return false;
        }
        Object propertiesValue = firstMapValue(schema, "properties");
        if (!(propertiesValue instanceof Map<?, ?> properties)) {
            return false;
        }
        Object propertyValue = properties.get(parameterName);
        if (!(propertyValue instanceof Map<?, ?> property)) {
            return false;
        }
        Object defaultValue = firstMapValue(property, "default", "defaultValue", "default_value");
        return defaultValue != null && (!(defaultValue instanceof String text) || !text.isBlank());
    }

    private String canonicalParameterKey(String key) {
        return key == null ? "" : key.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
    }

    @SuppressWarnings("unchecked")
    private void hydrateExecutionContextFromCompletedAssets(InterpretationPlan.Step step,
                                                            Map<Integer, StepExecution> completed,
                                                            Map<String, Object> input) {
        if (step == null || input == null || completed == null || completed.isEmpty()
            || !isExecutionContextTool(step.toolName()) || isRoutingDiscoveryTool(step.toolName())) {
            return;
        }
        Object existing = firstMapValue(input, "executionContext", "mcpExecutionContext");
        Map<String, Object> context = existing instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        Map<String, Object> assetContext = firstCompletedAssetExecutionContext(completed);
        Map<String, Object> templateAssetContext = firstCompletedTemplateAssetExecutionContext(completed);
        String assetId = stringValue(assetContext.get("assetId"));
        String templateAssetId = stringValue(templateAssetContext.get("assetId"));
        if (assetId != null && templateAssetId != null && !assetId.equals(templateAssetId)) {
            throw new IllegalStateException(
                "ASSET_CONTEXT_MISMATCH: asset discovery and template discovery resolved different canonical assets");
        }
        if (assetContext.isEmpty()) {
            assetContext = templateAssetContext;
        }
        if (assetContext.isEmpty()) {
            return;
        }
        assetContext.forEach((key, value) -> putIfAbsentOrPlaceholder(context, key, value));
        input.put("executionContext", context);
    }

    @SuppressWarnings("unchecked")
    private void enforceCanonicalAssetContinuity(InterpretationPlan.Step step,
                                                  Map<Integer, StepExecution> completed,
                                                  Map<String, Object> input) {
        if (step == null || input == null
            || (!isTemplateDiscoveryTool(step.toolName()) && !isExecutionContextTool(step.toolName()))) {
            return;
        }
        Map<String, Object> canonical = uniqueCompletedAssetExecutionContext(completed);
        if (canonical.isEmpty()) {
            return;
        }
        String envelopeKey = isTemplateDiscoveryTool(step.toolName()) ? "filters" : "executionContext";
        Object rawTarget = firstMapValue(input, envelopeKey,
            isTemplateDiscoveryTool(step.toolName()) ? "executionContext" : "mcpExecutionContext");
        Map<String, Object> target = rawTarget instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        assertSameCanonicalAsset("assetId", canonical.get("assetId"),
            firstNonBlankObject(target.get("assetId"), target.get("asset_id")), step);
        reconcileCanonicalAssetName(canonical, target, completed, step);
        assertSameCanonicalEnvironment(canonical.get("env"),
            firstNonBlankObject(target.get("env"), target.get("environment")), step);
        if (isTemplateDiscoveryTool(step.toolName())) {
            putIfAbsentOrPlaceholder(target, "assetName", canonical.get("assetName"));
            putIfAbsentOrPlaceholder(target, "env", canonical.get("env"));
        } else {
            canonical.forEach((key, value) -> putIfAbsentOrPlaceholder(target, key, value));
        }
        input.put(envelopeKey, target);
    }

    private void reconcileCanonicalAssetName(Map<String, Object> canonical,
                                             Map<String, Object> target,
                                             Map<Integer, StepExecution> completed,
                                             InterpretationPlan.Step step) {
        Object canonicalValue = canonical == null ? null : canonical.get("assetName");
        Object suppliedValue = firstNonBlankObject(
            target.get("assetName"), target.get("asset_name"), target.get("name"));
        if (canonicalValue == null || suppliedValue == null) {
            return;
        }
        if (isPlannerPlaceholder(suppliedValue)) {
            target.put("assetName", canonicalValue);
            target.remove("asset_name");
            target.remove("name");
            return;
        }
        String canonicalName = String.valueOf(canonicalValue);
        String suppliedName = String.valueOf(suppliedValue);
        if (!sameAssetIdentityText(canonicalName, suppliedName)) {
            if (!verifiedAssetDiscoveryAlias(canonical, suppliedName, completed)) {
                throw new IllegalStateException("ASSET_CONTEXT_MISMATCH: step " + step.id() + " ("
                    + step.toolName() + ") supplied assetName=" + suppliedValue
                    + " but asset discovery established assetName=" + canonicalValue);
            }
            log.info("InterpretationPlan canonicalized verified asset discovery alias: stepId={}, "
                    + "tool={}, suppliedAssetName={}, canonicalAssetName={}",
                step.id(), step.toolName(), suppliedName, canonicalName);
        }
        target.put("assetName", canonicalName);
        target.remove("asset_name");
        Object alternateName = target.get("name");
        if (alternateName != null && sameAssetIdentityText(String.valueOf(alternateName), suppliedName)) {
            target.remove("name");
        }
    }

    private boolean verifiedAssetDiscoveryAlias(Map<String, Object> canonical,
                                                String suppliedName,
                                                Map<Integer, StepExecution> completed) {
        if (suppliedName == null || suppliedName.isBlank() || completed == null) {
            return false;
        }
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isAssetDiscoveryExecution(execution)
                || discoveredAssetCount(execution.output(), "assets") != 1) {
                continue;
            }
            Map<String, Object> candidate = assetExecutionContext(execution.output());
            if (candidate.isEmpty() || !sameCanonicalAsset(canonical, candidate)) {
                continue;
            }
            for (Object identity : new Object[] {
                candidate.get("assetName"),
                candidate.get("assetDisplayName"),
                candidate.get("assetToolName"),
                candidate.get("assetId"),
                firstValueAtAnyPath(execution.metadata(),
                    "$.resolvedInput.filters.assetName",
                    "$.resolvedInput.filters.asset_name",
                    "$.resolvedInput.filters.name"),
                firstValueAtAnyPath(execution.output(),
                    "$.filters.assetName", "$.filters.asset_name", "$.filters.name")
            }) {
                if (identity != null && sameAssetIdentityText(String.valueOf(identity), suppliedName)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean sameAssetIdentityText(String left, String right) {
        return left != null && right != null && left.trim().equalsIgnoreCase(right.trim());
    }

    private Map<String, Object> uniqueCompletedAssetExecutionContext(Map<Integer, StepExecution> completed) {
        Map<String, Object> reviewed = reviewSelectedAssetExecutionContext(completed);
        if (!reviewed.isEmpty()) {
            return reviewed;
        }
        if (completed == null || completed.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> unique = Map.of();
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isAssetDiscoveryExecution(execution)
                || discoveredAssetCount(execution.output(), "assets") != 1) {
                continue;
            }
            Map<String, Object> candidate = assetExecutionContext(execution.output());
            if (candidate.isEmpty()) {
                continue;
            }
            if (!unique.isEmpty() && !sameCanonicalAsset(unique, candidate)) {
                return Map.of();
            }
            unique = candidate;
        }
        return unique;
    }

    private boolean sameCanonicalAsset(Map<String, Object> left, Map<String, Object> right) {
        String leftId = stringValue(left.get("assetId"));
        String rightId = stringValue(right.get("assetId"));
        if (leftId != null && rightId != null) {
            return leftId.equals(rightId);
        }
        return Objects.equals(stringValue(left.get("assetName")), stringValue(right.get("assetName")));
    }

    private void assertSameCanonicalAsset(String field,
                                          Object canonicalValue,
                                          Object suppliedValue,
                                          InterpretationPlan.Step step) {
        if (canonicalValue == null || suppliedValue == null
            || isPlannerPlaceholder(suppliedValue)
            || String.valueOf(canonicalValue).equals(String.valueOf(suppliedValue))) {
            return;
        }
        throw new IllegalStateException("ASSET_CONTEXT_MISMATCH: step " + step.id() + " ("
            + step.toolName() + ") supplied " + field + "=" + suppliedValue
            + " but asset discovery established " + field + "=" + canonicalValue);
    }

    private void assertSameCanonicalEnvironment(Object canonicalValue,
                                                Object suppliedValue,
                                                InterpretationPlan.Step step) {
        if (canonicalValue == null || suppliedValue == null
            || isPlannerPlaceholder(suppliedValue)
            || String.valueOf(canonicalValue).equalsIgnoreCase(String.valueOf(suppliedValue))) {
            return;
        }
        throw new IllegalStateException("ASSET_CONTEXT_MISMATCH: step " + step.id() + " ("
            + step.toolName() + ") supplied env=" + suppliedValue
            + " but asset discovery established env=" + canonicalValue);
    }

    private void putIfAbsentOrPlaceholder(Map<String, Object> target, String key, Object value) {
        if (target == null || key == null || key.isBlank() || value == null || String.valueOf(value).isBlank()) {
            return;
        }
        Object existing = target.get(key);
        if (existing == null || String.valueOf(existing).isBlank() || isPlannerPlaceholder(existing)) {
            target.put(key, value);
        }
    }

    private boolean hasUsableNonBlank(Map<?, ?> input, String... keys) {
        if (input == null || input.isEmpty() || keys == null) {
            return false;
        }
        for (String key : keys) {
            Object value = input.get(key);
            if (value != null && !String.valueOf(value).isBlank() && !isPlannerPlaceholder(value)) {
                return true;
            }
        }
        return false;
    }

    private boolean isPlannerPlaceholder(Object value) {
        if (!(value instanceof String text)) {
            return false;
        }
        String trimmed = text.trim();
        return trimmed.startsWith("$.")
            || trimmed.startsWith("$[")
            || trimmed.matches("^<[^<>]+>$")
            || trimmed.matches("^\\$\\{[^{}]+}$")
            || trimmed.matches("^\\{\\{[^{}]+}}$");
    }

    private Map<String, Object> firstCompletedAssetExecutionContext(Map<Integer, StepExecution> completed) {
        if (completed == null || completed.isEmpty()) {
            return Map.of();
        }
        if (runtimeSelectedAssetContexts(completed).size() > 1) return Map.of();
        Map<String, Object> reviewed = reviewSelectedAssetExecutionContext(completed);
        if (!reviewed.isEmpty()) {
            return reviewed;
        }
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success()
                || (!isAssetDiscoveryExecution(execution)
                    && !Boolean.TRUE.equals(firstValueAtAnyPath(
                        execution.output(), "$.queryIr.asset.scoped")))) {
                continue;
            }
            Map<String, Object> context = assetExecutionContext(execution.output());
            if (!context.isEmpty()) {
                return context;
            }
        }
        return Map.of();
    }

    private Map<Integer, StepExecution> workflowAncestorExecutions(InterpretationPlan.Step step,
                                                                  InterpretationPlan plan,
                                                                  Map<Integer, StepExecution> completed) {
        if (plan == null || completed == null) return Map.of();
        Map<Integer, InterpretationPlan.Step> steps = new LinkedHashMap<>();
        plan.steps().forEach(candidate -> steps.put(candidate.id(), candidate));
        LinkedHashSet<Integer> ids = new LinkedHashSet<>();
        collectAncestorStepIds(step, steps, ids);
        Map<Integer, StepExecution> scoped = new LinkedHashMap<>();
        ids.forEach(id -> { if (completed.containsKey(id)) scoped.put(id, completed.get(id)); });
        return scoped;
    }

    private List<Map<String, Object>> bindReviewedTemplatesToSelectedAssets(
        List<Map<String, Object>> bindings, List<Map<String, Object>> assets, StepExecution discovery) {
        boolean publishedSupply = publishedSupply(discovery)
            && Boolean.TRUE.equals(firstValueAtAnyPath(discovery.output(),
                "$.publicationScope.completeSupply", "$.data.publicationScope.completeSupply"));
        if (assets.size() < 2 && !publishedSupply) return bindings;
        Object rawCandidates = firstValueAtAnyPath(discovery == null ? null : discovery.output(),
            "$.queryIr.asset.candidates");
        Set<String> admitted = new LinkedHashSet<>();
        if (rawCandidates instanceof Iterable<?> candidates) {
            for (Object candidate : candidates) {
                String id = stringValue(firstValueAtAnyPath(candidate, "$.id", "$.assetId"));
                if (id != null) admitted.add(id);
            }
        }
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> selectedIds = assets.stream().map(asset -> String.valueOf(asset.get("assetId")))
            .collect(java.util.stream.Collectors.toSet());
        for (Map<String, Object> binding : bindings) {
            String templateId = canonicalTemplateId(firstMapValue(binding, "templateId", "template_id", "template"));
            Map<String, Object> template = templateId == null || discovery == null
                ? Map.of() : templateMetadataById(discovery.output(), templateId);
            if (publishedSupply && com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata
                    .templateOwnsTarget(template.get("assetType"))) {
                var publishedContexts = new LinkedHashMap<String, Map<String, Object>>();
                addPublishedTarget(publishedContexts, template.get("executionContext"));
                if (template.get("executionContexts") instanceof Iterable<?> contexts)
                    contexts.forEach(context -> addPublishedTarget(publishedContexts, context));
                if (!publishedContexts.isEmpty()) {
                    for (var target : publishedContexts.entrySet()) {
                        Map<String, Object> bound = new LinkedHashMap<>(binding);
                        bound.put("runtimeSelectedAssetContext", target.getValue());
                        bound.put("bindingId", target.getKey() + ":" + templateId);
                        result.add(bound);
                    }
                    continue;
                }
            }
            if (assets.size() < 2) {
                result.add(binding);
                continue;
            }
            Set<String> publishedTargets = new LinkedHashSet<>();
            Object target = firstValueAtAnyPath(template, "$.executionBinding.executionContext.assetId",
                "$.sqlExecutionBinding.executionContext.assetId", "$.execution.executionContext.assetId",
                "$.executionContext.assetId");
            if (target instanceof String id && !id.isBlank()) publishedTargets.add(id);
            if (template.get("executionContexts") instanceof Iterable<?> contexts) {
                for (Object context : contexts) {
                    String id = stringValue(firstValueAtAnyPath(context, "$.assetId"));
                    if (id != null) publishedTargets.add(id);
                }
            }
            if (!selectedIds.containsAll(publishedTargets)
                || (publishedTargets.isEmpty() && !admitted.containsAll(selectedIds))) {
                throw new IllegalStateException(
                    "ASSET_TEMPLATE_SCOPE_MISMATCH: selected asset is absent from the authorized template result");
            }
            for (Map<String, Object> asset : assets) {
                if (!publishedTargets.isEmpty() && !publishedTargets.contains(String.valueOf(asset.get("assetId")))) continue;
                Map<String, Object> bound = new LinkedHashMap<>(binding);
                bound.put("runtimeSelectedAssetContext", asset);
                bound.put("bindingId", String.valueOf(asset.get("assetId")) + ":" + binding.get("templateId"));
                result.add(bound);
            }
        }
        if (!publishedSupply && result.size() > ToolCallBatchSchema.DEFAULT_MAX_CALLS) throw new IllegalStateException(
            "ASSET_TEMPLATE_BATCH_LIMIT: authorized bindings exceed the published batch limit");
        return List.copyOf(result);
    }

    private void addPublishedTarget(Map<String, Map<String, Object>> targets, Object value) {
        var context = asStringMap(value);
        String assetId = stringValue(context.get("assetId"));
        if (assetId != null) targets.putIfAbsent(assetId, context);
    }

    private Map<String, Object> reviewSelectedAssetExecutionContext(
        Map<Integer, StepExecution> completed
    ) {
        List<Map<String, Object>> contexts = runtimeSelectedAssetContexts(completed);
        if (!contexts.isEmpty()) return contexts.size() == 1 ? contexts.get(0) : Map.of();
        if (completed == null || completed.isEmpty()) {
            return Map.of();
        }
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isAssetDiscoveryExecution(execution)
                || execution.metadata() == null) {
                continue;
            }
            Object nextActions = execution.metadata().get("nextActions");
            if (!(nextActions instanceof Iterable<?> actions)) {
                continue;
            }
            for (Object item : actions) {
                if (!(item instanceof Map<?, ?> action)) {
                    continue;
                }
                Object rawChanges = firstPresent(asStringMap(action), "input_changes", "inputChanges");
                Map<String, Object> changes = asStringMap(rawChanges);
                String assetId = stringValue(firstPresent(
                    changes, "assetId", "asset_id", "hostId", "host_id"));
                if (assetId == null) {
                    continue;
                }
                Map<String, Object> verified = assetExecutionContextForId(execution.output(), assetId);
                if (!verified.isEmpty()) {
                    return verified;
                }
                log.warn("InterpretationPlan ignored unverified reviewed asset selection: "
                        + "sourceStepId={}, requestedAssetId={}",
                    execution.stepId(), assetId);
            }
        }
        return Map.of();
    }

    /** Consume the validated selection, never a model-supplied identity without returned evidence. */
    private List<Map<String, Object>> runtimeSelectedAssetContexts(Map<Integer, StepExecution> completed) {
        if (completed == null) return List.of();
        Map<String, Map<String, Object>> contexts = new LinkedHashMap<>();
        for (StepExecution execution : completed.values()) {
            if (execution == null || !execution.success() || !isAssetDiscoveryExecution(execution)
                || execution.metadata() == null) continue;
            Object ids = execution.metadata().get("runtimeSelectedAssetIds");
            if (!(ids instanceof Iterable<?> selected)) continue;
            for (Object id : selected) {
                Map<String, Object> verified = assetExecutionContextForId(execution.output(), stringValue(id));
                if (verified.isEmpty()) throw new IllegalStateException(
                    "ASSET_SELECTION_EVIDENCE_MISSING: selected asset is absent from the authorized discovery result");
                contexts.put(String.valueOf(id), verified);
            }
        }
        return List.copyOf(contexts.values());
    }

    private Map<String, Object> assetExecutionContextForId(Object output, String expectedAssetId) {
        Object assetsValue = firstValueAtAnyPath(routingCapableOutput(output), "$.assets");
        if (!(assetsValue instanceof Iterable<?> assets) || expectedAssetId == null) {
            return Map.of();
        }
        for (Object item : assets) {
            String assetId = stringValue(firstValueAtAnyPath(item,
                "$.asset.id", "$.asset.assetId", "$.assetId", "$.id"));
            String selectionIdentity = assetId == null ? stringValue(firstValueAtAnyPath(item,
                "$.asset.name", "$.asset.assetName", "$.name", "$.assetName", "$.asset.toolName", "$.toolName")) : assetId;
            if (!expectedAssetId.equals(selectionIdentity)) {
                continue;
            }
            Map<String, Object> context = new LinkedHashMap<>();
            putIfPresent(context, "assetId", assetId);
            putIfPresent(context, "assetName", firstValueAtAnyPath(item,
                "$.asset.name", "$.asset.displayName", "$.name", "$.displayName"));
            putIfPresent(context, "assetDisplayName", firstValueAtAnyPath(item,
                "$.asset.displayName", "$.displayName", "$.asset.name", "$.name"));
            putIfPresent(context, "assetToolName", firstValueAtAnyPath(item,
                "$.asset.toolName", "$.toolName"));
            putIfPresent(context, "env", firstValueAtAnyPath(item,
                "$.asset.environment", "$.asset.env", "$.environment", "$.env"));
            putIfPresent(context, "databaseRole", firstValueAtAnyPath(item,
                "$.asset.databaseRole", "$.asset.database_role", "$.databaseRole"));
            return Map.copyOf(context);
        }
        return Map.of();
    }

    private Map<String, Object> assetExecutionContext(Object output) {
        output = routingCapableOutput(output);
        Object scopedAsset = firstValueAtAnyPath(output, "$.queryIr.asset.selected");
        if (Boolean.TRUE.equals(firstValueAtAnyPath(output, "$.queryIr.asset.scoped"))
            && scopedAsset instanceof Map<?, ?>) {
            output = Map.of("selectedAsset", scopedAsset);
        }
        Map<String, Object> context = new LinkedHashMap<>();
        Object assetName = firstValueAtAnyPath(output,
            "$.assetResolution.selected.name",
            "$.assetResolution.selected.displayName",
            "$.selectedAsset.name",
            "$.selectedAsset.displayName",
            "$.assets[0].asset.name",
            "$.assets[0].asset.displayName",
            "$.assets[0].name",
            "$.asset.name",
            "$.name");
        Object env = firstValueAtAnyPath(output,
            "$.assetResolution.selected.environment",
            "$.assetResolution.selected.env",
            "$.selectedAsset.environment",
            "$.selectedAsset.env",
            "$.assets[0].asset.environment",
            "$.assets[0].asset.env",
            "$.assets[0].environment",
            "$.asset.environment",
            "$.environment",
            "$.env");
        Object databaseRole = firstValueAtAnyPath(output,
            "$.assets[0].asset.databaseRole",
            "$.assets[0].asset.database_role",
            "$.assets[0].databaseRole",
            "$.asset.databaseRole",
            "$.databaseRole");
        Object assetId = firstValueAtAnyPath(output,
            "$.assetResolution.selected.id",
            "$.assetResolution.selected.assetId",
            "$.selectedAsset.id",
            "$.selectedAsset.assetId",
            "$.assets[0].asset.id",
            "$.assets[0].asset.assetId",
            "$.assets[0].assetId",
            "$.asset.id",
            "$.asset.assetId");
        Object displayName = firstValueAtAnyPath(output,
            "$.assetResolution.selected.displayName",
            "$.assetResolution.selected.title",
            "$.assetResolution.selected.name",
            "$.selectedAsset.displayName",
            "$.selectedAsset.title",
            "$.selectedAsset.name",
            "$.assets[0].asset.displayName",
            "$.assets[0].displayName",
            "$.asset.displayName");
        Object assetToolName = firstValueAtAnyPath(output,
            "$.assetResolution.selected.toolName",
            "$.assetResolution.selected.tool_name",
            "$.selectedAsset.toolName",
            "$.selectedAsset.tool_name",
            "$.assets[0].asset.toolName",
            "$.assets[0].toolName",
            "$.asset.toolName");
        if (assetName != null && !String.valueOf(assetName).isBlank()) {
            context.put("assetName", String.valueOf(assetName));
        }
        if (env != null && !String.valueOf(env).isBlank()) {
            context.put("env", String.valueOf(env));
        }
        if (databaseRole != null && !String.valueOf(databaseRole).isBlank()) {
            context.put("databaseRole", String.valueOf(databaseRole));
        }
        if (assetId != null && !String.valueOf(assetId).isBlank()) {
            context.put("assetId", String.valueOf(assetId));
        }
        if (displayName != null && !String.valueOf(displayName).isBlank()) {
            context.put("assetDisplayName", String.valueOf(displayName));
        }
        if (assetToolName != null && !String.valueOf(assetToolName).isBlank()) {
            context.put("assetToolName", String.valueOf(assetToolName));
        }
        return context;
    }

    @SuppressWarnings("unchecked")
    private void normalizeDiscoveryRoutingInput(InterpretationPlan.Step step,
                                                ExecutionRequest request,
                                                Map<Integer, StepExecution> completed,
                                                Map<String, Object> input) {
        if (step == null || input == null || !isRoutingDiscoveryTool(step.toolName(), request)) {
            return;
        }
        Object filters = firstMapValue(input, "filters", "executionContext", "mcpExecutionContext");
        if (!(filters instanceof Map<?, ?>)) {
            input.put("filters", new LinkedHashMap<>());
            filters = input.get("filters");
        }
        promoteLooseDiscoveryFilters(input);
        ToolMetadata publisher = request.toolRegistry() == null ? null : request.toolRegistry().getToolMetadata(step.toolName());
        Map<Integer, StepExecution> ancestors = workflowAncestorExecutions(step, request.plan(), completed);
        if (Boolean.TRUE.equals(com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.publisher(publisher)
                .get("authorizedAssetCatalog"))) {
            input.put("catalogMode", "AUTHORIZED_CATALOG");
            input.remove("pageToken");
            if (!input.containsKey("templateIds") && runtimeSelectedAssetContexts(ancestors).isEmpty()) {
                var unboundFilters = new LinkedHashMap<>(asStringMap(input.get("filters")));
                List.of("assetIds", "asset_ids", "assetId", "asset_id").forEach(unboundFilters::remove);
                input.put("filters", unboundFilters);
            }
        }
        var fixedPublication = com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.fixedScope(publisher);
        boolean publisherOwnsTarget = fixedPublication
            .filter(scope -> com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata
                .templateOwnsTarget(scope.assetType())).isPresent();
        if (!publisherOwnsTarget) applyReviewedAssetSelectionToTemplateDiscovery(step, ancestors, input);
        sanitizeDiscoveryFilters(step, request, input);
        sanitizeDiscoveryEnvironment(step, request, completed, input);
        filters = firstMapValue(input, "filters", "executionContext", "mcpExecutionContext");
        if (filters instanceof Map<?, ?> filterMap
            && TOOL_PAYLOAD_NAVIGATOR.discoveryRole(input, workflowRole(step.toolName(), request))
                == ToolWorkflowRole.ASSET_DISCOVERY) {
            var scope = new LinkedHashMap<>(asStringMap(filterMap));
            String assetName = stringValue(firstMapValue(scope, "assetName", "asset_name", "name"));
            String canonical = com.chatchat.agents.runtime.plan.review.CanonicalAssetReferenceReviewer
                .preserveLiteralSpacing(originalUserQuery(request), assetName);
            if (!Objects.equals(assetName, canonical)) {
                scope.remove("asset_name");
                scope.remove("name");
                scope.put("assetName", canonical);
                input.put("filters", scope);
                if (Objects.equals(input.get("query"), assetName)) input.put("query", canonical);
                filters = scope;
            }
        }
        if (filters instanceof Map<?, ?> filterMap && !hasTargetIdentityConstraint(filterMap)) {
            String searchText = discoverySearchText(request);
            if (searchText != null && !searchText.isBlank() && !hasRetrievalSignal(filterMap)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> mutableFilters = filterMap instanceof LinkedHashMap<?, ?>
                    ? (Map<String, Object>) filterMap
                    : new LinkedHashMap<>((Map<String, Object>) filterMap);
                mutableFilters.putIfAbsent("intent", searchText);
                mutableFilters.putIfAbsent("goal", searchText);
                input.put("filters", mutableFilters);
            }
        }
        sanitizeDiscoveryFilters(step, request, input);
        if (fixedPublication.isPresent()) {
            // Fixed publications determine the asset family. Search hints belong in filters.
            input.remove("assetType");
            Object query = input.remove("query");
            if (query instanceof String text && !text.isBlank()) {
                Map<String, Object> fixedFilters = new LinkedHashMap<>(asStringMap(input.get("filters")));
                fixedFilters.putIfAbsent("intent", text);
                input.put("filters", fixedFilters);
            }
            List.of("limit", "pageSize", "pageToken", "cursor").forEach(input::remove);
        } else if (isTemplateDiscoveryTool(step.toolName(), request)) {
            normalizeTemplateDiscoveryCandidateLimit(input);
        }
        input.putIfAbsent("filtersSchemaVersion", AgentProtocolCatalog.TARGET_FILTERS);
        Object trace = firstMapValue(input, "trace", "routingTrace", "routing_trace");
        if (trace instanceof Map<?, ?> traceMap && !traceMap.isEmpty()) {
            if (!input.containsKey("trace")) {
                input.put("trace", new LinkedHashMap<>((Map<String, Object>) traceMap));
            }
            return;
        }
        input.put("trace", routingTraceForStep(step, request));
    }

    private void normalizeTemplateDiscoveryCandidateLimit(Map<String, Object> input) {
        Integer requestedLimit = integerValue(input.get("limit"));
        if (requestedLimit == null || requestedLimit < MIN_TEMPLATE_DISCOVERY_CANDIDATE_LIMIT) {
            input.put("limit", MIN_TEMPLATE_DISCOVERY_CANDIDATE_LIMIT);
        }
    }

    @SuppressWarnings("unchecked")
    private void promoteLooseDiscoveryFilters(Map<String, Object> input) {
        Object value = firstMapValue(input, "filters", "executionContext", "mcpExecutionContext");
        if (!(value instanceof Map<?, ?> map)) {
            return;
        }
        Map<String, Object> filters = new LinkedHashMap<>((Map<String, Object>) map);
        for (String field : List.of(
            "intent", "goal", "category", "keywords", "queryTerms", "retrievalSignals",
            "intentCandidates", "bilingualIntent", "bilingualQuery", "intentZh", "intentEn"
        )) {
            Object semanticValue = input.remove(field);
            if (semanticValue != null) {
                filters.putIfAbsent(field, semanticValue);
            }
        }
        input.remove("executionContext");
        input.remove("mcpExecutionContext");
        input.put("filters", filters);
    }

    @SuppressWarnings("unchecked")
    private void applyReviewedAssetSelectionToTemplateDiscovery(InterpretationPlan.Step step,
                                                                 Map<Integer, StepExecution> completed,
                                                                 Map<String, Object> input) {
        if (step == null || input == null || !isTemplateDiscoveryTool(step.toolName())
            || "asset".equalsIgnoreCase(stringValue(input.get("stage")))) {
            return;
        }
        List<Map<String, Object>> selectedContexts = runtimeSelectedAssetContexts(completed);
        if (selectedContexts.isEmpty() && completed != null && completed.values().stream().anyMatch(execution ->
            execution != null && execution.success() && isAssetDiscoveryExecution(execution)
                && execution.metadata() != null
                && Boolean.TRUE.equals(execution.metadata().get("runtimeAssetSelectionApplied")))) {
            throw new IllegalStateException("ASSET_SELECTION_EMPTY: template binding cannot rediscover or widen an empty authorized asset selection");
        }
        if (selectedContexts.size() > 1) {
            Map<String, Object> filters = com.chatchat.agents.runtime.plan.template.TemplateAssetScope.bind(
                asStringMap(input.get("filters")), selectedContexts);
            input.put("filters", filters);
            log.info("InterpretationPlan handed off authorized asset selection: stepId={}, tool={}, assetIds={}",
                step.id(), step.toolName(), filters.get("assetIds"));
            return;
        }
        Map<String, Object> selected = reviewSelectedAssetExecutionContext(completed);
        if (selected.isEmpty()) {
            selected = uniqueCompletedAssetExecutionContext(completed);
            if (selected.isEmpty()) return;
        }
        Object filtersValue = firstMapValue(input, "filters", "executionContext", "mcpExecutionContext");
        Map<String, Object> filters = filtersValue instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        String previousAsset = stringValue(firstNonBlankObject(
            filters.get("assetName"), filters.get("asset_name"), filters.get("name")));
        String selectedAsset = stringValue(selected.get("assetName"));
        filters = com.chatchat.agents.runtime.plan.template.TemplateAssetScope.bind(filters, List.of(selected));
        input.put("filters", filters);
        if (!Objects.equals(previousAsset, selectedAsset)) {
            log.info("InterpretationPlan corrected template-discovery asset drift from reviewed "
                    + "asset evidence: stepId={}, tool={}, plannedAsset={}, selectedAsset={}, assetId={}",
                step.id(), step.toolName(), previousAsset, selectedAsset, selected.get("assetId"));
        }
    }

    @SuppressWarnings("unchecked")
    private void sanitizeDiscoveryEnvironment(InterpretationPlan.Step step,
                                              ExecutionRequest request,
                                              Map<Integer, StepExecution> completed,
                                              Map<String, Object> input) {
        Object filtersValue = input == null ? null : firstMapValue(input, "filters", "executionContext", "mcpExecutionContext");
        if (!(filtersValue instanceof Map<?, ?> filters)) {
            return;
        }
        Map<String, Object> mutable = filters instanceof LinkedHashMap<?, ?>
            ? (Map<String, Object>) filters
            : new LinkedHashMap<>((Map<String, Object>) filters);
        Object rawValue = firstNonBlankObject(mutable.get("env"), mutable.get("environment"));
        if (rawValue == null) {
            return;
        }
        String rawEnvironment = String.valueOf(rawValue).trim();
        String canonical = canonicalProtocolEnvironment(rawEnvironment);
        String explicit = explicitEnvironment(originalUserQuery(request));
        boolean observed = environmentObserved(completed, canonical);
        boolean requestAttribute = environmentFromAttributes(request, canonical);
        boolean originalQueryAvailable = originalUserQuery(request) != null;
        boolean accepted = canonical != null
            && (observed || requestAttribute || !originalQueryAvailable || canonical.equals(explicit));
        mutable.remove("environment");
        if (accepted) {
            mutable.put("env", canonical);
        } else {
            mutable.remove("env");
            log.info("InterpretationPlan discovery environment filter dropped: stepId={}, tool={}, value={}, reason={}",
                step == null ? null : step.id(), step == null ? null : step.toolName(), rawEnvironment,
                canonical == null ? "not_protocol_enum" : "not_explicit_or_observed");
        }
        input.put("filters", mutable);
    }

    @SuppressWarnings("unchecked")
    private void enforceAgentRuntimeEnvironment(InterpretationPlan.Step step,
                                                ExecutionRequest request,
                                                Map<String, Object> input) {
        String configured = agentRuntimeEnvironment(request);
        if (configured == null || step == null || input == null || !step.mcpToolAction()) {
            return;
        }
        if (isRoutingDiscoveryTool(step.toolName())) {
            Object existing = firstMapValue(input, "filters", "executionContext", "mcpExecutionContext");
            Map<String, Object> filters = existing instanceof Map<?, ?> map
                ? new LinkedHashMap<>((Map<String, Object>) map)
                : new LinkedHashMap<>();
            logEnvironmentCorrection(step, firstNonBlankObject(filters.get("env"), filters.get("environment")), configured);
            filters.remove("environment");
            filters.put("env", configured);
            input.put("filters", filters);
            return;
        }
        if (!isExecutionContextTool(step.toolName())) {
            return;
        }
        Object existing = firstMapValue(input, "executionContext", "mcpExecutionContext");
        Map<String, Object> context = existing instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        logEnvironmentCorrection(step, firstNonBlankObject(context.get("env"), context.get("environment")), configured);
        context.remove("environment");
        context.put("env", configured);
        input.remove("env");
        input.remove("environment");
        input.remove("mcpExecutionContext");
        input.put("executionContext", context);
    }

    private String agentRuntimeEnvironment(ExecutionRequest request) {
        if (request == null || request.attributes() == null) {
            return null;
        }
        Object value = request.attributes().get(AGENT_RUNTIME_ENVIRONMENT_ATTRIBUTE);
        if (value == null) {
            Object workflow = request.attributes().get("mcpWorkflow");
            if (workflow instanceof Map<?, ?> map) {
                value = map.get("runtimeEnvironment");
            }
        }
        return canonicalProtocolEnvironment(value == null ? null : String.valueOf(value));
    }

    private void logEnvironmentCorrection(InterpretationPlan.Step step, Object actual, String configured) {
        if (actual == null || configured.equals(canonicalProtocolEnvironment(String.valueOf(actual)))) {
            return;
        }
        log.info("InterpretationPlan MCP environment corrected from Agent configuration: stepId={}, tool={}, modelEnv={}, agentEnv={}",
            step.id(), step.toolName(), actual, configured);
    }

    private String discoverySearchText(ExecutionRequest request) {
        String original = originalUserQuery(request);
        return original == null ? planGoalSearchText(request == null ? null : request.plan()) : original;
    }

    private String originalUserQuery(ExecutionRequest request) {
        if (request == null || request.attributes() == null) {
            return null;
        }
        Object value = request.attributes().get(ORIGINAL_USER_QUERY_ATTRIBUTE);
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }

    private boolean environmentFromAttributes(ExecutionRequest request, String expected) {
        if (expected == null || request == null || request.attributes() == null) {
            return false;
        }
        if (expected.equals(agentRuntimeEnvironment(request))) {
            return true;
        }
        Object value = firstNonBlankObject(
            request.attributes().get("env"),
            request.attributes().get("environment")
        );
        return expected.equals(canonicalProtocolEnvironment(value == null ? null : String.valueOf(value)));
    }

    private boolean environmentObserved(Map<Integer, StepExecution> completed, String expected) {
        if (expected == null || completed == null || completed.isEmpty()) {
            return false;
        }
        for (StepExecution execution : completed.values()) {
            Object value = firstValueAtAnyPath(execution == null ? null : execution.output(),
                "$.assets[0].asset.environment",
                "$.assets[0].asset.env",
                "$.asset.environment",
                "$.environment",
                "$.env");
            if (expected.equals(canonicalProtocolEnvironment(value == null ? null : String.valueOf(value)))) {
                return true;
            }
        }
        return false;
    }

    private String explicitEnvironment(String query) {
        return semanticPolicy().explicitEnvironment(query);
    }

    private String canonicalProtocolEnvironment(String value) {
        return semanticPolicy().canonicalEnvironment(value);
    }

    @SuppressWarnings("unchecked")
    private void sanitizeDiscoveryFilters(InterpretationPlan.Step step,
                                          ExecutionRequest request,
                                          Map<String, Object> input) {
        Object filters = input == null ? null : firstMapValue(input, "filters", "executionContext", "mcpExecutionContext");
        if (!(filters instanceof Map<?, ?> map)) {
            return;
        }
        Map<String, Object> mutableFilters = map instanceof LinkedHashMap<?, ?>
            ? (Map<String, Object>) map
            : new LinkedHashMap<>((Map<String, Object>) map);
        ToolMetadata discoveryMetadata = step == null || request == null || request.toolRegistry() == null
            ? null : request.toolRegistry().getToolMetadata(step.toolName());
        McpArgumentBindingFieldPolicy fieldPolicy = McpArgumentBindingFieldPolicy.from(discoveryMetadata);
        if (fieldPolicy != null) {
            fieldPolicy.filterProtocolFields().forEach(mutableFilters::remove);
        }
        repairDiscoveryFiltersFromToolMetadata(step, request, mutableFilters);
        if (input.containsKey("filters") || !input.containsKey("executionContext")) {
            input.put("filters", mutableFilters);
        } else if (input.containsKey("executionContext")) {
            input.put("executionContext", mutableFilters);
        } else {
            input.put("mcpExecutionContext", mutableFilters);
        }
    }

    private void repairDiscoveryFiltersFromToolMetadata(InterpretationPlan.Step step,
                                                        ExecutionRequest request,
                                                        Map<String, Object> filters) {
        DiscoveryFilterContract contract = discoveryFilterContract(step, request);
        if (filters == null || filters.isEmpty() || contract.allowedFields().isEmpty()) {
            return;
        }
        List<String> semanticSignals = new ArrayList<>();
        List<String> removedFields = new ArrayList<>();
        List<String> forbiddenFields = new ArrayList<>();
        for (Map.Entry<String, Object> entry : new ArrayList<>(filters.entrySet())) {
            String canonical = canonicalFilterField(entry.getKey());
            if (contract.allowedFields().contains(canonical)) {
                continue;
            }
            filters.remove(entry.getKey());
            if (contract.forbiddenFields().contains(canonical)) {
                forbiddenFields.add(entry.getKey());
                continue;
            }
            removedFields.add(entry.getKey());
            appendSemanticFilterSignals(semanticSignals, entry.getKey(), entry.getValue());
        }
        if (!semanticSignals.isEmpty() && contract.allowedFields().contains("retrievalsignals")) {
            LinkedHashSet<String> merged = new LinkedHashSet<>(stringValues(filters.get("retrievalSignals")));
            merged.addAll(semanticSignals);
            filters.put("retrievalSignals", new ArrayList<>(merged));
        }
        if (!removedFields.isEmpty() || !forbiddenFields.isEmpty()) {
            log.info("InterpretationPlan discovery filters repaired from MCP metadata: stepId={}, tool={}, semanticFields={}, forbiddenFields={}",
                step == null ? null : step.id(), step == null ? null : step.toolName(), removedFields, forbiddenFields);
        }
    }

    private DiscoveryFilterContract discoveryFilterContract(InterpretationPlan.Step step, ExecutionRequest request) {
        if (step == null || request == null || request.toolRegistry() == null) {
            return DiscoveryFilterContract.empty();
        }
        ToolMetadata metadata = request.toolRegistry().getToolMetadata(step.toolName());
        if (metadata == null || metadata.getMetadata() == null) {
            return DiscoveryFilterContract.empty();
        }
        Map<String, Object> metadataMap = asStringMap(metadata.getMetadata());
        Map<String, Object> mcpMeta = asStringMap(metadataMap.get("mcpToolMeta"));
        Map<String, Object> routingProtocol = asStringMap(mcpMeta.get("routingProtocol"));
        Set<String> allowed = stringValues(routingProtocol.get("allowedFilterFields")).stream()
            .map(this::canonicalFilterField)
            .filter(value -> !value.isBlank())
            .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> forbidden = stringValues(mcpMeta.get("forbiddenConcreteTargetFields")).stream()
            .map(this::canonicalFilterField)
            .filter(value -> !value.isBlank())
            .collect(Collectors.toCollection(LinkedHashSet::new));
        return new DiscoveryFilterContract(allowed, forbidden);
    }

    private void appendSemanticFilterSignals(List<String> target, String field, Object value) {
        if (target == null || value == null || value instanceof Map<?, ?>) {
            return;
        }
        for (String item : stringValues(value)) {
            if (item == null || item.isBlank()) {
                continue;
            }
            target.add(field + ":" + item);
            target.add(item);
        }
    }

    private List<String> stringValues(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof Iterable<?> iterable) {
            List<String> values = new ArrayList<>();
            for (Object item : iterable) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    values.add(String.valueOf(item).trim());
                }
            }
            return values;
        }
        String text = String.valueOf(value).trim();
        return text.isBlank() ? List.of() : List.of(text);
    }

    private String canonicalFilterField(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private record DiscoveryFilterContract(Set<String> allowedFields, Set<String> forbiddenFields) {
        private static DiscoveryFilterContract empty() {
            return new DiscoveryFilterContract(Set.of(), Set.of());
        }
    }

    private static final class MissingPublishedTemplateParameters extends RuntimeException {
        private final String templateId;
        private final List<String> fields;

        private MissingPublishedTemplateParameters(String templateId, List<String> fields) {
            this.templateId = templateId;
            this.fields = List.copyOf(fields);
        }
    }

    private record TemplateExecutorInvocation(String toolName, Map<String, Object> arguments) {
    }

    private Map<String, Object> routingTraceForStep(InterpretationPlan.Step step, ExecutionRequest request) {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("schemaVersion", AgentProtocolCatalog.ROUTING_TRACE);
        trace.put("plannerVersion", request == null || request.plan() == null ? "unknown" : request.plan().version());
        trace.put("model", "runtime");
        trace.put("source", "interpretation_plan_runtime");
        trace.put("executionTraceId", executionTraceId(request));
        trace.put("stepId", step == null ? null : step.id());
        trace.put("toolName", step == null ? null : step.toolName());
        return trace;
    }

    private boolean hasTargetIdentityConstraint(Map<?, ?> filters) {
        if (filters == null || filters.isEmpty()) {
            return false;
        }
        for (String key : List.of("assetName", "asset_name", "name", "cluster", "namespace", "service",
            "target", "database", "labels")) {
            Object value = filters.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return true;
            }
        }
        return false;
    }

    private String planGoalSearchText(InterpretationPlan plan) {
        if (plan == null || plan.intent() == null || plan.intent().goal() == null) {
            return null;
        }
        String goal = plan.intent().goal().trim();
        return goal.isBlank() ? null : goal;
    }

    private boolean hasRetrievalSignal(Map<?, ?> filters) {
        if (filters == null || filters.isEmpty()) {
            return false;
        }
        for (String key : List.of("intent", "goal", "query", "q", "bilingualIntent", "bilingualQuery",
            "intentZh", "intentEn", "intentAliases", "keywords", "keyword", "queryTerms", "searchTerms",
            "retrievalSignals")) {
            Object value = filters.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return true;
            }
        }
        return false;
    }

    private String planText(InterpretationPlan plan) {
        if (plan == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        if (plan.intent() != null) {
            appendText(text, plan.intent().goal());
            appendText(text, plan.intent().type());
        }
        if (plan.context() != null) {
            appendText(text, plan.context().keyFacts());
            appendText(text, plan.context().assumptions());
            appendText(text, plan.context().missingInfo());
            appendText(text, plan.context().constraints());
        }
        return text.toString();
    }

    private void appendText(StringBuilder builder, Object value) {
        if (builder == null || value == null) {
            return;
        }
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                appendText(builder, item);
            }
            return;
        }
        builder.append(' ').append(value);
    }

    private void applyBindings(InterpretationPlan.Step step,
                               InterpretationPlan plan,
                               Map<Integer, StepExecution> completed,
                               Map<String, Object> input,
                               ExecutionRequest request) {
        if (step == null || step.id() == null || plan == null || plan.plan() == null
            || plan.plan().bindings() == null || plan.plan().bindings().isEmpty()) {
            return;
        }
        Map<String, Object> resolvedBindings = new LinkedHashMap<>();
        for (InterpretationPlan.Binding binding : plan.plan().bindings()) {
            if (binding == null || !step.id().equals(binding.to())) {
                continue;
            }
            StepExecution bindingSource = completed == null ? null : completed.get(binding.from());
            if (runtimeOwnsDiagnosticTemplateTransport(
                plan, binding.from(), binding.to(),
                firstText(binding.outputPath(), "") + " " + firstText(binding.inputField(), ""), completed
            ) && runtimeOwnedTemplateBatch(step, plan, completed) && (!bindingTargetsBatchChild(binding)
                || bindingSource == null || !bindingSource.success())) {
                log.info("InterpretationPlan ignored model template transport binding because Runtime "
                        + "will compile the authorized template batch: fromStep={}, toStep={}, outputPath={}, inputField={}",
                    binding.from(), binding.to(), binding.outputPath(), binding.inputField());
                continue;
            }
            StepExecution source = bindingSource;
            if (source == null || !source.success()) {
                if (binding.required() == null || binding.required()) {
                    throw new IllegalStateException("BINDING_FAILED: source step not completed for binding "
                        + binding.from() + " -> " + binding.to());
                }
                continue;
            }
            Object value = bindingValue(source, binding, request);
            if (value == null) {
                if (binding.required() == null || binding.required()) {
                    throw new IllegalStateException("BINDING_FAILED: missing output_path " + binding.outputPath()
                        + " from step " + binding.from() + " for input " + binding.inputField());
                }
                continue;
            }
            putInputValue(input, binding.inputField(), value);
            registerResolvedBinding(resolvedBindings, binding.inputField(), value);
            if (isTemplateExecutionTool(step.toolName()) && bindingAssignsTemplateId(binding)
                && !bindingTargetsBatchChild(binding)) {
                putRuntimeTemplateBinding(input, canonicalTemplateId(value), step.toolName(),
                    "plan_binding_from_template_discovery");
            }
        }
        resolveBindingPlaceholders(input, resolvedBindings);
    }

    private void establishRuntimeTemplateBinding(InterpretationPlan.Step step,
                                                 Map<Integer, StepExecution> completed,
                                                 Map<String, Object> input) {
        if (step == null || input == null || !isTemplateExecutionTool(step.toolName())) {
            return;
        }
        String boundTemplateId = runtimeOwnedTemplateId(input);
        if (boundTemplateId == null) {
            boundTemplateId = uniqueCompletedTemplateForExecutor(step.toolName(), completed);
            putRuntimeTemplateBinding(input, boundTemplateId, step.toolName(),
                "unique_completed_template_discovery");
        }
        enforceRuntimeTemplateBinding(step, input);
    }

    private boolean bindingAssignsTemplateId(InterpretationPlan.Binding binding) {
        if (binding == null) {
            return false;
        }
        String inputKey = contractFieldKey(binding.inputField());
        return "templateid".equals(inputKey) || "template".equals(inputKey);
    }

    private boolean bindingTargetsBatchChild(InterpretationPlan.Binding binding) {
        if (binding == null || binding.inputField() == null) {
            return false;
        }
        return pathTokens(binding.inputField()).stream()
            .map(value -> value.toLowerCase(Locale.ROOT))
            .anyMatch(value -> "calls".equals(value) || "toolcalls".equals(value) || "tool_calls".equals(value));
    }

    private void enforceRuntimeTemplateBinding(InterpretationPlan.Step step, Map<String, Object> input) {
        String boundTemplateId = runtimeOwnedTemplateId(input);
        if (boundTemplateId == null || input == null) {
            return;
        }
        input.put("templateId", boundTemplateId);
        input.put("template", boundTemplateId);
        input.remove("template_id");
        if (step != null) {
            log.debug("InterpretationPlan enforced Runtime-owned template binding stepId={} tool={} templateId={}",
                step.id(), step.toolName(), boundTemplateId);
        }
    }

    private void putRuntimeTemplateBinding(Map<String, Object> input,
                                           String templateId,
                                           String executorTool,
                                           String source) {
        if (input == null || templateId == null || templateId.isBlank()
            || executorTool == null || executorTool.isBlank()) {
            String reason = input == null ? "binding_target_missing"
                : templateId == null || templateId.isBlank() ? "template_id_missing"
                : "executor_tool_missing";
            if (input != null) input.put(McpTemplateBindingEvidence.SKIPPED_REASON_KEY, reason);
            log.warn("InterpretationPlan skipped Runtime template binding: templateId={} executorTool={} source={} reason={}",
                templateId, executorTool, source, reason);
            return;
        }
        input.remove(McpTemplateBindingEvidence.SKIPPED_REASON_KEY);
        input.put(McpTemplateBindingEvidence.CONTEXT_KEY, new McpTemplateBindingEvidence(
            McpTemplateBindingEvidence.SCHEMA_VERSION, source, templateId, executorTool).toMap());
    }

    private String runtimeOwnedTemplateId(Map<String, Object> input) {
        if (input == null) {
            return null;
        }
        return canonicalTemplateId(firstValueAtAnyPath(input,
            "$.runtimeTemplateBinding.templateId",
            "$.runtimeTemplateBinding.template_id"));
    }

    private void registerResolvedBinding(Map<String, Object> resolvedBindings, String inputField, Object value) {
        if (resolvedBindings == null || inputField == null || inputField.isBlank()) {
            return;
        }
        String normalized = String.join(".", pathTokens(inputField));
        if (normalized.isBlank()) {
            return;
        }
        resolvedBindings.put(normalized, value);
    }

    private void resolveBindingPlaceholders(Map<String, Object> input, Map<String, Object> resolvedBindings) {
        if (input == null || input.isEmpty() || resolvedBindings == null || resolvedBindings.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Object> entry : new ArrayList<>(input.entrySet())) {
            entry.setValue(resolveBindingPlaceholderValue(entry.getValue(), resolvedBindings));
        }
    }

    private Object resolveBindingPlaceholderValue(Object value, Map<String, Object> resolvedBindings) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> resolved = new LinkedHashMap<>();
            map.forEach((key, item) -> resolved.put(String.valueOf(key),
                resolveBindingPlaceholderValue(item, resolvedBindings)));
            return resolved;
        }
        if (value instanceof List<?> list) {
            return list.stream()
                .map(item -> resolveBindingPlaceholderValue(item, resolvedBindings))
                .toList();
        }
        if (!(value instanceof String text)) {
            return value;
        }
        Matcher matcher = BINDING_PLACEHOLDER_PATTERN.matcher(text.trim());
        if (!matcher.matches()) {
            return value;
        }
        return resolvedBindings.getOrDefault(matcher.group(1), value);
    }

    private void assertNoUnresolvedBindingPlaceholders(Object value) {
        String path = unresolvedBindingPlaceholderPath(value, "$");
        if (path != null) {
            throw new IllegalStateException("BINDING_FAILED: unresolved binding placeholder at " + path);
        }
    }

    private String unresolvedBindingPlaceholderPath(Object value, String path) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String unresolved = unresolvedBindingPlaceholderPath(
                    entry.getValue(), path + "." + String.valueOf(entry.getKey()));
                if (unresolved != null) {
                    return unresolved;
                }
            }
            return null;
        }
        if (value instanceof List<?> list) {
            for (int index = 0; index < list.size(); index++) {
                String unresolved = unresolvedBindingPlaceholderPath(list.get(index), path + "[" + index + "]");
                if (unresolved != null) {
                    return unresolved;
                }
            }
            return null;
        }
        return value instanceof String text && BINDING_PLACEHOLDER_PATTERN.matcher(text).find()
            ? path
            : null;
    }

    Object bindingValue(StepExecution source,
                        InterpretationPlan.Binding binding,
                        ExecutionRequest request) {
        if (source == null || binding == null) {
            return null;
        }
        Object reviewedOutput = source.output();
        Object value = valueAtPath(reviewedOutput, binding.outputPath());
        if (value != null) {
            return value;
        }
        if (isTemplateDiscoveryTool(source.toolName())) {
            Object projection = firstValueAtAnyPath(reviewedOutput, "$.routingProjection");
            value = valueAtPath(projection, binding.outputPath());
            if (value != null) {
                return value;
            }
        }
        value = canonicalProtocolValue(reviewedOutput, binding.inputField());
        if (value != null) {
            return value;
        }
        if (bindingTargetsTemplateId(binding)) {
            value = firstValueAtAnyPath(reviewedOutput,
                "$.runtimeTemplateSelection.selectedTemplateIds[0]",
                "$.routingProjection.runtimeTemplateSelection.selectedTemplateIds[0]");
            if (value != null) {
                return value;
            }
        }
        Object sourceData = completeStepOutput(source);
        if (sourceData != reviewedOutput) {
            value = valueAtPath(sourceData, binding.outputPath());
            if (value != null) {
                return value;
            }
            value = canonicalProtocolValue(sourceData, binding.inputField());
            if (value != null) {
                return value;
            }
        }
        if (EDGE_CONTRACT_VALIDATOR.environmentContractField(binding.outputPath())
            || EDGE_CONTRACT_VALIDATOR.environmentContractField(binding.inputField())) {
            value = EDGE_CONTRACT_VALIDATOR.environmentContractValue(
                source, request, binding.from(), edgeContractSemantics());
            if (value != null) {
                log.info("InterpretationPlan recovered environment binding from deterministic Agent context: "
                        + "fromStep={}, toStep={}, outputPath={}, inputField={}, env={}",
                    binding.from(), binding.to(), binding.outputPath(), binding.inputField(), value);
                return value;
            }
        }
        if (isTemplateDiscoveryTool(source.toolName()) && bindingTargetsTemplateId(binding)) {
            return firstValueAtAnyPath(sourceData,
                "$.templates[0].templateId",
                "$.templates[0].id",
                "$.templates[0].code",
                "$.candidates[0].templateId",
                "$.candidates[0].id",
                "$.candidates[0].code",
                "$.results[0].associatedTemplates[0].templateId",
                "$.results[0].associatedTemplates[0].id",
                "$.results[0].associatedTemplates[0].code",
                "$.templateId",
                "$.id",
                "$.code");
        }
        return null;
    }

    private Object completeStepOutput(StepExecution source) {
        if (source != null && source.toolExecution() != null
            && source.toolExecution().output() != null
            && source.toolExecution().output().getData() != null) {
            return source.toolExecution().output().getData();
        }
        return source == null ? null : source.output();
    }

    private boolean bindingTargetsTemplateId(InterpretationPlan.Binding binding) {
        if (binding == null) {
            return false;
        }
        String outputKey = contractFieldKey(binding.outputPath());
        String inputKey = contractFieldKey(binding.inputField());
        return "templateid".equals(outputKey)
            || "template".equals(outputKey)
            || "templateid".equals(inputKey)
            || "template".equals(inputKey);
    }

    private void putInputValue(Map<String, Object> input, String inputField, Object value) {
        if (input == null || inputField == null || inputField.isBlank()) {
            return;
        }
        List<String> tokens = pathTokens(inputField);
        if (tokens.isEmpty()) {
            return;
        }
        putPathValue(input, tokens, 0, value, inputField);
    }

    @SuppressWarnings("unchecked")
    private void putPathValue(Object container,
                              List<String> tokens,
                              int offset,
                              Object value,
                              String originalPath) {
        if (offset >= tokens.size()) {
            return;
        }
        String token = tokens.get(offset);
        boolean leaf = offset == tokens.size() - 1;
        if (container instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = (Map<String, Object>) rawMap;
            if (leaf) {
                map.put(token, value);
                return;
            }
            String nextToken = tokens.get(offset + 1);
            Object child = map.get(token);
            Object mutable = mutablePathContainer(child, nextToken, originalPath);
            map.put(token, mutable);
            putPathValue(mutable, tokens, offset + 1, value, originalPath);
            return;
        }
        if (container instanceof List<?> rawList) {
            List<Object> list = (List<Object>) rawList;
            int index;
            try {
                index = Integer.parseInt(token);
            } catch (NumberFormatException ex) {
                throw new IllegalStateException("BINDING_FAILED: list path requires numeric index at "
                    + originalPath + " but found " + token);
            }
            if (index < 0 || index >= list.size()) {
                throw new IllegalStateException("BINDING_FAILED: list index " + index
                    + " is outside " + originalPath);
            }
            if (leaf) {
                list.set(index, value);
                return;
            }
            String nextToken = tokens.get(offset + 1);
            Object mutable = mutablePathContainer(list.get(index), nextToken, originalPath);
            list.set(index, mutable);
            putPathValue(mutable, tokens, offset + 1, value, originalPath);
            return;
        }
        throw new IllegalStateException("BINDING_FAILED: cannot traverse " + originalPath);
    }

    @SuppressWarnings("unchecked")
    private Object mutablePathContainer(Object existing, String nextToken, String originalPath) {
        if (existing instanceof Map<?, ?> map) {
            return new LinkedHashMap<>((Map<String, Object>) map);
        }
        if (existing instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        if (existing != null) {
            throw new IllegalStateException("BINDING_FAILED: cannot replace scalar while traversing "
                + originalPath);
        }
        return nextToken != null && nextToken.matches("\\d+")
            ? new ArrayList<>()
            : new LinkedHashMap<String, Object>();
    }

    private boolean hasNonBlank(Map<?, ?> input, String... keys) {
        if (input == null || input.isEmpty() || keys == null) {
            return false;
        }
        for (String key : keys) {
            Object value = input.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return true;
            }
        }
        return false;
    }

    private List<String> selectedUrlsFromCompletedWebSearch(Map<Integer, StepExecution> completed) {
        if (completed == null || completed.isEmpty()) {
            return List.of();
        }
        List<String> urls = new ArrayList<>();
        completed.values().stream()
            .filter(step -> step != null && step.success() && isWebDiscoveryTool(step.toolName()))
            .forEach(step -> {
                collectUrls(step.metadata().get("selectedUrls"), urls);
                collectUrls(step.metadata().get("selected_urls"), urls);
                collectUrls(step.output(), urls);
            });
        return urls.stream()
            .filter(url -> url != null && !url.isBlank())
            .map(String::trim)
            .distinct()
            .limit(5)
            .toList();
    }

    private void collectUrls(Object value, List<String> urls) {
        if (value == null || urls == null || urls.size() >= 5) {
            return;
        }
        if (value instanceof String text) {
            if (looksLikeUrl(text)) {
                urls.add(text);
            }
            return;
        }
        if (value instanceof List<?> list) {
            for (Object item : list) {
                collectUrls(item, urls);
                if (urls.size() >= 5) {
                    return;
                }
            }
            return;
        }
        if (value instanceof Map<?, ?> map) {
            Object direct = firstMapValue(map, "url", "href", "link", "sourceUrl", "source_url");
            if (direct != null) {
                collectUrls(direct, urls);
            }
            for (Object nested : map.values()) {
                collectUrls(nested, urls);
                if (urls.size() >= 5) {
                    return;
                }
            }
        }
    }

    private Object firstMapValue(Map<?, ?> map, String... keys) {
        if (map == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private boolean looksLikeUrl(String value) {
        String text = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return text.startsWith("http://") || text.startsWith("https://");
    }

    private boolean isWebSearchTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "WEB_SEARCH");
    }

    private boolean isWebDiscoveryTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "WEB_DISCOVERY");
    }

    private boolean isAssetDiscoveryTool(String toolName) {
        return optimizer.workflowRoleFor(toolName) == ToolWorkflowRole.ASSET_DISCOVERY
            || semanticPolicy().hasRole(toolName, "ASSET_DISCOVERY");
    }

    private boolean isTemplateDiscoveryTool(String toolName) {
        return optimizer.workflowRoleFor(toolName) == ToolWorkflowRole.TEMPLATE_DISCOVERY
            || semanticPolicy().hasRole(toolName, "TEMPLATE_DISCOVERY");
    }

    private boolean isTemplateDiscoveryTool(String toolName, ExecutionRequest request) {
        return workflowRole(toolName, request) == ToolWorkflowRole.TEMPLATE_DISCOVERY;
    }

    private boolean isRoutingDiscoveryTool(String toolName, ExecutionRequest request) {
        ToolWorkflowRole role = workflowRole(toolName, request);
        return role == ToolWorkflowRole.ASSET_DISCOVERY || role == ToolWorkflowRole.TEMPLATE_DISCOVERY;
    }

    private ToolWorkflowRole workflowRole(String toolName, ExecutionRequest request) {
        if (request != null && request.toolRegistry() != null) {
            ToolWorkflowRole published = request.toolRegistry().getWorkflowRole(toolName);
            if (published != null) return published;
        }
        ToolWorkflowRole resolved = optimizer.workflowRoleFor(toolName);
        if (resolved != ToolWorkflowRole.DIRECT) return resolved;
        if (semanticPolicy().hasRole(toolName, "ASSET_DISCOVERY")) return ToolWorkflowRole.ASSET_DISCOVERY;
        if (semanticPolicy().hasRole(toolName, "TEMPLATE_DISCOVERY")) return ToolWorkflowRole.TEMPLATE_DISCOVERY;
        if (isTemplateExecutionTool(toolName)) return ToolWorkflowRole.TEMPLATE_EXECUTION;
        return resolved;
    }

    private boolean isPythonAnalysisQueryTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "PYTHON_ANALYSIS");
    }

    private boolean isSqlQueryExecuteTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "SQL_EXECUTE");
    }

    private boolean isLinuxCommandExecuteTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "SHELL_EXECUTE");
    }

    private boolean isHttpRequestExecuteTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "HTTP_EXECUTE");
    }

    private boolean isApiTemplateExecuteTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "API_EXECUTE");
    }

    private boolean isPythonTemplateExecuteTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "PYTHON_EXECUTE");
    }

    private boolean isTemplateExecutionTool(String toolName) {
        return optimizer.workflowRoleFor(toolName) == ToolWorkflowRole.TEMPLATE_EXECUTION
            || semanticPolicy().hasRole(toolName, "SQL_EXECUTE")
            || semanticPolicy().hasRole(toolName, "SHELL_EXECUTE")
            || semanticPolicy().hasRole(toolName, "HTTP_EXECUTE")
            || semanticPolicy().hasRole(toolName, "API_EXECUTE")
            || semanticPolicy().hasRole(toolName, "PYTHON_EXECUTE");
    }

    private boolean requiresTemplateId(String toolName) {
        return semanticPolicy().hasRole(toolName, "TEMPLATE_ID_REQUIRED");
    }

    private boolean isSqlMetadataSearchTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "SQL_METADATA");
    }

    private boolean isEnterpriseMetadataSearchTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "ENTERPRISE_METADATA");
    }

    private boolean isRoutingDiscoveryTool(String toolName) {
        return isAssetDiscoveryTool(toolName) || isTemplateDiscoveryTool(toolName);
    }

    private boolean isExecutionContextTool(String toolName) {
        return semanticPolicy().hasRole(toolName, "EXECUTION_CONTEXT");
    }

    private boolean isCrawlerTool(String toolName) {
        return !isWebDiscoveryTool(toolName) && semanticPolicy().hasRole(toolName, "CRAWLER");
    }

    private RuntimeSemanticPolicy semanticPolicy() {
        return optimizer.runtimeSemanticPolicy();
    }

    private String toolSemanticKey(String toolName) {
        return semanticPolicy().canonicalToolName(toolName);
    }

    private String runId(ExecutionRequest request) {
        if (request == null) {
            return null;
        }
        Object value = request.attributes() == null
            ? null : request.attributes().get(AGENT_RUN_ID_ATTRIBUTE);
        if (value != null && !String.valueOf(value).isBlank()) {
            return String.valueOf(value);
        }
        return request.requestId() == null || request.requestId().isBlank()
            ? null : request.requestId();
    }

    private String executionTraceId(ExecutionRequest request, long startedAt) {
        Map<String, Object> attributes = request == null ? null : request.attributes();
        Object configured = firstPresent(attributes, "executionTraceId", "interpretationExecutionTraceId", "__executionTraceId");
        if (configured != null && !String.valueOf(configured).isBlank()) {
            return String.valueOf(configured).trim();
        }
        String runId = runId(request);
        if (runId != null && !runId.isBlank()) {
            return runId + "::interpretation_plan";
        }
        String requestId = request == null ? null : request.requestId();
        if (requestId != null && !requestId.isBlank()) {
            return requestId + "::interpretation_plan::" + startedAt;
        }
        return "interpretation_plan::" + startedAt;
    }

    private String executionTraceId(ExecutionRequest request) {
        Map<String, Object> attributes = request == null ? null : request.attributes();
        Object configured = firstPresent(attributes, "executionTraceId", "interpretationExecutionTraceId", "__executionTraceId");
        return configured == null ? "" : String.valueOf(configured);
    }

    private Map<String, Object> attributesWithProtocol(Map<String, Object> attributes, String executionTraceId) {
        Map<String, Object> values = new LinkedHashMap<>(attributes == null ? Map.of() : attributes);
        values.put("protocolVersion", InterpretationExecutionProtocol.VERSION);
        values.put("executionTraceId", executionTraceId);
        values.put("interpretationExecutionTraceId", executionTraceId);
        return values;
    }

    private void recordControllerDecision(ExecutionRequest request,
                                          String executionTraceId,
                                          int decisionCount,
                                          DagDecision decision,
                                          PlanDagDecisionGuard.DecisionValidation validation,
                                          Set<Integer> remaining,
                                          Set<Integer> completedStepIds) {
        String runId = runId(request);
        if (!journalWritesEnabled || runStore == null || runId == null || runId.isBlank()) {
            return;
        }
        Map<String, Object> decisionMetadata = decision == null ? Map.of() : decisionMetadata(decision);
        Map<String, Object> guardResult = dagDecisionGuard.metadata(validation);
        Map<String, Object> metadata = new LinkedHashMap<>(InterpretationExecutionProtocol.protocolMetadata(
            executionTraceId,
            decisionCount,
            "controller_decision"
        ));
        metadata.put("workflow", "interpretation_plan");
        metadata.put("structuredRuntimeObservation", true);
        metadata.put("type", "controller_decision");
        metadata.put("workflowExecutionAttempt", workflowExecutionAttempt(request));
        metadata.put("planExecutionScope", planExecutionScope(request));
        metadata.put("decision", decisionMetadata);
        metadata.put("guardResult", guardResult);
        metadata.put("remainingStepIds", remaining == null ? List.of() : new ArrayList<>(remaining));
        metadata.put("completedStepIds", completedStepIds == null ? List.of() : new ArrayList<>(completedStepIds));
        runStore.recordObservation(runId, AgentObservation.builder()
            .type("controller_decision")
            .source(InterpretationExecutionProtocol.DECISION_OBSERVATION_SOURCE)
            .content("LLM DAG controller decision " + decisionCount + " was "
                + (validation != null && validation.valid() ? "accepted" : "rejected") + " by runtime guard.")
            .metadata(metadata)
            .build());
    }

    private StepExecution validateEdgeContracts(InterpretationPlan plan,
                                                List<StepExecution> waveResults,
                                                Map<Integer, StepExecution> completed,
                                                ExecutionRequest request) {
        PlanEdgeContractValidator.ValidationFailure failure = EDGE_CONTRACT_VALIDATOR.validate(
            plan, waveResults, completed, request, edgeContractSemantics(),
            (contract, state) -> runtimeOwnsDiagnosticTemplateTransport(
                plan, contract.from(), contract.to(), contract.field(), state));
        return failure == null ? null : new StepExecution(
            failure.targetStepId(), "edge_contract", null, false, null, failure.message(),
            null, null, 0L);
    }

    private PlanEdgeContractValidator.RuntimeSemantics edgeContractSemantics() {
        return new PlanEdgeContractValidator.RuntimeSemantics() {
            @Override
            public boolean isWebSearchTool(String toolName) {
                return InterpretationPlanRuntime.this.isWebSearchTool(toolName);
            }

            @Override
            public boolean isTemplateDiscoveryTool(String toolName) {
                return InterpretationPlanRuntime.this.isTemplateDiscoveryTool(toolName);
            }

            @Override
            public boolean isAssetDiscoveryTool(String toolName) {
                return InterpretationPlanRuntime.this.isAssetDiscoveryTool(toolName);
            }

            @Override
            public String runtimeEnvironment(ExecutionRequest request) {
                return agentRuntimeEnvironment(request);
            }

            @Override
            public String canonicalEnvironment(String value) {
                return canonicalProtocolEnvironment(value);
            }
        };
    }

    private boolean samePlanExecutionScope(Map<String, Object> metadata, ExecutionRequest request) {
        if (metadata == null || !sameWorkflowExecutionAttempt(
            metadata.get("workflowExecutionAttempt"), workflowExecutionAttempt(request))) {
            return false;
        }
        String currentScope = planExecutionScope(request);
        String storedScope = stringValue(metadata.get("planExecutionScope"));
        if (storedScope != null && !storedScope.isBlank()) {
            return currentScope.equals(storedScope);
        }
        return "0".equals(normalizedWorkflowExecutionAttempt(workflowExecutionAttempt(request)));
    }

    private StepExecution applyRuntimeAssetSelection(StepExecution execution,
                                                     StepReview review,
                                                     Map<String, Object> metadata,
                                                     long startedAt) {
        if (execution == null || review == null || !isAssetDiscoveryExecution(execution)) {
            return execution;
        }
        EvidenceBasedAssetCandidateEvaluator.Evaluation evaluation =
            ASSET_CANDIDATE_EVALUATOR.evaluate(execution.output(), review.metadata());
        metadata.put("runtimeAssetSelectionApplied", evaluation.applied());
        metadata.put("runtimeAssetCandidateCount", evaluation.candidateCount());
        metadata.put("runtimeAssetSelectedCount", evaluation.selectedCount());
        metadata.put("runtimeSelectedAssetIds", evaluation.selectedIds());
        metadata.put("runtimeAssetCandidateEvaluations", evaluation.candidateEvaluations());
        metadata.put("runtimeAssetSelectionReason", evaluation.reason());
        if (!evaluation.applied()) return execution;
        return new StepExecution(
            execution.stepId(), execution.actionType(), execution.toolName(), execution.success(),
            evaluation.output(), execution.errorMessage(), execution.toolExecution(), execution.finalAnswer(),
            elapsed(startedAt), metadata);
    }

    private boolean runtimeOwnsDiagnosticTemplateTransport(InterpretationPlan plan,
                                                           Integer fromStepId,
                                                           Integer toStepId,
                                                           String field,
                                                           Map<Integer, StepExecution> completed) {
        if (plan == null || plan.plan() == null || fromStepId == null || toStepId == null || field == null) return false;
        InterpretationPlan.Step sourceStep = plan.steps().stream()
            .filter(candidate -> candidate != null && fromStepId.equals(candidate.id()))
            .findFirst()
            .orElse(null);
        InterpretationPlan.Step targetStep = plan.steps().stream()
            .filter(candidate -> candidate != null && toStepId.equals(candidate.id()))
            .findFirst()
            .orElse(null);
        if (targetStep == null || !targetStep.mcpToolAction()
            || !isTemplateExecutionTool(targetStep.toolName())) {
            return false;
        }
        String normalizedField = field.toLowerCase(Locale.ROOT);
        if (sourceStep != null && sourceStep.mcpToolAction()
            && normalizedField.contains("template") && completed != null) {
            StepExecution discovery = completed.get(fromStepId);
            if (com.chatchat.agents.runtime.plan.selection.ReviewedTemplateTransport.owns(discovery, output -> templateCandidates(output).stream()
                .map(this::canonicalTemplateId).filter(Objects::nonNull).collect(Collectors.toSet()))) return true;
        }
        if ((runtimeOwnedReviewedTemplateBatch(targetStep, plan, completed)
                && (normalizedField.contains("template") || normalizedField.contains("call")))
            || (runtimeOwnedTemplateBatch(targetStep, plan, completed)
                && diagnosticAssetTransportField(normalizedField))) {
            return true;
        }
        if (plan.plan().diagnosticProfile() == null || sourceStep == null
            || (sourceStep.mcpToolAction() && !isTemplateDiscoveryTool(sourceStep.toolName()))
            || !normalizedField.contains("template")) {
            return false;
        }
        long mappedRequiredChecks = (plan.plan().diagnosticProfile().checks() == null
            ? List.<InterpretationPlan.DiagnosticCheck>of()
            : plan.plan().diagnosticProfile().checks()).stream()
            .filter(Objects::nonNull)
            .filter(check -> !Boolean.FALSE.equals(check.required()))
            .filter(check -> check.stepIds() != null && check.stepIds().contains(toStepId))
            .count();
        if (mappedRequiredChecks < 2 || completed == null || completed.isEmpty()) {
            return false;
        }
        return completed.values().stream()
            .filter(Objects::nonNull)
            .filter(StepExecution::success)
            .filter(execution -> isTemplateDiscoveryExecution(execution))
            .mapToInt(execution -> templateCandidates(execution.output()).size())
            .sum() >= 2;
    }

    private boolean diagnosticAssetTransportField(String field) {
        String semanticKey = field == null ? "" : field
            .replace("_", "")
            .replace("-", "")
            .replace(" ", "")
            .toLowerCase(Locale.ROOT);
        return semanticKey.contains("assetid")
            || semanticKey.contains("assetname")
            || semanticKey.contains("assetdisplayname")
            || semanticKey.contains("assettoolname");
    }

    private boolean isWholeStepOutputField(String field) {
        String normalized = field == null ? "" : field.trim();
        if ("output".equalsIgnoreCase(normalized) || "$".equals(normalized) || "$.".equals(normalized)) {
            return true;
        }
        String semanticKey = normalized
            .replace("_", "")
            .replace("-", "")
            .replace(" ", "")
            .toLowerCase(Locale.ROOT);
        return Set.of(
            "searchresult", "searchresults",
            "queryresult", "queryresults",
            "retrievalresult", "retrievalresults",
            "toolresult", "toolresults",
            "evidence", "evidenceresult", "evidenceresults",
            "搜索结果", "检索结果", "查询结果", "工具结果", "证据结果"
        ).contains(semanticKey);
    }

    /**
     * Oversized tool evidence may be externalized, but its redacted routing
     * projection remains inline so dependent execution can still target the
     * discovered asset deterministically.
     */
    private Object routingCapableOutput(Object output) {
        Object assets = firstValueAtAnyPath(output, "$.assets");
        if (assets instanceof Iterable<?>) {
            return output;
        }
        Object projection = firstValueAtAnyPath(output, "$.routingProjection");
        return projection instanceof Map<?, ?> ? projection : output;
    }

    private Object canonicalProtocolValue(Object output, String requestedField) {
        return EDGE_CONTRACT_VALIDATOR.contractValue(output, requestedField);
    }

    private Object firstValueAtAnyPath(Object output, String... paths) {
        return TOOL_PAYLOAD_NAVIGATOR.firstValue(output, paths);
    }

    private String contractFieldKey(String field) {
        return TOOL_PAYLOAD_NAVIGATOR.fieldKey(field);
    }

    private String normalizeFieldPath(String field) {
        return TOOL_PAYLOAD_NAVIGATOR.normalizeFieldPath(field);
    }

    private Object valueAtPath(Object output, String path) {
        return TOOL_PAYLOAD_NAVIGATOR.valueAtPath(output, path);
    }

    private List<String> pathTokens(String path) {
        return TOOL_PAYLOAD_NAVIGATOR.pathTokens(path);
    }

    private Map<String, Object> decisionMetadata(DagDecision decision) {
        if (decision == null) {
            return Map.of();
        }
        Map<String, Object> metadata = new LinkedHashMap<>(decision.metadata() == null ? Map.of() : decision.metadata());
        metadata.put("protocolVersion", firstText(decision.protocolVersion(), InterpretationExecutionProtocol.VERSION));
        metadata.put("action", decision.action());
        metadata.put("stepIds", decision.stepIds() == null ? List.of() : decision.stepIds());
        metadata.put("reason", decision.reason());
        if (decision.finalAnswer() != null && !decision.finalAnswer().isBlank()) {
            metadata.put("finalAnswerPreview", shortText(decision.finalAnswer(), 1000));
        }
        return metadata;
    }

    private List<String> safeList(List<String> values) {
        return values == null ? List.of() : values;
    }

    private List<Integer> safeIntegerList(List<Integer> values) {
        return values == null ? List.of() : values;
    }

    private Object firstPresent(Map<String, Object> values, String... keys) {
        return new ToolProtocolPayloadNavigator().firstPresent(values, keys);
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private Integer integerValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Boolean booleanValue(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private double doubleValue(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private long longValue(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private Map<String, Object> asStringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> values = new LinkedHashMap<>();
        map.forEach((key, item) -> {
            if (key != null) {
                values.put(String.valueOf(key), item);
            }
        });
        return values;
    }

    private String firstText(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private String shortText(String value, int maxChars) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.replaceAll("\\s+", " ").trim();
        int limit = Math.max(80, maxChars);
        return normalized.length() <= limit ? normalized : normalized.substring(0, limit);
    }

    private String summarize(Object value) {
        if (value == null) {
            return null;
        }
        return shortText(String.valueOf(value), 3000);
    }

    private Map<String, Object> mapOf(Object... values) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index + 1 < values.length; index += 2) {
            map.put(String.valueOf(values[index]), values[index + 1]);
        }
        return map;
    }

    private long elapsed(long startedAt) {
        return Math.max(0L, System.currentTimeMillis() - startedAt);
    }

    public record ExecutionRequest(
        InterpretationPlan plan,
        com.chatchat.agents.tool.ToolRegistry toolRegistry,
        List<String> allowedTools,
        String tenantId,
        String requestId,
        String conversationId,
        String userId,
        Map<String, Object> attributes
    ) {
        private ExecutionRequest withPlanAndAttributes(InterpretationPlan nextPlan, Map<String, Object> nextAttributes) {
            return new ExecutionRequest(nextPlan, toolRegistry, allowedTools, tenantId, requestId, conversationId, userId, nextAttributes);
        }

        private ExecutionRequest withPlanAttributesAndAllowedTools(
            InterpretationPlan nextPlan, Map<String, Object> nextAttributes, List<String> nextAllowedTools
        ) {
            return new ExecutionRequest(nextPlan, toolRegistry, nextAllowedTools,
                tenantId, requestId, conversationId, userId, nextAttributes);
        }
    }

    public record ExecutionResult(
        String status,
        boolean success,
        boolean approvalRequired,
        String errorMessage,
        String finalAnswer,
        List<StepExecution> steps,
        Map<String, Object> metadata,
        long durationMs
    ) {
        private static ExecutionResult failed(String status,
                                              String errorMessage,
                                              List<StepExecution> steps,
                                              Map<String, Object> metadata,
                                              String finalAnswer,
                                              long durationMs) {
            return new ExecutionResult(status, false, false, errorMessage, finalAnswer, steps, metadata, durationMs);
        }

        private static ExecutionResult approvalRequired(List<InterpretationPlanValidator.ValidationIssue> approvals,
                                                        List<StepExecution> steps,
                                                        Map<String, Object> metadata,
                                                        long durationMs) {
            Map<String, Object> values = new LinkedHashMap<>(metadata == null ? Map.of() : metadata);
            values.put("approvalRequests", approvals);
            return new ExecutionResult("approval_required", false, true, "Plan requires approval", null, steps, values, durationMs);
        }
    }

    public record StepExecution(
        Integer stepId,
        String actionType,
        String toolName,
        boolean success,
        Object output,
        String errorMessage,
        ToolRuntimeExecution toolExecution,
        String finalAnswer,
        long durationMs,
        Map<String, Object> metadata
    ) {
        public StepExecution {
            if (metadata == null) {
                metadata = Map.of();
            }
        }

        public StepExecution(
            Integer stepId,
            String actionType,
            String toolName,
            boolean success,
            Object output,
            String errorMessage,
            ToolRuntimeExecution toolExecution,
            String finalAnswer,
            long durationMs
        ) {
            this(stepId, actionType, toolName, success, output, errorMessage, toolExecution, finalAnswer, durationMs, Map.of());
        }

        private StepExecution withMetadata(Map<String, Object> nextMetadata, long nextDurationMs) {
            return new StepExecution(
                stepId,
                actionType,
                toolName,
                success,
                output,
                errorMessage,
                toolExecution,
                finalAnswer,
                nextDurationMs,
                nextMetadata
            );
        }
    }

    /** A materialized node result that may be reused only when its step is unchanged. */
    public record ReusableStep(InterpretationPlan.Step step, StepExecution execution) {
    }

    public interface DagExecutionController {
        DagDecision decide(DagDecisionRequest request);
    }

    public interface StepInputEnricher {
        Map<String, Object> enrich(StepInputEnrichmentRequest request);
    }

    public record StepInputEnrichmentRequest(
        InterpretationPlan.Step step,
        Map<String, Object> input,
        Map<Integer, StepExecution> completed,
        ExecutionRequest executionRequest,
        List<Map<String, Object>> templatesNeedingParameters
    ) {
        public StepInputEnrichmentRequest(InterpretationPlan.Step step, Map<String, Object> input,
                                          Map<Integer, StepExecution> completed, ExecutionRequest executionRequest) {
            this(step, input, completed, executionRequest, List.of());
        }
    }

    public record DagDecisionRequest(
        InterpretationPlan plan,
        Set<Integer> remainingStepIds,
        Set<Integer> readyStepIds,
        Map<Integer, StepExecution> completed,
        List<StepExecution> executions,
        Set<Integer> completedStepIds,
        int decisionCount,
        String protocolVersion,
        String executionTraceId,
        String finalAnswer,
        String decisionPurpose
    ) {
        public DagDecisionRequest(InterpretationPlan plan,
                                  Set<Integer> remainingStepIds,
                                  Map<Integer, StepExecution> completed,
                                  List<StepExecution> executions,
                                  Set<Integer> completedStepIds,
                                  int decisionCount,
                                  String protocolVersion,
                                  String executionTraceId,
                                  String finalAnswer) {
            this(plan, remainingStepIds, remainingStepIds, completed, executions, completedStepIds,
                decisionCount, protocolVersion, executionTraceId, finalAnswer, "LEGACY_ARBITRATION");
        }
    }

    public record DagDecision(
        String protocolVersion,
        String action,
        List<Integer> stepIds,
        String reason,
        String finalAnswer,
        Map<String, Object> metadata
    ) {
        public DagDecision {
            if (protocolVersion == null || protocolVersion.isBlank()) {
                protocolVersion = InterpretationExecutionProtocol.VERSION;
            }
            if (stepIds == null) {
                stepIds = List.of();
            }
            if (metadata == null) {
                metadata = Map.of();
            }
        }

        public static DagDecision executeStep(Integer stepId, String reason) {
            return new DagDecision(InterpretationExecutionProtocol.VERSION, "execute_step", stepId == null ? List.of() : List.of(stepId), reason, null, Map.of());
        }

        public static DagDecision executeParallelSteps(List<Integer> stepIds, String reason) {
            return new DagDecision(InterpretationExecutionProtocol.VERSION, "execute_parallel_steps", stepIds == null ? List.of() : stepIds, reason, null, Map.of());
        }

        public static DagDecision finalAnswer(Integer stepId, String answer, String reason) {
            return new DagDecision(InterpretationExecutionProtocol.VERSION, "final_answer", stepId == null ? List.of() : List.of(stepId), reason, answer, Map.of());
        }

        public static DagDecision abort(String reason) {
            return new DagDecision(InterpretationExecutionProtocol.VERSION, "abort", List.of(), reason, null, Map.of());
        }

        public static DagDecision rewritePlan(String reason) {
            return new DagDecision(InterpretationExecutionProtocol.VERSION, "rewrite_plan", List.of(), reason, null, Map.of());
        }
    }

    private record SemanticBranch(
        Integer targetStepId,
        List<Integer> candidateStepIds,
        boolean required
    ) {
        private SemanticBranch {
            candidateStepIds = candidateStepIds == null ? List.of() : List.copyOf(candidateStepIds);
        }

        private static SemanticBranch none() {
            return new SemanticBranch(null, List.of(), false);
        }
    }

    public interface StepResultReviewer {
        StepReview review(StepReviewRequest request);
    }

    public record StepReviewRequest(
        InterpretationPlan plan,
        InterpretationPlan.Step step,
        StepExecution execution,
        Map<Integer, StepExecution> completed,
        int attempt,
        int maxAttempts,
        String runId
    ) {
        public StepReviewRequest(InterpretationPlan plan,
                                 InterpretationPlan.Step step,
                                 StepExecution execution,
                                 Map<Integer, StepExecution> completed,
                                 int attempt,
                                 int maxAttempts) {
            this(plan, step, execution, completed, attempt, maxAttempts, null);
        }
    }

    public record StepReview(
        boolean satisfied,
        String reason,
        Map<String, Object> metadata
    ) {
        public StepReview {
            if (metadata == null || metadata.isEmpty()) {
                metadata = Map.of();
            } else {
                Map<String, Object> sanitized = new LinkedHashMap<>();
                metadata.forEach((key, value) -> {
                    if (key != null && value != null) sanitized.put(key, value);
                });
                metadata = Map.copyOf(sanitized);
            }
        }

        public static StepReview accepted(String reason, Map<String, Object> metadata) {
            return new StepReview(true, reason, metadata);
        }

        public static StepReview rejected(String reason, Map<String, Object> metadata) {
            return new StepReview(false, reason, metadata);
        }
    }

}
