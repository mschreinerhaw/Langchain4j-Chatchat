package com.chatchat.agents.orchestration.analysis.graph;

import com.chatchat.agents.orchestration.AgentRunResultAdapter;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator.Dataset;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisCoverageCoordinator;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class HarnessPromptAuditTest {
    @Test void measuresTheObjectiveHandedToNativeCodingWithFixedDataAndGuidance() {
        String objective = "Inspect authorized evidence";
        var context = new LinkedHashMap<String, Object>();
        context.put("modelAnalysisProtocol", "model_native_analysis.v2");
        context.put("skillAnalysisContext", Map.of("guidance", "Distinguish observations and hypotheses"));
        context.put("analysisInterpretationPlan", Map.of("notes", "Planning method ".repeat(50)));
        var source = new Dataset("source", Map.of("unit", "text"),
            List.of(Map.of("text", "Evidence ".repeat(600))));
        var data = mock(AnalysisEvidenceCoordinator.class);
        when(data.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(source), List.of()));
        var port = mock(AnalysisCodingPort.class);
        when(port.executePrimaryAnalysis(any(), any(), any())).thenAnswer(invocation -> {
            AnalysisCoverageCoordinator.Request request = invocation.getArgument(0);
            byte[] instruction = request.query().getBytes(StandardCharsets.UTF_8);
            assertThat(instruction).containsExactly(objective.getBytes(StandardCharsets.UTF_8));
            assertThat(request.metadata()).doesNotContainKey("modelAnalysisProtocol");
            Map<String, Dataset> inputs = invocation.getArgument(1);
            assertThat(inputs).containsOnlyKeys("source").containsEntry("source", source);
            inputs.put("result", new Dataset("result", Map.of(), List.of(Map.of("reportMarkdown", "Supported answer",
                "analysisStatus", "COMPLETE", "evidenceReferences", List.of("source"), "limitations", List.of()))));
            return Map.of("resultAvailable", true, "datasetReference", "result");
        });
        var coordinator = new AnalysisCoverageCoordinator(mock(AgentRunResultAdapter.class), "agentRunId", data,
            AnalysisEvidenceSpillStore.disabled(), new AnalysisCoverageCoordinator.Configuration(8));
        coordinator.setCodingPort(port);
        var model = mock(ChatModel.class);
        var execution = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, null, List.of(), Map.of(), 1);
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, objective, execution,
            Map.of("taskType", "DATA_ANALYSIS"), context, () -> false, () -> {},
            GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "session"), null));
        verifyNoInteractions(model);
        verify(port).executePrimaryAnalysis(any(), any(), any());
        assertThat(context).containsEntry("modelNativeReportDraft", "Supported answer");
    }
}
