package com.chatchat.agents.orchestration.analysis.nodes.synthesis;

import com.chatchat.agents.orchestration.AgentRunResultAdapter;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator.Dataset;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisCoverageCoordinator;
import com.chatchat.agents.orchestration.analysis.graph.AnalysisCodingPort;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SemanticClaimReviewerTest {
    private final ChatModel legacyModel = mock(ChatModel.class);
    private final AnalysisCodingPort coding = mock(AnalysisCodingPort.class);
    private final Map<String, Object> metadata = new LinkedHashMap<>();
    private final Dataset source = new Dataset("e1", Map.of(), List.of(Map.of("sample", 5)));

    private void analyze() {
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any()))
            .thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(source), List.of()));
        var coordinator = new AnalysisCoverageCoordinator(mock(AgentRunResultAdapter.class), "runId", evidence,
            AnalysisEvidenceSpillStore.disabled(), new AnalysisCoverageCoordinator.Configuration(8));
        coordinator.setCodingPort(coding);
        var acquisition = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, null,
            List.of(), Map.of(), 1);
        var scope = GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation");
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(legacyModel, "Summarize the observed sample",
            acquisition, Map.of("taskType", "DATA_ANALYSIS"), metadata, () -> false, () -> {}, scope, null));
    }

    private Map<String, Object> report(Map<String, Dataset> inputs, String reference) {
        inputs.put("report", new Dataset("report", Map.of(), List.of(Map.of(
            "analysisStatus", "COMPLETE", "reportMarkdown", "Observed sample only",
            "evidenceReferences", List.of(reference)))));
        return Map.of("resultAvailable", true, "datasetReference", "report",
            "authorizedEvidenceReferences", List.of("e1"));
    }

    @AfterEach void neverRunsAJavaSemanticReviewer() {
        verifyNoInteractions(legacyModel);
    }

    @Test void rejectsInventedEvidenceAndAcceptsAResultWithAnAuthorizedReference() {
        doAnswer(call -> report(call.getArgument(1), "other"))
            .doAnswer(call -> report(call.getArgument(1), "e1"))
            .when(coding).executePrimaryAnalysis(any(), any(), any());
        assertThatThrownBy(this::analyze).isInstanceOf(SecurityException.class);
        assertThat(metadata).doesNotContainKey("modelNativeReportDraft");
        analyze();
        assertThat(metadata).containsEntry("modelNativeReportDraft", "Observed sample only")
            .containsEntry("codingOwnedReportEvidenceReferences", List.of("e1"));
    }

    @Test void keepsTheAdmissionPendingUntilTheNativeExecutionReturns() throws Exception {
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            if (!finish.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Pending execution was not released");
            return report(call.getArgument(1), "e1");
        }).when(coding).executePrimaryAnalysis(any(), any(), any());

        CompletableFuture<Void> pending = CompletableFuture.runAsync(this::analyze);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(pending.isDone()).isFalse();
        } finally {
            finish.countDown();
        }
        pending.get(5, TimeUnit.SECONDS);
        assertThat(metadata).containsEntry("modelNativeReportDraft", "Observed sample only");
    }

    @Test void providerFailureRemainsUnavailable() {
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenReturn(Map.of(
            "resultAvailable", false, "status", "UNAVAILABLE", "reasonCode", "PROVIDER_UNAVAILABLE"));
        assertThatThrownBy(this::analyze).hasMessageContaining("PROVIDER_UNAVAILABLE");
        assertThat(metadata).doesNotContainKey("modelNativeReportDraft");
        verify(coding).executePrimaryAnalysis(any(), any(), any());
    }

    @Test void budgetExhaustionDoesNotStartAReplacementModelReview() {
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenReturn(Map.of(
            "resultAvailable", false, "status", "RESOURCE_BUDGET_EXHAUSTED", "reasonCode", "MODEL_BUDGET_EXCEEDED"));
        assertThatThrownBy(this::analyze).hasMessageContaining("MODEL_BUDGET_EXCEEDED");
        assertThat(metadata).doesNotContainKeys("modelNativeReportDraft", "analysisSynthesisBarrierReady");
        verify(coding).executePrimaryAnalysis(any(), any(), any());
    }

    @Test void nativeCancellationPropagatesWithoutPublishingAReport() {
        when(coding.executePrimaryAnalysis(any(), any(), any()))
            .thenThrow(new CancellationException("Native execution cancelled"));
        assertThatThrownBy(this::analyze).isInstanceOf(CancellationException.class);
        assertThat(metadata).doesNotContainKey("modelNativeReportDraft");
        verify(coding).executePrimaryAnalysis(any(), any(), any());
    }
}
