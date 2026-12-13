package com.chatchat.agents.orchestration;

import com.chatchat.agents.assessment.EvidenceAugmentationPolicy;
import com.chatchat.agents.orchestration.answer.AgentAnswerFinalizationPort;
import com.chatchat.agents.orchestration.planning.execution.AgentPlanExecutionBridge;
import com.chatchat.agents.orchestration.planning.snapshot.InterpretationPlanSnapshotService;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.ToolMetadata;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph.Phase.END;
import static com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph.Phase.FINAL_INITIAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class InterpretationRefinementAdmissionTest {
    @Test
    void directRetrievalUsesFrozenClineEvidenceEvenWithAnActionWorkflowFamily() throws Exception {
        var host = mock(AgentOrchestrationEngine.class);
        var registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata("evidence_lookup")).thenReturn(
            ToolMetadata.builder().id("evidence_lookup").dataType("DOCUMENT_SEARCH").build());
        set(host, "toolRegistry", registry);
        var metadata = new LinkedHashMap<String, Object>();
        var session = querySession(host, metadata);
        var result = new InterpretationPlanRuntime.ExecutionResult(
            "completed", true, false, null, null, List.of(), Map.of(), 1L);
        set(session, "firstResult", result);
        set(session, "planAttemptResults", List.of(result));

        assertThat(session.initialAnalysis()).isEqualTo(FINAL_INITIAL);
        assertThat(metadata).containsEntry("analysisExecutionMode", "CODING_OWNED_DATA_ANALYSIS");
        verify(host).analyzeClaimAdmissionCoverage(any(), anyString(), eq(result), eq(List.of(result)),
            argThat(attributes -> "CODING_OWNED_DATA_ANALYSIS".equals(attributes.get("analysisExecutionMode"))),
            eq(metadata), any());
        verify(host, never()).decideEvidenceAugmentation(anyList(), any(), anyBoolean(), anyBoolean(), anyMap());
    }

    @Test
    void acquisitionPreflightFailureRetainsItsReasonAndDoesNotAttemptRefinement() throws Exception {
        var host = mock(AgentOrchestrationEngine.class);
        var finalizer = mock(AgentAnswerFinalizationPort.class);
        var bridge = mock(AgentPlanExecutionBridge.class);
        set(host, "toolRegistry", mock(ToolRegistry.class));
        set(host, "answerFinalizer", finalizer);
        set(host, "planExecutionBridge", bridge);
        set(host, "planSnapshotService", mock(InterpretationPlanSnapshotService.class));
        var metadata = new LinkedHashMap<String, Object>();
        var session = querySession(host, metadata);
        set(session, "initialEvaluation", new InterpretationPlanValidator.ValidationResult(
            true, true, false, List.of(), List.of(), List.of(), List.of()));
        var failure = Map.of("stepId", 1, "toolName", "evidence_lookup",
            "errorCode", "MCP_CONTRACT_PREFLIGHT_FAILED", "findingCodes", List.of("MCP_INPUT_SCHEMA_MISSING"));
        when(bridge.consume(any(), any())).thenReturn(new InterpretationPlanRuntime.ExecutionResult(
            "RESOURCE_PREFLIGHT_FAILED", false, false, "Rejected by preflight", null, List.of(),
            Map.of("planResourcePreflight", Map.of("failures", List.of(failure))), 1L));

        assertThat(session.initialData()).isEqualTo(END);
        assertThat(metadata).containsEntry("errorCode", "RESOURCE_PREFLIGHT_FAILED")
            .containsEntry("fatalExecutionBlocked", true).containsEntry("interpretationPlanFinalResultProduced", false);
        verify(host).recordDataAcquisition(anyMap(), eq(metadata), eq("FAILED"), argThat(facts ->
            "RESOURCE_PREFLIGHT_FAILED".equals(facts.get("executionStatus"))
                && List.of(failure).equals(facts.get("resourcePreflightFailures"))));
        verify(finalizer).finishExecution(contains("未执行查询"), anyList(), eq(metadata), anyList());
        verify(host, never()).decideEvidenceAugmentation(anyList(), any(), anyBoolean(), anyBoolean(), anyMap());
    }

    @Test
    void requiredEvidenceGapReturnsAnExplicitFailureWithoutInvokingSynthesis() throws Exception {
        var host = mock(AgentOrchestrationEngine.class);
        var finalizer = mock(AgentAnswerFinalizationPort.class);
        set(host, "answerFinalizer", finalizer);
        var metadata = new LinkedHashMap<String, Object>();
        var session = querySession(host, metadata);
        set(session, "latestAugmentationDecision", new EvidenceAugmentationPolicy.Outcome(
            EvidenceAugmentationPolicy.CONTRACT_VERSION, EvidenceAugmentationPolicy.Decision.NO_EVIDENCE,
            false, false, "No usable evidence"));

        assertThat(session.finalInitial()).isEqualTo(END);
        assertThat(metadata).containsEntry("errorCode", "NO_EVIDENCE").containsEntry("fatalExecutionBlocked", true);
        verify(finalizer).finishExecution(contains("未取得可用证据"), anyList(), eq(metadata), anyList());
        verify(host, never()).synthesizeInterpretationPlanAnswer(any(), anyString(), any(), anyList(),
            anyMap(), anyMap(), any(), anyString(), any());
    }

    @Test
    void dataAnalysisSkipsJavaEvidenceExplorationAndGoesDirectlyToCodingCoverage() throws Exception {
        AgentOrchestrationEngine host = mock(AgentOrchestrationEngine.class);
        var metadata = new LinkedHashMap<String, Object>();
        var result = new InterpretationPlanRuntime.ExecutionResult(
            "completed", true, false, null, null, List.of(), Map.of(), 1L);
        var coverage = new AgentOrchestrationEngine.RecordCoverageBundle(
            "", "", List.of(), 1, 1, 1, false, true, true, true, 0, List.of(), List.of());
        when(host.analyzeClaimAdmissionCoverage(any(), anyString(), eq(result), anyList(), anyMap(),
            eq(metadata), any())).thenReturn(coverage);
        var session = new InterpretationAnalysisSession(host, null, mock(ChatModel.class), "analyze", "", "tenant",
            "request", "conversation", "user", List.of("query"), Map.of("workflowFamily", "DATA_ANALYSIS"),
            new ArrayList<>(), new ArrayList<>(), metadata, List.of(), List.of(), 5, 10, () -> false);
        set(session, "firstResult", result);
        set(session, "planAttemptResults", List.of(result));

        assertThat(session.initialAnalysis()).isEqualTo(
            com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph.Phase.FINAL_INITIAL);
        assertThat(metadata).containsEntry("analysisExecutionMode", "CODING_OWNED_DATA_ANALYSIS")
            .containsEntry("javaEvidenceExplorationSkipped", true)
            .containsEntry("javaEvidenceAugmentationSkipped", true);
        verify(host).analyzeClaimAdmissionCoverage(any(), anyString(), eq(result), anyList(), anyMap(), eq(metadata), any());
        verify(host, never()).analyzeInterpretationPlanEvidence(any(), anyString(), anyString(), any(), any(), anyInt(),
            anyList(), anyMap(), anyMap(), any());
    }

    @Test
    void supplementalDiscoveryGoesToSynthesisWithoutAnalysisOrRewrite() {
        AgentOrchestrationEngine host = mock(AgentOrchestrationEngine.class);
        var metadata = new LinkedHashMap<String, Object>();
        var session = new InterpretationAnalysisSession(host, null, mock(ChatModel.class), "question", "", "t",
            "r", "c", "u", List.of("opaque"), Map.of("discoveryEvidenceSupplemental", true),
            new ArrayList<>(), new ArrayList<>(), metadata, List.of(), List.of(), 5, 10, () -> false);
        assertThat(session.initialAnalysis()).isEqualTo(
            com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph.Phase.FINAL_SUPPLEMENTAL);
        assertThat(metadata).containsEntry("interpretationPlanRewriteCount", 0);
        verifyNoInteractions(host);
    }

    @Test
    void evidenceAdmittedByTheSharedAdapterSkipsLegacyExplorationWithoutAnIntentMarker() throws Exception {
        var host = mock(AgentOrchestrationEngine.class);
        var metadata = new LinkedHashMap<String, Object>();
        var model = mock(ChatModel.class);
        var result = new InterpretationPlanRuntime.ExecutionResult(
            "completed", true, false, null, null, List.of(), Map.of(), 1L);
        when(host.analyzeClaimAdmissionCoverage(eq(model), anyString(), eq(result), anyList(), anyMap(),
            eq(metadata), any())).thenAnswer(call -> {
                metadata.put("codingOwnedAnalysisActive", true);
                return new AgentOrchestrationEngine.RecordCoverageBundle(
                    "", "", List.of(), 1, 1, 1, false, true, true, true, 0, List.of(), List.of());
            });
        var session = new InterpretationAnalysisSession(host, null, model, "summarize authorized results", "", "t",
            "r", "c", "u", List.of("lookup", "execute"), Map.of(),
            new ArrayList<>(), new ArrayList<>(), metadata, List.of(), List.of(), 5, 10, () -> false);
        set(session, "firstResult", result);
        set(session, "planAttemptResults", List.of(result));

        assertThat(session.initialAnalysis()).isEqualTo(FINAL_INITIAL);
        assertThat(metadata).containsEntry("javaEvidenceExplorationSkipped", true)
            .containsEntry("javaEvidenceAugmentationSkipped", true);
        verify(host).analyzeClaimAdmissionCoverage(eq(model), anyString(), eq(result), anyList(), anyMap(),
            eq(metadata), any());
        verify(host, never()).analyzeInterpretationPlanEvidence(any(), anyString(), anyString(), any(), any(),
            anyInt(), anyList(), anyMap(), anyMap(), any());
        verify(host, never()).decideEvidenceAugmentation(anyList(), any(), anyBoolean(), anyBoolean(), anyMap());
    }

    private InterpretationAnalysisSession querySession(AgentOrchestrationEngine host, Map<String, Object> metadata)
        throws Exception {
        var retrieval = new InterpretationPlan.Step(1, "mcp_tool", "evidence_lookup", Map.of(), List.of(), null, null);
        var finalAnswer = new InterpretationPlan.Step(2, "final_answer", null, Map.of(), List.of(1), null, null);
        var plan = new InterpretationPlan("1.0", null, null,
            new InterpretationPlan.Plan(List.of(retrieval, finalAnswer)), null, null);
        var session = new InterpretationAnalysisSession(host, plan, mock(ChatModel.class), "question", "", "tenant",
            "request", "conversation", "user", List.of("evidence_lookup"), Map.of("workflowFamily", "ACTION"),
            new ArrayList<>(), new ArrayList<>(), metadata, List.of(), List.of(), 5, 10, () -> false);
        set(session, "evidenceHistory", new ArrayList<>());
        return session;
    }

    private void set(Object target, String name, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
