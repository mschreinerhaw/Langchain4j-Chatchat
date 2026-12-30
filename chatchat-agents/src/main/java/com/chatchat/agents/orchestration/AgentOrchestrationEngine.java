package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;
import com.chatchat.agents.orchestration.planning.validation.PlanValidationFeedback;

import com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph;

import com.chatchat.agents.orchestration.analysis.context.ContextCompressionEnvelope;
import com.chatchat.agents.orchestration.analysis.context.ContextTokenEstimator;
import com.chatchat.agents.orchestration.analysis.contract.SemanticInsightContractProvider;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisRecordChunkPlanner;
import com.chatchat.agents.orchestration.analysis.dataset.StructuredDataProjector;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator;
import com.chatchat.agents.orchestration.analysis.insight.DeterministicInsightEngine;
import com.chatchat.agents.orchestration.analysis.model.AnalysisSummaryResult;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisSummaryGovernanceCoordinator;
import com.chatchat.agents.orchestration.analysis.semantic.SemanticClaimCoordinator;
import com.chatchat.agents.orchestration.analysis.loop.AnalysisLoopCoordinator;
import com.chatchat.agents.orchestration.analysis.loop.AnalysisRefinementCoordinator;
import com.chatchat.agents.orchestration.analysis.nodes.synthesis.FinalSynthesisNode;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisCoverageCoordinator;
import com.chatchat.agents.orchestration.presentation.AgentLifecyclePresentationPolicy;
import com.chatchat.agents.orchestration.answer.AgentAnswerFinalizer;
import com.chatchat.agents.orchestration.answer.AgentAnswerFinalizationPort;
import com.chatchat.agents.orchestration.evidence.ContextEvidenceAggregator;
import com.chatchat.agents.orchestration.evidence.InterpretationPlanEvidenceAnalyzer;
import com.chatchat.agents.orchestration.evidence.AgentToolResultFactExtractor;
import com.chatchat.agents.orchestration.evidence.AgentEvidenceGraphService;
import com.chatchat.agents.orchestration.evidence.EvidenceTrustEvaluator;
import com.chatchat.agents.orchestration.model.AgentChatModelResolver;
import com.chatchat.agents.orchestration.model.AgentDeadlineExceededException;
import com.chatchat.agents.orchestration.planning.model.AgentContextBudget;
import com.chatchat.agents.orchestration.planning.model.AgentDecision;
import com.chatchat.agents.orchestration.planning.validation.AgentRuntimeGuard;
import com.chatchat.agents.orchestration.planning.execution.PlanExecutionResultCoordinator;
import com.chatchat.agents.orchestration.planning.execution.PlanExecutionObservationCoordinator;
import com.chatchat.agents.orchestration.planning.validation.RuntimeFunctionCallingPolicy;
import com.chatchat.agents.orchestration.planning.evolution.AgentPlanEvolutionAuditor;
import com.chatchat.agents.orchestration.planning.snapshot.InterpretationPlanSnapshotService;
import com.chatchat.agents.orchestration.planning.execution.AgentPlanExecutionBridge;
import com.chatchat.agents.orchestration.planning.evolution.AgentPlanPhaseActivityCoordinator;
import com.chatchat.agents.orchestration.lifecycle.AgentRunLifecycleCoordinator;
import com.chatchat.agents.orchestration.lifecycle.AgentRuntimeAttributeCompiler;
import com.chatchat.agents.orchestration.lifecycle.AgentRunScopeBinder;
import com.chatchat.agents.orchestration.retrieval.ClineDiscoveryPort;
import com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort;
import com.chatchat.agents.orchestration.retrieval.ClineSearchInput;
import com.chatchat.agents.orchestration.retrieval.RetrievalEvidenceContext;
import com.chatchat.agents.tool.RegistryMcpCapabilityHierarchy;
import com.chatchat.agents.orchestration.tool.AgentToolArgumentResolver;
import com.chatchat.agents.orchestration.tool.AgentToolExecutor;
import com.chatchat.agents.orchestration.tool.AgentToolCallCoordinator;
import com.chatchat.agents.orchestration.tool.AgentToolNameResolver;
import com.chatchat.agents.orchestration.tool.ToolCallFingerprint;
import com.chatchat.agents.orchestration.tool.ToolObservationBuilder;
import com.chatchat.agents.orchestration.workflow.AgentWorkflowStatePort;
import com.chatchat.agents.orchestration.workflow.AgentWorkflowStateTracker;
import com.chatchat.agents.orchestration.workflow.AgentWorkflowToolResolver;
import com.chatchat.agents.orchestration.workflow.MandatoryWorkflowResultReviewer;
import com.chatchat.agents.orchestration.workflow.MandatoryWorkflowRecoveryPolicy;
import com.chatchat.agents.orchestration.workflow.MandatoryWorkflowRecoveryCoordinator;
import com.chatchat.agents.orchestration.workflow.MandatoryWorkflowTopology;
import com.chatchat.agents.runtime.config.AgentRuntimeProperties;
import com.chatchat.agents.assessment.EvidenceAugmentationPolicy;
import com.chatchat.agents.assessment.RuntimeAnswerCandidate;
import com.chatchat.agents.assessment.TaskContract;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.answer.AnswerCandidateCollector;
import com.chatchat.agents.runtime.observation.AgentObservationPipeline;
import com.chatchat.agents.runtime.AgentRunRequest;
import com.chatchat.agents.runtime.AgentRunResult;
import com.chatchat.agents.runtime.AgentRunExecutor;
import com.chatchat.agents.runtime.store.AgentRunStore;
import com.chatchat.agents.runtime.observation.AgentRuntimeFactGroundingContract;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.observation.DefaultAgentObservationPipeline;
import com.chatchat.agents.runtime.store.InMemoryAgentRunStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.runtime.protocol.RuntimeAnalysisContextProtocol;
import com.chatchat.common.runtime.summary.analysis.spi.DataAnalysisSummaryProtocol;
import com.chatchat.agents.runtime.protocol.RuntimeResultAnalysisProtocol;
import com.chatchat.common.runtime.protocol.RuntimeProtocolRegistry;
import com.chatchat.agents.orchestration.protocol.RuntimeProtocolDefaults;
import com.chatchat.agents.runtime.batch.ToolCallBatchResult;
import com.chatchat.agents.runtime.batch.ToolCallResult;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.diagnostic.DiagnosticRunStateMachine;
import com.chatchat.agents.runtime.plan.DagGovernanceContractProvider;
import com.chatchat.agents.runtime.plan.RequiredToolExecution;
import com.chatchat.agents.runtime.batch.ToolCallBatchSchema;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata;
import com.chatchat.agents.runtime.plan.execution.LocalPlanToolExecutionPort;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionPort;
import com.chatchat.agents.runtime.plan.execution.LocalPlanDagControlPort;
import com.chatchat.agents.runtime.plan.execution.PlanDagControlPort;
import com.chatchat.agents.runtime.plan.execution.AgentPlanPipelineContinuation;
import com.chatchat.agents.runtime.plan.execution.AgentRunExecutionSlice;
import com.chatchat.agents.runtime.plan.execution.ResumableAgentRunExecutor;
import com.chatchat.agents.runtime.plan.execution.PlanExecutionPhaseHandler;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanModelArbitrationResult;
import com.chatchat.agents.runtime.plan.execution.PlanStepPreparationCommand;
import com.chatchat.agents.runtime.plan.execution.PlanStepPreparationResult;
import com.chatchat.agents.runtime.plan.execution.PlanStepFinalizationCommand;
import com.chatchat.agents.runtime.plan.execution.PreparedPlanStep;
import com.chatchat.agents.runtime.plan.execution.PlanNodePersistenceCommand;
import com.chatchat.agents.runtime.plan.execution.PlanNodePersistenceResult;
import com.chatchat.agents.runtime.plan.persistence.InterpretationPlanStore;
import com.chatchat.agents.runtime.plan.persistence.NodeAttemptStore;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.interaction.InteractionToolTrace;
import com.chatchat.common.tool.ToolLogSummarizer;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.chatchat.common.tool.ToolOutput;
import com.chatchat.common.config.ModelsConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import static com.chatchat.agents.orchestration.support.AgentValueSupport.*;

/**
 * Agent orchestrator with tool planning and execution loop.
 */
@Slf4j
class AgentOrchestrationEngine implements AgentRunExecutor, ResumableAgentRunExecutor,
    PlanExecutionPhaseHandler {

    private static final int DEFAULT_MAX_STEPS = 3;
    static final int MAX_INTERPRETATION_PLAN_ATTEMPTS =
        com.chatchat.common.runtime.analysis.execution.AdaptiveAnalysisController.MAX_ANALYSIS_ROUNDS;
    private static final int WEB_SEARCH_REFERENCE_LIMIT = 10;
    private static final Pattern TOOL_OUTPUT_DOCUMENT_ID = Pattern.compile(
        "tool-output:[A-Za-z0-9._:-]+"
    );
    private static final String AGENT_CANCELLATION_ATTRIBUTE = "__agentCancellation";
    private static final String AGENT_MAX_STEPS_ATTRIBUTE = "__agentMaxSteps";
    private static final String AGENT_MAX_TOOL_CALLS_ATTRIBUTE = "__agentMaxToolCalls";
    private static final String AGENT_TIMEOUT_MS_ATTRIBUTE = "__agentTimeoutMs";
    private static final String AGENT_DEADLINE_AT_ATTRIBUTE = "__agentDeadlineAt";
    private static final String AGENT_RUN_ID_ATTRIBUTE = "__agentRunId";
    private static final String FINAL = "final";
    private static final String TOOL = "tool";
    private static final String WORKFLOW_PROBLEM_SOLVING = "agent_problem_solving";
    final AgentPlanExecutionBridge planExecutionBridge;
    private final AgentPlanPhaseActivityCoordinator planPhaseActivities;
    final ToolRegistry toolRegistry;
    final ToolRuntimeService toolRuntimeService;
    PlanToolExecutionPort planToolExecutionPort;
    PlanDagControlPort planDagControlPort;
    final ObjectMapper objectMapper;
    private final EvidenceTrustEvaluator evidenceTrustEvaluator;
    final AgentRunStore runStore;
    private final AgentObservationPipeline observationPipeline;
    private final AgentWorkflowDecisionPort workflowDecisionEngine;
    final AgentRuntimeGuard runtimeGuard = new AgentRuntimeGuard(
        DEFAULT_MAX_STEPS,
        AGENT_CANCELLATION_ATTRIBUTE,
        AGENT_MAX_STEPS_ATTRIBUTE,
        AGENT_MAX_TOOL_CALLS_ATTRIBUTE,
        AGENT_TIMEOUT_MS_ATTRIBUTE,
        AGENT_DEADLINE_AT_ATTRIBUTE
    );
    private final AgentRuntimeAttributeCompiler runtimeAttributeCompiler;
    private final AgentPlanningPort planner;
    private final AgentPlanner agentPlanner;
    private final AgentRunResultAdapter runResultAdapter;
    final SemanticClaimCoordinator semanticClaimCoordinator;
    private final AnalysisLoopCoordinator analysisLoopCoordinator;
    final AnalysisRefinementCoordinator analysisRefinementCoordinator;
    private final PlanExecutionResultCoordinator planExecutionResultCoordinator;
    private final PlanExecutionObservationCoordinator planExecutionObservationCoordinator;
    private final AgentRunScopeBinder runScopeBinder;
    private final AgentRunLifecycleCoordinator runLifecycle;
    final AgentPlanEvolutionAuditor planEvolutionAuditor;
    private final InterpretationPlanEvidenceAnalyzer planEvidenceAnalyzer;
    final InterpretationPlanSnapshotService planSnapshotService;
    private ToolObservationBuilder toolObservationBuilder;
    private AgentChatModelResolver chatModelResolver;
    private final AgentToolNameResolver toolNames;
    private final AgentToolArgumentResolver toolArguments;
    private final AgentToolExecutor toolExecutor;
    private final AgentToolCallCoordinator toolCallCoordinator;
    private final MandatoryWorkflowResultReviewer mandatoryWorkflowResultReviewer;
    final AgentWorkflowToolResolver workflowTools;
    private final MandatoryWorkflowTopology mandatoryWorkflowTopology;
    private final MandatoryWorkflowRecoveryPolicy mandatoryWorkflowRecoveryPolicy;
    private final MandatoryWorkflowRecoveryCoordinator mandatoryWorkflowRecoveryCoordinator;
    private ClineDiscoveryPort clineDiscovery;
    @Autowired(required = false)
    public void setClineDiscoveryPort(ClineDiscoveryPort port) {
        this.clineDiscovery = port;
    }
    private final AnswerCandidateCollector answerCandidateCollector = new AnswerCandidateCollector();
    final AgentWorkflowStatePort workflowStateTracker;
    final AgentAnswerFinalizationPort answerFinalizer;
    final EvidenceAugmentationPolicy evidenceAugmentationPolicy = new EvidenceAugmentationPolicy();
    private final AgentContextBudget contextBudget;
    private final int recordAnalysisChunkMaxChars;
    private final int recordAnalysisChunkMaxRows;
    private final int analysisSpillThresholdBytes;
    private final AgentRuntimeProperties agentRuntimeProperties;
    private final ContextTokenEstimator contextTokenEstimator = new ContextTokenEstimator();
    private final AnalysisRecordChunkPlanner recordChunkPlanner;
    private final AnalysisSummaryGovernanceCoordinator summaryGovernanceCoordinator;
    private final FinalSynthesisNode analysisSynthesisCoordinator;
    private final AnalysisCoverageCoordinator analysisCoverageCoordinator;
    final AnalysisEvidenceCoordinator analysisEvidenceCoordinator;
    private final ContextEvidenceAggregator contextEvidenceAggregator = new ContextEvidenceAggregator();
    private final AgentToolResultFactExtractor toolResultFactExtractor;
    private final AgentEvidenceGraphService evidenceGraphService;
    private DataAnalysisSummaryProtocol<AnalysisSummaryResult, GovernanceIsolationScope> analysisSummaryGovernanceBridge =
        RuntimeProtocolDefaults.analysisSummary();
    private RuntimeResultAnalysisProtocol evidenceGovernanceBridge =
        RuntimeProtocolDefaults.resultAnalysis();
    private final DeterministicInsightEngine deterministicInsightEngine =
        new DeterministicInsightEngine();
    private final StructuredDataProjector structuredDataProjector = new StructuredDataProjector();
    private RuntimeAnalysisContextProtocol mcpAnalysisContextAdapter;
    private DagGovernanceContractProvider dagGovernanceContractProvider =
        DagGovernanceContractProvider.builtInFallback();
    private SemanticInsightContractProvider semanticInsightContractProvider =
        SemanticInsightContractProvider.disabled();
    NodeAttemptStore nodeAttemptStore;
    private com.chatchat.common.runtime.evidence.RuntimeExecutionCheckpointPort executionCheckpoints;
    @Autowired(required = false)
    public void setExecutionCheckpoints(com.chatchat.common.runtime.evidence.RuntimeExecutionCheckpointPort port) {
        this.executionCheckpoints = port;
    }
    private AnalysisEvidenceSpillStore analysisEvidenceSpillStore = AnalysisEvidenceSpillStore.disabled();
    private com.chatchat.agents.orchestration.analysis.graph.AnalysisCodingPort analysisCodingPort;
    private ClineTemplateParameterPort clineTemplateParameters;
    @Autowired(required = false)
    public void setClineTemplateParameterPort(ClineTemplateParameterPort port) {
        this.clineTemplateParameters = port;
    }
    private volatile InterpretationPlanEnhancementPort nativePlanPort;

    public void setInterpretationPlanEnhancementPort(InterpretationPlanEnhancementPort port) {
        nativePlanPort = port;
        agentPlanner.setPlanEnhancement(port);
    }

    /** Read-only Native preview review. Admission still revalidates with the live request context. */
    public PlanValidationFeedback reviewInterpretationPlanEnhancement(String candidate, com.fasterxml.jackson.databind.JsonNode context) {
        return agentPlanner.reviewEnhancementCandidate(candidate, context);
    }

    @Autowired(required = false)
    public void setAnalysisCodingPort(com.chatchat.agents.orchestration.analysis.graph.AnalysisCodingPort port) {
        this.analysisCodingPort = port;
        this.analysisCoverageCoordinator.setCodingPort(port);
    }
    public AgentOrchestrationEngine(ChatModel chatModel,
                             ToolRegistry toolRegistry,
                             ToolRuntimeService toolRuntimeService,
                             ObjectMapper objectMapper,
                             ModelsConfig modelsConfig) {
        this(chatModel, toolRegistry, toolRuntimeService, objectMapper, modelsConfig,
            new EvidenceTrustEvaluator(), new InMemoryAgentRunStore(), new DefaultAgentObservationPipeline());
    }
    public AgentOrchestrationEngine(ChatModel chatModel,
                             ToolRegistry toolRegistry,
                             ToolRuntimeService toolRuntimeService,
                             ObjectMapper objectMapper,
                             ModelsConfig modelsConfig,
                             EvidenceTrustEvaluator evidenceTrustEvaluator) {
        this(chatModel, toolRegistry, toolRuntimeService, objectMapper, modelsConfig,
            evidenceTrustEvaluator, new InMemoryAgentRunStore(), new DefaultAgentObservationPipeline());
    }

    public AgentOrchestrationEngine(ChatModel chatModel,
                             ToolRegistry toolRegistry,
                             ToolRuntimeService toolRuntimeService,
                             ObjectMapper objectMapper,
                             ModelsConfig modelsConfig,
                             EvidenceTrustEvaluator evidenceTrustEvaluator,
                             AgentRunStore runStore) {
        this(chatModel, toolRegistry, toolRuntimeService, objectMapper, modelsConfig,
            evidenceTrustEvaluator, runStore, new DefaultAgentObservationPipeline());
    }

    public AgentOrchestrationEngine(ChatModel chatModel,
                             ToolRegistry toolRegistry,
                             ToolRuntimeService toolRuntimeService,
                             ObjectMapper objectMapper,
                             ModelsConfig modelsConfig,
                             EvidenceTrustEvaluator evidenceTrustEvaluator,
                             AgentRunStore runStore,
                             AgentObservationPipeline observationPipeline) {
        this(chatModel, toolRegistry, toolRuntimeService, objectMapper, modelsConfig,
            evidenceTrustEvaluator, runStore, observationPipeline, null, new AgentRuntimeProperties());
    }

    public AgentOrchestrationEngine(ChatModel chatModel,
                             ToolRegistry toolRegistry,
                             ToolRuntimeService toolRuntimeService,
                             ObjectMapper objectMapper,
                             ModelsConfig modelsConfig,
                             EvidenceTrustEvaluator evidenceTrustEvaluator,
                             AgentRunStore runStore,
                             AgentObservationPipeline observationPipeline,
                             InterpretationPlanStore interpretationPlanStore,
                             AgentRuntimeProperties agentRuntimeProperties) {
        this(new AgentChatModelResolver(chatModel, modelsConfig),
            toolRegistry, toolRuntimeService, objectMapper, modelsConfig, evidenceTrustEvaluator,
            runStore, observationPipeline, interpretationPlanStore, agentRuntimeProperties);
    }

    protected AgentOrchestrationEngine(AgentChatModelResolver chatModelResolver, ToolRegistry toolRegistry,
        ToolRuntimeService toolRuntimeService, ObjectMapper objectMapper, ModelsConfig modelsConfig,
        EvidenceTrustEvaluator evidenceTrustEvaluator,
        AgentRunStore runStore, AgentObservationPipeline observationPipeline,
        InterpretationPlanStore interpretationPlanStore, AgentRuntimeProperties agentRuntimeProperties) {
        this.toolRegistry = toolRegistry;
        this.workflowDecisionEngine = new AgentWorkflowDecisionEngine(toolRegistry);
        this.workflowStateTracker = new AgentWorkflowStateTracker(toolRegistry);
        this.toolRuntimeService = toolRuntimeService;
        this.planToolExecutionPort = new LocalPlanToolExecutionPort(toolRuntimeService);
        this.planDagControlPort = new LocalPlanDagControlPort();
        this.objectMapper = objectMapper;
        this.runtimeAttributeCompiler = new AgentRuntimeAttributeCompiler(
            runtimeGuard, () -> dagGovernanceContractProvider, AGENT_RUN_ID_ATTRIBUTE,
            AGENT_MAX_STEPS_ATTRIBUTE, AGENT_MAX_TOOL_CALLS_ATTRIBUTE, AGENT_TIMEOUT_MS_ATTRIBUTE);
        this.planExecutionBridge = new AgentPlanExecutionBridge(objectMapper, AGENT_CANCELLATION_ATTRIBUTE);
        this.toolResultFactExtractor = new AgentToolResultFactExtractor(objectMapper);
        this.recordChunkPlanner = new AnalysisRecordChunkPlanner(objectMapper);
        this.evidenceGraphService = new AgentEvidenceGraphService(objectMapper);
        this.mcpAnalysisContextAdapter = RuntimeProtocolDefaults.analysisContext(objectMapper);
        this.evidenceTrustEvaluator = evidenceTrustEvaluator == null ? new EvidenceTrustEvaluator() : evidenceTrustEvaluator;
        this.runStore = runStore == null ? new InMemoryAgentRunStore() : runStore;
        this.observationPipeline = observationPipeline == null ? new DefaultAgentObservationPipeline() : observationPipeline;
        this.agentPlanner = new AgentPlanner(toolRegistry, objectMapper);
        this.planner = new GraphPlanningPort(agentPlanner);
        this.runResultAdapter = new AgentRunResultAdapter(this.runStore, this.observationPipeline);
        this.semanticClaimCoordinator = new SemanticClaimCoordinator(
            this.runResultAdapter, AGENT_RUN_ID_ATTRIBUTE);
        this.analysisLoopCoordinator = new AnalysisLoopCoordinator(
            this.runResultAdapter, AGENT_RUN_ID_ATTRIBUTE);
        this.summaryGovernanceCoordinator = new AnalysisSummaryGovernanceCoordinator(
            this.runResultAdapter, AGENT_RUN_ID_ATTRIBUTE);
        this.analysisSynthesisCoordinator = new FinalSynthesisNode(
            this.runResultAdapter, AGENT_RUN_ID_ATTRIBUTE, this.summaryGovernanceCoordinator,
            this.answerCandidateCollector);
        this.runScopeBinder = new AgentRunScopeBinder();
        this.runLifecycle = new AgentRunLifecycleCoordinator(this.runStore, this.runResultAdapter);
        this.planEvolutionAuditor =
            new AgentPlanEvolutionAuditor(this.runResultAdapter, AGENT_RUN_ID_ATTRIBUTE);
        this.toolObservationBuilder = new ToolObservationBuilder(this.evidenceTrustEvaluator);
        this.chatModelResolver = java.util.Objects.requireNonNull(chatModelResolver);
        this.toolNames = new AgentToolNameResolver(
            new RegistryMcpCapabilityHierarchy(toolRegistry), toolRegistry);
        this.analysisRefinementCoordinator = new AnalysisRefinementCoordinator(
            this.toolNames, MAX_INTERPRETATION_PLAN_ATTEMPTS);
        this.planExecutionResultCoordinator = new PlanExecutionResultCoordinator();
        this.planExecutionObservationCoordinator = new PlanExecutionObservationCoordinator(
            this.objectMapper, this.toolObservationBuilder);
        this.planEvidenceAnalyzer = new InterpretationPlanEvidenceAnalyzer(
            this.toolResultFactExtractor,
            this.evidenceGraphService,
            this.toolNames,
            this.runResultAdapter,
            AGENT_RUN_ID_ATTRIBUTE
        );
        this.toolArguments = new AgentToolArgumentResolver(this.toolNames, WEB_SEARCH_REFERENCE_LIMIT, this.toolRegistry);
        this.toolExecutor = new AgentToolExecutor(
            this.toolRegistry, this.toolRuntimeService, this.toolArguments, this.toolObservationBuilder);
        this.toolCallCoordinator = new AgentToolCallCoordinator(
            this.toolExecutor, this.runResultAdapter, AGENT_RUN_ID_ATTRIBUTE);
        this.mandatoryWorkflowResultReviewer = new MandatoryWorkflowResultReviewer(
            this.toolNames, this.toolResultFactExtractor, this.toolObservationBuilder, objectMapper);
        this.workflowTools = new AgentWorkflowToolResolver(this.toolNames);
        this.mandatoryWorkflowTopology = new MandatoryWorkflowTopology(this.toolNames, this.workflowTools);
        this.mandatoryWorkflowRecoveryPolicy = new MandatoryWorkflowRecoveryPolicy(toolRegistry, this.toolNames);
        this.planPhaseActivities = new AgentPlanPhaseActivityCoordinator(
            toolRegistry, toolRuntimeService, this.runStore, phaseActivityOperations());
        this.answerFinalizer = new AgentAnswerFinalizer();
        this.mandatoryWorkflowRecoveryCoordinator = new MandatoryWorkflowRecoveryCoordinator(
            this.toolNames, this.toolArguments, this.workflowTools, this.workflowStateTracker,
            this.mandatoryWorkflowTopology, this.mandatoryWorkflowRecoveryPolicy,
            this.mandatoryWorkflowResultReviewer, (recovery, tool, arguments) -> searchInput(tool, arguments,
                recovery.query(), planKernelScope(recovery.tenantId(), recovery.userId(), recovery.requestId(),
                    recovery.conversationId(), recovery.runtimeAttributes()),
                stringValue(recovery.metadata().get("modelName")), 0, recovery.cancellationCheck()),
            this.answerFinalizer, this.runStore, this.objectMapper);
        ModelsConfig resolvedModelsConfig = modelsConfig == null ? new ModelsConfig() : modelsConfig;
        this.contextBudget = new AgentContextBudget(
            Math.max(32_000, resolvedModelsConfig.getContextWindowMaxTokens()),
            Math.max(0, resolvedModelsConfig.getContextReservedSystemTokens()),
            Math.max(0, resolvedModelsConfig.getContextReservedHistoryTokens()),
            Math.max(0, resolvedModelsConfig.getContextReservedOutputTokens())
        );
        AgentRuntimeProperties resolvedRuntimeProperties = agentRuntimeProperties == null
            ? new AgentRuntimeProperties()
            : agentRuntimeProperties;
        this.agentRuntimeProperties = resolvedRuntimeProperties;
        this.recordAnalysisChunkMaxChars = resolvedRuntimeProperties.recordAnalysisChunkMaxChars();
        this.recordAnalysisChunkMaxRows = resolvedRuntimeProperties.recordAnalysisChunkMaxRows();
        this.analysisSpillThresholdBytes = resolvedRuntimeProperties.analysisSpillThresholdBytes();
        this.analysisEvidenceCoordinator = new AnalysisEvidenceCoordinator(
            this.toolRegistry, this.toolRuntimeService, this.structuredDataProjector,
            this.recordChunkPlanner, this.recordAnalysisChunkMaxChars,
            this.mcpAnalysisContextAdapter, this.evidenceGovernanceBridge,
            this.semanticInsightContractProvider);
        this.analysisCoverageCoordinator = new AnalysisCoverageCoordinator(
            this.runResultAdapter, AGENT_RUN_ID_ATTRIBUTE, this.analysisEvidenceCoordinator,
            this.analysisEvidenceSpillStore, new AnalysisCoverageCoordinator.Configuration(
                resolvedRuntimeProperties.getHarnessMaxModelTurns()));
        this.analysisCoverageCoordinator.setToolAccessFactory(request -> {
            var scope = request.isolationScope();
            List<String> authorized = metadataStringList(request.metadata(), "availableTools");
            List<InteractionToolTrace> priorTraces = new ArrayList<>();
            if (request.result() != null && request.result().steps() != null) {
                request.result().steps().stream().map(InterpretationPlanRuntime.StepExecution::toolExecution)
                    .filter(java.util.Objects::nonNull).map(com.chatchat.agents.runtime.tool.ToolRuntimeExecution::trace)
                    .filter(java.util.Objects::nonNull).forEach(priorTraces::add);
            }
            return new com.chatchat.agents.orchestration.analysis.graph.HarnessToolAccess(toolRegistry, authorized,
                (name, arguments) -> {
                    var callAttributes = new LinkedHashMap<String,Object>(request.runtimeAttributes());
                    if (request.metadata().containsKey("harnessActiveToolRequestId")) {
                        callAttributes.put("harnessToolRequestId", request.metadata().get("harnessActiveToolRequestId"));
                        callAttributes.put("harnessRunId", scope.runId());
                        callAttributes.put("harnessReadOnlyContinuation", true);
                        callAttributes.put("toolRetryAttempts", 0);
                    }
                    var execution = toolCallCoordinator.execute(name, arguments, scope.conversationId(),
                    scope.requestId(), scope.userId(), scope.tenantId(), authorized, Map.of(), harnessRecoveryTraces(priorTraces, request.metadata()),
                    callAttributes).runtimeExecution();
                    if (execution.trace() != null) priorTraces.add(execution.trace());
                    return execution;
                }, analysisEvidenceCoordinator,
                request.runtimeAttributes(), request.metadata(), scope, analysisEvidenceSpillStore,
                request.result() == null || request.result().steps() == null ? 0 : request.result().steps().size())
                .withExecutionCheckpoints(executionCheckpoints)
                .withBatchRecovery(executionCheckpoints != null)
                .withRecoveryAdmission((name, arguments) -> toolCallCoordinator.checkRecoveryAdmission(name, arguments,
                    scope.conversationId(), scope.requestId(), scope.userId(), scope.tenantId(), authorized,
                    Map.of(), harnessRecoveryTraces(priorTraces, request.metadata()), request.runtimeAttributes()));
        });
        InterpretationPlanStore resolvedPlanStore = interpretationPlanStore == null && this.runStore instanceof InterpretationPlanStore store
            ? store
            : interpretationPlanStore;
        this.planSnapshotService = new InterpretationPlanSnapshotService(
            resolvedPlanStore, AGENT_RUN_ID_ATTRIBUTE);
    }

    private List<InteractionToolTrace> harnessRecoveryTraces(List<InteractionToolTrace> prior, Map<String,Object> metadata) {
        var result = new ArrayList<InteractionToolTrace>(prior);
        if (metadata.get("harnessToolTraces") instanceof Iterable<?> restored)
            for (Object value : restored) {
                var trace = value instanceof InteractionToolTrace typed ? typed : objectMapper.convertValue(value, InteractionToolTrace.class);
                if (!result.contains(trace)) result.add(trace);
            }
        return List.copyOf(result);
    }

    /** Use the shared published model registry in production, including runtime model updates. */
    public void setChatModelResolver(AgentChatModelResolver resolver) {
        this.chatModelResolver = java.util.Objects.requireNonNull(resolver);
    }

    /** Production supplies the database-backed provider; direct unit construction retains a deterministic fallback. */
    @Autowired(required = false)
    public void setDagGovernanceContractProvider(DagGovernanceContractProvider provider) {
        if (provider != null) {
            this.dagGovernanceContractProvider = provider;
        }
    }

    /** Production supplies the database-backed semantic formula provider; default is fail-closed. */
    @Autowired(required = false)
    public void setSemanticInsightContractProvider(SemanticInsightContractProvider provider) {
        this.semanticInsightContractProvider = provider == null
            ? SemanticInsightContractProvider.disabled() : provider;
        this.analysisEvidenceCoordinator.setSemanticInsightContractProvider(
            this.semanticInsightContractProvider);
    }

    /** Production supplies the database-backed node attempt journal. */
    @Autowired(required = false)
    public void setNodeAttemptStore(NodeAttemptStore nodeAttemptStore) {
        this.nodeAttemptStore = nodeAttemptStore;
    }

    /** Production Temporal configuration replaces the in-process plan tool execution boundary. */
    @Autowired(required = false)
    public void setPlanToolExecutionPort(PlanToolExecutionPort planToolExecutionPort) {
        if (planToolExecutionPort != null) {
            this.planToolExecutionPort = planToolExecutionPort;
        }
    }

    /** Production Temporal configuration persists Ready-node and commit-barrier state. */
    @Autowired(required = false)
    public void setPlanDagControlPort(PlanDagControlPort planDagControlPort) {
        if (planDagControlPort != null) {
            this.planDagControlPort = planDagControlPort;
        }
    }

    /** Production supplies the lossless RocksDB overflow/checkpoint store. */
    @Autowired(required = false)
    public void setAnalysisEvidenceSpillStore(AnalysisEvidenceSpillStore spillStore) {
        this.analysisEvidenceSpillStore = spillStore == null
            ? AnalysisEvidenceSpillStore.disabled()
            : spillStore;
        this.analysisCoverageCoordinator.setSpillStore(this.analysisEvidenceSpillStore);
    }

    public void setAnalysisSummaryProtocol(
        DataAnalysisSummaryProtocol<AnalysisSummaryResult, GovernanceIsolationScope> protocol
    ) {
        if (protocol != null) {
            this.analysisSummaryGovernanceBridge = protocol;
            this.summaryGovernanceCoordinator.setProtocol(protocol);
            this.answerFinalizer.setAnalysisSummaryProtocol(protocol);
        }
    }

    /**
     * Executes an agent run through the stable runtime request/result contract.
     *
     * @param request the agent run request
     * @return the agent run result
     */


    @Override
    public AgentRunResult execute(AgentRunRequest request) {
        return runLifecycle.execute(request, this::executeAgentRequest);
    }

    /** Executes until completion or the first durable InterpretationPlan boundary. */
    @Override
    public AgentRunExecutionSlice executeUntilPlanSuspension(
        AgentRunRequest request, KernelDataScope scope) {
        return planExecutionBridge.executeUntilSuspension(request, scope, this::execute);
    }

    @Override
    public AgentRunExecutionSlice resumeAfterPlanExecution(
        AgentPlanPipelineContinuation continuation,
        InterpretationPlanRuntime.ExecutionResult executionResult,
        KernelDataScope scope
    ) {
        return planExecutionBridge.resume(continuation, executionResult, scope, this::execute);
    }

    @Override
    public PlanModelArbitrationResult arbitrate(PlanModelArbitrationCommand command) {
        return planPhaseActivities.arbitrate(command);
    }

    @Override
    public PlanStepPreparationResult prepare(PlanStepPreparationCommand command) {
        return planPhaseActivities.prepare(command);
    }

    @Override
    public PreparedPlanStep finalizeStep(PlanStepFinalizationCommand command) {
        return planPhaseActivities.finalizeStep(command);
    }

    @Override
    public PlanNodePersistenceResult persist(PlanNodePersistenceCommand command) {
        return planPhaseActivities.persist(command);
    }

    private AgentPlanPhaseActivityCoordinator.Operations phaseActivityOperations() {
        return new AgentPlanPhaseActivityCoordinator.Operations() {
            public Map<String, Object> enrich(String query,
                InterpretationPlanRuntime.StepInputEnrichmentRequest request) {
                var call = request.executionRequest();
                return enrichPlanSearchInput(query, request,
                    planKernelScope(call.tenantId(), call.userId(), call.requestId(), call.conversationId(), call.attributes()),
                    stringValue(call.attributes().get("modelName")), () -> false);
            }

            @Override public InterpretationPlanRuntime.StepReview review(String query, String modelName,
                    InterpretationPlanRuntime.ExecutionRequest call, InterpretationPlanRuntime.StepReviewRequest review) {
                return reviewNativeDiscovery(query, call.attributes(),
                    planKernelScope(call.tenantId(), call.userId(), call.requestId(), call.conversationId(), call.attributes()),
                    modelName, Thread.currentThread()::isInterrupted, review);
            }
        };
    }

    private AgentOrchestrator.AgentExecutionResult executeAgentRequest(AgentRunRequest request) {

        return planExecutionBridge.withRequest(request, () -> executeAgent(
                request.getQuery(),
                request.getTenantId(),
                request.getAvailableTools(),
                request.getSystemPrompt(),
                request.getModelName(),
                request.getBoundDocumentIds(),
                request.getBoundDocumentTags(),
                request.getSkillId(),
                request.getRequestId(),
                request.getConversationId(),
                request.getUserId(),
                request.getWebSearchResultLimit(),
                request.getRequiredToolNames(),
                request.isRequireBoundToolCall(),
                runtimeAttributesFor(request)
            ));
    }

    /** Installs the Runtime OS protocol suite without coupling orchestration to implementations. */
    @Autowired(required = false)
    @SuppressWarnings("unchecked")
    public void setRuntimeProtocolRegistry(RuntimeProtocolRegistry registry) {
        if (registry == null) return;
        this.evidenceGovernanceBridge = registry.require(RuntimeResultAnalysisProtocol.class);
        this.mcpAnalysisContextAdapter = registry.require(RuntimeAnalysisContextProtocol.class);
        this.analysisSummaryGovernanceBridge =
            (DataAnalysisSummaryProtocol<AnalysisSummaryResult, GovernanceIsolationScope>)
                (DataAnalysisSummaryProtocol<?, ?>)
                    registry.require(DataAnalysisSummaryProtocol.class);
        this.summaryGovernanceCoordinator.setProtocol(this.analysisSummaryGovernanceBridge);
        this.analysisEvidenceCoordinator.setProtocols(
            this.mcpAnalysisContextAdapter, this.evidenceGovernanceBridge);
        this.toolObservationBuilder = new ToolObservationBuilder(
            this.evidenceTrustEvaluator, this.evidenceGovernanceBridge);
        this.planExecutionObservationCoordinator.setObservationBuilder(this.toolObservationBuilder);
        this.toolExecutor.setObservationBuilder(this.toolObservationBuilder);
        this.mandatoryWorkflowResultReviewer.setObservationBuilder(this.toolObservationBuilder);
        this.answerFinalizer.setAnalysisSummaryProtocol(this.analysisSummaryGovernanceBridge);
    }


    private Map<String, Object> runtimeAttributesFor(AgentRunRequest request) {
        return runtimeAttributeCompiler.compile(request);
    }

    private void pinDagGovernanceContract(Map<String, Object> attributes) {
        runtimeAttributeCompiler.pinContract(attributes);
    }

    /**
     * Executes the agent.
     *
     * @param query the query value
     * @param tenantId the tenant id value
     * @param availableTools the available tools value
     * @param systemPrompt the system prompt value
     * @param modelName the model name value
     * @param boundDocumentIds the bound document ids value
     * @param boundDocumentTags the bound document tags value
     * @param skillId the skill id value
     * @param requestId the request id value
     * @param conversationId the conversation id value
     * @param userId the user id value
     * @param webSearchResultLimit the web search result limit value
     * @param requiredToolNames the required tool names value
     * @param requireBoundToolCall the require bound tool call value
     * @return the operation result
     */
    public AgentOrchestrator.AgentExecutionResult executeAgent(String query,
                                             String tenantId,
                                             List<String> availableTools,
                                             String systemPrompt,
                                             String modelName,
                                             List<String> boundDocumentIds,
                                             List<String> boundDocumentTags,
                                             String skillId,
                                             String requestId,
                                             String conversationId,
                                             String userId,
                                             int webSearchResultLimit,
                                             List<String> requiredToolNames,
                                             boolean requireBoundToolCall) {
        return executeAgent(query, tenantId, availableTools, systemPrompt, modelName, boundDocumentIds,
            boundDocumentTags, skillId, requestId, conversationId, userId, webSearchResultLimit,
            requiredToolNames, requireBoundToolCall, Map.of());
    }

    /**
     * Executes the agent.
     *
     * @param query the query value
     * @param tenantId the tenant id value
     * @param availableTools the available tools value
     * @param systemPrompt the system prompt value
     * @param modelName the model name value
     * @param boundDocumentIds the bound document ids value
     * @param boundDocumentTags the bound document tags value
     * @param skillId the skill id value
     * @param requestId the request id value
     * @param conversationId the conversation id value
     * @param userId the user id value
     * @param webSearchResultLimit the web search result limit value
     * @param requiredToolNames the required tool names value
     * @param requireBoundToolCall the require bound tool call value
     * @param runtimeAttributes the runtime attributes value
     * @return the operation result
     */
    public AgentOrchestrator.AgentExecutionResult executeAgent(String query,
                                             String tenantId,
                                             List<String> availableTools,
                                             String systemPrompt,
                                             String modelName,
                                             List<String> boundDocumentIds,
                                             List<String> boundDocumentTags,
                                             String skillId,
                                             String requestId,
                                             String conversationId,
                                             String userId,
                                             int webSearchResultLimit,
                                             List<String> requiredToolNames,
                                             boolean requireBoundToolCall,
                                             Map<String, Object> runtimeAttributes) {
        List<String> tools = availableTools == null ? List.of() : availableTools;
        Map<String, Object> deadlineSeed = new LinkedHashMap<>(
            runtimeAttributes == null ? Map.of() : runtimeAttributes);
        Object owner = deadlineSeed.remove(BusinessExecutionMode.OWNER);
        Object governedDeadline = deadlineSeed.get(com.chatchat.common.runtime.coding.AnalysisExecutionDeadline.ATTRIBUTE);
        java.time.Instant nativeDeadline = governedDeadline instanceof java.time.Instant t ? t : null;
        if (owner == BusinessExecutionMode.OPENCODE && BusinessExecutionMode.configured() == BusinessExecutionMode.OPENCODE) {
            // Snapshot the parent deadline before the user-managed planner clears Java's relative timeout.
            long absolute = runtimeGuard.runtimeLong(deadlineSeed.get(AGENT_DEADLINE_AT_ATTRIBUTE), 0);
            long relative = runtimeGuard.runtimeLong(deadlineSeed.get(AGENT_TIMEOUT_MS_ATTRIBUTE), 0);
            nativeDeadline = BusinessExecutionMode.earliestDeadline(nativeDeadline, absolute, relative, java.time.Instant.now());
        }
        if (governedDeadline instanceof java.time.Instant deadline) {
            deadlineSeed.put(AGENT_DEADLINE_AT_ATTRIBUTE, deadline.toEpochMilli());
        } else if (agentPlanner.usesUserManagedPlanning()) {
            deadlineSeed.remove(AGENT_TIMEOUT_MS_ATTRIBUTE);
            deadlineSeed.remove(AGENT_DEADLINE_AT_ATTRIBUTE);
        } else if (runtimeGuard.runtimeLong(deadlineSeed.get(AGENT_TIMEOUT_MS_ATTRIBUTE), 0L) <= 0L
            && agentRuntimeProperties.executionTimeoutMs() > 0L) {
            deadlineSeed.put(AGENT_TIMEOUT_MS_ATTRIBUTE, agentRuntimeProperties.executionTimeoutMs());
        }
        Map<String, Object> requestRuntimeAttributes = new LinkedHashMap<>(
            runtimeGuard.attributesWithDeadline(deadlineSeed)
        );
        requestRuntimeAttributes.remove("mcpExecutionWorkflowDag");
        requestRuntimeAttributes.remove("analysisCodingAvailable");
        if (analysisCodingPort != null) requestRuntimeAttributes.put("analysisCodingAvailable", true);
        requestRuntimeAttributes.remove("authorizationAgentId");
        if (skillId != null && !skillId.isBlank()) requestRuntimeAttributes.put("authorizationAgentId", skillId);
        if (query != null && !query.isBlank()) {
            requestRuntimeAttributes.putIfAbsent("originalUserQuery", query);
        }
        BooleanSupplier cancellationCheck = runtimeGuard.cancellationCheck(requestRuntimeAttributes);
        int maxSteps = runtimeGuard.maxSteps(requestRuntimeAttributes);
        int maxToolCalls = runtimeGuard.maxToolCalls(requestRuntimeAttributes);
        List<String> documentIds = normalizeList(boundDocumentIds);
        List<String> documentTags = normalizeList(boundDocumentTags);
        String documentSearchTool = toolNames.resolveDocumentSearchTool(tools);
        requestRuntimeAttributes.put("boundDocumentIds", documentIds);
        requestRuntimeAttributes.put("boundDocumentTags", documentTags);
        if (documentSearchTool != null && !documentSearchTool.isBlank()) {
            requestRuntimeAttributes.put("documentSearchTool", documentSearchTool);
        }
        String verificationWebSearchTool = toolNames.resolveVerificationWebSearchTool(tools);
        boolean requireDocumentWebVerification = workflowTools.shouldRequireDocumentWebVerification(
            tools,
            documentSearchTool,
            verificationWebSearchTool,
            documentIds,
            documentTags
        );
        WorkflowMandatoryResolution workflowMandatoryResolution = workflowDecisionEngine.resolveWorkflowMandatoryTools(
            tools,
            requestRuntimeAttributes,
            query
        );
        List<Map<String, Object>> authoritativeWorkflowDag = workflowMandatoryResolution.authoritativeDag().stream()
            .map(node -> metadataOf(
                "id", node.id(),
                "tool", node.toolName(),
                "dependsOnTools", node.dependsOnTools(),
                "order", node.order(),
                "sourceIndex", node.sourceIndex()
            ))
            .toList();
        String authoritativeWorkflowTaskId = firstNonBlank(
            stringValue(requestRuntimeAttributes.get("__agentTaskId")),
            firstNonBlank(stringValue(requestRuntimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE)), requestId)
        );
        if (!authoritativeWorkflowDag.isEmpty()) {
            requestRuntimeAttributes.put("authoritativeWorkflowDag", authoritativeWorkflowDag);
            requestRuntimeAttributes.put("authoritativeWorkflowTaskId", authoritativeWorkflowTaskId);
            requestRuntimeAttributes.put("authoritativeWorkflowSource", "user_defined_mcp_workflow");
        }
        List<String> workflowMandatoryTools = workflowMandatoryResolution.tools();
        List<String> mandatoryTools = workflowMandatoryTools.isEmpty()
            ? workflowTools.resolveMandatoryToolCandidates(tools, requiredToolNames)
            : workflowMandatoryTools;
        if (requireDocumentWebVerification) {
            mandatoryTools = workflowTools.withDocumentWebVerificationMandatoryTools(mandatoryTools, documentSearchTool, verificationWebSearchTool);
        }
        // A published business child is the model-facing implementation. Its
        // abstract parent remains registered for transport delegation and for the
        // no-child fallback, but exposing both to the planner creates duplicate
        // discovery/review nodes for one logical capability.
        List<String> plannerVisibleTools = toolNames.plannerVisibleTools(tools);
        Map<String, List<String>> plannerInternalDelegations =
            toolNames.plannerInternalDelegations(tools);
        List<String> configuredOptionalTools = metadataStringList(
            requestRuntimeAttributes, "plannerOptionalTools");
        List<String> resolvedMandatoryTools = List.copyOf(mandatoryTools);
        List<String> plannerOptionalTools = (configuredOptionalTools.isEmpty()
            ? plannerVisibleTools : configuredOptionalTools).stream()
            .filter(tool -> containsSameTool(plannerVisibleTools, tool))
            .filter(tool -> !containsSameTool(resolvedMandatoryTools, tool))
            .distinct()
            .toList();
        requestRuntimeAttributes.put("plannerOptionalTools", plannerOptionalTools);
        if (!mandatoryTools.isEmpty() && !runtimeGuard.hasConfiguredMaxSteps(requestRuntimeAttributes)) {
            maxSteps = Math.max(maxSteps, mandatoryTools.size() + 1);
        }
        boolean requireToolBeforeFinal = !mandatoryTools.isEmpty();
        List<Map<String, Object>> requiredToolExecutionContracts = requiredToolExecutionContracts(
            mandatoryTools,
            requiredToolNames,
            workflowMandatoryTools
        );
        // Plan execution and final admission consume the same immutable evidence contract.
        // This prevents model-authored supporting steps from being promoted to mandatory evidence.
        requestRuntimeAttributes.put("mandatoryTools", List.copyOf(mandatoryTools));
        requestRuntimeAttributes.put("requiredToolExecutions", List.copyOf(requiredToolExecutionContracts));
        ChatModel activeChatModel = chatModelResolver.resolveChatModel(modelName);
        var modelConfiguration = chatModelResolver.checkpointModelConfiguration(modelName, activeChatModel);
        requestRuntimeAttributes.putIfAbsent("checkpointModelConfig", modelConfiguration);
        Map<String, Object> modelUsage = Collections.synchronizedMap(new LinkedHashMap<>());
        modelUsage.put("runId", stringValue(requestRuntimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE)));
        var planningBudget = new NativePlanningBudget(
            modelUsage,
            runtimeGuard.runtimeLong(requestRuntimeAttributes.get("__agentTokenBudget"),
                agentRuntimeProperties.modelTokenBudget()),
            runtimeDouble(requestRuntimeAttributes.get("__agentCostBudget"),
                agentRuntimeProperties.modelCostBudget()));
        List<InteractionToolTrace> traces = new ArrayList<>();
        List<String> observations = runResultAdapter.runtimeObservationList(stringValue(requestRuntimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE)));
        Map<String, Object> metadata = new LinkedHashMap<>();
        List<Map<String, Object>> plannerSteps = new ArrayList<>();
        metadata.put("agentRunId", stringValue(requestRuntimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE)));
        metadata.put("executionId", stringValue(requestRuntimeAttributes.get("__executionId")));
        metadata.put("rootExecutionId", stringValue(requestRuntimeAttributes.get("__rootExecutionId")));
        metadata.put("executionAttemptId", stringValue(requestRuntimeAttributes.get("__executionAttemptId")));
        metadata.put("parentAttemptId", stringValue(requestRuntimeAttributes.get("__parentAttemptId")));
        metadata.put("executionAttemptNumber", requestRuntimeAttributes.get("__executionAttemptNumber"));
        metadata.put("requestId", requestId);
        metadata.put("conversationId", conversationId);
        metadata.put("tenantId", tenantId);
        metadata.put("userId", userId);
        metadata.put("skillId", skillId == null ? "general" : skillId);
        metadata.put("modelName", normalizeModelName(modelName));
        metadata.put("modelUsage", modelUsage);
        metadata.put("requiredToolParameters",
            requestRuntimeAttributes.getOrDefault("requiredToolParameters", Map.of()));
        metadata.put("boundDocumentIds", documentIds);
        metadata.put("boundDocumentTags", documentTags);
        metadata.put("availableTools", tools);
        metadata.put("webSearchResultLimit", webSearchResultLimit);
        metadata.put("mandatoryToolCall", requireToolBeforeFinal);
        metadata.put("mandatoryTools", mandatoryTools);
        metadata.put("optionalTools", plannerOptionalTools);
        metadata.put("workflowMandatoryTools", workflowMandatoryTools);
        metadata.put("authoritativeWorkflowDag", authoritativeWorkflowDag);
        metadata.put("authoritativeWorkflowTaskId", authoritativeWorkflowTaskId);
        metadata.put("authoritativeWorkflowSource", authoritativeWorkflowDag.isEmpty()
            ? "none" : "user_defined_mcp_workflow");
        metadata.put("executionPolicy", runtimeExecutionPolicy(requireToolBeforeFinal));
        metadata.put("factGroundingContract", AgentRuntimeFactGroundingContract.metadata());
        metadata.put("requiredToolExecutions", requiredToolExecutionContracts);
        if (!workflowMandatoryResolution.skippedTools().isEmpty()) {
            metadata.put("workflowSkippedTools", workflowMandatoryResolution.skippedTools());
        }
        if (!workflowMandatoryResolution.skippedDecisions().isEmpty()) {
            metadata.put("workflowSkipDecisions", workflowDecisionEngine.decisionRecords(workflowMandatoryResolution.skippedDecisions()));
        }
        metadata.put("workflowDecisionEngine", true);
        metadata.put("requiredToolNames", normalizeList(requiredToolNames));
        metadata.put("documentWebVerificationRequired", requireDocumentWebVerification);
        metadata.put("documentSearchTool", documentSearchTool);
        metadata.put("verificationWebSearchTool", verificationWebSearchTool);
        metadata.put("maxSteps", maxSteps);
        if (maxToolCalls != Integer.MAX_VALUE) {
            metadata.put("maxToolCalls", maxToolCalls);
        }
        Object timeoutMs = requestRuntimeAttributes.get(AGENT_TIMEOUT_MS_ATTRIBUTE);
        if (timeoutMs != null) {
            metadata.put("timeoutMs", runtimeGuard.runtimeLong(timeoutMs, 0L));
        }
        metadata.put("plannerSteps", plannerSteps);

        AgentPlanPipelineContinuation continuation = planExecutionBridge.resumedPipeline();
        if (continuation != null) {
            var resumedMetadata = new LinkedHashMap<>(continuation.metadata());
            recordBusinessRoute(requestId, resumedMetadata, BusinessExecutionMode.Reason.RESUME_DAG);
            return executeInterpretationPlanPipeline(
                continuation.currentPlan(),
                activeChatModel,
                query,
                systemPrompt,
                tenantId,
                requestId,
                conversationId,
                userId,
                tools,
                new LinkedHashMap<>(continuation.runtimeAttributes()),
                new ArrayList<>(continuation.traces()),
                new ArrayList<>(continuation.observations()),
                resumedMetadata,
                documentIds,
                documentTags,
                webSearchResultLimit,
                maxToolCalls,
                cancellationCheck
            );
        }

        log.info("[{}] Agent orchestration started. tools={}", requestId, tools.size());
        log.info("[{}] Agent planner capability projection. plannerVisibleTools={} internalToolDelegations={}",
            requestId, plannerVisibleTools, plannerInternalDelegations);
        recordDomainKnowledgeCompilation(requestRuntimeAttributes, metadata);
        recordLifecyclePhase(
            requestRuntimeAttributes,
            metadata,
            "problem_identification",
            "Problem identified from user input.",
            metadataOf(
                "queryPreview", preview(query),
                "skillId", metadata.get("skillId"),
                "documentWebVerificationRequired", requireDocumentWebVerification
            )
        );
        recordLifecyclePhase(
            requestRuntimeAttributes,
            metadata,
            "tool_discovery",
            "Tool discovery completed and capability space was constructed.",
            metadataOf(
                "availableTools", tools,
                "plannerVisibleTools", plannerVisibleTools,
                "internalToolDelegations", plannerInternalDelegations,
                "mandatoryTools", mandatoryTools,
                "documentSearchTool", documentSearchTool,
                "verificationWebSearchTool", verificationWebSearchTool
            )
        );

        Set<String> completedWorkflowTools = new LinkedHashSet<>();
        AgentOrchestrator.ToolCallExecution pendingConfirmedExecution = executePendingConfirmedTool(
            query,
            conversationId,
            requestId,
            userId,
            tenantId,
            tools,
            workflowStateTracker.attributesWithCompletedTools(runtimeAttributes, completedWorkflowTools)
        );
        var route = BusinessExecutionMode.route(owner,
            !authoritativeWorkflowDag.isEmpty() || requestRuntimeAttributes.containsKey("mcpWorkflow")
                || requestRuntimeAttributes.containsKey("agentWorkflow")
                || requestRuntimeAttributes.containsKey("authoritativeWorkflowTaskId"),
            pendingConfirmedExecution != null || requestRuntimeAttributes.containsKey("mcpPendingToolExecution")
                || requestRuntimeAttributes.containsKey("mcpConfirmation"),
            !mandatoryTools.isEmpty(),
            maxToolCalls != Integer.MAX_VALUE || runtimeGuard.runtimeLong(
                requestRuntimeAttributes.get(AGENT_MAX_TOOL_CALLS_ATTRIBUTE), -1) >= 0,
            runtimeGuard.hasConfiguredMaxSteps(requestRuntimeAttributes), modelUsage.get("costBudget") != null);
        recordBusinessRoute(requestId, metadata, route);
        if (pendingConfirmedExecution != null) {
            traces.add(pendingConfirmedExecution.trace());
            observations.add("Confirmed pending " + pendingConfirmedExecution.observation());
            workflowStateTracker.rememberCompletedWorkflowTool(completedWorkflowTools, pendingConfirmedExecution);
            metadata.put("resumedPendingToolExecution", true);
            metadata.put("resumedPendingTool", pendingConfirmedExecution.trace() == null
                ? null
                : pendingConfirmedExecution.trace().getToolName());
            if (workflowStateTracker.isConfirmationRequired(pendingConfirmedExecution)) {
                metadata.put("stopReason", "confirmation_required");
                metadata.put("confirmationRequired", true);
                return answerFinalizer.finishExecution("", traces, metadata, observations);
            }
        }

        if (!workflowMandatoryTools.isEmpty()) {
            metadata.put("runtimeEnforcedMcpWorkflow", true);
            metadata.put("mandatoryWorkflowPending", true);
        }

        requestRuntimeAttributes.remove("compiledPublishedDataAcquisition");
        int step = 1;
        runtimeGuard.checkCancelled(cancellationCheck);
        if (route == BusinessExecutionMode.Reason.NATIVE_ELIGIBLE) {
            if (nativeDeadline != null) {
                if (!nativeDeadline.isAfter(java.time.Instant.now()))
                    throw new IllegalStateException("Native business deadline exhausted");
                requestRuntimeAttributes.put(com.chatchat.common.runtime.coding.AnalysisExecutionDeadline.ATTRIBUTE, nativeDeadline);
            }
            if (nativePlanPort == null) throw new IllegalStateException("Native business port unavailable");
            metadata.put("orchestrationExecutionMode", "OPENCODE_BUSINESS");
            long calls = com.chatchat.common.runtime.coding.CodingLimit.parse(
                requestRuntimeAttributes.getOrDefault("__agentMaxModelCalls", -1)).value();
            long tokens = modelUsage.get("tokenBudget") instanceof Number value ? value.longValue() : -1;
            if (calls == 0) throw new IllegalStateException("Native model request budget exhausted");
            metadata.put("nativeBusinessModelCallsLimit",calls);
            metadata.put("nativeBusinessTokenLimit",tokens);
            var scope = new KernelDataScope(tenantId, userId, requestId, conversationId,
                stringValue(requestRuntimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE)), null, Map.of());
            var report = nativePlanPort.autonomousBusiness(scope, query, requestRuntimeAttributes, metadata,
                cancellationCheck, event -> recordLifecyclePhase(requestRuntimeAttributes, metadata,
                    "data_analysis", "OpenCode business analysis", event));
            runtimeGuard.checkCancelled(cancellationCheck);
            return answerFinalizer.finishExecution(NativeBusinessDelivery.finish(report, metadata),
                traces, metadata, observations);
        }
        long plannedAt = System.currentTimeMillis();
        Set<String> plannerCompletedTools = completedWorkflowToolsFromEvents(
            requestRuntimeAttributes,
            completedWorkflowToolsWithTraces(completedWorkflowTools, traces)
        );
        List<String> plannerMandatoryTools = workflowTools.missingMandatoryTools(mandatoryTools, plannerCompletedTools);
        boolean plannerRequiresToolBeforeFinal = !plannerMandatoryTools.isEmpty();
        var stageReview = com.chatchat.agents.runtime.stage.AgentStageReview.current();
        var stagePlanningRequest = new AgentPlanningRequest(
            planningBudget, query, systemPrompt, plannerVisibleTools, observations, documentIds,
            documentTags, plannerMandatoryTools, plannerRequiresToolBeforeFinal,
            requireDocumentWebVerification, documentSearchTool,
            verificationWebSearchTool, RuntimeFunctionCallingPolicy.planningAttributes(requestRuntimeAttributes, plannerVisibleTools, mandatoryTools, plannerCompletedTools, authoritativeWorkflowDag, requireDocumentWebVerification, workflowTools, toolRegistry),
            new AgentPlanningRequest.PlanEnhancementContext(
                new KernelDataScope(tenantId, userId, requestId, conversationId,
                    stringValue(requestRuntimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE)), null, Map.of()),
                stringValue(modelConfiguration.get("selectedModel")),
                () -> runtimeGuard.remainingTimeMs(requestRuntimeAttributes), cancellationCheck,
                progress -> {
                    if ("CODING_TRACE".equals(progress.get("eventKind"))) {
                        runResultAdapter.recordRuntimeObservation(requestRuntimeAttributes, AGENT_RUN_ID_ATTRIBUTE,
                            "Native planning progress", "agent_lifecycle", progress);
                    } else {
                        recordLifecyclePhase(requestRuntimeAttributes, metadata, "plan_enhancement",
                            "Planning node status", progress);
                    }
                }));
        PlannerExecutionResult plannerResult = com.chatchat.agents.runtime.stage.AgentStageReview.checkpoint(
            stageReview, com.chatchat.agents.runtime.stage.AgentStageReview.Stage.PLAN,
            PlannerExecutionResult.class, () -> planner.plan(stagePlanningRequest), outcome -> {
                    var selected = outcome.decision();
                    if (!Boolean.TRUE.equals(selected.executionPlan().get("interpretationPlanValid"))) return null;
                    var interpretation = selected.interpretationPlan();
                    if (interpretation == null) return "已校验执行计划及模板执行回执。";
                    var steps = interpretation.steps().stream().map(planStep -> {
                        if (planStep.finalAnswerAction()) return "整理证据并交付回答";
                        var tool = planStep.mcpToolAction() ? toolMetadataOrNull(planStep.toolName()) : null;
                        return tool != null && tool.getTitle() != null && !tool.getTitle().isBlank()
                            ? tool.getTitle() : "执行计划中的授权步骤";
                    }).toList();
                    return "**已校验的执行步骤**\n\n- " + String.join("\n- ", steps);
                });
        metadata.put("analysisPlanningNodes", plannerResult.graphNodes());
        AgentDecision decision = plannerResult.decision();
        Map<String, Object> planningAudit = new LinkedHashMap<>();
        decision.executionPlan().forEach((key, value) -> {
            if (key.startsWith("plannerEnhancement") || "plannerGenerationMode".equals(key)) {
                planningAudit.put(key, value);
            }
        });
        metadata.putAll(planningAudit);
        if (decision.interpretationPlan() != null
            && decision.interpretationPlan().executionPolicy() != null) {
            metadata.put("modelDeclaredLatencyBudgetMs",
                decision.interpretationPlan().executionPolicy().latencyBudgetMs());
            metadata.put("modelDeclaredLatencyBudgetAdvisory", true);
            metadata.put("remainingTimeMs", runtimeGuard.remainingTimeMs(requestRuntimeAttributes));
        }
        metadata.put("taskContract", plannerResult.taskContract());
        metadata.put("taskContractVersion", plannerResult.taskContract().contractVersion());
        metadata.put("taskType", plannerResult.taskContract().taskType());
        metadata.put("evidenceRequirement",
            plannerResult.taskContract().evidenceRequirement().name());
        if (decision.executionPlan() != null
            && decision.executionPlan().get("artifactContract") instanceof Map<?, ?> artifactContract) {
            metadata.put("artifactContract", new LinkedHashMap<>(artifactContract));
        }
        RuntimeAnswerCandidate plannerCandidate = plannerResult.candidateAnswer();
        if (plannerCandidate != null) {
            plannerCandidate = plannerCandidate.transition(
                RuntimeAnswerCandidate.Status.VALIDATED,
                metadataOf(
                    "contentPresent", !plannerCandidate.content().isBlank(),
                    "planValidityIndependent", true
                )
            );
            metadata.put("answerCandidate", plannerCandidate);
            metadata.put("answerCandidateContractVersion", plannerCandidate.contractVersion());
            metadata.put("answerOrigin", plannerCandidate.source());
            metadata.put("answerGenerationType", plannerCandidate.type());
            metadata.put("answerLifecycleStatus", plannerCandidate.status().name());
            metadata.put("protectedCandidateAnswer", true);
            metadata.put("plannerCandidateAnswerPreserved", true);
        }
        runtimeGuard.checkCancelled(cancellationCheck);
        String plannedToolName = toolNames.normalizeToolName(decision.toolName(), decision.arguments(), tools);
        metadata.put("steps", step);
        Map<String, Object> plannerStep = new LinkedHashMap<>();
        plannerStep.put("step", step);
        plannerStep.put("action", decision.action());
        plannerStep.put("toolName", stringValue(decision.toolName()));
        plannerStep.put("resolvedToolName", plannedToolName);
        plannerStep.put("reason", stringValue(decision.reason()));
        plannerStep.put("executionPlan", decision.executionPlan());
        plannerStep.put("answerPreview", preview(decision.answer()));
        plannerStep.put("plannedAt", plannedAt);
        plannerStep.put("observationCount", observations.size());
        plannerSteps.add(plannerStep);
        runResultAdapter.recordRuntimeStep(requestRuntimeAttributes, AGENT_RUN_ID_ATTRIBUTE, plannerStep);
        var planningEvent = metadataOf(
                "step", step,
                "action", decision.action(),
                "toolName", stringValue(decision.toolName()),
                "resolvedToolName", plannedToolName,
                "plannerProtocol", decision.executionPlan() == null ? null : decision.executionPlan().get("plannerProtocol"),
                "eventKind", "DAG_VALIDATION",
                "eventState", Boolean.TRUE.equals(decision.executionPlan().get("interpretationPlanValid")) ? "PASSED" : "FAILED"
        );
        planningEvent.putAll(planningAudit);
        if ("FAILED".equals(planningEvent.get("eventState"))) {
            for (String key : List.of("interpretationPlanIssues", "interpretationPlanRuntimeIssues")) {
                Object issues = decision.executionPlan().get(key);
                if (issues instanceof List<?> list && !list.isEmpty()) planningEvent.put(key, list);
            }
        }
        recordLifecyclePhase(requestRuntimeAttributes, metadata, "plan_generation",
            AgentLifecyclePresentationPolicy.planGenerationContent(decision), planningEvent);

        if ("JAVA".equals(planningAudit.get("plannerEnhancementExecutionOwner"))) {
            var scope = new KernelDataScope(tenantId, userId, requestId, conversationId,
                stringValue(requestRuntimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE)), null, Map.of());
            var report = nativePlanPort.analyzeJavaExecution(scope,
                stringValue(planningAudit.get("plannerEnhancementTaskId")), query, requestRuntimeAttributes, metadata,
                cancellationCheck, event -> recordLifecyclePhase(requestRuntimeAttributes, metadata,
                    "data_analysis", "Native data analysis", event));
            try {
                runtimeGuard.checkCancelled(cancellationCheck);
            } catch (AgentDeadlineExceededException elapsed) {
                if (!(governedDeadline instanceof java.time.Instant)) throw elapsed;
                // Native has already returned its stop/partial-delivery receipt. Preserve it for closeout.
            }
            var row = report.get("results") instanceof List<?> rows && rows.size() == 1
                && rows.get(0) instanceof Map<?, ?> result ? result : Map.of();
            String markdown = stringValue(row.get("reportMarkdown"));
            if ((markdown == null || markdown.isBlank()) && report.get("visualReport") instanceof Map<?, ?> visual
                    && visual.get("htmlReport") instanceof Map<?, ?>) {
                String title = stringValue(visual.get("title"));
                markdown = title == null || title.isBlank() ? "Analysis report" : title;
            }
            boolean settled = Boolean.TRUE.equals(report.get("terminal"))
                && !Boolean.TRUE.equals(report.get("reconciliationRequired"))
                && !Boolean.TRUE.equals(report.get("cancellationRequested"));
            boolean fileDeliveryCompleted = settled && "COMPLETED".equals(report.get("status"))
                && Boolean.TRUE.equals(report.get("fileDeliveryCompleted"));
            if (fileDeliveryCompleted && (markdown == null || markdown.isBlank()))
                markdown = "成果已归档，可在任务的「交付产物」中预览或下载。";
            boolean verifiedBasicReport = settled && report.get("basicReportReceipt") instanceof Map<?, ?>
                && "PASSED".equals(report.get("reportDeliveryStatus"));
            boolean archivedMarkdown = settled && Boolean.TRUE.equals(report.get("archivedMarkdownReport"));
            boolean nativeFinalAnswer = settled && report.get("nativeFinalAnswer") instanceof String text && !text.isBlank();
            boolean deliverable = archivedMarkdown || nativeFinalAnswer || "COMPLETED".equals(report.get("status"))
                || settled && "PARTIAL".equals(report.get("status")) || verifiedBasicReport;
            if (report.get("taskId") != null) {
                metadata.put("nativeAnalysisTaskId", report.get("taskId"));
                metadata.put("nativeAnalysisSettled", settled);
            }
            if (report.get("status") != null) metadata.put("nativeAnalysisStatus", report.get("status"));
            if (report.get("reasonCode") != null) metadata.put("nativeAnalysisReason", report.get("reasonCode"));
            if (report.get("analysisDeadlineAt") != null) metadata.put("analysisDeadlineAt", report.get("analysisDeadlineAt"));
            if (report.get("formalArtifactDeliveryStatus") != null)
                metadata.put("nativeArchiveStatus", report.get("formalArtifactDeliveryStatus"));
            if (report.get("artifacts") instanceof List<?> artifacts) metadata.put("nativeArtifactCount", artifacts.size());
            if (settled && report.get("deliveredRows") instanceof Number verifiedRows && verifiedRows.longValue() > 0
                && !metadata.containsKey("dataSupply")) {
                metadata.put("dataSupply", Map.of("schemaVersion",
                    com.chatchat.agents.orchestration.analysis.dataset.DataSupplyStatus.VERSION, "businessDataAvailable", true,
                    "rowCount", verifiedRows.longValue(), "deliveryComplete", Boolean.TRUE.equals(metadata.get("javaTemplateDataComplete"))));
            }
            if (settled && report.get("archivedExecutionOutput") instanceof String output && !output.isBlank()) {
                if (report.get("visualReport") instanceof Map<?, ?> visual) metadata.put("visualReport", visual);
                return finishArchivedExecution(output, traces, metadata);
            }
            if (markdown == null || markdown.isBlank() || !deliverable) {
                metadata.put("executionStatus", "FAILED");
                metadata.put("analysisGraphStatus", "FAILED");
                metadata.put("analysisSynthesisBlocked", true);
                metadata.put("interpretationPlanFinalResultProduced", false);
                metadata.put("stopReason", "DEADLINE_EXCEEDED".equals(report.get("reasonCode"))
                    ? "analysis_timeout" : "native_analysis_delivery_failed");
                return answerFinalizer.finishExecution("Analysis report delivery failed.", traces, metadata, observations);
            }
            metadata.put("orchestrationExecutionMode", "JAVA_TEMPLATE_EXECUTION");
            metadata.put("interpretationPlanFinalResultProduced", true);
            metadata.put("analysisGraphStatus", "COMPLETED");
            metadata.put("codingOwnedReportEvidenceReferences", row.get("evidenceReferences"));
            if (report.containsKey("runtimeSnapshotCitations"))
                metadata.put("runtimeSnapshotCitations", report.get("runtimeSnapshotCitations"));
            metadata.put("analysisResultDatasetReference", report.get("datasetReference"));
            if ("DEADLINE_EXCEEDED".equals(report.get("reasonCode"))) {
                markdown = "本次分析已达到执行时间上限。以下为已保存的阶段性报告。\n\n" + markdown;
            }
            metadata.put("analyticalReport", markdown);
            var contract = com.chatchat.agents.orchestration.analysis.model.AnalysisReportContract.modelReport(markdown, 0, 0, 1);
            metadata.put("analysisReportContract", contract.toMap());
            if (report.containsKey("visualReport")) metadata.put("visualReport", report.get("visualReport"));
            if (fileDeliveryCompleted || settled && "COMPLETED".equals(report.get("status"))
                    && Boolean.TRUE.equals(report.get("consoleDeliveryCompleted"))) {
                metadata.put("executionStatus", "SUCCESS");
            } else if (archivedMarkdown || nativeFinalAnswer || verifiedBasicReport || "PARTIAL".equals(report.get("status"))) {
                metadata.put("executionStatus", "PARTIAL_SUCCESS");
                metadata.put("stopReason", archivedMarkdown ? "archived_markdown_recovered"
                    : nativeFinalAnswer ? "native_final_answer_recovered"
                    : verifiedBasicReport ? "verified_basic_report_recovered" : "partial_native_report_recovered");
            } else if (!Boolean.TRUE.equals(metadata.get("javaTemplateDataAvailable"))) {
                metadata.put("executionStatus", "FAILED");
                metadata.put("stopReason", "template_data_unavailable");
            } else {
                metadata.put("executionStatus", "COMPLETE".equals(row.get("analysisStatus"))
                    && Boolean.TRUE.equals(metadata.get("javaTemplateDataComplete")) ? "SUCCESS" : "PARTIAL_SUCCESS");
            }
            return answerFinalizer.finishExecution(markdown, traces, metadata, observations);
        }
        metadata.put("orchestrationExecutionMode", "INTERPRETATION_GRAPH_ONLY");
        if (decision.interpretationPlan() == null
            || !Boolean.TRUE.equals(decision.executionPlan().get("interpretationPlanValid"))) {
            var failure = AgentLifecyclePresentationPolicy.planFailure(
                stringValue(planningAudit.get("plannerEnhancementStatus")));
            metadata.put("executionStatus", failure.outcome().publicStatus());
            metadata.put("planningAdmissionFailed", true);
            if ("NO_AUTHORIZED_DATA_PATH".equals(decision.reason()) || "TEMPLATE_INFO_SCOPE_CONFLICT".equals(decision.reason())) {
                String message = String.join(" ", stringList(decision.executionPlan().get("interpretationPlanRuntimeIssues")));
                metadata.put("executionStatus","FAILED");
                metadata.put("errorCode",decision.reason());
                metadata.put("errorMessage",message);
                metadata.put("failureStage","PLAN_VALIDATION");
                metadata.put("stopReason","business_not_executed");
                metadata.put("fatalExecutionBlocked",true);
                return answerFinalizer.finishExecution(message,traces,metadata,observations);
            }
            metadata.put("analysisGraphStatus", "FAILED");
            metadata.put("stopReason", failure.outcome().reason());
            metadata.put("interpretationPlanFinalResultProduced", false);
            metadata.remove("analyticalReport");
            return answerFinalizer.finishExecution(failure.message(), traces, metadata, observations);
        }
        requireRuntimePlanExecutionAuthority(planningAudit);
        if (Boolean.TRUE.equals(planningAudit.get("plannerEnhancementInputOnly"))) {
            if (decision.interpretationPlan().plan().steps().stream().anyMatch(InterpretationPlan.Step::mcpToolAction))
                throw new IllegalStateException("Input-only plan cannot acquire external data");
        }
        if ((Boolean.TRUE.equals(planningAudit.get("plannerEnhancementContextAnswer"))
                || Boolean.TRUE.equals(planningAudit.get("plannerEnhancementInputOnly")))
                && plannerCompletedTools.isEmpty() && traces.isEmpty()) {
            metadata.put("contextAnswerHandoff", true);
            metadata.put("stopReason", "context_answer_handoff");
            return answerFinalizer.finishExecution("", traces, metadata, observations);
        }
        if (Boolean.TRUE.equals(decision.executionPlan().get("runtimeAssembledWorkflow"))) {
            requestRuntimeAttributes.put("runtimeAssembledWorkflow", true);
            if (Boolean.TRUE.equals(planningAudit.get("plannerEnhancementTemplateInfoOnly")))
                requestRuntimeAttributes.put("plannerEnhancementInputOnly", true);
            var assetKeywords = stringList(decision.executionPlan().get("plannerEnhancementAssetSearchKeywords"));
            if (!assetKeywords.isEmpty()) requestRuntimeAttributes.put("plannerEnhancementAssetSearchKeywords", assetKeywords);
        }
        if (Boolean.TRUE.equals(decision.executionPlan().get("lightweightDataRequests"))) {
            requestRuntimeAttributes.remove("authoritativeWorkflowDag");
            if (!authoritativeWorkflowDag.isEmpty()) {
                requestRuntimeAttributes.put("mcpExecutionWorkflowDag", authoritativeWorkflowDag);
            }
            requestRuntimeAttributes.remove("authoritativeWorkflowTaskId");
        }
        return executeInterpretationPlanPipeline(
            decision.interpretationPlan(), activeChatModel, query, systemPrompt,
            tenantId, requestId, conversationId, userId, tools,
            workflowStateTracker.attributesWithCompletedTools(requestRuntimeAttributes, completedWorkflowTools),
            traces, observations, metadata, documentIds, documentTags,
            webSearchResultLimit, maxToolCalls, cancellationCheck);
    }

    /**
     * Bound customer-service agents repeatedly need the same transport DAG. Semantic template
     * admission and report analysis still use the model; only the invariant transport planning
     * call is removed from the critical path.
     */
    InterpretationPlan deterministicBoundTemplatePlan(String query, List<String> plannerVisibleTools) {
        return new com.chatchat.agents.runtime.plan.template.PublishedDataAcquisitionPlanner(toolRegistry)
            .compile(query, plannerVisibleTools, List.of());
    }

    static void requireRuntimePlanExecutionAuthority(Map<String, Object> planningAudit) {
        if ("CLINE".equals(planningAudit.get("plannerEnhancementExecutionOwner"))) {
            if (InterpretationPlanEnhancementPort.EXECUTION_TURN_COMPLETED.equals(planningAudit.get("plannerEnhancementNativeStage")))
                throw new IllegalStateException("CLINE_NATIVE_EXECUTION_DELIVERY_PENDING");
            throw new IllegalStateException("CLINE_NATIVE_EXECUTION_HANDOFF_REQUIRED");
        }
    }

    private AgentOrchestrator.AgentExecutionResult executeInterpretationPlanPipeline(InterpretationPlan plan,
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
        metadata.put("orchestrationExecutionMode", "INTERPRETATION_GRAPH_ONLY");
        InterpretationAnalysisSession session = new InterpretationAnalysisSession(this,
            plan, activeChatModel, query, systemPrompt, tenantId, requestId, conversationId, userId, tools, runtimeAttributes, traces, observations, metadata, documentIds, documentTags, webSearchResultLimit, maxToolCalls, cancellationCheck);
        new InterpretationAnalysisGraph().execute(session::execute, metadata);
        return java.util.Objects.requireNonNull(session.completion, "Analysis graph did not produce a terminal result");
    }

    AgentOrchestrator.AgentExecutionResult rejectPlanExceedingRequestBudget(
        InterpretationPlan plan, Map<String, Object> attributes, List<InteractionToolTrace> traces,
        Map<String, Object> metadata, List<String> observations) {
        long tools = plan.steps().stream().filter(InterpretationPlan.Step::mcpToolAction).count();
        boolean toolLimit = tools > Math.max(0, runtimeGuard.maxToolCalls(attributes) - traces.size());
        boolean stepLimit = attributes.containsKey(AGENT_MAX_STEPS_ATTRIBUTE)
            && plan.steps().size() > runtimeGuard.maxSteps(attributes);
        if (!toolLimit && !stepLimit) return null;
        metadata.put("planningAdmissionFailed", true);
        metadata.put("analysisGraphStatus", "FAILED");
        metadata.put("toolBudgetExceeded", toolLimit);
        metadata.put("stepBudgetExceeded", stepLimit);
        metadata.put("stopReason", toolLimit ? "tool_budget_exceeded" : "step_budget_exceeded");
        metadata.put("interpretationPlanFinalResultProduced", false);
        metadata.remove("analyticalReport");
        return answerFinalizer.finishExecution("执行计划超过本次请求的步骤或工具调用预算，已停止执行。",
            traces, metadata, observations);
    }

    String terminalSynthesisStage(boolean usablePartialAnalysis, boolean duplicateSuppressed,
                                  boolean mandatoryWorkflowRecovered) {
        if (usablePartialAnalysis) return "completed_with_limitations";
        if (mandatoryWorkflowRecovered) return "mandatory_workflow_completed";
        if (duplicateSuppressed) return "duplicate_tool_plan_suppressed";
        return "attempts_exhausted";
    }

    AgentOrchestrator.AgentExecutionResult finishInterpretationPlanWorkflowBlockedIfPending(
        List<InteractionToolTrace> traces,
        Map<String, Object> metadata,
        List<String> observations,
        String stopReason,
        String reason
    ) {
        if (metadata == null || !Boolean.TRUE.equals(metadata.get("interpretationPlanWorkflowBlocked"))) {
            return null;
        }
        List<String> missingTools = metadataStringList(metadata, "interpretationPlanWorkflowMissingTools");
        List<String> missingStepIds = metadataStringList(metadata, "interpretationPlanWorkflowMissingPlanStepIds");
        if (!missingTools.isEmpty()) {
            Set<String> successfullyCompletedTools = traces == null
                ? Set.of()
                : traces.stream()
                    .filter(Objects::nonNull)
                    .filter(InteractionToolTrace::isSuccess)
                    .map(InteractionToolTrace::getToolName)
                    .filter(tool -> tool != null && !tool.isBlank())
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            List<String> unresolvedTools = workflowTools.missingMandatoryTools(
                missingTools,
                successfullyCompletedTools
            );
            if (unresolvedTools.size() != missingTools.size()) {
                metadata.put("interpretationPlanWorkflowMissingTools", unresolvedTools);
                metadata.put("interpretationPlanWorkflowReconciledFromTerminalEvents", true);
                observations.add("InterpretationPlan workflow guard reconciled later successful tool observations. Remaining tools: "
                    + unresolvedTools + ".");
                missingTools = unresolvedTools;
            }
        }
        if (missingTools.isEmpty() && missingStepIds.isEmpty()) {
            metadata.put("interpretationPlanWorkflowBlocked", false);
            metadata.put("interpretationPlanWorkflowResolvedAfterFallback", true);
            return null;
        }
        if (missingTools.isEmpty()
            && Boolean.TRUE.equals(metadata.get("interpretationPlanUsableEvidenceForLimitedSynthesis"))) {
            metadata.put("interpretationPlanWorkflowBlocked", false);
            metadata.put("interpretationPlanWorkflowLimitedSynthesis", true);
            metadata.put("interpretationPlanWorkflowResolvedWithUsableEvidence", true);
            metadata.put("mandatoryWorkflowBlocked", false);
            metadata.put("mandatoryWorkflowPending", false);
            observations.add("InterpretationPlan retained usable evidence and will synthesize a limited report."
                + " Unfinished non-mandatory plan steps: " + missingStepIds + ".");
            return null;
        }
        metadata.put("stopReason", stopReason);
        metadata.put("fatalExecutionBlocked", true);
        metadata.put("mandatoryWorkflowBlocked", true);
        metadata.put("mandatoryWorkflowCompleted", false);
        metadata.put("mandatoryWorkflowPending", true);
        metadata.put("errorCode", "PLAN_INVALID_REQUIRED_STEP_NOT_EXECUTED");
        metadata.put("errorMessage", "PLAN_INVALID_REQUIRED_STEP_NOT_EXECUTED: " + reason
            + " Missing tools: " + missingTools
            + "; missing plan steps: " + missingStepIds);
        observations.add(reason + " Missing tools: " + missingTools
            + "; missing plan steps: " + missingStepIds);
        String deterministicFailure = "InterpretationPlan workflow is incomplete. final_answer was blocked before all required DAG steps completed."
            + " Missing tools: " + missingTools
            + "; missing plan steps: " + missingStepIds
            + ". Completed tool evidence has been preserved, but this run will not synthesize a final answer from an incomplete workflow.";
        return answerFinalizer.finishExecution(deterministicFailure, traces, metadata, observations);
    }

    AgentOrchestrator.AgentExecutionResult finishSynthesizedInterpretationPlanAnswer(
        ChatModel activeChatModel,
        String query,
        String systemPrompt,
        List<InteractionToolTrace> traces,
        Map<String, Object> metadata,
        List<String> observations,
        String synthesizedAnswer,
        BooleanSupplier cancellationCheck,
        String stopReason
    ) {
        if (Boolean.TRUE.equals(metadata.get("analysisDataAcquisitionBlocked"))) {
            metadata.put("stopReason", "data_acquisition_failed");
            metadata.put("analysisGraphStatus", "FAILED");
            metadata.put("interpretationPlanFinalResultProduced", false);
            return answerFinalizer.finishExecution(synthesizedAnswer, traces, metadata, observations);
        }
        if (com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.active(metadata)) {
            return answerFinalizer.finishExecution("DELIVERED".equals(metadata.get("publicationState"))
                ? synthesizedAnswer : "", traces, metadata, observations);
        }
        String directPublication = com.chatchat.agents.orchestration.analysis.graph.AnalysisFinalizationPolicy
            .directPublicationReason(metadata);
        if (!directPublication.isBlank()) {
            metadata.put("stopReason", stopReason);
            metadata.put("answerReviewSkipped", true);
            metadata.put("answerReviewSkipReason", directPublication);
            return answerFinalizer.finishExecution(synthesizedAnswer, traces, metadata, observations);
        }
        return answerFinalizer.finishProducedAnswer(
            query, traces, metadata, observations, synthesizedAnswer, cancellationCheck, stopReason);
    }

    /**
     * Prevents a final synthesis model from copying an external evidence handle out of chat
     * history or a behavioral system prompt. External document handles are opaque capabilities:
     * only handles present in this execution's persisted tool evidence may be shown as current
     * results. The guard is deliberately protocol-based and contains no domain vocabulary.
     */
    String removeUnsupportedCurrentTurnDocumentReferences(
        String answer,
        InterpretationPlanRuntime.ExecutionResult currentEvidence,
        Map<String, Object> metadata
    ) {
        if (answer == null || answer.isBlank()) {
            return answer;
        }
        Set<String> supported = toolOutputDocumentIds(stringify(currentEvidence));
        Matcher answerIds = TOOL_OUTPUT_DOCUMENT_ID.matcher(answer);
        if (!answerIds.find()) {
            return answer;
        }
        List<String> keptLines = new ArrayList<>();
        int removed = 0;
        for (String line : answer.split("\\R", -1)) {
            Set<String> referenced = toolOutputDocumentIds(line);
            if (!referenced.isEmpty() && !supported.containsAll(referenced)) {
                removed++;
                continue;
            }
            keptLines.add(line);
        }
        if (removed == 0) {
            return answer;
        }
        String guarded = String.join("\n", keptLines).replaceAll("\n{3,}", "\n\n").trim();
        if (metadata != null) {
            metadata.put("unsupportedCurrentTurnDocumentReferencesRemoved", removed);
            metadata.put("currentTurnDocumentReferenceGuardApplied", true);
        }
        log.warn("Removed unsupported external evidence references from final synthesis: count={}", removed);
        return guarded;
    }

    private Set<String> toolOutputDocumentIds(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        Matcher matcher = TOOL_OUTPUT_DOCUMENT_ID.matcher(text);
        while (matcher.find()) {
            ids.add(matcher.group());
        }
        return Set.copyOf(ids);
    }

    private boolean hasBatchExecutionTrace(List<InteractionToolTrace> traces) {
        return traces != null && traces.stream().anyMatch(trace ->
            trace != null
                && trace.getRuntimeMetadata() != null
                && Boolean.TRUE.equals(trace.getRuntimeMetadata().get("batchExecution")));
    }

    void checkCancelledUnlessBatchEvidence(
        BooleanSupplier cancellationCheck,
        InterpretationPlanRuntime.ExecutionResult result,
        Map<String, Object> metadata
    ) {
        try {
            runtimeGuard.checkCancelled(cancellationCheck);
        } catch (CancellationException ex) {
            String message = firstNonBlank(ex.getMessage(), "");
            if (!hasBatchExecutionResult(result)
                || (!(ex instanceof AgentDeadlineExceededException)
                    && !message.toLowerCase(Locale.ROOT).contains("timed out"))) {
                throw ex;
            }
            metadata.put("stopReason", "time_budget_exhausted");
            metadata.put("executionStatus",
                DiagnosticRunStateMachine.FailureCode.TIME_BUDGET_EXHAUSTED.wireValue());
            metadata.put("completedEvidencePreservedAfterTimeout", true);
        }
    }

    @SuppressWarnings("unchecked")
    void recordMandatoryWorkflowCompletion(List<InteractionToolTrace> traces,
                                                   Map<String, Object> metadata,
                                                   Map<String, Object> runtimeAttributes) {
        if (metadata == null || !Boolean.TRUE.equals(metadata.get("runtimeEnforcedMcpWorkflow"))) {
            if (!Boolean.TRUE.equals(metadata == null ? null : metadata.get("mandatoryToolCall"))) {
                return;
            }
        }
        Object mandatoryToolsValue = metadata.get("mandatoryTools");
        if (!(mandatoryToolsValue instanceof List<?> rawMandatoryTools)) {
            return;
        }
        List<String> mandatoryTools = rawMandatoryTools.stream()
            .map(String::valueOf)
            .filter(tool -> tool != null && !tool.isBlank())
            .toList();
        Set<String> eventCompletedTools = completedWorkflowToolsFromEvents(
            runtimeAttributes,
            completedWorkflowToolsWithTraces(Set.of(), traces)
        );
        var verified=new LinkedHashSet<>(eventCompletedTools);
        verified.addAll(metadataStringList(metadata,"verifiedWorkflowCoverage"));
        List<String> missingMandatoryTools = workflowTools.missingMandatoryTools(mandatoryTools,verified);
        metadata.put("missingMandatoryTools", missingMandatoryTools);
        metadata.put("mandatoryWorkflowCompleted", missingMandatoryTools.isEmpty());
        metadata.put("mandatoryWorkflowPending", !missingMandatoryTools.isEmpty());
    }

    AgentOrchestrator.AgentExecutionResult finishMandatoryWorkflowBlockedIfPending(ChatModel activeChatModel,
                                                                         String query,
                                                                         String systemPrompt,
                                                                         List<InteractionToolTrace> traces,
                                                                         Map<String, Object> metadata,
                                                                         List<String> observations,
                                                                         Map<String, Object> runtimeAttributes,
                                                                         BooleanSupplier cancellationCheck,
                                                                         String stopReason,
                                                                         String reason) {
        List<String> mandatoryTools = metadataStringList(metadata, "mandatoryTools");
        if (mandatoryTools.isEmpty()) {
            return null;
        }
        Set<String> completedTools = completedWorkflowToolsFromEvents(
            runtimeAttributes,
            workflowStateTracker.completedToolsFromTraces(traces)
        );
        List<String> missingMandatoryTools = workflowTools.missingMandatoryTools(mandatoryTools, completedTools);
        if (missingMandatoryTools.isEmpty()) {
            metadata.put("missingMandatoryTools", List.of());
            metadata.put("mandatoryWorkflowCompleted", true);
            metadata.put("mandatoryWorkflowPending", false);
            return null;
        }
        metadata.put("stopReason", stopReason);
        metadata.put("mandatoryWorkflowBlocked", true);
        metadata.put("fatalExecutionBlocked", true);
        List<String> failedMandatoryTools = missingMandatoryTools.stream()
            .filter(tool -> workflowTools.hasToolTrace(traces, tool))
            .toList();
        List<String> pendingMandatoryTools = missingMandatoryTools.stream()
            .filter(tool -> !workflowTools.hasToolTrace(traces, tool))
            .filter(tool -> workflowTools.hasAnyToolTrace(traces, tool))
            .toList();
        List<String> unattemptedMandatoryTools = missingMandatoryTools.stream()
            .filter(tool -> !workflowTools.hasAnyToolTrace(traces, tool))
            .toList();
        String workflowErrorCode = !failedMandatoryTools.isEmpty()
            ? "MANDATORY_TOOL_EXECUTION_FAILED"
            : (!pendingMandatoryTools.isEmpty()
                ? "MANDATORY_TOOL_CONFIRMATION_PENDING"
                : "MANDATORY_TOOL_NOT_SCHEDULED");
        metadata.put("errorCode", workflowErrorCode);
        metadata.put("errorMessage", workflowErrorCode + ": " + reason
            + " Unsuccessful mandatory tools: " + missingMandatoryTools);
        metadata.put("missingMandatoryTools", missingMandatoryTools);
        metadata.put("failedMandatoryTools", failedMandatoryTools);
        metadata.put("pendingMandatoryTools", pendingMandatoryTools);
        metadata.put("unattemptedMandatoryTools", unattemptedMandatoryTools);
        metadata.put("terminalMandatoryTools", failedMandatoryTools);
        Map<String, Object> mandatoryToolStates = new LinkedHashMap<>();
        for (String tool : mandatoryTools) {
            boolean successful = workflowTools.missingMandatoryTools(List.of(tool), completedTools).isEmpty();
            boolean failed = failedMandatoryTools.contains(tool);
            boolean pending = pendingMandatoryTools.contains(tool);
            mandatoryToolStates.put(tool, Map.of(
                "attempted", successful || failed || pending,
                "terminal", successful || failed,
                "successful", successful,
                "evidenceAccepted", successful
            ));
        }
        boolean mandatoryWorkflowTerminal = pendingMandatoryTools.isEmpty()
            && unattemptedMandatoryTools.isEmpty();
        metadata.put("mandatoryToolStates", mandatoryToolStates);
        metadata.put("mandatoryWorkflowTerminal", mandatoryWorkflowTerminal);
        metadata.put("mandatoryWorkflowCompleted", false);
        metadata.put("mandatoryWorkflowPending", !mandatoryWorkflowTerminal);
        observations.add(reason + " Unsuccessful mandatory tools: " + missingMandatoryTools);
        observations.add(workflowErrorCode + ": failed=" + failedMandatoryTools
            + ", pending=" + pendingMandatoryTools
            + ", unattempted=" + unattemptedMandatoryTools + ".");
        metadata.put("failureSummaryRequiresToolCompletionContext", true);
        metadata.put("deterministicMandatoryWorkflowFailure", true);
        String workflowContractError = stringValue(metadata.get("mandatoryWorkflowContractError"));
        if (workflowContractError != null && !workflowContractError.isBlank()) {
            String contractCode = stringValue(metadata.get("mandatoryWorkflowContractCode"));
            String contractFailure = "必需数据工作流未执行：MCP 运行时合同无效："
                + (contractCode == null ? "" : contractCode + "：") + workflowContractError;
            return answerFinalizer.finishExecution(contractFailure, traces, metadata, observations);
        }
        List<String> failureParts = new ArrayList<>();
        if (!failedMandatoryTools.isEmpty()) {
            failureParts.add("必需数据获取步骤已执行但失败");
        }
        if (!pendingMandatoryTools.isEmpty()) {
            failureParts.add("必需数据获取步骤正在等待确认");
        }
        if (!unattemptedMandatoryTools.isEmpty()) {
            failureParts.add("必需数据获取步骤尚未执行；前置节点失败或覆盖校验未通过");
        }
        String deterministicFailure = String.join("；", failureParts)
            + "。本次工作流未满足必需证据条件。"
            + " 已完成的工具证据和失败原因均已保留，可在修复失败节点后继续诊断。";
        return answerFinalizer.finishExecution(deterministicFailure, traces, metadata, observations);
    }

    RetrievalEvidenceContext templateRetrievalEvidenceContext(
        String userQuery,
        Map<Integer, InterpretationPlanRuntime.StepExecution> completed
    ) {
        Map<Integer, Object> outputs = new LinkedHashMap<>();
        if (completed != null) {
            completed.forEach((stepId, execution) -> {
                if (stepId != null && execution != null && execution.success() && execution.output() != null) {
                    outputs.put(stepId, execution.output());
                }
            });
        }
        return new RetrievalEvidenceContext(userQuery, outputs);
    }

    Map<String, Object> enrichPlanSearchInput(String query,
            InterpretationPlanRuntime.StepInputEnrichmentRequest request, KernelDataScope scope,
            String modelName, BooleanSupplier cancelled) {
        if (!request.templatesNeedingParameters().isEmpty()) {
            return extractTemplateParameters(query, request, scope, modelName, cancelled);
        }
        String tool = request.step() == null ? null : request.step().toolName();
        var metadata = toolMetadataOrNull(tool);
        if (TemplateWorkflowMetadata.fixedScope(metadata).isPresent()
                && !"asset".equals(request.input().get("stage"))) {
            return new LinkedHashMap<>(request.input());
        }
        if ("AUTHORIZED_CATALOG".equals(request.input().get("catalogMode"))) {
            var filters = asMap(request.input().get("filters"));
            boolean identityBound = !stringList(filters.get("assetIds")).isEmpty();
            if (identityBound || request.input().containsKey("templateIds")) {
                return new LinkedHashMap<>(request.input());
            }
            boolean asset = ClineSearchInput.assetSearch(tool, metadata, request.input());
            boolean hasTerms = !stringList(filters.get("queryTerms")).isEmpty()
                || !stringList(request.input().get("queryTerms")).isEmpty();
            if (!asset || hasTerms) return new LinkedHashMap<>(request.input());
            var execution = request.executionRequest();
            var attributes = execution == null || execution.attributes() == null
                ? Map.<String, Object>of() : execution.attributes();
            Object original = attributes.get("originalUserQuery");
            if (original instanceof String question && !question.isBlank()) query = question;
            var interpretedTerms = stringList(attributes.get("plannerEnhancementAssetSearchKeywords"));
            if (!interpretedTerms.isEmpty()) {
                return ClineSearchInput.apply(tool, metadata, request.input(), Map.of("queryTerms",
                    interpretedTerms.stream().limit(ClineSearchInput.maximumTerms(metadata)).toList()), query);
            }
        }
        return searchInput(tool, request.input(), query, scope, modelName,
            request.step() == null ? 0 : request.step().id(), cancelled);
    }

    private Map<String, Object> extractTemplateParameters(String query,
            InterpretationPlanRuntime.StepInputEnrichmentRequest request, KernelDataScope scope,
            String modelName, BooleanSupplier cancelled) {
        runtimeGuard.checkCancelled(cancelled);
        if (clineTemplateParameters == null) return Map.of();
        var execution = request.executionRequest();
        Object original = execution == null || execution.attributes() == null
            ? null : execution.attributes().get("originalUserQuery");
        String question = original instanceof String text && !text.isBlank() ? text : query;
        try {
            var proposals = clineTemplateParameters.propose(proposalProgressScope(scope), modelName, request.step().id(), question,
                request.templatesNeedingParameters(), ClineTemplateParameterPort.Selection.ALL_PUBLISHED, cancelled);
            var result = new LinkedHashMap<String, Object>();
            var templateIds = request.templatesNeedingParameters().stream().map(template -> template.get("templateId")).toList();
            for (var proposal : proposals) {
                String id = stringValue(proposal.get("template_id"));
                if (id == null || !templateIds.contains(id) || result.putIfAbsent(id, proposal) != null)
                    return Map.of();
            }
            if (!result.isEmpty()) {
                var lines = request.templatesNeedingParameters().stream().filter(template -> result.containsKey(template.get("templateId")))
                    .map(template -> {
                        String title = Objects.toString(firstObject(template, "title", "name", "templateId"), "");
                        var proposal = asMap(result.get(template.get("templateId")));
                        var names = asMap(proposal.get("arguments")).keySet();
                        var missing = stringList(proposal.get("unresolved_parameters"));
                        String fields = names.isEmpty() ? "暂无可用参数" : "已提取 " + String.join("、", names);
                        return title + "：" + fields + (missing.isEmpty() ? "" : "，缺少 " + String.join("、", missing));
                    }).toList();
                publishExploration("template-parameters-" + request.step().id(), "**模板参数提取**\n\n- "
                    + String.join("\n- ", lines));
            }
            return Map.copyOf(result);
        } catch (java.util.concurrent.CancellationException stopped) {
            throw stopped;
        } catch (RuntimeException unavailable) {
            log.info("Template parameter extraction unavailable for step {} ({})",
                request.step().id(), unavailable.getClass().getSimpleName());
            return Map.of();
        }
    }

    private Map<String, Object> searchInput(String tool, Map<String, Object> input, String query,
            KernelDataScope scope, String modelName, int stepId, BooleanSupplier cancelled) {
        var toolMetadata = toolMetadataOrNull(tool);
        boolean assetSearch = ClineSearchInput.assetSearch(tool, toolMetadata, input);
        boolean knowledgeSearch = !assetSearch && ClineSearchInput.directRetrieval(toolMetadata);
        if ((!ClineSearchInput.applies(tool, toolMetadata, input) && !knowledgeSearch)
                || input.get("cursor") instanceof String cursor && !cursor.isBlank()
                || knowledgeSearch && input.containsKey("operation") && !"search".equals(input.get("operation"))) {
            return new LinkedHashMap<>(input);
        }
        var filters = asMap(input.get("filters"));
        if (Boolean.TRUE.equals(scope.attributes().get("runtimeAssembledWorkflow"))
                && ClineSearchInput.assetSearch(tool, toolMetadata, input)) {
            var terms = stringList(filters.get("queryTerms"));
            if (!terms.isEmpty()) {
                return ClineSearchInput.apply(tool, toolMetadata, input, Map.of("queryTerms",
                    terms.stream().limit(ClineSearchInput.maximumTerms(toolMetadata)).toList()));
            }
        }
        var constraints = new LinkedHashMap<String, Object>();
        for (String name : List.of("assetId", "assetName", "assetType", "database", "schema",
            "tableName", "fieldName", "environment")) {
            Object value = firstObject(filters, name);
            if (value == null) value = input.get(name);
            if (value instanceof String text && text.length() <= 256) constraints.put(name, text);
        }
        var discovery = new LinkedHashMap<>(Map.<String, Object>of("question", Objects.toString(query, ""), "tool", tool,
            "maximumTerms", ClineSearchInput.maximumTerms(toolMetadata),
            "discoveryStage", Objects.toString(input.get("stage"), ""), "requestConstraints", constraints));
        if (knowledgeSearch) {
            discovery.put("retrievalPurpose", "KNOWLEDGE");
            if (ClineSearchInput.supportsFinancialDataDecision(toolMetadata)) {
                discovery.put("includeFinancialDataDecision", true);
            }
            recordLifecyclePhase(scope.attributes(), null, "discovery_search_terms",
                "Cline is preparing knowledge retrieval terms.",
                Map.of("eventKind", "CLINE_DISCOVERY_SEARCH_TERMS", "eventState", "RUNNING",
                    "retrievalPurpose", "KNOWLEDGE", "stepId", stepId));
        }
        Map<String, Object> resolved;
        try {
            if (clineDiscovery == null) throw new IllegalStateException("Cline discovery is not available.");
            var proposal = clineDiscovery.propose(proposalProgressScope(scope), modelName, stepId, ClineDiscoveryPort.Stage.SEARCH_TERMS,
                discovery, cancelled);
            if (assetSearch && ClineSearchInput.hasOnlyUnboundNumericTerms(proposal, constraints)) {
                var correction = new LinkedHashMap<>(discovery);
                correction.put("proposalFeedback", "The previous search terms were only numeric values without a bound "
                    + "asset identity. Propose the registered asset or capability to discover, leaving record values "
                    + "for the parameter stage. Represent each independently requested capability.");
                proposal = clineDiscovery.propose(proposalProgressScope(scope), modelName, stepId, ClineDiscoveryPort.Stage.SEARCH_TERMS,
                    correction, cancelled);
                if (ClineSearchInput.hasOnlyUnboundNumericTerms(proposal, constraints)) {
                    throw new IllegalStateException("CLINE_SEARCH_TERMS_UNAVAILABLE: No catalog capability identified.");
                }
            }
            resolved = ClineSearchInput.apply(tool, toolMetadata, input, proposal, query);
        } catch (java.util.concurrent.CancellationException | SecurityException stopped) {
            throw stopped;
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            if (!knowledgeSearch) throw unavailable;
            runtimeGuard.checkCancelled(cancelled);
            recordLifecyclePhase(scope.attributes(), null, "discovery_search_terms",
                "Cline could not supply usable knowledge retrieval terms.",
                Map.of("eventKind", "CLINE_DISCOVERY_SEARCH_TERMS", "eventState", "FAILED",
                    "retrievalPurpose", "KNOWLEDGE", "stepId", stepId));
            throw new IllegalStateException("CLINE_SEARCH_TERMS_UNAVAILABLE: " + unavailable.getMessage(), unavailable);
        }
        recordLifecyclePhase(scope.attributes(), null, "discovery_search_terms",
            "Cline supplied search terms for Runtime discovery.",
            Map.of("eventKind", "CLINE_DISCOVERY_SEARCH_TERMS", "eventState", "COMPLETED",
                "retrievalPurpose", knowledgeSearch ? "KNOWLEDGE" : "CATALOG", "stepId", stepId));
        var terms = stringList(asMap(resolved.get("filters")).get("queryTerms"));
        if (terms.isEmpty()) terms = stringList(resolved.get("queryTerms"));
        if (terms.isEmpty() && knowledgeSearch && resolved.get("query") instanceof String searchQuery) {
            terms = List.of(searchQuery);
        }
        if (!terms.isEmpty()) {
            publishExploration("search-terms-" + stepId, (knowledgeSearch ? "**知识检索词**" : "**目录检索词**")
                + "\n\n- " + String.join("\n- ", terms));
        }
        return resolved;
    }

    private KernelDataScope proposalProgressScope(KernelDataScope scope) {
        if (scope == null || scope.runId() == null) return scope;
        var attributes = new LinkedHashMap<>(scope.attributes());
        attributes.put(ClineTemplateParameterPort.PROGRESS_OBSERVER, (java.util.function.Consumer<Map<String, Object>>) event -> {
            if (!Boolean.TRUE.equals(event.get("openCode"))) return;
            var progress = new LinkedHashMap<>(event);
            progress.put("nodeType", "DATA_EXPLORATION");
            runResultAdapter.recordRuntimeObservation(scope.attributes(), AGENT_RUN_ID_ATTRIBUTE,
                "OpenCode data exploration", "coding_agent", progress);
        });
        return new KernelDataScope(scope.tenantId(), scope.userId(), scope.requestId(), scope.conversationId(),
            scope.runId(), scope.environment(), attributes);
    }

    private void publishExploration(String section, String text) {
        com.chatchat.agents.runtime.stage.AgentStageReview.publish(
            com.chatchat.agents.runtime.stage.AgentStageReview.current(),
            com.chatchat.agents.runtime.stage.AgentStageReview.Stage.EXPLORE, section, text);
    }

    KernelDataScope planKernelScope(String tenantId, String userId, String requestId,
                                            String conversationId, Map<String, Object> attributes) {
        Map<String, Object> values = attributes == null ? Map.of() : attributes;
        String runId = stringValue(values.get(AGENT_RUN_ID_ATTRIBUTE));
        String environment = stringValue(values.get("agentRuntimeEnvironment"));
        return new KernelDataScope(tenantId, userId, requestId, conversationId, runId, environment, values);
    }

    InterpretationPlanRuntime.ExecutionRequest planExecutionRequest(InterpretationPlan plan,
                                                                            String tenantId,
                                                                            String requestId,
                                                                            String conversationId,
                                                                            String userId,
                                                                            List<String> tools,
                                                                            Map<String, Object> runtimeAttributes) {
        Map<String, Object> executionAttributes = new LinkedHashMap<>(runtimeAttributes == null ? Map.of() : runtimeAttributes);
        executionAttributes.put("requireTemplateParameterProtocol", true);
        executionAttributes.put(InterpretationPlanRuntime.ACQUIRE_BEFORE_PARAMETER_REUSE, true);
        executionAttributes.put("toolRegistryRevision", toolRegistry == null ? 0L : toolRegistry.getRevision());
        Map<String, Long> toolRegistryRevisions = new LinkedHashMap<>();
        if (toolRegistry != null && tools != null) {
            tools.stream().filter(Objects::nonNull).map(String::trim).filter(name -> !name.isEmpty())
                .distinct().forEach(name -> toolRegistryRevisions.put(name, toolRegistry.getToolRevision(name)));
        }
        executionAttributes.put("toolRegistryRevisions", Map.copyOf(toolRegistryRevisions));
        return new InterpretationPlanRuntime.ExecutionRequest(
            plan,
            toolRegistry,
            tools,
            tenantId,
            requestId,
            conversationId,
            userId,
            executionAttributes
        );
    }

    void suspendForDurablePlanExecution(
        InterpretationPlan initialPlan,
        InterpretationPlan currentPlan,
        InterpretationPlanRuntime.ExecutionRequest executionRequest,
        int rewriteCount,
        int maxRewriteTimes,
        List<InterpretationPlanRuntime.ExecutionResult> attemptResults,
        List<Map<String, Object>> evidenceHistory,
        Map<String, Object> runtimeAttributes,
        List<InteractionToolTrace> traces,
        List<String> observations,
        Map<String, Object> metadata
    ) {
        planExecutionBridge.suspend(
            initialPlan, currentPlan, executionRequest, rewriteCount, maxRewriteTimes,
            attemptResults, evidenceHistory, runtimeAttributes, traces, observations, metadata,
            ToolCallFingerprint.forPlan(currentPlan));
    }

    Map<String, Object> workflowAttemptAttributes(Map<String, Object> runtimeAttributes, int attempt) {
        Map<String, Object> attributes = new LinkedHashMap<>(runtimeAttributes == null ? Map.of() : runtimeAttributes);
        attributes.put("workflowExecutionAttempt", Math.max(0, attempt));
        attributes.put("toolResultReviewMaxAttempts", 1);
        return attributes;
    }

    Map<String, Object> workflowAttemptAttributes(Map<String, Object> runtimeAttributes,
                                                          int attempt,
                                                          Object authoritativeWorkflowDag) {
        Map<String, Object> attributes = workflowAttemptAttributes(runtimeAttributes, attempt);
        if (authoritativeWorkflowDag != null) {
            attributes.put("authoritativeWorkflowDag", authoritativeWorkflowDag);
        }
        return attributes;
    }

    Map<String, Object> interpretationPlanInitialAttributes(Map<String, Object> runtimeAttributes,
                                                             List<InteractionToolTrace> traces) {
        Set<String> completedTools = completedWorkflowToolsFromEvents(
            runtimeAttributes,
            workflowStateTracker.completedToolsFromTraces(traces)
        );
        Map<String, Object> attributes = new LinkedHashMap<>(
            workflowStateTracker.attributesWithCompletedWorkflowState(runtimeAttributes, completedTools, traces)
        );
        pinDagGovernanceContract(attributes);
        return attributes;
    }

    private Map<String, Object> runtimeExecutionPolicy(boolean requireToolBeforeFinal) {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("userSelectedToolsMustRun", requireToolBeforeFinal);
        policy.put("modelCanSuggestSkip", false);
        policy.put("finalAnswerRequiresToolCompletion", requireToolBeforeFinal);
        policy.put("factGroundingContractVersion", AgentRuntimeFactGroundingContract.CONTRACT_VERSION);
        return policy;
    }

    private List<Map<String, Object>> requiredToolExecutionContracts(List<String> tools,
                                                                     List<String> userSelectedTools,
                                                                     List<String> workflowMandatoryTools) {
        List<Map<String, Object>> contracts = new ArrayList<>();
        for (RequiredToolExecution execution : requiredToolExecutions(
            tools,
            userSelectedTools,
            workflowMandatoryTools
        )) {
            Map<String, Object> contract = new LinkedHashMap<>();
            contract.put("toolName", execution.toolName());
            contract.put("source", execution.source());
            contract.put("required", execution.required());
            contracts.add(contract);
        }
        return contracts;
    }

    List<RequiredToolExecution> requiredToolExecutions(List<String> tools,
                                                                                          List<String> userSelectedTools,
                                                                                          List<String> workflowMandatoryTools) {
        List<RequiredToolExecution> executions = new ArrayList<>();
        for (String tool : normalizeList(tools)) {
            executions.add(new RequiredToolExecution(
                tool,
                requiredToolSource(tool, userSelectedTools, workflowMandatoryTools),
                true
            ));
        }
        return executions;
    }

    private String requiredToolSource(String tool,
                                      List<String> userSelectedTools,
                                      List<String> workflowMandatoryTools) {
        if (containsSameTool(userSelectedTools, tool)) {
            return "USER_SELECTED";
        }
        if (containsSameTool(workflowMandatoryTools, tool)) {
            return "RUNTIME_WORKFLOW";
        }
        return "RUNTIME_POLICY";
    }

    private boolean containsSameTool(List<String> tools, String expectedTool) {
        if (expectedTool == null || expectedTool.isBlank() || tools == null || tools.isEmpty()) {
            return false;
        }
        for (String tool : tools) {
            if (toolNames.sameToolName(tool, expectedTool)) {
                return true;
            }
        }
        return false;
    }

    String runtimeDagExecutionStatus(InterpretationPlanRuntime.DagDecisionRequest request) {
        List<Integer> succeeded = new ArrayList<>();
        List<Integer> failed = new ArrayList<>();
        List<Integer> partialEvidence = new ArrayList<>();
        if (request != null && request.executions() != null) {
            for (InterpretationPlanRuntime.StepExecution execution : request.executions()) {
                if (execution == null || execution.stepId() == null) {
                    continue;
                }
                if (execution.success()) {
                    succeeded.add(execution.stepId());
                    Map<String, Object> stepMetadata = execution.metadata() == null
                        ? Map.of() : execution.metadata();
                    if (Boolean.TRUE.equals(stepMetadata.get("partialEvidence"))
                        || "INSUFFICIENT".equals(String.valueOf(stepMetadata.get("evidenceSufficiency")))
                        || outputIsTruncated(execution.output())) {
                        partialEvidence.add(execution.stepId());
                    }
                } else {
                    failed.add(execution.stepId());
                }
            }
        }
        return "Authoritative Runtime state: succeededStepIds=" + succeeded
            + ", failedStepIds=" + failed
            + ", partialEvidenceStepIds=" + partialEvidence + ".";
    }

    private boolean outputIsTruncated(Object output) {
        Map<String, Object> root = objectMap(output);
        return Boolean.TRUE.equals(booleanValue(firstObject(root,
            "outputTruncated", "truncated", "isTruncated")));
    }

    InterpretationPlanRuntime.DagDecision dagDecisionFailureFallback(
        InterpretationPlanRuntime.DagDecisionRequest request,
        RuntimeException failure
    ) {
        if (request != null && request.remainingStepIds() != null
            && request.remainingStepIds().size() == 1 && request.plan() != null
            && request.plan().plan() != null && request.plan().plan().steps() != null) {
            Integer remainingStepId = request.remainingStepIds().iterator().next();
            InterpretationPlan.Step remainingStep = request.plan().plan().steps().stream()
                .filter(step -> step != null && Objects.equals(step.id(), remainingStepId))
                .findFirst()
                .orElse(null);
            boolean dependenciesCompleted = remainingStep != null
                && (remainingStep.dependsOn() == null
                    || (request.completedStepIds() != null
                        && request.completedStepIds().containsAll(remainingStep.dependsOn())));
            if (dependenciesCompleted && "final_answer".equalsIgnoreCase(remainingStep.actionType())) {
                return InterpretationPlanRuntime.DagDecision.executeStep(
                    remainingStepId,
                    "DAG controller model failed after all dependencies completed; Runtime selected the sole remaining final_answer step."
                );
            }
        }
        return InterpretationPlanRuntime.DagDecision.abort(
            "DAG controller model failed: "
                + firstNonBlank(failure == null ? null : failure.getMessage(),
                    failure == null ? "unknown error" : failure.getClass().getSimpleName())
        );
    }

    Map<String, Object> dagDecisionOutputSnapshot(Object output) {
        return objectMap(output);
    }

    private Map<String, Object> objectMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return asStringObjectMap(map);
        }
        if (value instanceof String text) {
            return asMap(text);
        }
        if (value == null) {
            return Map.of();
        }
        try {
            return objectMapper.convertValue(value, Map.class);
        } catch (IllegalArgumentException ignored) {
            return Map.of();
        }
    }

    AgentOrchestrator.AgentExecutionResult finishArchivedExecution(String output,
            List<InteractionToolTrace> traces, Map<String, Object> metadata) {
        var reason = Objects.toString(metadata.get("nativeAnalysisReason"), "EXECUTION_FAILED");
        metadata.put("executionStatus", "PARTIAL_SUCCESS");
        metadata.put("analysisGraphStatus", "PARTIAL");
        metadata.put("archivedExecutionOutputDelivered", true);
        metadata.put("stopReason", "DEADLINE_EXCEEDED".equals(reason) ? "analysis_timeout" : "partial_native_output_recovered");
        metadata.put(com.chatchat.common.runtime.capability.WorkflowOutcome.METADATA_KEY,
            new com.chatchat.common.runtime.capability.WorkflowOutcome(
                com.chatchat.common.runtime.capability.WorkflowOutcome.Type.PARTIAL_RESULT, reason, List.of(), List.of(), true));
        return new AgentOrchestrator.AgentExecutionResult(output, List.copyOf(traces), metadata);
    }

    RecordCoverageBundle analyzeClaimAdmissionCoverage(ChatModel activeChatModel, String query,
        InterpretationPlanRuntime.ExecutionResult latest, List<InterpretationPlanRuntime.ExecutionResult> attempts,
        Map<String, Object> runtimeAttributes, Map<String, Object> metadata, BooleanSupplier cancellationCheck) {
        if (metadata != null
            && Boolean.TRUE.equals(metadata.get("selfContainedCurrentTableBrief"))
            && latest != null
            && latest.finalAnswer() != null
            && !latest.finalAnswer().isBlank()) {
            metadata.put(com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.active(metadata) ? "modelAnalysisOutput" : "modelNativeReportDraft", latest.finalAnswer().trim());
            metadata.put("modelNativeHarnessActive", true);
            metadata.put("unifiedAnalysisReportDraftChars", latest.finalAnswer().trim().length());
            metadata.put("analysisCoverageSkipped", true);
            metadata.put("analysisCoverageSkipReason", "SELF_CONTAINED_CURRENT_TABLE_BRIEF");
            return RecordCoverageBundle.empty();
        }
        if (activeChatModel == null || latest == null) return RecordCoverageBundle.empty();
        return buildRecordCoverageBundle(activeChatModel, query, cumulativeEvidenceResult(latest, attempts),
            runtimeAttributes, metadata, cancellationCheck);
    }

    private List<Map<String, Object>> objectMapList(Object value) {
        if (!(value instanceof Iterable<?> values)) {
            return List.of();
        }
        List<Map<String, Object>> records = new ArrayList<>();
        for (Object item : values) {
            Map<String, Object> record = objectMap(item);
            if (!record.isEmpty()) {
                records.add(record);
            }
        }
        return List.copyOf(records);
    }


    String synthesizeInterpretationPlanAnswer(ChatModel activeChatModel, String query,
        InterpretationPlanRuntime.ExecutionResult result, List<InterpretationPlanRuntime.ExecutionResult> attemptResults,
        Map<String, Object> runtimeAttributes, Map<String, Object> metadata,
        BooleanSupplier cancellationCheck, String stage, RecordCoverageBundle precomputedRecordCoverage) {
        InterpretationPlanRuntime.ExecutionResult cumulativeEvidenceResult =
            cumulativeEvidenceResult(result, attemptResults);
        if (metadata != null && hasBatchExecutionResult(cumulativeEvidenceResult)) {
            metadata.put("cumulativeBatchEvidencePresent", true);
        }
        try {
            runtimeGuard.checkCancelled(cancellationCheck);
        } catch (CancellationException ex) {
            if (!hasBatchExecutionResult(cumulativeEvidenceResult)) {
                throw ex;
            }
            metadata.put("stopReason", "time_budget_exhausted");
            metadata.put("executionStatus",
                DiagnosticRunStateMachine.FailureCode.TIME_BUDGET_EXHAUSTED.wireValue());
            metadata.put("interpretationPlanSummaryGenerated", false);
            metadata.put("interpretationPlanSummaryFailure", firstNonBlank(ex.getMessage(), "Agent run timed out"));
            return "";
        }
        if (activeChatModel == null) {
            return result == null ? "" : firstNonBlank(result.finalAnswer(), "");
        }
        RecordCoverageBundle coverageCandidate = precomputedRecordCoverage == null
            ? buildRecordCoverageBundle(activeChatModel, query, cumulativeEvidenceResult,
                runtimeAttributes, metadata, cancellationCheck)
            : precomputedRecordCoverage;
        if (Boolean.TRUE.equals(metadata.get("analysisDataAcquisitionBlocked"))) {
            Map<?, ?> supply = (Map<?, ?>) metadata.get("dataSupply");
            String detail = switch (String.valueOf(supply.get("status"))) {
                case "SELECTION_FAILED" -> "授权数据源或模板未能完成选择。";
                case "PARAMETER_INVALID" -> "模板参数未通过校验。";
                default -> "取数步骤未返回可验证的业务数据。";
            };
            return "分析已停止。"+ detail + "取得授权且可验证的数据后，可重新运行分析。";
        }
        boolean traceReviewRequired = coverageCandidate.returnedRecordCount() > 0
            && !coverageCandidate.evidenceTraceComplete();
        if (traceReviewRequired) {
            // Trace completeness grades claim-level verification. Replaying every retained
            // dataset usually reproduces the same model/schema mismatch and must not become a
            // publication veto when records already exist. Let the Driver analyse the available
            // products and bounded returned-data projection, with an explicit review marker.
            metadata.put("analysisCompletionBarrierReviewRequired", true);
            metadata.put("analysisCompletionBarrierReason", "EVIDENCE_TRACE_INCOMPLETE");
            metadata.put("analysisCompletionBarrierRepairSkipped", true);
            recordLifecyclePhase(runtimeAttributes, metadata, "analysis_completion_review",
                "Returned data is available; incomplete claim trace is advisory and final synthesis will continue with limitations.",
                metadataOf("reuseExistingDataset", true, "dataAcquisitionAllowed", false,
                    "returnedRecordCount", coverageCandidate.returnedRecordCount()));
        }
        boolean partialDatasetAnalysis = partialDatasetAnalysisAvailable(metadata)
            || traceReviewRequired;
        metadata.put("analysisCompletionBarrierPassed", true);
        metadata.put("analysisCompletionBarrierOutcome",
            partialDatasetAnalysis ? "PARTIAL" : "COMPLETE");
        metadata.put("analysisFinalAdmissionBlocked", false);
        recordLifecyclePhase(runtimeAttributes, metadata, "final_synthesis",
            "Publishing the retained analysis report.", metadataOf("stage", stage));
        String runId = stringValue(runtimeAttributes == null ? null : runtimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE));
        var recordCoverage = coverageCandidate;
        metadata.put("analysisAcceptanceQuestion", query == null ? "" : query);
        FinalSynthesisNode.FinalSynthesisResult synthesis =
            analysisSynthesisCoordinator.synthesizeFinal(
                new FinalSynthesisNode.FinalModelSynthesisRequest(
                    stage, firstNonBlank(runId, ""),
                    recordCoverage.returnedRecordCount(), recordCoverage.processedRecordCount(),
                    recordCoverage.coverageComplete(), recordCoverage.evidenceTraceComplete(),
                    recordCoverage.sourceContentComplete(), recordCoverage.iterations(),
                    recordCoverage.rawReplayChunkCount(), recordCoverage.summaryResults(),
                    recordCoverage.synthesisInputs(), runtimeAttributes, metadata));
        return synthesis.content();
    }

    private boolean partialDatasetAnalysisAvailable(Map<String, Object> metadata) {
        if (metadata == null || !"PARTIAL".equals(metadata.get("analysisCompletionOutcome"))) {
            return false;
        }
        Object count = metadata.get("recordAnalysisSuccessfulDatasetCount");
        return count instanceof Number number && number.intValue() > 0;
    }


    private GovernanceIsolationScope governanceIsolationScope(Map<String, Object> metadata,
                                                               Map<String, Object> runtimeAttributes) {
        Map<String, Object> safeMetadata = metadata == null ? Map.of() : metadata;
        Map<String, Object> safeAttributes = runtimeAttributes == null ? Map.of() : runtimeAttributes;
        return GovernanceIsolationScope.runtime(
            stringValue(safeMetadata.get("tenantId")),
            stringValue(safeMetadata.get("userId")),
            firstNonBlank(stringValue(safeAttributes.get(AGENT_RUN_ID_ATTRIBUTE)),
                stringValue(safeMetadata.get("agentRunId"))),
            stringValue(safeMetadata.get("requestId")),
            stringValue(safeMetadata.get("conversationId"))
        );
    }

    /** Builds the evidence view used by deterministic final-answer guards. Incremental DAG repair
     * may move an executed batch into an earlier attempt while the latest attempt only contains
     * repaired downstream steps. Prompt synthesis already sees every attempt; the immutable
     * record-coverage and concrete-value guards must see the same cumulative evidence chain. */
    InterpretationPlanRuntime.ExecutionResult cumulativeEvidenceResult(
        InterpretationPlanRuntime.ExecutionResult latest,
        List<InterpretationPlanRuntime.ExecutionResult> attempts
    ) {
        List<InterpretationPlanRuntime.ExecutionResult> sources = attempts == null || attempts.isEmpty()
            ? (latest == null ? List.of() : List.of(latest))
            : attempts;
        List<InterpretationPlanRuntime.StepExecution> steps = new ArrayList<>();
        List<ToolCallResult> batchChildren = new ArrayList<>();
        Set<String> seenBatchChildren = new LinkedHashSet<>();
        Set<String> seenSteps = new LinkedHashSet<>();
        for (InterpretationPlanRuntime.ExecutionResult attempt : sources) {
            if (attempt == null || attempt.steps() == null) {
                continue;
            }
            for (InterpretationPlanRuntime.StepExecution step : attempt.steps()) {
                if (step == null || step.output() == null) {
                    continue;
                }
                if (step.output() instanceof ToolCallBatchResult batch) {
                    for (ToolCallResult child : batch.results()) {
                        String identity = firstNonBlank(child.templateId(),
                            firstNonBlank(child.templateCode(), firstNonBlank(child.callId(), "batch-child")))
                            + "|" + stringify(child.output());
                        if (seenBatchChildren.add(identity)) {
                            batchChildren.add(child);
                        }
                    }
                    continue;
                }
                String identity = firstNonBlank(step.toolName(), step.actionType())
                    + "|" + stringify(step.output());
                if (seenSteps.add(identity)) {
                    steps.add(step);
                }
            }
        }
        if (!batchChildren.isEmpty()) {
            int succeeded = (int) batchChildren.stream()
                .filter(child -> "SUCCESS".equalsIgnoreCase(child.status()))
                .count();
            int failed = batchChildren.size() - succeeded;
            ToolCallBatchResult cumulativeBatch = new ToolCallBatchResult(
                "cumulative-interpretation-plan-evidence",
                "CUMULATIVE",
                "",
                "",
                failed == 0 ? "SUCCESS" : (succeeded > 0 ? "PARTIAL_SUCCESS" : "FAILED"),
                new ToolCallBatchResult.Summary(
                    batchChildren.size(), succeeded, failed, 0, 0, batchChildren.size()),
                batchChildren
            );
            steps.add(new InterpretationPlanRuntime.StepExecution(
                -1,
                "mcp_tool",
                "cumulative_batch_execution",
                succeeded > 0,
                cumulativeBatch,
                null,
                null,
                null,
                0L,
                Map.of("batchExecution", true, "cumulativeEvidence", true)
            ));
        }
        if (steps.isEmpty() && latest != null) {
            return latest;
        }
        return new InterpretationPlanRuntime.ExecutionResult(
            latest == null ? "cumulative_evidence" : latest.status(),
            latest == null || latest.success(),
            latest != null && latest.approvalRequired(),
            latest == null ? null : latest.errorMessage(),
            latest == null ? null : latest.finalAnswer(),
            List.copyOf(steps),
            latest == null || latest.metadata() == null ? Map.of() : latest.metadata(),
            latest == null ? 0L : latest.durationMs()
        );
    }

    /** Returns whether trace recovery contributes evidence absent from the executed plan chain. */
    boolean hasAdditionalRecoveredEvidence(
        InterpretationPlanRuntime.ExecutionResult latest,
        List<InterpretationPlanRuntime.ExecutionResult> attempts,
        List<InterpretationPlanRuntime.ExecutionResult> recovered,
        Map<String, Object> runtimeAttributes,
        String analyzedSnapshotFingerprint
    ) {
        if (recovered == null || recovered.isEmpty()) return false;
        List<InterpretationPlanRuntime.ExecutionResult> merged = new ArrayList<>(
            attempts == null ? List.of() : attempts);
        merged.addAll(recovered);
        InterpretationPlanRuntime.ExecutionResult after = cumulativeEvidenceResult(
            recovered.get(recovered.size() - 1), merged);
        if (analyzedSnapshotFingerprint != null && !analyzedSnapshotFingerprint.isBlank()) {
            return !analyzedSnapshotFingerprint.equals(evidenceSnapshotFingerprint(after, runtimeAttributes));
        }
        InterpretationPlanRuntime.ExecutionResult before = cumulativeEvidenceResult(latest, attempts);
        return !evidenceIdentities(before).containsAll(evidenceIdentities(after));
    }

    String evidenceSnapshotFingerprint(InterpretationPlanRuntime.ExecutionResult result,
                                       Map<String, Object> runtimeAttributes) {
        var projection = analysisEvidenceCoordinator.project(result,
            runtimeAttributes == null ? Map.of() : runtimeAttributes);
        return ModelProtocolJson.sha256Hex(projection.datasets().stream().map(dataset -> Map.of(
            "reference", dataset.reference(),
            "contentSha256", dataset.handle().contentSha256())).toList());
    }

    private Set<String> evidenceIdentities(InterpretationPlanRuntime.ExecutionResult result) {
        Set<String> identities = new LinkedHashSet<>();
        if (result == null || result.steps() == null) return identities;
        for (InterpretationPlanRuntime.StepExecution step : result.steps()) {
            if (step == null || step.output() == null) continue;
            if (step.output() instanceof ToolCallBatchResult batch) {
                for (ToolCallResult child : batch.results()) {
                    identities.add(firstNonBlank(child.templateId(),
                        firstNonBlank(child.templateCode(), firstNonBlank(child.callId(), "batch-child")))
                        + "|" + stringify(child.output()));
                }
            } else {
                identities.add(firstNonBlank(step.toolName(), step.actionType())
                    + "|" + stringify(step.output()));
            }
        }
        return identities;
    }

    private boolean hasBatchExecutionResult(InterpretationPlanRuntime.ExecutionResult result) {
        return result != null
            && result.steps() != null
            && result.steps().stream().anyMatch(step ->
                step != null
                    && step.toolExecution() != null
                    && step.toolExecution().audit() != null
                    && Boolean.TRUE.equals(step.toolExecution().audit().get("batchExecution")));
    }


    RecordCoverageBundle buildRecordCoverageBundle(
        ChatModel activeChatModel,
        String query,
        InterpretationPlanRuntime.ExecutionResult result,
        Map<String, Object> runtimeAttributes,
        Map<String, Object> metadata,
        BooleanSupplier cancellationCheck
    ) {
        metadata.put(com.chatchat.agents.orchestration.analysis.context.SynthesisContextBudget.RUNTIME_KEY,
            com.chatchat.agents.orchestration.analysis.context.SynthesisContextBudget
                .from(contextBudget).toMap());
        AnalysisCoverageCoordinator.CoverageBundle coverage = analysisCoverageCoordinator.analyze(
            new AnalysisCoverageCoordinator.Request(
                activeChatModel, query, result, runtimeAttributes, metadata, cancellationCheck,
                () -> runtimeGuard.checkCancelled(cancellationCheck),
                governanceIsolationScope(metadata, runtimeAttributes),
                analysisSummaryGovernanceBridge));
        return new RecordCoverageBundle(
            coverage.promptEvidence(), coverage.appendix(), coverage.recordValueGroups(),
            coverage.returnedRecordCount(), coverage.processedRecordCount(), coverage.iterations(),
            coverage.iterative(), coverage.coverageComplete(), coverage.sourceContentComplete(),
            coverage.evidenceTraceComplete(), coverage.rawReplayChunkCount(),
            coverage.summaryResults(), coverage.synthesisInputs());
    }


    String ensureCompleteRecordCoveragePresented(
        String answer,
        RecordCoverageBundle coverage,
        Map<String, Object> metadata
    ) {
        return analysisSynthesisCoordinator.presentGovernedAnalysis(answer,
            new FinalSynthesisNode.PresentationRequest(
                coverage.appendix(), coverage.recordValueGroups(), coverage.returnedRecordCount(),
                coverage.iterative(), coverage.coverageComplete(), coverage.sourceContentComplete(),
                coverage.evidenceTraceComplete(), coverage.summaryResults(), coverage.synthesisInputs(),
                metadata));
    }

    record RecordCoverageBundle(
        String promptEvidence,
        String appendix,
        List<List<String>> recordValueGroups,
        int returnedRecordCount,
        int processedRecordCount,
        int iterations,
        boolean iterative,
        boolean coverageComplete,
        boolean sourceContentComplete,
        boolean evidenceTraceComplete,
        int rawReplayChunkCount,
        List<AnalysisSummaryResult> summaryResults,
        List<AnalysisSummaryResult> synthesisInputs
    ) {
        private static RecordCoverageBundle empty() {
            return new RecordCoverageBundle(
                "", "", List.of(), 0, 0, 0, false, true, true, true, 0, List.of(), List.of());
        }
    }

    String buildDeterministicAvailableResultAnswer(
        InterpretationPlanRuntime.ExecutionResult result
    ) {
        StringBuilder answer = new StringBuilder("## \u53ef\u7528\u6267\u884c\u7ed3\u679c\n\n");
        int successfulChildren = 0;
        int failedChildren = 0;
        if (result != null && result.steps() != null) {
            for (InterpretationPlanRuntime.StepExecution step : result.steps()) {
                if (!(step.output() instanceof ToolCallBatchResult batch)) {
                    continue;
                }
                for (ToolCallResult child : batch.results()) {
                    String title = firstNonBlank(child.templateId(),
                        firstNonBlank(child.templateCode(), firstNonBlank(child.callId(), "\u7ed3\u679c")));
                    answer.append("### ").append(title).append("\n\n");
                    if ("SUCCESS".equalsIgnoreCase(child.status()) && child.evidenceUsable()) {
                        successfulChildren++;
                        answer.append("- \u72b6\u6001\uff1a\u6210\u529f\n");
                        Map<String, Object> output = objectMap(child.output());
                        Map<String, Object> data = objectMap(output.get("data"));
                        Map<String, Object> body = objectMap(data.get("body"));
                        List<Map<String, Object>> records = objectMapList(body.get("records"));
                        if (!records.isEmpty()) {
                            answer.append("- \u8fd4\u56de\u8bb0\u5f55\u6570\uff1a").append(records.size()).append("\n")
                                .append("- \u4ee3\u8868\u8bb0\u5f55\uff1a`")
                                .append(shortObservationText(stringify(records.get(0)), 2_000))
                                .append("`\n");
                        } else {
                            answer.append("- \u8fd4\u56de\u5185\u5bb9\uff1a`")
                                .append(shortObservationText(stringify(
                                    contextEvidenceAggregator.aggregate(child.output())), 2_000))
                                .append("`\n");
                        }
                    } else {
                        failedChildren++;
                        answer.append("- \u72b6\u6001\uff1a")
                            .append(firstNonBlank(child.status(), "FAILED"));
                        if (child.error() != null && !child.error().isEmpty()) {
                            answer.append("\n- \u539f\u56e0\uff1a`")
                                .append(shortObservationText(stringify(child.error()), 1_000))
                                .append("`");
                        }
                        answer.append("\n");
                    }
                    answer.append("\n");
                }
            }
        }
        if (successfulChildren == 0 && failedChildren == 0) {
            answer.append("\u672c\u6b21\u6ca1\u6709\u53ef\u5c55\u793a\u7684\u6279\u91cf\u5b50\u7ed3\u679c\u3002\n\n");
        }
        answer.append("---\n")
            .append("\u6210\u529f\u5b50\u9879\uff1a").append(successfulChildren)
            .append("\uff1b\u672a\u6210\u529f\u5b50\u9879\uff1a").append(failedChildren)
            .append("\u3002\u4ee5\u4e0a\u5185\u5bb9\u7531 Runtime \u6839\u636e\u5df2\u8fd4\u56de\u8bc1\u636e\u751f\u6210\u3002\n");
        return answer.toString();
    }

    private String buildLegacyDeterministicAvailableResultAnswer(
        InterpretationPlanRuntime.ExecutionResult result
    ) {
        StringBuilder answer = new StringBuilder("## 可用执行结果\n\n");
        int successfulChildren = 0;
        int failedChildren = 0;
        if (result != null && result.steps() != null) {
            for (InterpretationPlanRuntime.StepExecution step : result.steps()) {
                if (!(step.output() instanceof ToolCallBatchResult batch)) {
                    continue;
                }
                for (ToolCallResult child : batch.results()) {
                    if ("SUCCESS".equalsIgnoreCase(child.status()) && child.evidenceUsable()) {
                        successfulChildren++;
                        answer.append("### ")
                            .append(firstNonBlank(child.templateId(),
                                firstNonBlank(child.templateCode(), firstNonBlank(child.callId(), "结果"))))
                            .append("\n\n")
                            .append("- 状态：成功\n");
                        Map<String, Object> output = objectMap(child.output());
                        Map<String, Object> data = objectMap(output.get("data"));
                        Map<String, Object> body = objectMap(data.get("body"));
                        Object recordsValue = body.get("records");
                        if (recordsValue instanceof List<?> records) {
                            answer.append("- 返回记录数：").append(records.size()).append("\n");
                            if (!records.isEmpty()) {
                                answer.append("- 代表记录：`")
                                    .append(shortObservationText(stringify(records.get(0)), 2_000))
                                    .append("`\n");
                            }
                        } else {
                            answer.append("- 返回内容：`")
                                .append(shortObservationText(stringify(
                                    contextEvidenceAggregator.aggregate(child.output())), 2_000))
                                .append("`\n");
                        }
                        answer.append("\n");
                    } else {
                        failedChildren++;
                        answer.append("### ")
                            .append(firstNonBlank(child.templateId(),
                                firstNonBlank(child.templateCode(), firstNonBlank(child.callId(), "子任务"))))
                            .append("\n\n- 状态：")
                            .append(firstNonBlank(child.status(), "FAILED"));
                        if (child.error() != null && !child.error().isEmpty()) {
                            answer.append("\n- 原因：`")
                                .append(shortObservationText(stringify(child.error()), 1_000))
                                .append("`");
                        }
                        answer.append("\n\n");
                    }
                }
            }
        }
        if (successfulChildren == 0 && failedChildren == 0) {
            answer.append("本次没有可展示的批量子结果。\n");
        }
        answer.append("---\n")
            .append("成功子项：").append(successfulChildren)
            .append("；未成功子项：").append(failedChildren)
            .append("。最终模型整理失败，以上内容由 Runtime 直接根据已返回证据生成。\n");
        return answer.toString();
    }

    String ensureConcreteBatchEvidencePresented(
        String modelAnswer,
        String query,
        InterpretationPlanRuntime.ExecutionResult result,
        Map<String, Object> metadata
    ) {
        List<List<String>> concreteValueGroups = concreteBatchValueGroups(result, query);
        if (concreteValueGroups.isEmpty()
            || concreteValueGroups.stream().allMatch(values -> containsAnyConcreteValue(modelAnswer, values))) {
            return modelAnswer;
        }
        String deterministic = buildDeterministicAvailableResultAnswer(result);
        if (deterministic.isBlank()) {
            return modelAnswer;
        }
        if (metadata != null) {
            metadata.put("concreteBatchEvidencePresentationFallback", true);
            metadata.put("concreteBatchEvidenceChildCount", concreteValueGroups.size());
            metadata.put("concreteBatchEvidenceCandidateCount", concreteValueGroups.stream()
                .mapToInt(List::size).sum());
        }
        return firstNonBlank(modelAnswer, "")
            + "\n\n## \u5b9e\u9645\u8fd4\u56de\u6570\u636e\uff08Runtime \u6838\u9a8c\u8865\u5145\uff09\n\n"
            + deterministic;
    }

    private List<List<String>> concreteBatchValueGroups(
        InterpretationPlanRuntime.ExecutionResult result,
        String query
    ) {
        if (result == null || result.steps() == null) {
            return List.of();
        }
        String normalizedQuery = firstNonBlank(query, "").replace(",", "");
        List<List<String>> groups = new ArrayList<>();
        for (InterpretationPlanRuntime.StepExecution step : result.steps()) {
            if (!(step.output() instanceof ToolCallBatchResult batch)) {
                continue;
            }
            for (ToolCallResult child : batch.results()) {
                LinkedHashSet<String> values = new LinkedHashSet<>();
                Map<String, Object> output = asMap(child.output());
                Map<String, Object> data = asMap(output.get("data"));
                Map<String, Object> body = asMap(data.get("body"));
                for (Map<String, Object> record : objectMapList(body.get("records"))) {
                    for (Object rawValue : record.values()) {
                        if (rawValue instanceof Map<?, ?> || rawValue instanceof Iterable<?> || rawValue == null) {
                            continue;
                        }
                        String value = String.valueOf(rawValue).trim();
                        String comparable = value.replace(",", "");
                        if (value.length() >= 3
                            && !normalizedQuery.contains(comparable)
                            && !"0.00".equals(comparable)
                            && !"0.0".equals(comparable)) {
                            values.add(value);
                        }
                    }
                }
                if (!values.isEmpty()) {
                    groups.add(List.copyOf(values));
                }
            }
        }
        return List.copyOf(groups);
    }

    private boolean containsAnyConcreteValue(String answer, List<String> values) {
        String normalizedAnswer = firstNonBlank(answer, "").replace(",", "");
        return values.stream()
            .map(value -> value.replace(",", ""))
            .anyMatch(normalizedAnswer::contains);
    }

    Map<String, Object> dagDecisionModelOutputSnapshot(InterpretationPlanRuntime.StepExecution execution) {
        return dagDecisionModelOutputSnapshot(execution, 1);
    }

    private Map<String, Object> dagDecisionModelOutputSnapshot(
        InterpretationPlanRuntime.StepExecution execution,
        int executionCount
    ) {
        return dagDecisionModelOutputSnapshot(
            execution, executionCount, contextBudget.availableEvidenceTokens());
    }

    private Map<String, Object> dagDecisionModelOutputSnapshot(
        InterpretationPlanRuntime.StepExecution execution,
        int executionCount,
        int totalEvidenceBudgetTokens
    ) {
        if (execution == null) {
            return Map.of();
        }
        int perEvidenceBudget = Math.max(1_000,
            totalEvidenceBudgetTokens / Math.max(1, executionCount));
        ContextTokenEstimator.Size before = contextTokenEstimator.estimate(execution.output())
            .plus(contextTokenEstimator.estimate(execution.metadata()));
        Map<String, Object> content = new LinkedHashMap<>();
        Map<String, Object> outputFacts = toolResultFactExtractor.structuredOutputFacts(execution.output());
        if (!outputFacts.isEmpty()) {
            content.put("outputFacts", outputFacts);
        }
        String authoritativeEvidence = execution.success()
            ? toolObservationBuilder.buildAuthoritativeExecutionEvidence(
                execution.toolName(),
                execution.output()
            )
            : null;
        boolean preserveStructuredBatchEvidence = false;
        String strategy;
        String lossLevel;
        if (authoritativeEvidence != null
            && !authoritativeEvidence.isBlank()
            && contextTokenEstimator.estimate(authoritativeEvidence).tokens() <= perEvidenceBudget) {
            Map<String, Object> structuredAuthoritativeEvidence = asMap(authoritativeEvidence);
            preserveStructuredBatchEvidence = "batch_execution_evidence.v1".equals(
                stringValue(structuredAuthoritativeEvidence.get("schemaVersion")));
            content.put("semanticEvidence", structuredAuthoritativeEvidence.isEmpty()
                ? authoritativeEvidence
                : structuredAuthoritativeEvidence);
            content.put("metadata", contextEvidenceAggregator.aggregate(execution.metadata()));
            strategy = "TOOL_SEMANTIC_PROJECTION";
            lossLevel = "LOW";
        } else {
            Object structuredEvidence = contextEvidenceAggregator.aggregate(execution.output());
            content.put("structuredEvidence", structuredEvidence == null
                ? Map.of("valuePresent", false)
                : structuredEvidence);
            content.put("metadata", contextEvidenceAggregator.aggregate(execution.metadata()));
            strategy = "STRUCTURED_AGGREGATION";
            lossLevel = "MEDIUM";
        }
        int boundedChars = Math.max(2_000, perEvidenceBudget * 2);
        int contentBudget = Math.max(1_000, perEvidenceBudget - 1_000);
        Object boundedContent = preserveStructuredBatchEvidence
            && contextTokenEstimator.estimate(content).tokens() <= contentBudget
            ? content
            : ToolLogSummarizer.summarize(content, boundedChars);
        if (boundedContent instanceof Map<?, ?> boundedMap) {
            content = asStringObjectMap(boundedMap);
        } else {
            content = new LinkedHashMap<>(Map.of(
                "summary", boundedContent == null ? "" : boundedContent));
        }
        strategy = strategy + "_BOUNDED";
        ContextTokenEstimator.Size after = contextTokenEstimator.estimate(content);
        String evidenceId = "step:" + execution.stepId() + ":tool:"
            + firstNonBlank(execution.toolName(), execution.actionType());
        return new ContextCompressionEnvelope(
            evidenceId,
            Map.copyOf(content),
            strategy,
            lossLevel,
            before,
            after,
            perEvidenceBudget
        ).asMap();
    }

    private InterpretationPlanRuntime.StepReview reviewClineAssetDiscovery(String query, Map<String, Object> attributes,
            InterpretationPlanRuntime.StepExecution execution, KernelDataScope scope,
            String modelName, BooleanSupplier cancelled) {
        Object output = execution.output() instanceof String ? asMap(execution.output()) : execution.output();
        Map<String, Object> catalog = asMap(com.chatchat.common.mcp.runtime.McpAnalysisPayload.canonicalData(output));
        if (!catalog.containsKey("catalogMode")) catalog = asMap(catalog.get("data"));
        boolean catalogMode = "AUTHORIZED_CATALOG".equals(catalog.get("catalogMode"));
        List<Map<String, Object>> candidates = findCandidateMaps(catalogMode ? catalog : output, "assets", 0);
        var audit = new LinkedHashMap<String, Object>();
        if (catalogMode) {
            String version = Objects.toString(catalog.get("catalogVersion"), "");
            int total = catalog.get("authorizedAssetCount") instanceof Number count ? count.intValue() : -1;
            boolean complete = Boolean.TRUE.equals(catalog.get("catalogComplete")) && total == candidates.size()
                && !version.isBlank();
            audit.put("phase", "ASSET_DISCOVERY");
            audit.put("catalogVersion", version);
            audit.put("catalogComplete", complete);
            if (catalog.get("assetType") instanceof String type) audit.put("catalogAssetType", type);
            audit.put("authorizedAssetCount", total);
            audit.put("deliveredAssetCount", 0);
            audit.put("catalogDeliveryComplete", false);
            audit.put("selectedAssetCount", 0);
            if (!complete) return assetSelectionFailure(audit, "CATALOG_INCOMPLETE");
            if (candidates.isEmpty()) return assetSelectionFailure(audit, "TARGET_NOT_FOUND");
        }
        try {
            Map<String, Map<String, Object>> descriptors = new LinkedHashMap<>();
            for (var candidate : candidates) {
                var asset = candidate.get("asset") instanceof Map<?, ?> nested ? asMap(nested) : candidate;
                String id = stringValue(catalogMode ? firstObject(asset, "id", "assetId")
                    : firstObject(asset, "id", "assetId", "name", "assetName", "toolName"));
                if (id == null) continue;
                var identity = asMap(candidate.get("analysisIdentity"));
                String type = stringValue(firstObject(asset, "assetType", "type"));
                String description = stringValue(firstObject(asset, "description", "summary"));
                var card = new LinkedHashMap<>(Map.<String, Object>of("assetId", id,
                    "name", Objects.toString(firstObject(asset, "name", "assetName"), ""),
                    "displayName", Objects.toString(asset.get("displayName"), ""),
                    "type", Objects.toString(type != null ? type : firstObject(candidate, "assetType", "type"), ""),
                    "environment", Objects.toString(asset.get("environment"), ""),
                    "description", Objects.toString(description != null ? description
                        : firstObject(identity, "toolDescription", "description"), "")));
                if (catalogMode && asset.get("toolName") instanceof String name && !name.isBlank())
                    card.put("logicalToolName", name);
                if (descriptors.putIfAbsent(id, card) != null) {
                    if (catalogMode) {
                        audit.put("catalogComplete", false);
                        return assetSelectionFailure(audit, "CATALOG_INCOMPLETE");
                    }
                    throw new IllegalArgumentException("Ambiguous asset identity");
                }
            }
            if (catalogMode && descriptors.size() != candidates.size()) {
                audit.put("catalogComplete", false);
                return assetSelectionFailure(audit, "CATALOG_INCOMPLETE");
            }
            if (!descriptors.isEmpty()) {
                String question = firstNonBlank(stringValue(attributes.get("originalUserQuery")), query);
                var input = new LinkedHashMap<String, Object>(Map.of("question", question,
                    "tool", execution.toolName(), "candidates", List.copyOf(descriptors.values())));
                var resolved = asMap(execution.metadata().get("resolvedInput"));
                var searchTerms = stringList(asMap(resolved.get("filters")).get("queryTerms"));
                if (searchTerms.isEmpty()) searchTerms = stringList(resolved.get("queryTerms"));
                if (searchTerms.isEmpty() && catalogMode)
                    searchTerms = stringList(attributes.get("plannerEnhancementAssetSearchKeywords"));
                if (!searchTerms.isEmpty()) input.put("assetSearchTerms", searchTerms);
                if (catalogMode) {
                    input.put("catalogVersion", audit.get("catalogVersion"));
                    if (audit.containsKey("catalogAssetType")) input.put("catalogAssetType", audit.get("catalogAssetType"));
                }
                var proposal = clineDiscovery.propose(proposalProgressScope(scope), modelName, execution.stepId(),
                    ClineDiscoveryPort.Stage.CONFIRM_ASSETS, input, cancelled);
                if (catalogMode) {
                    audit.put("deliveredAssetCount", descriptors.size());
                    audit.put("catalogDeliveryComplete", true);
                }
                boolean validFields = proposal.size() == 1 || catalogMode && proposal.size() == 2
                    && proposal.containsKey("selectionStatus");
                if (validFields && proposal.get("selectedAssetIds") instanceof List<?> selected
                    && (!proposal.containsKey("selectionStatus") || "MATCHED".equals(proposal.get("selectionStatus")))
                    && !selected.isEmpty() && selected.stream().allMatch(id -> id instanceof String && descriptors.containsKey(id))
                    && new LinkedHashSet<>(selected).size() == selected.size()) {
                    if (!catalogMode) recordLifecyclePhase(scope.attributes(), null, "asset_confirmation",
                        "Cline confirmed assets from the authorized discovery results.",
                        Map.of("eventKind", "CLINE_ASSET_CONFIRMATION", "eventState", "COMPLETED",
                            "stepId", execution.stepId(), "selectedCount", selected.size()));
                    audit.put("selectedAssetIds", List.copyOf(selected));
                    audit.put("toolResultReviewMode", "CLINE_ASSET_CONFIRMATION");
                    audit.put("toolResultReviewModelCalls", 0);
                    if (catalogMode) {
                        audit.put("selectedAssetCount", selected.size());
                        audit.put("selectionStatus", "MATCHED");
                    }
                    var names = selected.stream().map(id -> {
                        var descriptor = descriptors.get(id);
                        return java.util.stream.Stream.of(descriptor.get("displayName"), descriptor.get("name"), id)
                            .map(Objects::toString).filter(name -> !name.isBlank()).findFirst().orElseThrow();
                    }).toList();
                    publishExploration("selected-assets-" + execution.stepId(), "**选定的授权资产**\n\n- "
                        + String.join("\n- ", names));
                    return InterpretationPlanRuntime.StepReview.accepted("Cline confirmed authorized asset candidates.", audit);
                }
                if (catalogMode && validFields && proposal.get("selectedAssetIds") instanceof List<?> selected
                    && selected.isEmpty() && Set.of("TARGET_NOT_FOUND", "AMBIGUOUS_TARGET")
                        .contains(Objects.toString(proposal.get("selectionStatus"), ""))) {
                    return assetSelectionFailure(audit, proposal.get("selectionStatus").toString());
                }
            }
        } catch (ClineDiscoveryPort.CatalogLimitException limited) {
            if (catalogMode) return assetSelectionFailure(audit, "CATALOG_INCOMPLETE");
            throw limited;
        } catch (java.util.concurrent.CancellationException cancelledTask) {
            throw cancelledTask;
        } catch (RuntimeException unavailable) {
            log.warn("Cline asset confirmation failed: stepId={}, errorType={}",
                execution.stepId(), unavailable.getClass().getSimpleName());
        }
        if (catalogMode) return assetSelectionFailure(audit, "CLINE_CONFIRMATION_FAILED");
        return InterpretationPlanRuntime.StepReview.accepted("Cline did not confirm an authorized asset.", Map.of(
            "selectedAssetIds", List.of(), "candidateSelectionErrorCode", "CLINE_ASSET_CONFIRMATION_REQUIRED",
            "candidateSelectionError", "The returned candidates did not yield a valid Cline asset confirmation."));
    }

    private InterpretationPlanRuntime.StepReview assetSelectionFailure(Map<String, Object> audit, String status) {
        audit.put("selectionStatus", status);
        audit.put("selectedAssetIds", List.of());
        audit.put("candidateSelectionErrorCode", status);
        audit.put("candidateSelectionError", "Authorized asset confirmation ended with " + status);
        return InterpretationPlanRuntime.StepReview.accepted("Authorized asset confirmation ended with " + status, audit);
    }

    private InterpretationPlanRuntime.StepReview attachPublishedSupplyScope(
            String toolName, Map<?, ?> publication,
            InterpretationPlanRuntime.StepReview review) {
        if (TemplateWorkflowMetadata.fixedScope(toolMetadataOrNull(toolName)).isEmpty()) return review;
        if (!Boolean.TRUE.equals(asMap(publication.get("publicationScope")).get("completeSupply"))) return review;
        var metadata = new LinkedHashMap<>(review.metadata());
        var selected = new LinkedHashSet<>(stringList(metadata.get("selectedTemplateIds")));
        if (selected.isEmpty()) return review;
        var supply = new LinkedHashMap<>(asMap(publication.get("dataSupply")));
        supply.put("publicationRequiredTemplateCount", supply.getOrDefault("requiredTemplateCount", 0));
        supply.put("requiredTemplateCount", selected.size());
        metadata.put("publishedSupplyCounts", supply);
        // Preserve the publisher's target bindings, never expand the reviewed set.
        metadata.put("publishedDataSupply", true);
        return new InterpretationPlanRuntime.StepReview(review.satisfied(), review.reason(), metadata);
    }

    InterpretationPlanRuntime.StepReview reviewNativeDiscovery(String query, Map<String, Object> attributes,
            KernelDataScope scope, String modelName, BooleanSupplier cancelled,
            InterpretationPlanRuntime.StepReviewRequest request) {
        var execution = request.execution();
        Object output = execution.output() instanceof String ? asMap(execution.output()) : execution.output();
        var canonical = com.chatchat.common.mcp.runtime.McpAnalysisPayload.canonicalData(output);
        if(ToolWorkflowContract.resolveRole(execution.toolName(),toolMetadataOrNull(execution.toolName()))==ToolWorkflowRole.TEMPLATE_EXECUTION
                && analysisEvidenceCoordinator.completeTemplateResult(execution))
            return InterpretationPlanRuntime.StepReview.accepted("Complete governed template execution receipt.",
                Map.of("toolResultReviewMode","VERIFIED_TEMPLATE_RECEIPT","toolResultReviewModelCalls",0));
        var evidenceType = execution.metadata().get("localFactCheckEvidenceType");
        if (execution.success() && clineDiscovery != null && scope != null
                && ("asset_discovery".equals(evidenceType)
                    || discoveryResultRole(execution.toolName(), output) == ToolWorkflowRole.ASSET_DISCOVERY)) {
            return reviewClineAssetDiscovery(query, attributes == null ? Map.of() : attributes,
                execution, scope, modelName, cancelled);
        }
        if (execution.success() && "template_discovery".equals(evidenceType) && scope != null) {
            var candidates = findCandidateMaps(output, "templates", 0);
            if (!candidates.isEmpty()) {
                var catalog = asMap(canonical);
                if (TemplateWorkflowMetadata.fixedScope(toolMetadataOrNull(execution.toolName())).isPresent()
                        && (Boolean.TRUE.equals(catalog.get("hasMore"))
                            || Boolean.TRUE.equals(catalog.get("possiblyTruncated")))) {
                    return InterpretationPlanRuntime.StepReview.accepted("The fixed publication is incomplete.", Map.of(
                        "candidateSelectionErrorCode", "INCOMPLETE_TEMPLATE_PUBLICATION",
                        "selectedTemplateIds", List.of()));
                }
                runtimeGuard.checkCancelled(cancelled);
                if (clineTemplateParameters == null) return InterpretationPlanRuntime.requireClineToolResultSelection(request);
                var context = discoveryCatalogContext(request, catalog);
                var review = selectClineTemplates(execution, query, scope, modelName,
                    cancelled, candidates, context);
                return attachPublishedSupplyScope(execution.toolName(), catalog, review);
            }
        }
        return InterpretationPlanRuntime.requireClineToolResultSelection(request);
    }

    private Map<String, Object> discoveryCatalogContext(InterpretationPlanRuntime.StepReviewRequest request,
            Map<String, Object> catalog) {
        var context = new LinkedHashMap<String, Object>();
        var plan = request.plan();
        if (plan != null && plan.intent() != null && plan.intent().goal() != null) {
            context.put("userIntent", plan.intent().goal());
        }
        if (plan != null && plan.context() != null && !plan.context().constraints().isEmpty()) {
            context.put("requestedData", plan.context().constraints());
        }
        var selectedAssets = new LinkedHashMap<String, Map<String, Object>>();
        var dependencies = request.step() == null ? List.<Integer>of() : request.step().dependsOn();
        for (int dependency : dependencies) {
            var previous = request.completed().get(dependency);
            if (previous == null || !previous.success()) continue;
            var selected = stringList(previous.metadata().get("selectedAssetIds"));
            for (var asset : findCandidateMaps(previous.output(), "assets", 0)) {
                var details = asset.get("asset") instanceof Map<?, ?> nested ? asMap(nested) : asset;
                var id = stringValue(firstObject(details, "id", "assetId"));
                if (id != null && selected.contains(id)) selectedAssets.putIfAbsent(id, Map.of("assetId", id,
                    "name", Objects.toString(firstObject(details, "displayName", "name", "assetName"), ""),
                    "type", Objects.toString(firstObject(details, "assetType", "type"), ""),
                    "environment", Objects.toString(details.get("environment"), "")));
            }
            for (String id : selected) selectedAssets.putIfAbsent(id, Map.of("assetId", id));
        }
        if (!selectedAssets.isEmpty()) context.put("selectedAssets", List.copyOf(selectedAssets.values()));
        var collected = request.completed().values().stream()
            .filter(step -> step != null && step.success() && step.output() instanceof ToolCallBatchResult)
            .flatMap(step -> ((ToolCallBatchResult) step.output()).results().stream())
            .filter(result -> result.evidenceUsable() && "SUCCESS".equalsIgnoreCase(result.status()))
            .filter(result -> result.templateId() != null && result.assetId() != null)
            .map(result -> Map.of("templateId", result.templateId(), "assetId", result.assetId()))
            .distinct().limit(ToolCallBatchSchema.DEFAULT_MAX_CALLS).toList();
        if (!collected.isEmpty()) context.put("collectedEvidence", collected);
        var publication = asMap(catalog.get("publicationScope"));
        if (!publication.isEmpty()) context.put("publicationScope", publication);
        var tool = toolMetadataOrNull(request.execution().toolName());
        if (tool != null && tool.getDescription() != null) context.put("workflowDescription", tool.getDescription());
        if (Boolean.TRUE.equals(catalog.get("hasMore"))) context.put("hasMoreTemplates", true);
        return Map.copyOf(context);
    }

    private InterpretationPlanRuntime.StepReview selectClineTemplates(
            InterpretationPlanRuntime.StepExecution execution, String query,
            KernelDataScope scope, String modelName, BooleanSupplier cancelled,
            List<Map<String, Object>> candidates, Map<String, Object> catalogContext) {
        try {
            Map<String, Map<String, Object>> descriptors = new LinkedHashMap<>();
            for (var candidate : candidates) {
                String id = stringValue(firstObject(candidate, "templateId", "template_id", "id"));
                if (id == null) continue;
                var descriptor = new LinkedHashMap<>(Map.<String, Object>of("templateId", id,
                    "title", Objects.toString(firstObject(candidate, "title", "name"), ""),
                    "description", Objects.toString(firstObject(candidate, "description", "summary"), ""),
                    "parameterSchema", asMap(firstObject(candidate, "parameterSchema", "inputSchema", "schema"))));
                // Publication coverage is not a task requirement. Only expose selection metadata.
                var previous = descriptors.putIfAbsent(id, Map.copyOf(descriptor));
                if (previous != null && !previous.equals(descriptor))
                    throw new IllegalArgumentException("Ambiguous template descriptor");
            }
            var selected = clineTemplateParameters.selectTemplates(proposalProgressScope(scope), modelName, execution.stepId(),
                    query, List.copyOf(descriptors.values()), catalogContext, cancelled).stream()
                .map(template -> Objects.toString(template.get("templateId"), "")).toList();
            if (selected.isEmpty()) {
                return InterpretationPlanRuntime.StepReview.accepted("No authorized template matched the request.", Map.of(
                    "candidateSelectionErrorCode", "NO_MATCHING_AUTHORIZED_TEMPLATE",
                    "selectedTemplateIds", List.of(), "mcpDiscoverySucceeded", true));
            }
            if (selected.size() > ToolCallBatchSchema.DEFAULT_MAX_CALLS
                    || new LinkedHashSet<>(selected).size() != selected.size() || !descriptors.keySet().containsAll(selected)) {
                throw new IllegalArgumentException("Cline selection does not match authorized template candidates");
            }
            var titles = selected.stream().map(id -> {
                String title = Objects.toString(descriptors.get(id).get("title"), "");
                return title.isBlank() ? id : title;
            }).toList();
            publishExploration("selected-templates-" + execution.stepId(), "**选定的授权模板**\n\n- "
                + String.join("\n- ", titles));
            return InterpretationPlanRuntime.StepReview.accepted("Cline selected authorized templates.",
                Map.of("candidateDecisionOwner", "CLINE",
                    "candidateSelectionStatus", "SELECTED",
                    "selectedTemplateIds", selected,
                    "toolResultReviewMode", "CLINE_TEMPLATE_SELECTION",
                    "toolResultReviewModelCalls", 0,
                    "mcpDiscoverySucceeded", true));
        } catch (java.util.concurrent.CancellationException cancelledTask) {
            throw cancelledTask;

        } catch (ClineTemplateParameterPort.EvidencePublicationException unavailable) {
            return InterpretationPlanRuntime.StepReview.accepted("Native proposal evidence publication failed.", Map.of(
                "candidateSelectionErrorCode", "EVIDENCE_COMMIT_FAILED",
                "candidateSelectionError", "The proposal could not be published in artifact storage.",
                "selectedTemplateIds", List.of(), "mcpDiscoverySucceeded", true));
        } catch (RuntimeException unavailable) {
            log.warn("Cline template selection failed: stepId={}, errorType={}",
                execution.stepId(), unavailable.getClass().getSimpleName());
            return InterpretationPlanRuntime.StepReview.accepted("Cline template selection unavailable.", Map.of(
                "candidateSelectionErrorCode", "CLINE_TEMPLATE_SELECTION_UNAVAILABLE",
                "candidateSelectionError", "Cline did not return a valid selection from the authorized Catalog.",
                "selectedTemplateIds", List.of(), "mcpDiscoverySucceeded", true));
        }
    }

    /** Uses the result envelope's discovery role for staged tools. */
    private ToolWorkflowRole discoveryResultRole(String toolName, Object output) {
        return new com.chatchat.agents.runtime.plan.protocol.ToolProtocolPayloadNavigator().discoveryRole(
            output, toolNames.isAssetDiscoveryToolName(toolName) ? ToolWorkflowRole.ASSET_DISCOVERY
                : toolNames.isTemplateDiscoveryToolName(toolName) ? ToolWorkflowRole.TEMPLATE_DISCOVERY
                : ToolWorkflowContract.resolveRole(toolName, toolMetadataOrNull(toolName)));
    }

    private List<Map<String, Object>> findCandidateMaps(Object value, String key, int depth) {
        if (value == null || depth > 10) {
            return List.of();
        }
        Object governed = com.chatchat.common.mcp.runtime.McpAnalysisPayload.canonicalData(value);
        if (governed != value) return findCandidateMaps(governed, key, depth + 1);
        if (value instanceof Map<?, ?> raw) {
            Map<String, Object> map = asMap(raw);
            Object direct = map.get(key);
            if (direct instanceof Iterable<?> iterable) {
                List<Map<String, Object>> found = new ArrayList<>();
                for (Object item : iterable) {
                    Map<String, Object> candidate = asMap(item);
                    if (!candidate.isEmpty()) {
                        found.add(candidate);
                    }
                }
                if (!found.isEmpty()) {
                    return List.copyOf(found);
                }
            }
            for (String nestedKey : List.of("data", "result", "payload", "structuredContent", "body", "preview",
                    "routingProjection", "output")) {
                List<Map<String, Object>> nested = findCandidateMaps(map.get(nestedKey), key, depth + 1);
                if (!nested.isEmpty()) {
                    return nested;
                }
            }
        }
        return List.of();
    }

    private ToolMetadata toolMetadataOrNull(String toolName) {
        return toolName == null || toolName.isBlank()
            ? null : toolRegistry.getToolMetadata(toolName);
    }

    private boolean isPublishedTemplateCapability(String toolName) {
        ToolMetadata metadata = toolMetadataOrNull(toolName);
        Map<String, Object> published = metadata == null ? null : metadata.getMetadata();
        if (published == null) return false;
        if (published.get("mcpToolMeta") instanceof Map<?, ?> nested) {
            return Boolean.TRUE.equals(nested.get("templateCapability"))
                && "template-capability.v1".equals(nested.get("schemaVersion"));
        }
        return Boolean.TRUE.equals(published.get("templateCapability"))
            && "template-capability.v1".equals(published.get("schemaVersion"));
    }

    /** Describes the consumer of a remaining model review; never grants execution rights. */
    private String toolResultReviewPurpose(ToolWorkflowRole role,
                                          InterpretationPlanRuntime.StepReviewRequest request) {
        if (role == ToolWorkflowRole.ASSET_DISCOVERY) return "ASSET_SELECTION";
        if (!request.execution().success()) return "EXECUTION_RECOVERY";
        String toolName = request.execution().toolName();
        if (isWebDiscoveryTool(toolName)) return "DOWNSTREAM_URL_SELECTION";
        if (isDocumentSearchTool(toolName)) return "DOCUMENT_EVIDENCE_SELECTION";
        return "EVIDENCE_ASSESSMENT";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> evidenceEvaluationContract(Map<String, Object> payload,
                                                           boolean satisfied,
                                                           String reason,
                                                           List<String> usefulRefs,
                                                           List<String> rejectedRefs,
                                                           Object confidence) {
        if (payload == null || payload.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("contractVersion", "evidence_evaluation_contract_v1");
        value.put("satisfied", satisfied);
        value.put("relevance", scoreValue(firstObject(payload, "relevance", "relevanceScore", "semantic_relevance")));
        value.put("answerability", scoreValue(firstObject(payload, "answerability", "answerabilityScore", "can_answer_score")));
        value.put("supportsQuestionAspect", stringList(firstObject(
            payload,
            "supportsQuestionAspect",
            "supports_question_aspect",
            "supportedAspects",
            "supported_aspects"
        )));
        value.put("missingAspects", stringList(firstObject(
            payload,
            "missingAspects",
            "missing_aspects",
            "unsupportedAspects",
            "unsupported_aspects"
        )));
        value.put("usefulness", usefulnessValue(firstObject(payload, "usefulness", "utility", "usefulnessLevel")));
        value.put("usefulRefs", usefulRefs == null ? List.of() : usefulRefs);
        value.put("rejectedRefs", rejectedRefs == null ? List.of() : rejectedRefs);
        value.put("shouldExpandQuery", booleanObject(firstObject(
            payload,
            "shouldExpandQuery",
            "should_expand_query",
            "expandQuery",
            "expand_query"
        )));
        value.put("confidence", scoreValue(confidence));
        value.put("reason", firstNonBlank(reason, stringValue(firstObject(payload, "reason", "feedback", "analysis"))));
        return value;
    }

    private double scoreValue(Object value) {
        if (value instanceof Number number) {
            return clampScore(number.doubleValue());
        }
        if (value == null) {
            return 0.0;
        }
        try {
            return clampScore(Double.parseDouble(String.valueOf(value).trim()));
        } catch (NumberFormatException ex) {
            return 0.0;
        }
    }

    private double clampScore(double value) {
        if (value > 1.0) {
            value = value / 100.0;
        }
        return Math.max(0.0, Math.min(1.0, Math.round(value * 1000.0) / 1000.0));
    }

    private String usefulnessValue(Object value) {
        String text = stringValue(value);
        if (text == null || text.isBlank()) {
            return "LOW";
        }
        String normalized = text.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        if ("HIGH".equals(normalized) || "MEDIUM".equals(normalized) || "LOW".equals(normalized)) {
            return normalized;
        }
        return switch (normalized) {
            case "STRONG", "USEFUL", "RELEVANT" -> "HIGH";
            case "PARTIAL", "SOME", "WEAK" -> "MEDIUM";
            default -> "LOW";
        };
    }

    private boolean isWebDiscoveryTool(String toolName) {
        String semantic = toolSemanticKey(toolName);
        return semantic.equals("web_search")
            || semantic.endsWith("_web_search")
            || semantic.contains("web_search")
            || semantic.equals("web_page_analyze")
            || semantic.contains("web_page_analyze")
            || semantic.equals("site_intelligence_resolver")
            || semantic.contains("site_intelligence")
            || semantic.equals("generic_web_site_search")
            || semantic.contains("generic_web_site_search")
            || semantic.equals("web_site_search")
            || (semantic.contains("site_search") && !semantic.contains("search_and_extract"));
    }

    /**
     * Discovery needs semantic URL selection only when a later crawler consumes its output.
     * Terminal discovery evidence is interpreted once by the unified analysis graph instead of
     * paying for a second model call that cannot affect routing.
     */
    private boolean hasDownstreamCrawler(InterpretationPlanRuntime.StepReviewRequest request) {
        if (request == null || request.plan() == null || request.step() == null
            || request.step().id() == null || request.plan().steps() == null) {
            return false;
        }
        Integer discoveryStepId = request.step().id();
        for (InterpretationPlan.Step step : request.plan().steps()) {
            if (step == null || !isCrawlerTool(step.toolName()) || step.dependsOn() == null) {
                continue;
            }
            if (step.dependsOn().contains(discoveryStepId)) {
                return true;
            }
        }
        return false;
    }

    private boolean isCrawlerTool(String toolName) {
        String semantic = toolSemanticKey(toolName);
        return !isWebDiscoveryTool(toolName)
            && (semantic.equals("crawl_url")
                || semantic.contains("crawl")
                || semantic.contains("page_content")
                || semantic.contains("search_and_extract"));
    }

    private boolean isDocumentSearchTool(String toolName) {
        String semantic = toolSemanticKey(toolName);
        return semantic.equals("document_search")
            || semantic.endsWith("_document_search")
            || (semantic.contains("document") && semantic.contains("search"));
    }

    private boolean isMetadataDiscoveryTool(String toolName) {
        String semantic = toolSemanticKey(toolName);
        return semantic.equals("sql_schema_context_query")
            || semantic.endsWith("_sql_schema_context_query")
            || semantic.equals("enterprise_metadata_search")
            || semantic.endsWith("_enterprise_metadata_search");
    }

    private String toolSemanticKey(String toolName) {
        if (toolName == null) {
            return "";
        }
        String normalized = toolName.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        while (normalized.startsWith("mcp_")) {
            normalized = normalized.substring(4);
        }
        String[] prefixes = {
            "chatchat_mcp_server_",
            "chatchat_",
            "xxx_"
        };
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String prefix : prefixes) {
                if (normalized.startsWith(prefix)) {
                    normalized = normalized.substring(prefix.length());
                    changed = true;
                }
            }
        }
        return normalized;
    }

    protected InterpretationPlanRuntime.ExecutionResult rejectUnsatisfiedInterpretationPlanResult(
        String stage,
        InterpretationPlanRuntime.ExecutionResult result,
        List<String> observations,
        Map<String, Object> metadata
    ) {
        return planExecutionResultCoordinator.review(stage, result, observations, metadata);
    }

    InterpretationPlanRuntime.ExecutionResult consumePlanExecutionResult(
        String stage,
        InterpretationPlan plan,
        InterpretationPlanRuntime.ExecutionResult result,
        Map<String, Object> runtimeAttributes,
        List<String> observations,
        Map<String, Object> metadata
    ) {
        // Apply the same bound-discovery coverage as PublishedDataAcquisitionPlanner.
        // Explicit plan steps, unrelated families and failed discoveries remain mandatory.
        var required=metadataStringList(metadata,"mandatoryTools");
        var covered=new LinkedHashSet<>(metadataStringList(runtimeAttributes,"workflowCompletedTools"));
        if (result!=null && result.steps()!=null && plan!=null && plan.steps()!=null) {
            for (var step:result.steps()) {
                if(step==null || !step.success() || step.toolName()==null) continue;
                var provider=toolMetadataOrNull(step.toolName());
                if(TemplateWorkflowMetadata.fixedScope(provider).isEmpty()
                        || !TemplateWorkflowMetadata.templateOwnsTarget(TemplateWorkflowMetadata.assetType(provider))) continue;
                for(var tool:required) if(plan.steps().stream().noneMatch(p->p!=null && tool.equals(p.toolName()))
                        && TemplateWorkflowMetadata.suppliesBoundDiscovery(provider,toolMetadataOrNull(tool))) covered.add(tool);
            }
        }
        if (metadata!=null && !covered.isEmpty()) metadata.put("verifiedWorkflowCoverage",List.copyOf(covered));
        return planExecutionResultCoordinator.consume(new PlanExecutionResultCoordinator.Request(
            stage,
            plan,
            result,
            required, List.copyOf(covered),
            observations,
            metadata
        )).result();
    }

    int maxRewriteTimes(InterpretationPlan plan) {
        int runtimeMaximum = MAX_INTERPRETATION_PLAN_ATTEMPTS - 1;
        if (plan == null || plan.executionPolicy() == null
            || plan.executionPolicy().maxRewriteTimes() == null) {
            return runtimeMaximum;
        }
        return Math.max(0, Math.min(runtimeMaximum, plan.executionPolicy().maxRewriteTimes()));
    }

    Object authoritativeWorkflowDagForContinuation(Object rawDag,
                                                            InterpretationPlan rewrittenPlan,
                                                            Set<String> completedTools) {
        if (!(rawDag instanceof Collection<?> nodes) || nodes.isEmpty()
            || completedTools == null || completedTools.isEmpty()
            || rewrittenPlan == null || rewrittenPlan.steps() == null) {
            return rawDag;
        }
        Set<String> plannedTools = rewrittenPlan.steps().stream()
            .filter(Objects::nonNull)
            .map(InterpretationPlan.Step::toolName)
            .filter(Objects::nonNull)
            .map(this::toolSemanticKey)
            .filter(value -> !value.isBlank())
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Map<String, Long> plannedToolCounts = rewrittenPlan.steps().stream()
            .filter(Objects::nonNull)
            .map(InterpretationPlan.Step::toolName)
            .filter(Objects::nonNull)
            .map(this::toolSemanticKey)
            .filter(value -> !value.isBlank())
            .collect(java.util.stream.Collectors.groupingBy(
                value -> value,
                LinkedHashMap::new,
                java.util.stream.Collectors.counting()
            ));
        Set<String> completedWorkflowTools = completedTools.stream()
            .filter(Objects::nonNull)
            .map(this::toolSemanticKey)
            .filter(value -> !value.isBlank())
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        // A repeated tool represents a completed historical call plus a new refinement call.
        // The original workflow's exactly-once contract has already been satisfied and must not
        // reject the continuation merely because it reuses the same capability with new input.
        Set<String> completedToolsOutsideContinuationContract = completedWorkflowTools.stream()
            .filter(value -> !plannedTools.contains(value)
                || plannedToolCounts.getOrDefault(value, 0L) > 1L)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        if (completedToolsOutsideContinuationContract.isEmpty()) {
            return rawDag;
        }
        List<Map<String, Object>> continuationDag = new ArrayList<>();
        for (Object rawNode : nodes) {
            if (!(rawNode instanceof Map<?, ?> node)) {
                continue;
            }
            String toolName = firstNonBlank(
                stringValue(node.get("tool")),
                stringValue(node.get("toolName"))
            );
            if (completedToolsOutsideContinuationContract.contains(toolSemanticKey(toolName))) {
                continue;
            }
            Map<String, Object> continuationNode = new LinkedHashMap<>();
            node.forEach((key, value) -> {
                if (key != null) {
                    continuationNode.put(String.valueOf(key), value);
                }
            });
            Object dependencies = node.get("dependsOnTools");
            if (dependencies instanceof Collection<?> values) {
                continuationNode.put("dependsOnTools", values.stream()
                    .filter(Objects::nonNull)
                    .filter(value -> !completedToolsOutsideContinuationContract.contains(
                        toolSemanticKey(String.valueOf(value))))
                    .toList());
            }
            continuationDag.add(continuationNode);
        }
        return continuationDag;
    }

    void recordInterpretationPlanEvaluation(
        String stage,
        InterpretationPlanValidator.ValidationResult evaluation,
        Map<String, Object> runtimeAttributes,
        Map<String, Object> metadata
    ) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("stage", stage);
        record.put("valid", evaluation != null && evaluation.valid());
        record.put("executable", evaluation != null && evaluation.executable());
        record.put("approvalRequired", evaluation != null && evaluation.approvalRequired());
        // This metadata is part of the UI event contract. Without it a rejected
        // plan is persisted as a generic lifecycle observation and disappears
        // from the execution timeline, while later successful tool evidence is
        // still rendered in green. Keep the presentation machine-readable; the
        // client must not infer a DAG failure from localized log text.
        record.put("eventKind", "DAG_VALIDATION");
        record.put("eventState", evaluation != null && evaluation.valid() && evaluation.executable()
            ? "PASSED"
            : "FAILED");
        record.put("errors", evaluation == null || evaluation.errors() == null ? List.of() : evaluation.errors());
        record.put("warnings", evaluation == null || evaluation.warnings() == null ? List.of() : evaluation.warnings());
        record.put(
            "approvalRequests",
            evaluation == null || evaluation.approvalRequests() == null ? List.of() : evaluation.approvalRequests()
        );
        addCandidateList(metadataList(metadata, "interpretationPlanEvaluations"), List.of(record));
        if (evaluation == null || !evaluation.valid()) {
            log.warn("InterpretationPlan evaluation rejected stage={} errors={} warnings={}",
                stage,
                evaluation == null || evaluation.errors() == null ? List.of() : evaluation.errors(),
                evaluation == null || evaluation.warnings() == null ? List.of() : evaluation.warnings());
        }
        recordLifecyclePhase(
            runtimeAttributes,
            metadata,
            "plan_evaluation",
            evaluation != null && evaluation.valid()
                ? "InterpretationPlan passed evaluation and may proceed to execution."
                : "InterpretationPlan failed evaluation and will not be executed.",
            record
        );
    }

    void recordInterpretationPlanExecutionStarted(
        String stage,
        InterpretationPlan plan,
        Map<String, Object> runtimeAttributes,
        Map<String, Object> metadata
    ) {
        recordLifecyclePhase(
            runtimeAttributes,
            metadata,
            "step_execution",
            "InterpretationPlan DAG execution started.",
            metadataOf(
                "stage", stage,
                "planVersion", plan == null ? null : plan.version(),
                "stepCount", plan == null || plan.steps() == null ? 0 : plan.steps().size()
            )
        );
    }

    InterpretationPlanRuntime.ExecutionResult planEvaluationFailure(
        String stage,
        InterpretationPlanValidator.ValidationResult evaluation
    ) {
        return planEvaluationFailure(stage, evaluation, null);
    }

    InterpretationPlanRuntime.ExecutionResult planEvaluationFailure(
        String stage,
        InterpretationPlanValidator.ValidationResult evaluation,
        String explicitError
    ) {
        String validationErrors = evaluation == null || evaluation.errors() == null || evaluation.errors().isEmpty()
            ? null
            : evaluation.errors().stream()
                .map(issue -> issue.path() + ": " + issue.message())
                .collect(java.util.stream.Collectors.joining("; "));
        String evaluationError = firstNonBlank(
            explicitError,
            firstNonBlank(validationErrors, "plan evaluation rejected the generated plan")
        );
        return new InterpretationPlanRuntime.ExecutionResult(
            "plan_evaluation_failed",
            false,
            false,
            "InterpretationPlan " + stage + " was not executed: " + evaluationError,
            null,
            List.of(),
            metadataOf(
                "planEvaluationValid", false,
                "planEvaluationStage", stage,
                "planEvaluationError", evaluationError
            ),
            0L
        );
    }

    Map<String, Object> analyzeInterpretationPlanEvidence(
        ChatModel activeChatModel,
        String query,
        String systemPrompt,
        InterpretationPlan plan,
        InterpretationPlanRuntime.ExecutionResult result,
        int iteration,
        List<Map<String, Object>> previousEvidence,
        Map<String, Object> runtimeAttributes,
        Map<String, Object> metadata,
        BooleanSupplier cancellationCheck
    ) {
        checkCancelledUnlessBatchEvidence(cancellationCheck, result, metadata);
        return planEvidenceAnalyzer.analyze(
            activeChatModel, query, systemPrompt, plan, result, iteration,
            previousEvidence, runtimeAttributes, metadata, cancellationCheck);
    }


    List<Map<String, Object>> interpretationToolEvidence(
        InterpretationPlan plan,
        InterpretationPlanRuntime.ExecutionResult result,
        int iteration
    ) {
        return planEvidenceAnalyzer.interpretationToolEvidence(plan, result, iteration);
    }

    List<Map<String, Object>> discoveredExecutorActions(
        Object output,
        String sourceTool,
        Integer sourceStepId
    ) {
        return planEvidenceAnalyzer.discoveredExecutorActions(output, sourceTool, sourceStepId);
    }

    List<Object> pendingEvidenceNextActions(List<Map<String, Object>> toolEvidence) {
        return planEvidenceAnalyzer.pendingEvidenceNextActions(toolEvidence);
    }

    private boolean evidenceSufficient(Map<String, Object> snapshot) {
        return analysisLoopCoordinator.sufficient(snapshot);
    }

    EvidenceAugmentationPolicy.Outcome decideEvidenceAugmentation(
        List<Map<String, Object>> evidenceHistory,
        InterpretationPlanRuntime.ExecutionResult result,
        boolean explorationAvailable,
        boolean authorizationRequired,
        Map<String, Object> metadata
    ) {
        boolean retainedModelReport = metadata != null
            && Boolean.TRUE.equals(metadata.get("semanticClaimPreflightFailed"))
            && metadata.get("unifiedAnalysisReportDraft") instanceof String draft
            && !draft.isBlank()
            && result != null && result.success();
        if (retainedModelReport) {
            // A secondary semantic-product extraction failure must not discard a report that
            // the unified model already authored from successful tool evidence. Close the
            // retrieval loop with limitations; final publication still applies the normal
            // report sanitizer and concrete batch-evidence guards.
            explorationAvailable = false;
            metadata.put("semanticClaimPreflightReportRetained", true);
            metadata.put("semanticClaimPreflightFailureDisposition", "ADVISORY_REPORT_RETAINED");
        }
        return analysisLoopCoordinator.decide(evidenceHistory, result != null && result.success(),
            explorationAvailable, authorizationRequired, metadata);
    }

    /** Compatibility entry point for callers that have not accumulated iteration history yet. */
    EvidenceAugmentationPolicy.Outcome decideEvidenceAugmentation(
        Map<String, Object> evidenceSnapshot,
        InterpretationPlanRuntime.ExecutionResult result,
        boolean explorationAvailable,
        boolean authorizationRequired,
        Map<String, Object> metadata
    ) {
        return decideEvidenceAugmentation(evidenceSnapshot == null
                ? List.of() : List.of(evidenceSnapshot),
            result, explorationAvailable, authorizationRequired, metadata);
    }

    boolean evidenceExplorationAvailable(Map<String, Object> snapshot,
                                         InterpretationPlanRuntime.ExecutionResult result,
                                         List<String> availableTools,
                                         boolean budgetAvailable) {
        if (result != null && "INVALID_PLAN".equals(result.status())) {
            return budgetAvailable && availableTools != null && !availableTools.isEmpty();
        }
        return analysisLoopCoordinator.explorationAvailable(snapshot, result != null && result.success(),
            availableTools != null && !availableTools.isEmpty(), budgetAvailable,
            snapshot != null && !evidenceRefinementRequiredTools(List.of(snapshot), availableTools).isEmpty());
    }


    TaskContract.EvidenceRequirement taskEvidenceRequirement(Map<String, Object> metadata) {
        return analysisLoopCoordinator.evidenceRequirement(metadata);
    }

    boolean usableEvidenceAvailable(Map<String, Object> snapshot) {
        return analysisLoopCoordinator.usableEvidence(snapshot);
    }

    void recordEvidenceAugmentationDecision(
        EvidenceAugmentationPolicy.Outcome outcome,
        int iteration,
        Map<String, Object> runtimeAttributes,
        Map<String, Object> metadata
    ) {
        analysisLoopCoordinator.recordDecision(outcome, iteration, runtimeAttributes, metadata);
    }

    void recordEvidenceStopState(
        Map<String, Object> metadata,
        List<Map<String, Object>> evidenceHistory,
        String stopReason,
        int iterations
    ) {
        analysisLoopCoordinator.recordStop(metadata, evidenceHistory, stopReason, iterations);
    }

    List<RequiredToolExecution> evidenceRefinementRequiredTools(
        List<Map<String, Object>> evidenceHistory,
        List<String> availableTools
    ) {
        boolean sufficient = evidenceHistory == null || evidenceHistory.isEmpty()
            || evidenceSufficient(evidenceHistory.get(evidenceHistory.size() - 1));
        return analysisRefinementCoordinator.requiredTools(
            evidenceHistory, availableTools, sufficient);
    }

    private Map<String, Object> asStringObjectMap(Map<?, ?> source) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (source != null) {
            source.forEach((key, value) -> {
                if (key != null) {
                    values.put(String.valueOf(key), value);
                }
            });
        }
        return values;
    }

    void recordPlanRuntimeResult(String stage,
                                         InterpretationPlanRuntime.ExecutionResult result,
                                         List<InteractionToolTrace> traces,
                                         List<String> observations,
                                         Map<String, Object> metadata) {
        planExecutionObservationCoordinator.record(
            stage, result, traces, observations, metadata);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> metadataList(Map<String, Object> metadata, String key) {
        Object existing = metadata.get(key);
        if (existing instanceof List<?> list) {
            return (List<Map<String, Object>>) list;
        }
        List<Map<String, Object>> values = new ArrayList<>();
        metadata.put(key, values);
        return values;
    }

    List<String> metadataStringList(Map<String, Object> metadata, String key) {
        if (metadata == null || key == null || key.isBlank()) {
            return List.of();
        }
        Object value = metadata.get(key);
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        return list.stream()
            .filter(item -> item != null && !String.valueOf(item).isBlank())
            .map(String::valueOf)
            .toList();
    }

    String templateSelectionFeedbackObservation(String stage,
                                                 InterpretationPlanRuntime.StepExecution step) {
        return planExecutionObservationCoordinator.templateSelectionFeedbackObservation(stage, step);
    }

    /**
     * Lets evidence, rather than a model's optimistic initial rewrite estimate,
     * decide whether another bounded refinement round is still useful. An
     * explicit zero remains the caller's stop decision; positive estimates may
     * expand only when the latest evidence names a tool that is actually in the
     * current availability snapshot.
     */
    int evidenceDrivenRewriteLimit(int configuredMaxRewriteTimes,
                                   EvidenceAugmentationPolicy.Outcome outcome,
                                   List<Map<String, Object>> evidenceHistory,
                                   List<String> availableTools) {
        return analysisRefinementCoordinator.evidenceDrivenRewriteLimit(
            configuredMaxRewriteTimes, outcome,
            !evidenceRefinementRequiredTools(evidenceHistory, availableTools).isEmpty());
    }

    private int collectionSize(Object value) {
        if (value instanceof Collection<?> collection) {
            return collection.size();
        }
        if (value instanceof Map<?, ?> map) {
            return map.size();
        }
        return value == null || String.valueOf(value).isBlank() ? 0 : 1;
    }

    int initialRewriteLimit(int configuredMaxRewriteTimes,
                            EvidenceAugmentationPolicy.Outcome outcome,
                            boolean augmentationOverrideAvailable,
                            boolean executionRecoveryRequired,
                            boolean templateExecutionRetryRequested,
                            boolean toolsAvailable) {
        return analysisRefinementCoordinator.initialRewriteLimit(
            configuredMaxRewriteTimes, outcome, augmentationOverrideAvailable,
            executionRecoveryRequired, templateExecutionRetryRequested, toolsAvailable);
    }

    /**
     * Executes the pending confirmed tool.
     *
     * @param query the query value
     * @param conversationId the conversation id value
     * @param requestId the request id value
     * @param userId the user id value
     * @param tenantId the tenant id value
     * @param tools the tools value
     * @param runtimeAttributes the runtime attributes value
     * @return the operation result
     */
    @SuppressWarnings("unchecked")
    private AgentOrchestrator.ToolCallExecution executePendingConfirmedTool(String query,
                                                          String conversationId,
                                                          String requestId,
                                                          String userId,
                                                          String tenantId,
                                                          List<String> tools,
                                                          Map<String, Object> runtimeAttributes) {
        if (runtimeAttributes == null || runtimeAttributes.isEmpty()) {
            return null;
        }
        Map<String, Object> confirmation = asMap(runtimeAttributes.get("mcpConfirmation"));
        if (confirmation.isEmpty()) {
            return null;
        }
        Map<String, Object> pending = asMap(runtimeAttributes.get("mcpPendingToolExecution"));
        if (pending.isEmpty()) {
            return null;
        }
        String pendingToolName = toolNames.normalizeToolName(stringValue(pending.get("toolName")), tools);
        if (pendingToolName == null || pendingToolName.isBlank() || !tools.contains(pendingToolName)) {
            return null;
        }
        Map<String, Object> arguments = asMap(pending.get("input"));
        // Runtime-owned template batches must be compiled again from current
        // authorized discovery. A persisted UI command cannot restore ownership
        // flags or manufacture the binding context that the MCP kernel requires.
        Object pendingCalls = arguments.get("calls");
        if (pendingCalls instanceof List<?> calls && calls.stream().anyMatch(call ->
                call instanceof Map<?,?> item && item.get("arguments") instanceof Map<?,?> input
                    && input.containsKey(com.chatchat.common.mcp.contract.McpTemplateBindingEvidence.CONTEXT_KEY))) {
            return null;
        }
        Map<String, Object> executionPlan = asMap(pending.get("executionPlan"));
        return executeToolCall(
            pendingToolName,
            new LinkedHashMap<>(arguments),
            conversationId,
            requestId,
            userId,
            tenantId,
            tools,
            executionPlan,
            List.of(),
            runtimeAttributes
        );
    }

    /**
     * Executes the tool call.
     *
     * @param toolName the tool name value
     * @param arguments the arguments value
     * @param conversationId the conversation id value
     * @param requestId the request id value
     * @param userId the user id value
     * @param tenantId the tenant id value
     * @param allowedTools the allowed tools value
     * @param plannerExecutionPlan the planner execution plan value
     * @param runtimeAttributes the runtime attributes value
     * @return the operation result
     */
    private AgentOrchestrator.ToolCallExecution executeToolCall(String toolName,
                                              Map<String, Object> arguments,
                                              String conversationId,
                                              String requestId,
                                              String userId,
                                              String tenantId,
                                              List<String> allowedTools,
                                              Map<String, Object> plannerExecutionPlan,
                                              List<InteractionToolTrace> priorTraces,
                                              Map<String, Object> runtimeAttributes) {
        AgentToolExecutor.Execution execution = toolCallCoordinator.execute(
            toolName, arguments, conversationId, requestId, userId, tenantId,
            allowedTools, plannerExecutionPlan, priorTraces, runtimeAttributes);
        return new AgentOrchestrator.ToolCallExecution(
            execution.trace(), execution.observation(), execution.output());
    }

    private Map<String, Object> attributesWithWorkflowStep(Map<String, Object> runtimeAttributes,
                                                           Integer stepId,
                                                           String toolName) {
        Map<String, Object> attributes = new LinkedHashMap<>(runtimeAttributes == null ? Map.of() : runtimeAttributes);
        if (stepId != null) {
            attributes.put("workflowStepId", stepId);
        }
        if (toolName != null && !toolName.isBlank()) {
            attributes.put("workflowToolName", toolName);
        }
        return attributes;
    }

    Set<String> completedWorkflowToolsFromEvents(Map<String, Object> runtimeAttributes,
                                                         Set<String> fallbackCompletedTools) {
        Set<String> completed = new LinkedHashSet<>(fallbackCompletedTools == null ? Set.of() : fallbackCompletedTools);
        // The execution snapshot is the synchronous completion barrier shared by parallel DAG
        // workers. Merge it before consulting the event journal so an asynchronously published
        // terminal event cannot make an already committed tool look unattempted.
        completed.addAll(metadataStringList(runtimeAttributes, "workflowCompletedTools"));
        String runId = stringValue(runtimeAttributes == null ? null : runtimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE));
        if (runId == null || runId.isBlank()) {
            return completed;
        }
        completed.addAll(workflowStateTracker.completedToolsFromEvents(runStore.events(runId)));
        return completed;
    }

    private Set<String> completedWorkflowToolsWithTraces(Set<String> completedWorkflowTools,
                                                         List<InteractionToolTrace> traces) {
        Set<String> completed = new LinkedHashSet<>(completedWorkflowTools == null ? Set.of() : completedWorkflowTools);
        completed.addAll(workflowStateTracker.completedToolsFromTraces(traces));
        return completed;
    }


    /**
     * Builds the runtime execution plan.
     *
     * @param toolName the tool name value
     * @param arguments the arguments value
     * @param plannerExecutionPlan the planner execution plan value
     * @return the built runtime execution plan
     */
    void runMissingMandatoryWorkflowTools(ChatModel activeChatModel,
                                                   List<InteractionToolTrace> traces,
                                                   List<String> observations,
                                                   String query,
                                                   String conversationId,
                                                   String requestId,
                                                   String userId,
                                                   String tenantId,
                                                   List<String> tools,
                                                   List<String> mandatoryTools,
                                                   List<String> documentIds,
                                                   List<String> documentTags,
                                                   int webSearchResultLimit,
                                                   Map<String, Object> metadata,
                                                   Map<String, Object> runtimeAttributes,
                                                   int maxToolCalls,
                                                   String systemPrompt,
                                                   BooleanSupplier cancellationCheck) {
        MandatoryWorkflowRecoveryCoordinator.Request recoveryRequest =
            new MandatoryWorkflowRecoveryCoordinator.Request(
                activeChatModel, traces, observations, query, conversationId, requestId,
                userId, tenantId, tools, mandatoryTools, documentIds, documentTags,
                webSearchResultLimit, metadata, runtimeAttributes, maxToolCalls,
                systemPrompt, cancellationCheck);
        mandatoryWorkflowRecoveryCoordinator.recover(
            recoveryRequest,
            this::executeToolCall,
            this::authoritativeWorkflowCandidateInput,
            (toolName, input, output) -> {
                MandatoryCandidateReview review = reviewMandatoryDiscoveryCandidates(
                    activeChatModel, query, systemPrompt, cancellationCheck,
                    toolName, input, output, runtimeAttributes,
                    planKernelScope(tenantId, userId, requestId, conversationId, runtimeAttributes),
                    stringValue(metadata.get("modelName")));
                return new MandatoryWorkflowRecoveryCoordinator.SemanticReview(
                    review.required(), review.satisfied(), review.reason(),
                    review.projectedOutput(), review.auditMetadata());
            });
    }

    /**
     * Orders mandatory recovery calls by the authoritative DAG instead of by the
     * incidental order of a bound-tool collection. The latter may be sorted by a
     * repository, UI, or set implementation and is therefore not an execution
     * contract. Dependencies are tool identities published in workflow metadata;
     * no business domain or concrete tool name is encoded here.
     */
    List<String> dependencyOrderedMandatoryFallbackTools(Object authoritativeWorkflowDag,
                                                          Object mcpWorkflow,
                                                          List<String> mandatoryTools,
                                                          Set<String> completedTools) {
        return mandatoryWorkflowTopology.dependencyOrderedFallbackTools(
            authoritativeWorkflowDag, mcpWorkflow, mandatoryTools, completedTools);
    }

    List<String> dependencyOrderedMandatoryFallbackTools(Object authoritativeWorkflowDag,
                                                          List<String> mandatoryTools,
                                                          Set<String> completedTools) {
        return dependencyOrderedMandatoryFallbackTools(
            authoritativeWorkflowDag, null, mandatoryTools, completedTools);
    }

    MandatoryCandidateReview reviewMandatoryDiscoveryCandidates(
        ChatModel activeChatModel,
        String query,
        String systemPrompt,
        BooleanSupplier cancellationCheck,
        String toolName,
        Map<String, Object> input,
        ToolOutput output,
        Map<String, Object> runtimeAttributes
    ) {
        return reviewMandatoryDiscoveryCandidates(activeChatModel, query, systemPrompt, cancellationCheck,
            toolName, input, output, runtimeAttributes, null, null);
    }

    private MandatoryCandidateReview reviewMandatoryDiscoveryCandidates(
        ChatModel activeChatModel, String query, String systemPrompt, BooleanSupplier cancellationCheck,
        String toolName, Map<String, Object> input, ToolOutput output, Map<String, Object> runtimeAttributes,
        KernelDataScope scope, String modelName
    ) {
        boolean assetDiscovery = discoveryResultRole(toolName, output) == ToolWorkflowRole.ASSET_DISCOVERY;
        boolean templateDiscovery = discoveryResultRole(toolName, output) == ToolWorkflowRole.TEMPLATE_DISCOVERY;
        if (!assetDiscovery && !templateDiscovery) {
            return MandatoryCandidateReview.notRequired();
        }
        if (output == null || !output.isSuccess()) {
            return MandatoryCandidateReview.rejected(
                "candidate discovery did not return a successful ToolOutput", Map.of());
        }
        return MandatoryCandidateReview.rejected(
            "CLINE_CANDIDATE_SELECTION_REQUIRED", Map.of("candidateType", assetDiscovery ? "ASSET" : "TEMPLATE"));
    }

    record MandatoryCandidateReview(
        boolean required,
        boolean satisfied,
        String reason,
        Object projectedOutput,
        Map<String, Object> auditMetadata
    ) {
        MandatoryCandidateReview {
            if (auditMetadata == null || auditMetadata.isEmpty()) {
                auditMetadata = Map.of();
            } else {
                Map<String, Object> sanitized = new LinkedHashMap<>();
                auditMetadata.forEach((key, value) -> {
                    if (key != null && value != null) sanitized.put(key, value);
                });
                auditMetadata = Map.copyOf(sanitized);
            }
        }

        static MandatoryCandidateReview notRequired() {
            return new MandatoryCandidateReview(false, true, "not a candidate discovery tool", null, Map.of());
        }

        static MandatoryCandidateReview accepted(String reason, Object output, Map<String, Object> metadata) {
            return new MandatoryCandidateReview(true, true, reason, output, metadata);
        }

        static MandatoryCandidateReview rejected(String reason, Map<String, Object> metadata) {
            return new MandatoryCandidateReview(true, false, reason, null, metadata);
        }
    }

    boolean shouldSuppressLegacyMandatoryFallback(String fallbackTool,
                                                   Map<String, Object> metadata) {
        return mandatoryWorkflowRecoveryPolicy.shouldSuppressLegacyFallback(fallbackTool, metadata);
    }

    List<String> missingRequiredToolInputs(String toolName, Map<String, Object> arguments) {
        return mandatoryWorkflowRecoveryPolicy.missingRequiredInputs(toolName, arguments);
    }

    List<InteractionToolTrace> mandatoryPredecessorTraces(Object authoritativeWorkflowDag,
                                                           List<String> mandatoryTools,
                                                           String fallbackTool,
                                                           List<InteractionToolTrace> traces) {
        return mandatoryWorkflowTopology.predecessorTraces(
            authoritativeWorkflowDag, mandatoryTools, fallbackTool, traces);
    }

    protected Map<String, Object> mandatoryWorkflowResultReview(String toolName, ToolOutput output) {
        return mandatoryWorkflowResultReviewer.review(toolName, output);
    }
    boolean templateExecutionRetryRequested(InterpretationPlanRuntime.ExecutionResult result) {
        return result != null && result.steps() != null && result.steps().stream()
            .filter(Objects::nonNull)
            .map(InterpretationPlanRuntime.StepExecution::metadata)
            .filter(Objects::nonNull)
            .anyMatch(metadata -> Boolean.TRUE.equals(metadata.get("templateExecutionRetryRequested")));
    }

    protected Map<String, Object> mandatoryWorkflowPredecessorReview(
        String fallbackTool,
        List<InteractionToolTrace> predecessorTraces
    ) {
        return mandatoryWorkflowResultReviewer.reviewPredecessors(fallbackTool, predecessorTraces);
    }
    private Map<String, Object> authoritativeWorkflowCandidateInput(
        Map<String, Object> runtimeAttributes,
        String toolName
    ) {
        if (runtimeAttributes == null || toolName == null
            || !(runtimeAttributes.get("authoritativeWorkflowCandidateInputs") instanceof Map<?, ?> rawInputs)) {
            return Map.of();
        }
        for (Map.Entry<?, ?> entry : rawInputs.entrySet()) {
            if (!toolNames.sameToolName(toolName, stringValue(entry.getKey()))
                || !(entry.getValue() instanceof Map<?, ?> rawInput)) {
                continue;
            }
            return new LinkedHashMap<>(asStringObjectMap(rawInput));
        }
        return Map.of();
    }

    /**
     * Performs the as map operation.
     *
     * @param data the data value
     * @return the operation result
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object data) {
        if (data instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        if (data instanceof String text && !text.isBlank()) {
            try {
                return objectMapper.readValue(text, Map.class);
            } catch (Exception ex) {
                return Map.of();
            }
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(extractJsonObject(raw), Map.class);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private String extractJsonObject(String raw) {
        String text = raw == null ? "" : raw.trim();
        int blockStart = text.indexOf("```");
        if (blockStart >= 0) {
            int firstBrace = text.indexOf('{', blockStart);
            int lastBrace = text.lastIndexOf('}');
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                return text.substring(firstBrace, lastBrace + 1);
            }
        }
        int firstBrace = text.indexOf('{');
        int lastBrace = text.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return text.substring(firstBrace, lastBrace + 1);
        }
        return text;
    }

    void recordDataAcquisition(Map<String, Object> runtimeAttributes, Map<String, Object> metadata,
                               String state, Map<String, Object> facts) {
        if (!Boolean.TRUE.equals(runtimeAttributes.get("runtimeAssembledWorkflow"))) return;
        var details = new LinkedHashMap<>(facts);
        details.put("eventKind", "WORKFLOW_NODE");
        details.put("nodeType", "DATA_ACQUISITION");
        details.put("eventState", state);
        recordLifecyclePhase(runtimeAttributes, metadata, "data_acquisition", "Java authorized data acquisition", details);
    }

    private void recordLifecyclePhase(Map<String, Object> runtimeAttributes,
                                      Map<String, Object> metadata,
                                      String phase,
                                      String content,
                                      Map<String, Object> phaseMetadata) {
        if (phase == null || phase.isBlank()) {
            return;
        }
        Map<String, Object> values = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        values.put("type", "lifecycle");
        values.put("workflow", WORKFLOW_PROBLEM_SOLVING);
        values.put("lifecyclePhase", phase);
        values.put("createdAt", now);
        values.putAll(phaseMetadata == null ? Map.of() : phaseMetadata);
        if (metadata != null) {
            List<Map<String, Object>> phases = metadataList(metadata, "agentLifecyclePhases");
            if (!phases.isEmpty()) {
                Map<String, Object> previous = phases.get(phases.size() - 1);
                long previousAt = runtimeGuard.runtimeLong(previous.get("createdAt"), now);
                long duration = Math.max(0L, now - previousAt);
                previous.put("durationMs", duration);
                @SuppressWarnings("unchecked")
                Map<String, Object> durations = metadata.get("agentPhaseDurationsMs") instanceof Map<?, ?> map
                    ? (Map<String, Object>) map : new LinkedHashMap<>();
                durations.merge(String.valueOf(previous.get("lifecyclePhase")), duration,
                    (left, right) -> ((Number) left).longValue() + ((Number) right).longValue());
                metadata.put("agentPhaseDurationsMs", durations);
            }
            phases.add(values);
            if (!phases.isEmpty()) {
                long firstAt = runtimeGuard.runtimeLong(phases.get(0).get("createdAt"), now);
                metadata.put("executionElapsedMs", Math.max(0L, now - firstAt));
            }
        }
        log.info("agentLifecycle phase={} runId={} content={}",
            phase,
            firstNonBlank(stringValue(runtimeAttributes == null ? null : runtimeAttributes.get(AGENT_RUN_ID_ATTRIBUTE)), ""),
            content);
        runResultAdapter.recordRuntimeObservation(
            runtimeAttributes,
            AGENT_RUN_ID_ATTRIBUTE,
            content,
            "agent_lifecycle",
            values
        );
    }

    /**
     * Exposes the Knowledge Planner/Context Compiler hand-off in the normal Runtime trace.
     * The event deliberately carries only provenance and budget data; compiled document text
     * remains in the bounded runtime attribute and is never copied into UI event payloads.
     */
    private void recordDomainKnowledgeCompilation(Map<String, Object> runtimeAttributes,
                                                  Map<String, Object> metadata) {
        var skillAnalysisContext = com.chatchat.agents.runtime.context.SkillAnalysisContext.from(runtimeAttributes);
        if (!skillAnalysisContext.isEmpty()) {
            metadata.put(com.chatchat.agents.runtime.context.SkillAnalysisContext.ATTRIBUTE, skillAnalysisContext);
            runResultAdapter.recordRuntimeObservation(runtimeAttributes, AGENT_RUN_ID_ATTRIBUTE,
                "Skill methodology snapshot inherited by analysis workflow", "skill_analysis_context",
                metadataOf("status", skillAnalysisContext.get("status"), "fingerprint", skillAnalysisContext.get("fingerprint"),
                    "skills", skillAnalysisContext.get("skills"), "stages", com.chatchat.agents.runtime.context.SkillAnalysisContext.STAGES));
        }
        Map<String, Object> knowledge = objectMap(runtimeAttributes == null
            ? null : runtimeAttributes.get(com.chatchat.common.knowledge.runtime.KnowledgeContext.RUNTIME_ATTRIBUTE));
        Map<String, Object> domainSkillContext = objectMap(runtimeAttributes == null
            ? null : runtimeAttributes.get(com.chatchat.common.skills.DomainSkillRuntimePort.PLANNING_CONTEXT_ATTRIBUTE));
        if (!skillAnalysisContext.isEmpty()) {
            domainSkillContext = com.chatchat.agents.runtime.context.SkillAnalysisContext.planningProjection(
                skillAnalysisContext, stringList(domainSkillContext.get("configuredSkillIds")));
        }
        metadata.put(com.chatchat.common.skills.DomainSkillRuntimePort.PLANNING_CONTEXT_ATTRIBUTE, domainSkillContext);
        List<Map<String, Object>> selectedDomainSkills = objectMapList(domainSkillContext.get("skills"));
        List<Map<String, Object>> routedDomainSkills = objectMapList(domainSkillContext.get("activatedSkills"));
        List<Map<String, Object>> activatedDomainSkills = routedDomainSkills.isEmpty()
            && "domain_skill_planning.v1".equals(stringValue(domainSkillContext.get("schemaVersion")))
            ? selectedDomainSkills : routedDomainSkills;
        if (knowledge.isEmpty() && domainSkillContext.isEmpty()) return;
        List<Map<String, Object>> sources = objectMapList(knowledge.get("sources"));
        List<Map<String, Object>> activatedSkills = new ArrayList<>(objectMapList(knowledge.get("activatedSkills")));
        activatedDomainSkills.stream().map(skill -> metadataOf(
            "instanceId", skill.get("id"),
            "skillType", "DOMAIN_SKILL",
            "goal", skill.get("name"),
            "category", skill.get("category"),
            "source", "SELECTED_DOMAIN_SKILL"
        )).forEach(activatedSkills::add);
        List<String> skillTypes = activatedSkills.stream()
            .map(skill -> firstNonBlank(stringValue(skill.get("skillType")), "UNKNOWN"))
            .distinct()
            .toList();
        String activatedSkillSummary = activatedSkills.stream()
            .map(skill -> firstNonBlank(stringValue(skill.get("skillType")), "UNKNOWN")
                + ":" + firstNonBlank(stringValue(skill.get("goal")), stringValue(skill.get("instanceId"))))
            .toList().toString();
        Map<String, Object> extractedEvent = metadataOf(
            "type", "knowledge_skill_lifecycle",
            "eventKind", "KNOWLEDGE_SKILLS",
            "eventState", "COMPLETED",
            "stage", "SKILLS_EXTRACTED",
            "schemaVersion", firstNonBlank(stringValue(knowledge.get("schemaVersion")),
                stringValue(domainSkillContext.get("schemaVersion"))),
            "status", domainSkillContext.isEmpty() ? knowledge.get("status") : domainSkillContext.get("status"),
            "skillCount", activatedSkills.size(),
            "activatedSkills", activatedSkills,
            "domainSkillCount", selectedDomainSkills.size(),
            "activatedDomainSkillCount", activatedDomainSkills.size(),
            "methodologyFingerprint", skillAnalysisContext.getOrDefault("fingerprint", ""),
            "methodologyStatus", skillAnalysisContext.getOrDefault("status", ""),
            "skillTypes", skillTypes
        );
        runResultAdapter.recordRuntimeObservation(runtimeAttributes, AGENT_RUN_ID_ATTRIBUTE,
            "Knowledge Skill routing completed: activated " + activatedSkills.size()
                + " Knowledge Skill(s), selected " + selectedDomainSkills.size()
                + " domain skill(s) " + activatedSkillSummary,
            "knowledge_skills", extractedEvent);
        boolean applied = Boolean.TRUE.equals(knowledge.get("used")) || !activatedDomainSkills.isEmpty();
        Map<String, Object> appliedEvent = metadataOf(
            "type", "knowledge_skill_lifecycle",
            "eventKind", "KNOWLEDGE_SKILLS",
            "eventState", applied ? "APPLIED" : "NOT_APPLIED",
            "stage", "CONTEXT_APPLIED",
            "schemaVersion", firstNonBlank(stringValue(knowledge.get("schemaVersion")),
                stringValue(domainSkillContext.get("schemaVersion"))),
            "status", domainSkillContext.isEmpty() ? knowledge.get("status") : domainSkillContext.get("status"),
            "applied", applied,
            "skillCount", activatedSkills.size(),
            "activatedSkills", activatedSkills,
            "domainSkillCount", selectedDomainSkills.size(),
            "activatedDomainSkillCount", activatedDomainSkills.size(),
            "methodologyFingerprint", skillAnalysisContext.getOrDefault("fingerprint", ""),
            "methodologyStatus", skillAnalysisContext.getOrDefault("status", ""),
            "sourceCount", sources.size(),
            "sources", sources.stream().map(source -> metadataOf(
                "documentId", source.get("documentId"),
                "documentName", source.get("documentName"),
                "section", source.get("section"),
                "citation", source.get("citation")
            )).toList(),
            "skillTypes", skillTypes,
            "estimatedTokens", knowledge.getOrDefault("estimatedTokens", 0),
            "maxTokens", knowledge.getOrDefault("maxTokens", 0),
            "truncated", knowledge.getOrDefault("truncated", false),
            "currentFactAuthority", false
        );
        metadata.put("domainKnowledgeContext", knowledge);
        metadata.put("domainKnowledgeSourceCount", sources.size());
        metadata.put("selectedDomainSkillCount", selectedDomainSkills.size());
        metadata.put("activatedDomainSkillCount", activatedDomainSkills.size());
        metadata.put("selectedDomainSkills", selectedDomainSkills.stream().map(skill -> metadataOf(
            "id", skill.get("id"), "name", skill.get("name"), "category", skill.get("category"))).toList());
        runResultAdapter.recordRuntimeObservation(runtimeAttributes, AGENT_RUN_ID_ATTRIBUTE,
            (applied ? "领域知识已应用到分析流程，共使用 " : "领域知识未应用到分析流程，共使用 ") + sources.size() + " 个文档来源、"
                + activatedSkills.size() + " 个 Knowledge Skill、"
                + selectedDomainSkills.size() + " 个领域技能。",
            "knowledge_skills", appliedEvent);
    }

    private static void recordBusinessRoute(String requestId, Map<String,Object> metadata, BusinessExecutionMode.Reason reason) {
        String selected = reason == BusinessExecutionMode.Reason.NATIVE_ELIGIBLE ? "OPENCODE" : "JAVA_DAG";
        metadata.put("businessExecutionRequested", BusinessExecutionMode.configured().name());
        metadata.put("businessExecutionSelected", selected);
        metadata.put("businessExecutionReason", reason.name());
        log.info("[{}] Business execution requested={} selected={} reason={}", requestId,
            BusinessExecutionMode.configured(), selected, reason);
    }

}
