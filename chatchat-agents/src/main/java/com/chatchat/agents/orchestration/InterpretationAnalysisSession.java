package com.chatchat.agents.orchestration;

import static com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph.Phase.*;
import static com.chatchat.agents.orchestration.support.AgentValueSupport.*;

import com.chatchat.agents.assessment.EvidenceAugmentationPolicy;
import com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph.Phase;
import com.chatchat.agents.orchestration.planning.validation.AgentPlanBudgetPolicy;
import com.chatchat.agents.orchestration.retrieval.ClineSearchInput;
import com.chatchat.agents.orchestration.tool.ToolCallFingerprint;
import com.chatchat.agents.runtime.batch.ToolCallBatchResult;
import com.chatchat.agents.runtime.context.AgentRoleAnalysisContext;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.DiscoveryEvidencePolicy;
import com.chatchat.agents.runtime.plan.InterpretationPlanOptimizer;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.runtime.plan.execution.AgentPlanPipelineContinuation;
import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.StageQueryProjection;
import com.chatchat.common.interaction.InteractionToolTrace;
import com.chatchat.common.mcp.service.McpResultKind;
import com.chatchat.common.mcp.service.McpServiceResult;
import com.chatchat.common.tool.ToolDataType;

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
    private final AgentStageReview.Session stageReview = AgentStageReview.current();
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
        var requiredExecutors = stringList(metadata.get("plannerEnhancementRequiredExecutors"));
        if (!requiredExecutors.isEmpty()) {
            runtime.setFinalEvidenceCheck(steps -> acquisitionStatus(host,runtimeAttributes,steps,requiredExecutors));
        }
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
                var scope = host.planKernelScope(tenantId, userId, requestId, conversationId, runtimeAttributes);
                if (stageReview == null) {
                    firstResult = runtime.execute(executionRequest, scope);
                } else {
                    var checkpoint = AgentStageReview.checkpoint(stageReview, AgentStageReview.Stage.EXPLORE,
                        AcquisitionCheckpoint.class, () -> AcquisitionCheckpoint.capture(runtime.execute(executionRequest, scope)),
                        result -> acquisitionReviewOutput(result.execution()));
                    firstResult = checkpoint.restore();
                }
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
            var acquisition = new java.util.LinkedHashMap<String, Object>(Map.of(
                "executedSteps", executed.size(), "successfulSteps", succeeded,
                "failedSteps", executed.size() - succeeded, "durationMs", firstResult.durationMs()));
            if (!firstResult.success()) acquisition.put("executionStatus", firstResult.status());
            if (firstResult.metadata() != null
                && firstResult.metadata().get("planResourcePreflight") instanceof Map<?, ?> preflight
                && preflight.get("failures") instanceof List<?> failures && !failures.isEmpty()) {
                acquisition.put("resourcePreflightFailures", failures.stream()
                    .filter(Map.class::isInstance)
                    .map(failure -> {
                        var finding = (Map<?, ?>) failure;
                        return metadataOf("stepId", finding.get("stepId"), "toolName", finding.get("toolName"),
                            "errorCode", finding.get("errorCode"), "findingCodes", finding.get("findingCodes"));
                    }).toList());
            }
            host.recordDataAcquisition(runtimeAttributes, metadata, state, acquisition);
        }

        if (awaitsConfirmation(firstResult)) {
            metadata.put("stopReason", "confirmation_required");
            metadata.put("confirmationRequired", true);
            completion = host.answerFinalizer.finishExecution("", traces, metadata, observations);
            return END;
        }
        var requiredExecutors = stringList(metadata.get("plannerEnhancementRequiredExecutors"));
        if (!requiredExecutors.isEmpty() && !firstResult.success()
                && ("BUSINESS_EVIDENCE_BLOCKED".equals(firstResult.status())
                    || "STEP_FAILED".equals(firstResult.status()) && firstResult.steps().stream()
                        .anyMatch(step -> !step.success() && step.toolName() != null
                            && (requiredExecutors.contains(step.toolName())
                                || DiscoveryEvidencePolicy.discovery(host.toolRegistry.getWorkflowRole(step.toolName())))))) {
            var supply = firstResult.metadata() != null && firstResult.metadata().get("dataSupply") instanceof Map<?,?> saved
                ? saved : acquisitionStatus(host,runtimeAttributes,firstResult.steps(),requiredExecutors);
            metadata.put("dataSupply",supply);
            String status = String.valueOf(supply.get("status"));
            if ("DATASET_READY".equals(status)) status = "INCOMPLETE_DATA";
            String message = switch (status) {
                case "PARAMETER_INVALID" -> "参数解析失败，必填字段缺失或未通过校验。";
                case "SELECTION_FAILED" -> "未能从已授权的候选模板中完成选择。";
                case "DISCOVERY_FAILED" -> "业务目录或模板查询失败，未进入执行阶段。";
                case "NOT_EXECUTED" -> "模板已发现，但缺少业务执行回执。";
                default -> "业务接口执行失败或返回数据不完整，已停止生成结论。";
            };
            metadata.put("executionStatus","FAILED");
            if (supply.get("failures") instanceof List<?> failures && !failures.isEmpty()
                    && failures.get(0) instanceof Map<?,?> detail) {
                if (detail.get("stepId") instanceof Number id) message += " 步骤 " + id + "。";
                if (detail.get("code") instanceof String code && code.matches("[A-Z0-9_]{1,96}"))
                    message += " " + code;
            }
            metadata.put("failureStage",status);
            metadata.put("stopReason","business_evidence_blocked");
            return finishWithoutEvidence("business_evidence_blocked","BUSINESS_"+status,message);
        }
        if ("RESOURCE_PREFLIGHT_FAILED".equals(firstResult.status())) {
            return finishWithoutEvidence("resource_preflight_failed", "RESOURCE_PREFLIGHT_FAILED",
                "数据获取前的资源契约校验失败，本次未执行查询。请检查已配置工具的输入契约和服务状态。");
        }
        firstResult =
                host.consumePlanExecutionResult(
                        "initial", plan, firstResult, runtimeAttributes, observations, metadata);
        planAttemptResults.add(firstResult);

        return INITIAL_ANALYSIS;
    }

    private String acquisitionReviewOutput(InterpretationPlanRuntime.ExecutionResult result) {
        if (awaitsConfirmation(result)) return null;
        var tools = result.steps().stream().filter(step -> step.toolExecution() != null).toList();
        var successful = tools.stream().filter(InterpretationPlanRuntime.StepExecution::success).toList();
        if (!successful.isEmpty()) {
            var delivered = successful.stream().filter(step -> !emptyDocumentSearch(step)).toList();
            long noMatch = successful.size() - delivered.size();
            var sources = delivered.stream()
                .map(step -> step.toolExecution().metadata())
                .filter(java.util.Objects::nonNull).map(tool -> tool.getTitle())
                .filter(title -> title != null && !title.isBlank()).distinct().limit(8).toList();
            var sections = new ArrayList<String>();
            if (!delivered.isEmpty()) {
                sections.add("已取得 " + delivered.size() + " 项授权查询结果。"
                    + (sources.isEmpty() ? "" : "\n数据来源：" + String.join("、", sources)));
            }
            if (noMatch > 0) sections.add(noMatch + " 项授权检索未匹配到文档。");
            if (tools.size() > successful.size()) {
                sections.add("另外 " + (tools.size() - successful.size()) + " 项查询未成功。");
            }
            return String.join("\n", sections);
        }
        return result.success() && tools.isEmpty() ? "本轮计划无需执行外部查询。" : null;
    }

    private boolean emptyDocumentSearch(InterpretationPlanRuntime.StepExecution step) {
        var execution = step.toolExecution();
        var output = execution.output();
        boolean documents = ToolDataType.DOCUMENT_SEARCH.name().equalsIgnoreCase(ToolDataType.declared(execution.metadata()))
            || output != null && output.getMetadata() != null
                && McpResultKind.DOCUMENT.name().equalsIgnoreCase(
                    String.valueOf(output.getMetadata().get(McpServiceResult.RESULT_KIND_KEY)));
        if (!documents) return false;
        var previews = StageQueryProjection.project("", step.output(), true);
        return !previews.isEmpty() && previews.stream().allMatch(preview -> preview.count() == 0);
    }

    private record AcquisitionCheckpoint(InterpretationPlanRuntime.ExecutionResult execution,
                                         Map<Integer, ToolCallBatchResult> batches) {
        static AcquisitionCheckpoint capture(InterpretationPlanRuntime.ExecutionResult execution) {
            var batches = new java.util.LinkedHashMap<Integer, ToolCallBatchResult>();
            for (var step : execution.steps()) {
                if (step.output() instanceof ToolCallBatchResult batch) batches.put(step.stepId(), batch);
            }
            return new AcquisitionCheckpoint(execution, batches);
        }

        InterpretationPlanRuntime.ExecutionResult restore() {
            if (batches.isEmpty()) return execution;
            var steps = execution.steps().stream().map(step -> {
                var batch = batches.get(step.stepId());
                return batch == null ? step : new InterpretationPlanRuntime.StepExecution(
                    step.stepId(), step.actionType(), step.toolName(), step.success(), batch, step.errorMessage(),
                    step.toolExecution(), step.finalAnswer(), step.durationMs(), step.metadata());
            }).toList();
            return new InterpretationPlanRuntime.ExecutionResult(execution.status(), execution.success(),
                execution.approvalRequired(), execution.errorMessage(), execution.finalAnswer(), steps,
                execution.metadata(), execution.durationMs());
        }
    }

    Phase initialAnalysis() {
        boolean reportFromToolResult = com.chatchat.common.runtime.coding.VisualReportMode.active(runtimeAttributes)
                && firstResult != null && firstResult.steps().stream().anyMatch(step ->
                    step.success() && step.toolName() != null && !step.toolName().isBlank());
        if (reportFromToolResult || directRetrievalOnly()) {
            // Direct retrieval results use the same frozen evidence transport as data analysis.
            runtimeAttributes = new java.util.LinkedHashMap<>(runtimeAttributes);
            runtimeAttributes.put("analysisExecutionMode", "CODING_OWNED_DATA_ANALYSIS");
        }
        if (DiscoveryEvidencePolicy.enabled(runtimeAttributes) && !reportFromToolResult) {
            metadata.put("interpretationPlanRewriteCount", 0);
            metadata.put("interpretationPlanMaxRewriteTimes", 0);
            metadata.put("refinementStopReason", "supplemental_discovery_complete");
            return FINAL_SUPPLEMENTAL;
        }
        boolean codingOwned = codingOwnedDataAnalysis();
        if (codingOwned) {
            metadata.put("analysisExecutionMode", "CODING_OWNED_DATA_ANALYSIS");
        }
        latestRecordCoverage = host.analyzeClaimAdmissionCoverage(
            activeChatModel, query, firstResult, planAttemptResults, runtimeAttributes, metadata, cancellationCheck);
        if (codingOwned || Boolean.TRUE.equals(metadata.get("codingOwnedAnalysisActive"))) {
            metadata.put("analysisExecutionMode", "CODING_OWNED_DATA_ANALYSIS");
            metadata.put("javaEvidenceExplorationSkipped", true);
            metadata.put("javaEvidenceAugmentationSkipped", true);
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
        return FINAL_INITIAL;
    }

    Phase finalSupplemental() {
        host.runtimeGuard.checkCancelled(cancellationCheck);
        host.recordMandatoryWorkflowCompletion(traces, metadata, runtimeAttributes);
        throw new IllegalStateException("CLINE_SUPPLEMENTAL_SYNTHESIS_UNAVAILABLE");
    }

    Phase finalInitial() {
        if (metadata.remove("archivedExecutionOutput") instanceof String output && !output.isBlank()) {
            try {
                host.runtimeGuard.checkCancelled(cancellationCheck);
            } catch (com.chatchat.agents.orchestration.model.AgentDeadlineExceededException elapsed) {
                // The stopped task already supplied its authorized closeout evidence.
            }
            completion = host.finishArchivedExecution(output, traces, metadata);
            return END;
        }
        host.checkCancelledUnlessBatchEvidence(cancellationCheck, firstResult, metadata);
        String stopReason = "evidence_sufficient";
        if (latestAugmentationDecision != null) {
            switch (latestAugmentationDecision.decision()) {
                case BLOCKED_AUTHORIZATION:
                    return finishWithoutEvidence("authorization_required", "AUTHORIZATION_REQUIRED",
                        "本次查询需要访问授权。获得授权后可重新查询。");
                case EXACT_RESULT_UNAVAILABLE:
                    return finishWithoutEvidence("exact_result_unavailable", "EXACT_RESULT_UNAVAILABLE",
                        "本次查询未取得可核实的数据，无法给出所需的精确结果。");
                case NO_EVIDENCE, RETRIEVE_MORE:
                    return finishWithoutEvidence("no_evidence", "NO_EVIDENCE",
                        "本次查询未取得可用证据，暂时无法核实相关结论。");
                case ANALYZE_WITH_LIMITATIONS:
                    stopReason = "evidence_limitations";
                    break;
                case COMPLETE:
                    break;
            }
        }
        host.recordEvidenceStopState(metadata, evidenceHistory, stopReason, evidenceHistory.size());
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
                        stopReason);
        return END;
    }

    static Map<String,Object> acquisitionStatus(AgentOrchestrationEngine host, Map<String,Object> runtimeAttributes,
            List<InterpretationPlanRuntime.StepExecution> steps, List<String> required) {
        var receipts = steps.stream().filter(step -> step.toolName() != null
            && (required.contains(step.toolName())
                || DiscoveryEvidencePolicy.discovery(host.toolRegistry.getWorkflowRole(step.toolName())))).toList();
        var execution = new InterpretationPlanRuntime.ExecutionResult("CHECKING",true,false,null,null,receipts,Map.of(),0);
        var projection = host.analysisEvidenceCoordinator.project(execution,runtimeAttributes);
        try {
            var supply = com.chatchat.agents.orchestration.analysis.dataset.DataSupplyStatus.describe(
                execution,projection.datasets(),projection.excludedDatasets());
            return enforceReceipts(steps,required,supply);
        } finally {
            projection.datasets().forEach(dataset -> dataset.close());
        }
    }

    static Map<String,Object> enforceReceipts(List<InterpretationPlanRuntime.StepExecution> steps,
            List<String> required, Map<String,Object> supply) {
        if ("PARAMETER_INVALID".equals(supply.get("status")) || "SELECTION_FAILED".equals(supply.get("status")))
            return supply;
        for (String name : required) {
            var receipts = steps.stream().filter(step -> name.equals(step.toolName())).toList();
            if (receipts.isEmpty() || receipts.stream().anyMatch(step -> !step.success() || step.output()==null)) {
                var failure = new java.util.LinkedHashMap<>(supply);
                boolean discoveryFailed = receipts.isEmpty() && steps.stream().anyMatch(step -> !step.success());
                failure.put("status",discoveryFailed ? "DISCOVERY_FAILED"
                    : receipts.isEmpty() ? "NOT_EXECUTED" : "EXECUTION_FAILED");
                failure.put("deliveryComplete",false);
                failure.put("missingExecutor",name);
                return failure;
            }
        }
        return supply;
    }

    private Phase finishWithoutEvidence(String stopReason, String errorCode, String message) {
        host.recordEvidenceStopState(metadata, evidenceHistory, stopReason, evidenceHistory.size());
        host.recordMandatoryWorkflowCompletion(traces, metadata, runtimeAttributes);
        metadata.put("fatalExecutionBlocked", true);
        metadata.put("analysisGraphStatus", "FAILED");
        metadata.put("errorCode", errorCode);
        metadata.put("errorMessage", message);
        metadata.put("interpretationPlanFinalResultProduced", false);
        completion = host.answerFinalizer.finishExecution(message, traces, metadata, observations);
        return END;
    }

    private boolean directRetrievalOnly() {
        if (plan == null) return false;
        var steps = plan.steps().stream()
            .filter(step -> !step.finalAnswerAction())
            .toList();
        return !steps.isEmpty() && steps.stream().allMatch(step -> step.mcpToolAction()
            && ClineSearchInput.directRetrieval(host.toolRegistry.getToolMetadata(step.toolName())));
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
        return AgentStageReview.withSession(stageReview, () -> switch (phase) {
            case PREPARE -> prepare();
            case INITIAL_DATA -> initialData();
            case INITIAL_ANALYSIS -> initialAnalysis();
            case FINAL_SUPPLEMENTAL -> finalSupplemental();
            case FINAL_INITIAL -> finalInitial();
            case END -> throw new IllegalStateException("END is not an executable node");
        });
    }
}
