package com.chatchat.agents.orchestration;

import static com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph.Phase.*;
import static com.chatchat.agents.orchestration.support.AgentValueSupport.*;

import com.chatchat.agents.assessment.EvidenceAugmentationPolicy;
import com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph.Phase;
import com.chatchat.agents.orchestration.planning.validation.AgentPlanBudgetPolicy;
import com.chatchat.agents.orchestration.tool.ToolCallFingerprint;
import com.chatchat.agents.runtime.context.AgentRoleAnalysisContext;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.DiscoveryEvidencePolicy;
import com.chatchat.agents.runtime.plan.InterpretationPlanOptimizer;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.runtime.plan.execution.AgentPlanPipelineContinuation;
import com.chatchat.common.interaction.InteractionToolTrace;

import dev.langchain4j.model.chat.ChatModel;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Per-invocation node actions. Graph edges own ordering; the host supplies existing Runtime
 * operations.
 */
final class InterpretationAnalysisSession {
    private final AgentOrchestrationEngine host;
    private final ChatModel activeChatModel;
    private final String query;
    private final String systemPrompt;
    private final String tenantId;
    private final String requestId;
    private final String conversationId;
    private final String userId;
    private final List<String> tools;
    private final List<InteractionToolTrace> traces;
    private final List<String> observations;
    private final Map<String, Object> metadata;
    private final List<String> documentIds;
    private final List<String> documentTags;
    private final int webSearchResultLimit;
    private final int maxToolCalls;
    private final BooleanSupplier cancellationCheck;

    InterpretationAnalysisSession(
            AgentOrchestrationEngine host,
            InterpretationPlan plan,
            ChatModel activeChatModel,
            String query,
            String systemPrompt,
            String tenantId,
            String requestId,
            String conversationId,
            String userId,
            List<String> tools,
            Map<String, Object> runtimeAttributes,
            List<InteractionToolTrace> traces,
            List<String> observations,
            Map<String, Object> metadata,
            List<String> documentIds,
            List<String> documentTags,
            int webSearchResultLimit,
            int maxToolCalls,
            BooleanSupplier cancellationCheck) {
        this.host = host;
        this.plan = plan;
        this.activeChatModel = activeChatModel;
        this.query = query;
        this.systemPrompt = systemPrompt;
        this.tenantId = tenantId;
        this.requestId = requestId;
        this.conversationId = conversationId;
        this.userId = userId;
        this.tools = tools;
        this.runtimeAttributes = runtimeAttributes;
        this.traces = traces;
        this.observations = observations;
        this.metadata = metadata;
        this.documentIds = documentIds;
        this.documentTags = documentTags;
        this.webSearchResultLimit = webSearchResultLimit;
        this.maxToolCalls = maxToolCalls;
        this.cancellationCheck = cancellationCheck;
    }

    private InterpretationPlan plan;
    private Map<String, Object> runtimeAttributes;
    private InterpretationPlanRuntime.ExecutionResult firstResult;
    private AgentPlanBudgetPolicy.BudgetCaps budgetCaps;
    private Object authoritativeWorkflowDag;
    private String authoritativeWorkflowTaskId;
    private boolean hasAuthoritativeWorkflowDag;
    private InterpretationPlanValidator validator;
    private InterpretationPlanRuntime runtime;
    private InterpretationPlan initialPipelinePlan;
    private int resumedRewriteCount;
    private List<InterpretationPlanRuntime.ExecutionResult> planAttemptResults;
    private List<Map<String, Object>> evidenceHistory;
    private InterpretationPlanValidator.ValidationResult initialEvaluation;
    private Map<String, Object> firstEvidence;
    private AgentOrchestrator.RecordCoverageBundle latestRecordCoverage;
    private EvidenceAugmentationPolicy.Outcome latestAugmentationDecision;
    // Reuse the accepted plan; credentials/tool inputs are not part of analysis context.
    private void recordAnalysisPlan(InterpretationPlan plan) {
        metadata.put("analysisInterpretationPlan", Map.of(
            "version", String.valueOf(plan.version()),
            "intent", plan.intent() == null ? Map.of() : plan.intent(),
            "context", plan.context() == null ? Map.of() : plan.context(),
            "steps", plan.steps().stream().map(step -> Map.of(
                "id", String.valueOf(step.id()), "actionType", String.valueOf(step.actionType()),
                "toolName", String.valueOf(step.toolName()), "dependsOn", step.dependsOn())).toList()));
        metadata.put("analysisInterpretationPlanValidated", true);
    }

    AgentOrchestrator.AgentExecutionResult completion;
    Phase prepare() {
        host.runtimeGuard.checkCancelled(cancellationCheck);
        runtimeAttributes = host.interpretationPlanInitialAttributes(runtimeAttributes, traces);
        budgetCaps = AgentPlanBudgetPolicy.fromRuntimeAttributes(runtimeAttributes);
        AgentPlanBudgetPolicy.ApplyResult budgetResult = AgentPlanBudgetPolicy.apply(plan, budgetCaps);
        plan = budgetResult.plan();
        metadata.put("runtimePlanLatencyBudgetMs", budgetCaps.latencyBudgetMs());
        metadata.put(
                "effectivePlanLatencyBudgetMs",
                plan.executionPolicy() == null ? null : plan.executionPolicy().latencyBudgetMs());
        metadata.put("modelPlanLatencyBudgetEnforced", false);
        authoritativeWorkflowDag =
                runtimeAttributes == null
                        ? null
                        : runtimeAttributes.get("authoritativeWorkflowDag");
        authoritativeWorkflowTaskId =
                runtimeAttributes == null
                        ? null
                        : stringValue(runtimeAttributes.get("authoritativeWorkflowTaskId"));
        hasAuthoritativeWorkflowDag =
                authoritativeWorkflowDag instanceof Collection<?> collection
                        && !collection.isEmpty();
        List<String> authoritativeWorkflowDagPasses = List.of();
        Map<String, Object> authoritativeWorkflowDagRepair = Map.of();
        if (hasAuthoritativeWorkflowDag) {
            InterpretationPlanOptimizer.OptimizationResult workflowDagOptimization =
                    new InterpretationPlanOptimizer(host.toolRegistry)
                            .optimize(plan, authoritativeWorkflowDag);
            plan = workflowDagOptimization.plan() == null ? plan : workflowDagOptimization.plan();
            authoritativeWorkflowDagPasses = workflowDagOptimization.appliedPasses();
            authoritativeWorkflowDagRepair = workflowDagOptimization.repairResult().auditMetadata();
        }
        runtimeAttributes = new java.util.LinkedHashMap<>(runtimeAttributes);
        boolean supplemental = DiscoveryEvidencePolicy.supplemental(plan, tools, runtimeAttributes, host.toolRegistry);
        runtimeAttributes.put(DiscoveryEvidencePolicy.ATTRIBUTE, supplemental);
        metadata.put(DiscoveryEvidencePolicy.ATTRIBUTE, supplemental);
        if (supplemental) {
            metadata.put("evidenceRequirement", "OPTIONAL");
            if (metadata.get("taskContract") instanceof com.chatchat.agents.assessment.TaskContract contract) {
                metadata.put("plannerTaskContract", contract);
                metadata.put("taskContract", DiscoveryEvidencePolicy.supplementalContract(contract));
            }
        }
        metadata.put("interpretationPlanPipeline", true);
        metadata.put("interpretationPlanVersion", plan.version());
        metadata.put("authoritativeWorkflowDagPasses", authoritativeWorkflowDagPasses);
        if (!authoritativeWorkflowDagRepair.isEmpty()) {
            metadata.put("authoritativeWorkflowDagRepair", authoritativeWorkflowDagRepair);
        }
        if (budgetCaps.configured()) {
            metadata.put("agentBudgetCaps", budgetCaps.metadata());
            metadata.put("agentBudgetAdjusted", budgetResult.adjusted());
        }
        host.planSnapshotService.saveGenerated(
                "initial", plan, tenantId, requestId, runtimeAttributes, metadata);
        validator = new InterpretationPlanValidator();
        Map<String, Object> pipelineRuntimeAttributes = runtimeAttributes;
        runtime =
                new InterpretationPlanRuntime(
                        host.toolRuntimeService,
                        validator,
                        new InterpretationPlanOptimizer(host.toolRegistry),
                        host.runStore,
                        review -> host.reviewNativeDiscovery(query, pipelineRuntimeAttributes,
                                host.planKernelScope(tenantId, userId, requestId, conversationId, pipelineRuntimeAttributes),
                                stringValue(metadata.get("modelName")), cancellationCheck, review),
                        null,
                        request -> host.enrichPlanSearchInput(query, request,
                                host.planKernelScope(tenantId, userId, requestId, conversationId, pipelineRuntimeAttributes),
                                stringValue(metadata.get("modelName")), cancellationCheck),
                        host.planToolExecutionPort,
                        host.planDagControlPort);
        runtime.setNodeAttemptStore(host.nodeAttemptStore);
        AgentPlanPipelineContinuation resumedPipeline = host.planExecutionBridge.resumedPipeline();
        initialPipelinePlan = resumedPipeline == null ? plan : resumedPipeline.initialPlan();
        resumedRewriteCount = resumedPipeline == null ? 0 : resumedPipeline.rewriteCount();
        planAttemptResults =
                new ArrayList<>(
                        resumedPipeline == null ? List.of() : resumedPipeline.attemptResults());
        evidenceHistory =
                new ArrayList<>(
                        resumedPipeline == null ? List.of() : resumedPipeline.evidenceHistory());
        initialEvaluation =
                validator.validate(
                        plan,
                        host.toolRegistry,
                        new LinkedHashSet<>(executionTools(plan)),
                        authoritativeWorkflowDag,
                        authoritativeWorkflowTaskId);
        host.recordInterpretationPlanEvaluation(
                "initial", initialEvaluation, runtimeAttributes, metadata);
        if (initialEvaluation.valid()) recordAnalysisPlan(plan);

        return INITIAL_DATA;
    }

    Phase initialData() {
        if (initialEvaluation.valid()) {
            host.recordDataAcquisition(runtimeAttributes, metadata, "RUNNING", Map.of());
            host.recordInterpretationPlanExecutionStarted(
                    "initial", plan, runtimeAttributes, metadata);
            InterpretationPlanRuntime.ExecutionRequest executionRequest =
                    host.planExecutionRequest(
                            plan,
                            tenantId,
                            requestId,
                            conversationId,
                            userId,
                            executionTools(plan),
                            host.workflowAttemptAttributes(runtimeAttributes, 0));
            InterpretationPlanRuntime.ExecutionResult resumedResult =
                    host.planExecutionBridge.consume(plan, ToolCallFingerprint.forPlan(plan));
            if (resumedResult != null) {
                firstResult = resumedResult;
            } else {
                completion = host.rejectPlanExceedingRequestBudget(
                    plan, runtimeAttributes, traces, metadata, observations);
                if (completion != null) return END;

                host.suspendForDurablePlanExecution(
                        initialPipelinePlan,
                        plan,
                        executionRequest,
                        resumedRewriteCount,
                        host.maxRewriteTimes(initialPipelinePlan),
                        planAttemptResults,
                        evidenceHistory,
                        runtimeAttributes,
                        traces,
                        observations,
                        metadata);
                firstResult =
                        runtime.execute(
                                executionRequest,
                                host.planKernelScope(
                                        tenantId,
                                        userId,
                                        requestId,
                                        conversationId,
                                        runtimeAttributes));
            }
        } else {
            firstResult = host.planEvaluationFailure("initial", initialEvaluation);
        }
        host.recordPlanRuntimeResult("initial", firstResult, traces, observations, metadata);
        host.planSnapshotService.saveExecution(
                "initial_result",
                plan,
                tenantId,
                requestId,
                runtimeAttributes,
                metadata,
                firstResult);
        host.checkCancelledUnlessBatchEvidence(cancellationCheck, firstResult, metadata);

        if (initialEvaluation.valid()) {
            var executed = firstResult.steps().stream().filter(step -> step.toolExecution() != null).toList();
            long succeeded = executed.stream().filter(InterpretationPlanRuntime.StepExecution::success).count();
            String state = awaitsConfirmation(firstResult) ? "AWAITING_CONFIRMATION"
                : firstResult.success() ? "COMPLETED" : succeeded > 0 ? "PARTIAL" : "FAILED";
            host.recordDataAcquisition(runtimeAttributes, metadata, state, Map.of(
                "executedSteps", executed.size(), "successfulSteps", succeeded,
                "failedSteps", executed.size() - succeeded, "durationMs", firstResult.durationMs()));
        }

        if (awaitsConfirmation(firstResult)) {
            metadata.put("stopReason", "confirmation_required");
            metadata.put("confirmationRequired", true);
            completion = host.answerFinalizer.finishExecution("", traces, metadata, observations);
            return END;
        }
        firstResult =
                host.consumePlanExecutionResult(
                        "initial", plan, firstResult, runtimeAttributes, observations, metadata);
        planAttemptResults.add(firstResult);

        return INITIAL_ANALYSIS;
    }

    Phase initialAnalysis() {
        boolean reportFromToolResult = com.chatchat.common.runtime.coding.VisualReportMode.active(runtimeAttributes)
                && firstResult != null && firstResult.steps().stream().anyMatch(step ->
                    step.success() && step.toolName() != null && !step.toolName().isBlank());
        if (reportFromToolResult) {
            // A report requested for tool results uses the same frozen evidence
            // transport as data analysis, even when the workflow starts as an action.
            runtimeAttributes = new java.util.LinkedHashMap<>(runtimeAttributes);
            runtimeAttributes.put("analysisExecutionMode", "CODING_OWNED_DATA_ANALYSIS");
        }
        if (DiscoveryEvidencePolicy.enabled(runtimeAttributes) && !reportFromToolResult) {
            metadata.put("interpretationPlanRewriteCount", 0);
            metadata.put("interpretationPlanMaxRewriteTimes", 0);
            metadata.put("refinementStopReason", "supplemental_discovery_complete");
            return FINAL_SUPPLEMENTAL;
        }
        if (codingOwnedDataAnalysis()) {
            metadata.put("analysisExecutionMode", "CODING_OWNED_DATA_ANALYSIS");
            metadata.put("javaEvidenceExplorationSkipped", true);
            metadata.put("javaEvidenceAugmentationSkipped", true);
            latestRecordCoverage =
                    host.analyzeClaimAdmissionCoverage(
                            activeChatModel,
                            query,
                            firstResult,
                            planAttemptResults,
                            runtimeAttributes,
                            metadata,
                            cancellationCheck);
            return FINAL_INITIAL;
        }
        firstEvidence =
                host.analyzeInterpretationPlanEvidence(
                        activeChatModel,
                        query,
                        systemPrompt,
                        plan,
                        firstResult,
                        1,
                        evidenceHistory,
                        runtimeAttributes,
                        metadata,
                        cancellationCheck);
        latestRecordCoverage =
                host.analyzeClaimAdmissionCoverage(
                        activeChatModel,
                        query,
                        firstResult,
                        planAttemptResults,
                        runtimeAttributes,
                        metadata,
                        cancellationCheck);
        firstEvidence =
                host.semanticClaimCoordinator.evaluate(
                        firstEvidence,
                        latestRecordCoverage.summaryResults(),
                        1,
                        runtimeAttributes,
                        metadata);
        evidenceHistory.add(firstEvidence);
        if (com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.active(metadata)) return FINAL_INITIAL;
        latestAugmentationDecision = host.decideEvidenceAugmentation(
            evidenceHistory, firstResult, false, false, metadata);
        host.recordEvidenceAugmentationDecision(
            latestAugmentationDecision, 1, runtimeAttributes, metadata);
        if (latestAugmentationDecision.decision() == EvidenceAugmentationPolicy.Decision.COMPLETE)
            return FINAL_INITIAL;
        host.recordEvidenceStopState(metadata, evidenceHistory,
            "cline_plan_refinement_unavailable", evidenceHistory.size());
        throw new IllegalStateException("CLINE_PLAN_REFINEMENT_UNAVAILABLE");
    }

    Phase finalSupplemental() {
        host.runtimeGuard.checkCancelled(cancellationCheck);
        host.recordMandatoryWorkflowCompletion(traces, metadata, runtimeAttributes);
        throw new IllegalStateException("CLINE_SUPPLEMENTAL_SYNTHESIS_UNAVAILABLE");
    }

    Phase finalInitial() {
        host.recordEvidenceStopState(metadata, evidenceHistory, "evidence_sufficient", 1);
        host.recordMandatoryWorkflowCompletion(traces, metadata, runtimeAttributes);
        String synthesizedAnswer =
                host.synthesizeInterpretationPlanAnswer(
                        activeChatModel,
                        query,
                        firstResult,
                        planAttemptResults,
                        runtimeAttributes,
                        metadata,
                        cancellationCheck,
                        "initial",
                        latestRecordCoverage);
        completion =
                host.finishSynthesizedInterpretationPlanAnswer(
                        activeChatModel,
                        query,
                        systemPrompt,
                        traces,
                        metadata,
                        observations,
                        synthesizedAnswer,
                        cancellationCheck,
                        "evidence_sufficient");
        return END;
    }

    /**
     * Extends the request-scoped allow-list only with discovery tools explicitly
     * declared by an executor publisher and materialized by its workflow plugin.
     */
    private List<String> executionTools(InterpretationPlan executablePlan) {
        LinkedHashSet<String> scoped = new LinkedHashSet<>(tools == null ? List.of() : tools);
        scoped.addAll(new InterpretationPlanOptimizer(host.toolRegistry)
            .runtimeCompanionTools(executablePlan));
        return List.copyOf(scoped);
    }

    private boolean codingOwnedDataAnalysis() {
        return com.chatchat.agents.orchestration.analysis.contract.RuntimeAnalysisOwnership
                .codingOwnsAnalysis(runtimeAttributes);
    }

    private boolean awaitsConfirmation(InterpretationPlanRuntime.ExecutionResult result) {
        return result.approvalRequired() || result.steps().stream().anyMatch(step ->
            step.toolExecution() != null
                && "confirmation_required".equals(step.toolExecution().outcome()));
    }

    Phase execute(Phase phase) {
        return switch (phase) {
            case PREPARE -> prepare();
            case INITIAL_DATA -> initialData();
            case INITIAL_ANALYSIS -> initialAnalysis();
            case FINAL_SUPPLEMENTAL -> finalSupplemental();
            case FINAL_INITIAL -> finalInitial();
            case END -> throw new IllegalStateException("END is not an executable node");
        };
    }
}
