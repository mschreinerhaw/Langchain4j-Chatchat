package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator.Dataset;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisCoverageCoordinator;
import com.chatchat.agents.orchestration.analysis.graph.AnalysisCodingPort;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CodingToolReviewBenchmarkTest {
    @Test
    void admittedDirectEvidenceReachesCodingWithNoJavaReviewerModelCalls() throws Exception {
        var model = mock(ChatModel.class);
        var port = mock(AnalysisCodingPort.class);
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        var rows = List.<Map<String, Object>>of(Map.of("amount", "100.10"), Map.of("amount", "53.07"));
        var input = new Dataset("direct-amounts", Map.of(), rows);
        var metadata = new LinkedHashMap<String, Object>();
        when(evidence.project(any(), any()))
            .thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(input), List.of()));
        var coordinator = new AnalysisCoverageCoordinator(mock(AgentRunResultAdapter.class), "runId", evidence,
            AnalysisEvidenceSpillStore.disabled(), new AnalysisCoverageCoordinator.Configuration(8));
        coordinator.setCodingPort(port);
        doAnswer(call -> {
            Map<String, Dataset> authorizedInputs = call.getArgument(1);
            assertThat(authorizedInputs).containsOnlyKeys("direct-amounts");
            assertThat(authorizedInputs.get("direct-amounts").handle().contentSha256())
                .isEqualTo(input.handle().contentSha256());
            authorizedInputs.put("coding-result", new Dataset("coding-result", Map.of(), List.of(Map.of(
                "reportMarkdown", "The two delivered amounts were analyzed.",
                "analysisStatus", "COMPLETE", "evidenceReferences", List.of("direct-amounts")))));
            return Map.of("taskId", "coding-review-fixture", "resultAvailable", true,
                "datasetReference", "coding-result", "authorizedEvidenceReferences", List.of("direct-amounts"));
        }).when(port).executePrimaryAnalysis(any(), any(), any());

        var execution = new InterpretationPlanRuntime.StepExecution(1, "mcp_tool", "fixture_direct",
            true, Map.of("rows", rows), null, null, null, 0L);
        var acquisition = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, null,
            List.of(execution), Map.of(), 1);
        var scope = GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation");

        long started = System.nanoTime();
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, "Analyze the delivered amounts", acquisition,
            Map.of("taskType", "DATA_ANALYSIS"), metadata, () -> false, () -> {}, scope, null));
        double elapsedMillis = (System.nanoTime() - started) / 1_000_000.0;
        verify(port, times(1)).executePrimaryAnalysis(any(), any(), any());
        verifyNoInteractions(model);
        assertThat(metadata).containsEntry("analysisSynthesisBarrierReady", true)
            .containsEntry("javaContentAnalysisModelCallCount", 0)
            .containsEntry("codingOwnedReportEvidenceReferences", List.of("direct-amounts"));

        var report = Map.of("measurement", "CURRENT_RUNTIME_WITH_STUB_CODING_PORT",
            "javaReviewerModelCalls", 0, "orchestrationWallMs", elapsedMillis,
            "accepted", true, "businessCorrectness", "NOT_MEASURED");
        var path = Path.of("target/runtime-review-cleanup/reviewer-benchmark.json");
        Files.createDirectories(path.getParent());
        Files.writeString(path, ModelProtocolJson.compact(report));
    }
}
