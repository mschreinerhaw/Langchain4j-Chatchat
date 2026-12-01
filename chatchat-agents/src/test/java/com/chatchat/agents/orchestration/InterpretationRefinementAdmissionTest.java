package com.chatchat.agents.orchestration;

import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class InterpretationRefinementAdmissionTest {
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

    private void set(Object target, String name, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
