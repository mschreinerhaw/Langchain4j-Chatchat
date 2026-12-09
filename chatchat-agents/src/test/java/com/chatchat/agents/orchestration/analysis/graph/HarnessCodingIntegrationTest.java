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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HarnessCodingIntegrationTest {
    private final ChatModel model = mock(ChatModel.class);
    private final AnalysisCodingPort coding = mock(AnalysisCodingPort.class);
    private final AnalysisEvidenceCoordinator evidence = mock(AnalysisEvidenceCoordinator.class);
    private final GovernanceIsolationScope scope = GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation");
    private final Map<String, Object> metadata = new LinkedHashMap<>();
    private final Dataset source = new Dataset("source", Map.of(), List.of(Map.of("value", 5)));

    private AnalysisCoverageCoordinator.CoverageBundle analyze(AnalysisCodingPort port, List<Dataset> sources,
            String finalAnswer, Runnable cancellation, GovernanceIsolationScope authorizedScope) {
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(sources, List.of()));
        var coordinator = new AnalysisCoverageCoordinator(mock(AgentRunResultAdapter.class), "agentRunId", evidence,
            AnalysisEvidenceSpillStore.disabled(), new AnalysisCoverageCoordinator.Configuration(8));
        coordinator.setCodingPort(port);
        var acquisition = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, finalAnswer,
            List.of(), Map.of(), 1);
        return coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, "Compute a statistic", acquisition,
            Map.of("taskType", "DATA_ANALYSIS"), metadata, () -> false, cancellation, authorizedScope, null));
    }

    private AnalysisCoverageCoordinator.CoverageBundle analyze() {
        return analyze(coding, List.of(source), null, () -> {}, scope);
    }

    private Map<String, Object> registerResult(Map<String, Dataset> inputs, String status, List<String> references, String body) {
        inputs.put("coding-result", new Dataset("coding-result", Map.of("validationScope", "STRUCTURAL_ONLY"), List.of(Map.of(
            "reportMarkdown", body, "analysisStatus", status, "evidenceReferences", references, "limitations", List.of()))));
        return Map.of("taskId", "coding-task", "resultAvailable", true, "datasetReference", "coding-result",
            "authorizedEvidenceReferences", List.of("source"), "businessValidation", "NOT_EVALUATED");
    }

    private void returnsReport(String status, List<String> references, String body) {
        doAnswer(call -> registerResult(call.getArgument(1), status, references, body))
            .when(coding).executePrimaryAnalysis(any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void exhaustedToolBudgetDoesNotTriggerJavaAnalysisOrReplacement(boolean unresolved, boolean blocked) {
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenReturn(Map.of(
            "taskId", "coding-task", "status", "RESOURCE_BUDGET_EXHAUSTED", "reasonCode", "DEADLINE_EXCEEDED",
            "resultAvailable", false, "analysisBlocked", blocked, "reconciliationRequired", unresolved));
        assertThatThrownBy(this::analyze).hasMessageContaining(
            unresolved ? "CODING_RECONCILIATION_REQUIRED" : "DEADLINE_EXCEEDED");
        assertThat(((Map<?, ?>) metadata.get("primaryCodingReceipt")).get("taskId")).isEqualTo("coding-task");
        assertThat(metadata).doesNotContainKey("modelNativeReportDraft");
        verify(coding).executePrimaryAnalysis(any(), any(), any());
        verifyNoInteractions(model);
    }

    @Test void nativeCodingOwnsTheCalculationAndItsCommittedResult() {
        returnsReport("COMPLETE", List.of("source"), "The computed statistic is 17.");
        analyze();
        assertThat(metadata).containsEntry("analysisResultDatasetReference", "coding-result")
            .containsEntry("modelNativeReportDraft", "The computed statistic is 17.")
            .containsEntry("primaryCodingDispatchCount", 1).containsEntry("javaContentAnalysisModelCallCount", 0);
        assertThat(((Map<?, ?>) metadata.get("primaryCodingReceipt")).get("businessValidation")).isEqualTo("NOT_EVALUATED");
        verifyNoInteractions(model);
    }

    @Test void aNoAcquisitionAnswerDoesNotInvokeAvailableCoding() {
        analyze(coding, List.of(), "No authorized evidence was requested.", () -> {}, scope);
        assertThat(metadata).containsEntry("analysisNoAcquisitionAnswer", true)
            .containsEntry("modelNativeReportDraft", "No authorized evidence was requested.");
        verify(coding, never()).executePrimaryAnalysis(any(), any(), any());
        verifyNoInteractions(model);
    }

    @Test void codingReceivesMultipleImmutableHandlesWithoutPackingRowsIntoAnObjective() {
        var right = new Dataset("right", Map.of(), List.of(Map.of("key", "other")));
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenAnswer(call -> {
            AnalysisCoverageCoordinator.Request request = call.getArgument(0);
            assertThat(request.query()).isEqualTo("Compute a statistic");
            Map<String, Dataset> inputs = call.getArgument(1);
            assertThat(inputs).containsOnlyKeys("source", "right");
            assertThat(inputs.get("source").handle().contentSha256()).isEqualTo(source.handle().contentSha256());
            assertThat(inputs.get("right").handle().contentSha256()).isEqualTo(right.handle().contentSha256());
            return registerResult(inputs, "COMPLETE", List.of("source"), "Combined calculation");
        });
        analyze(coding, List.of(source, right), null, () -> {}, scope);
        verify(coding).executePrimaryAnalysis(any(), any(), any());
        verifyNoInteractions(model);
    }

    @Test void unavailableCodingFailsClosedWithoutInventingAPythonResult() {
        assertThatThrownBy(() -> analyze(null, List.of(source), null, () -> {}, scope))
            .hasMessageContaining("PYTHON_ANALYSIS_UNAVAILABLE");
        assertThat(metadata).doesNotContainKey("modelNativeReportDraft");
        verifyNoInteractions(model, coding);
    }

    @Test void undeliveredReferenceIsNotPromotedAndCanBeCorrectedInALaterReport() {
        returnsReport("COMPLETE", List.of("undelivered"), "Unverified result");
        analyze();
        assertThat(metadata).containsEntry("modelNativeReportDraft", "Unverified result")
            .containsEntry("codingOwnedReportEvidenceReferences", List.of())
            .containsEntry("recordAnalysisEvidenceTraceComplete", false);
        returnsReport("COMPLETE", List.of("source"), "Corrected result");
        analyze();
        assertThat(metadata).containsEntry("codingOwnedReportEvidenceReferences", List.of("source"))
            .containsEntry("modelNativeReportDraft", "Corrected result");
        verifyNoInteractions(model);
    }

    @Test void javaDoesNotPromoteTheLastPrivateCodingReceiptIntoTheNewResult() {
        metadata.put("primaryCodingReceipt", Map.of("taskId", "historical", "resultAvailable", true));
        returnsReport("COMPLETE", List.of("source"), "Admitted result");
        analyze();
        assertThat(((Map<?, ?>) metadata.get("primaryCodingReceipt")).get("taskId")).isEqualTo("coding-task");
        verifyNoInteractions(model);
    }

    @Test void boundAuthorizationRejectsAnotherRunBeforeAnyModelExecution() {
        var actor = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var another = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "other", null, Map.of());
        var access = new com.chatchat.agents.runtime.coding.BoundCodingTaskAccess(() -> actor,
            java.util.Set.of(com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ));
        assertThatThrownBy(() -> access.require(another, com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ))
            .hasMessageContaining("scope or action is not authorized");
        verifyNoInteractions(model, coding);
    }

    @Test void realAuthorizationFailuresAreNotConvertedToModelCorrectableInputErrors() {
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenThrow(new SecurityException("Scope revoked"));
        assertThatThrownBy(this::analyze).isInstanceOf(SecurityException.class).hasMessage("Scope revoked");
        verify(coding).executePrimaryAnalysis(any(), any(), any());
        verifyNoInteractions(model);
    }

    @Test void incompleteCodingReceiptsDoNotInventAResultOrForceModelCompletion() {
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenReturn(Map.of(
            "resultAvailable", false, "status", "CANCELLED", "reasonCode", "ACTOR_REQUESTED"));
        assertThatThrownBy(this::analyze).hasMessageContaining("ACTOR_REQUESTED");
        assertThat(metadata).doesNotContainKeys("modelNativeReportDraft", "analysisSynthesisBarrierReady");
        verifyNoInteractions(model);
    }

    @Test void cancelledAcquisitionDoesNotDispatchCoding() {
        assertThatThrownBy(() -> analyze(coding, List.of(source), null,
            () -> { throw new CancellationException("User cancelled"); }, scope)).isInstanceOf(CancellationException.class);
        verifyNoInteractions(coding, model);
    }

    @Test void historicalTaskSummariesAreNotAppendedToTheNativeCodingInstruction() {
        metadata.put("codingTaskSummaries", java.util.stream.IntStream.range(0, 16)
            .mapToObj(i -> "Historical work " + i).toList());
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenAnswer(call -> {
            AnalysisCoverageCoordinator.Request request = call.getArgument(0);
            assertThat(request.query()).isEqualTo("Compute a statistic");
            return registerResult(call.getArgument(1), "COMPLETE", List.of("source"), "Fresh result");
        });
        analyze();
        verifyNoInteractions(model);
    }

    @Test void pythonPolicyDoesNotPublishAnUnregisteredComputedReference() {
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenReturn(Map.of(
            "resultAvailable", true, "datasetReference", "not-in-the-workspace"));
        assertThatThrownBy(this::analyze).hasMessageContaining("not registered in the authorized analysis scope");
        assertThat(metadata).containsEntry("analysisExecutionPolicy", "PYTHON_REQUIRED")
            .doesNotContainKey("modelNativeReportDraft");
        verifyNoInteractions(model);
    }

    @Test void pythonPolicyDoesNotFallBackToJavaModelWhenWorkerIsDisabled() {
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenReturn(Map.of(
            "resultAvailable", false, "status", "UNAVAILABLE", "reasonCode", "WORKER_DISABLED"));
        assertThatThrownBy(this::analyze).hasMessageContaining("WORKER_DISABLED");
        verifyNoInteractions(model);
    }

    @Test void independentCalculationsUseOneNativeExecutionContract() {
        returnsReport("COMPLETE", List.of("source"), "Calculated two independent statistics.");
        analyze();
        assertThat(metadata).containsEntry("primaryCodingDispatchCount", 1);
        verify(coding).executePrimaryAnalysis(any(), any(), any());
        verifyNoInteractions(model);
    }

    @Test void runtimeRetainsAuthorizedAgentConclusionsWithoutAnOsSemanticVeto() {
        String authored = "The result carries an explicit uncertainty.";
        returnsReport("PARTIAL", List.of("source"), authored);
        analyze();
        assertThat(metadata).containsEntry("modelNativeReportDraft", authored)
            .containsEntry("codingOwnedAnalysisStatus", "PARTIAL")
            .containsEntry("analysisSemanticReviewPolicy", "NONE_USER_JUDGES");
        verifyNoInteractions(model);
    }

    @Test void emptyAnalysisCannotClaimCompleteWithoutAComputedReport() {
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenAnswer(call -> {
            Map<String, Dataset> inputs = call.getArgument(1);
            inputs.put("coding-result", new Dataset("coding-result", Map.of(), List.of()));
            return Map.of("resultAvailable", true, "datasetReference", "coding-result");
        });
        assertThatThrownBy(this::analyze).hasMessageContaining("must produce exactly one report row");
        assertThat(metadata).doesNotContainKeys("modelNativeReportDraft", "analysisSynthesisBarrierReady");
        verifyNoInteractions(model);
    }
}
