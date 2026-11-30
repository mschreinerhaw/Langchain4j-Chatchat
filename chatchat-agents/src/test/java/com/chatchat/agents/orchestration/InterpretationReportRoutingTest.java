package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.common.runtime.coding.VisualReportMode;
import dev.langchain4j.model.chat.ChatModel;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InterpretationReportRoutingTest {
    @Test
    void routesAuthorizedActionResultsWithVisualPreferenceToNativeReportCoverage() throws Exception {
        var host = mock(AgentOrchestrationEngine.class);
        var model = mock(ChatModel.class);
        var step = new InterpretationPlanRuntime.StepExecution(1, "mcp_tool", "authorized_reader", true,
            Map.of("items", List.of(Map.of("value", 1))), null, null, null, 1L, Map.of());
        var result = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null,
            null, List.of(step), Map.of(), 1L);
        var metadata = new LinkedHashMap<String, Object>();
        var session = new InterpretationAnalysisSession(host, null, model, "Show the observed values", "",
            "tenant", "request", "conversation", "user", List.of("authorized_reader"),
            Map.of("workflowFamily", "ACTION", "reportMode", "visual"), new ArrayList<>(),
            new ArrayList<>(), metadata, List.of(), List.of(), 5, 10, () -> false);
        set(session, "firstResult", result);
        set(session, "planAttemptResults", List.of(result));

        assertThat(session.initialAnalysis()).isEqualTo(InterpretationAnalysisGraph.Phase.FINAL_INITIAL);
        verify(host).analyzeClaimAdmissionCoverage(eq(model), anyString(), eq(result), anyList(),
            argThat(attributes -> VisualReportMode.analysisRequested(attributes)
                && "ACTION".equals(attributes.get("workflowFamily"))),
            eq(metadata), any());
        assertThat(metadata).containsEntry("javaEvidenceExplorationSkipped", true);
        verify(host, never()).analyzeInterpretationPlanEvidence(any(), anyString(), anyString(), any(), any(),
            anyInt(), anyList(), anyMap(), anyMap(), any());
        verifyNoInteractions(model);
    }

    private static void set(InterpretationAnalysisSession session, String fieldName, Object value) throws Exception {
        var field = InterpretationAnalysisSession.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(session, value);
    }
}
