package com.chatchat.agents.orchestration.analysis.prompt;

import com.chatchat.agents.orchestration.AgentRunResultAdapter;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator.Dataset;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisCoverageCoordinator;
import com.chatchat.agents.orchestration.analysis.graph.AnalysisCodingPort;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdaptiveBusinessAnalysisPromptSynthesizerTest {
    private static final GovernanceIsolationScope SCOPE = GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation");

    @Test
    void handsOffTheOriginalQuestionAndAuthorizedHandleWithoutPreparingAModelPrompt() {
        var source = dataset("observations", Map.of("schema", Map.of("type", "numeric")), 18);
        run("Explain the observed series.", List.of(source), SCOPE, (request, inputs) -> {
            assertThat(request.query()).isEqualTo("Explain the observed series.");
            assertThat(inputs).containsOnlyKeys("observations");
            assertThat(inputs.get("observations").handle().contentSha256()).isEqualTo(source.handle().contentSha256());
            assertThat(request.query()).doesNotContain("row-private-sentinel");
            return result(inputs, "observations");
        });
    }

    @Test
    void preservesDeclaredTimeBasisForClineWithoutClaimingATrend() {
        var source = dataset("snapshot", Map.of("timeBasis", "single-observation"), 18);
        run("Describe the observation.", List.of(source), SCOPE, (request, inputs) -> {
            assertThat(inputs.get("snapshot").analysisContext()).containsEntry("timeBasis", "single-observation");
            assertThat(request.query()).isEqualTo("Describe the observation.");
            return result(inputs, "snapshot");
        });
    }

    @Test
    void malformedNativeResultDoesNotCauseJavaToSynthesizeAFallbackAnalysis() {
        assertThatThrownBy(() -> run("Describe the observation.", List.of(dataset("snapshot", Map.of(), 9)),
            SCOPE, (request, inputs) -> Map.of("resultAvailable", true, "datasetReference", "unregistered")))
            .hasMessageContaining("not registered in the authorized analysis scope");
    }

    @Test
    void keepsAllDatasetIdentitiesWithoutCopyingLongSourceDescriptionsIntoTheQuestion() {
        String description = "dataset-semantic-metadata-".repeat(1_200);
        var sources = List.of(dataset("left", Map.of("description", description), 1),
            dataset("right", Map.of("description", description), 2),
            dataset("third", Map.of("description", description), 3));
        run("Compare every dataset.", sources, SCOPE, (request, inputs) -> {
            assertThat(inputs).containsOnlyKeys("left", "right", "third");
            assertThat(request.query()).isEqualTo("Compare every dataset.");
            return result(inputs, "left");
        });
    }

    @Test
    void repeatedQuestionUsesTheCurrentSnapshotInsteadOfAnEarlierAnalysisContract() {
        var first = dataset("snapshot", Map.of(), 5);
        var second = dataset("snapshot", Map.of(), 10);
        assertThat(second.handle().contentSha256()).isNotEqualTo(first.handle().contentSha256());
        for (var snapshot : List.of(first, second)) {
            run("Describe the observation.", List.of(snapshot), SCOPE, (request, inputs) -> {
                assertThat(inputs.get("snapshot").handle().contentSha256()).isEqualTo(snapshot.handle().contentSha256());
                return result(inputs, "snapshot");
            });
        }
    }

    static Dataset dataset(String reference, Map<String, Object> dataContext, int value) {
        return new Dataset(reference, dataContext, List.of(Map.of("value", value, "note", "row-private-sentinel")));
    }

    static Map<String, Object> result(Map<String, Dataset> inputs, String reference) {
        inputs.put("published", new Dataset("published", Map.of(), List.of(Map.of("reportMarkdown",
            "Observed records were analyzed.", "analysisStatus", "COMPLETE", "evidenceReferences", List.of(reference)))));
        return Map.of("resultAvailable", true, "datasetReference", "published",
            "authorizedEvidenceReferences", List.of(reference));
    }

    static void run(String query, List<Dataset> datasets, GovernanceIsolationScope scope,
                    BiFunction<AnalysisCoverageCoordinator.Request, Map<String, Dataset>, Map<String, Object>> port) {
        var model = mock(ChatModel.class);
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        var coding = mock(AnalysisCodingPort.class);
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(datasets, List.of()));
        when(coding.executePrimaryAnalysis(any(), any(), any()))
            .thenAnswer(call -> port.apply(call.getArgument(0), call.getArgument(1)));
        var coordinator = new AnalysisCoverageCoordinator(mock(AgentRunResultAdapter.class), "runId", evidence,
            AnalysisEvidenceSpillStore.disabled(), new AnalysisCoverageCoordinator.Configuration(8));
        coordinator.setCodingPort(coding);
        var acquisition = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, null,
            List.of(), Map.of(), 1);
        try {
            coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, query, acquisition,
                Map.of("taskType", "DATA_ANALYSIS"), new LinkedHashMap<>(), () -> false, () -> {}, scope, null));
        } finally {
            verify(coding).executePrimaryAnalysis(any(), any(), any());
            verifyNoInteractions(model);
        }
    }
}
