package com.chatchat.agents.runtime.run;


import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AgentOutcomeProjectionTest {

    private final AgentOutcomeProjection projection = new AgentOutcomeProjection();

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void modelDeclaredPartialResultCannotBecomeFullSuccess(boolean nested) {
        Map<String,Object> intent=Map.of("modelAnalysisProtocol","model_native_analysis.v2",
            "modelDecision",Map.of("action","PARTIAL_COMPLETE"));
        var result=projection.project(nested ? Map.of("analysisModelIntent",intent) : intent,
            "Calculation could not finish; only structural evidence is available.");
        assertThat(result.publicStatus()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(result.answerStatus()).isEqualTo("PARTIAL");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void exhaustedAnalysisBudgetCannotBecomeFullSuccess(boolean nested) {
        Map<String,Object> intent=Map.of("modelAnalysisProtocol","model_native_analysis.v2",
            "executionStopReason","RESOURCE_BUDGET_EXHAUSTED");
        var result=projection.project(nested ? Map.of("analysisModelIntent",intent) : intent,"Retained progress.");
        assertThat(result.publicStatus()).isEqualTo("TIME_BUDGET_EXHAUSTED");
        assertThat(result.answerStatus()).isEqualTo("PARTIAL");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void fatalBlockClosesRunEvenWhenRequiredNodesNeverStarted(boolean mandatoryBlocked) {
        var outcome = projection.project(Map.of(
            "fatalExecutionBlocked", true, "mandatoryWorkflowBlocked", mandatoryBlocked,
            "mandatoryWorkflowPending", true, "mandatoryWorkflowTerminal", false),
            "Required nodes could not run after dependency rejection.");
        assertThat(outcome.runStatus()).isEqualTo("FAILED");
        assertThat(outcome.publicStatus()).isEqualTo("FAILED");
        assertThat(outcome.answerStatus()).isEqualTo("FAILED");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"cancelled,CANCELLED", "time_budget_exhausted,TIME_BUDGET_EXHAUSTED"})
    void explicitInterruptionWinsOverDependencyFailure(String reason, String status) {
        assertThat(projection.project(Map.of("fatalExecutionBlocked", true,
            "stopReason", reason), "").publicStatus()).isEqualTo(status);
    }

    @Test
    void mandatoryEvidenceFailureIsACompletedRunWithPartialAnswer() {
        AgentOutcomeProjection.Outcome outcome = projection.project(Map.of(
            "mandatoryWorkflowBlocked", true,
            "failedMandatoryTools", java.util.List.of("metadata_search")
        ), "Partial evidence is available.");

        assertThat(outcome.runStatus()).isEqualTo("COMPLETED");
        assertThat(outcome.answerStatus()).isEqualTo("PARTIAL");
        assertThat(outcome.workflowStatus()).isEqualTo("FAILED_REQUIRED_EVIDENCE");
        assertThat(outcome.publicStatus()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(outcome.contractVersion()).isEqualTo("ui_response_v2");
    }

    @Test
    void stoppedNativeAnalysisKeepsPartialUserDeliverySeparateFromTimeout() {
        var metadata = Map.<String, Object>of("archivedExecutionOutputDelivered", true,
            "nativeAnalysisStatus", "BUDGET_EXCEEDED", "nativeAnalysisReason", "DEADLINE_EXCEEDED",
            "stopReason", "analysis_timeout");
        var result = projection.enrich(metadata, "Partial execution output.");
        assertThat(result).containsEntry("publicStatus", "PARTIAL_SUCCESS")
            .containsEntry("answerStatus", "PARTIAL").containsEntry("nativeAnalysisStatus", "BUDGET_EXCEEDED")
            .containsEntry("nativeAnalysisReason", "DEADLINE_EXCEEDED");
        var cancelled = new java.util.LinkedHashMap<>(metadata);
        cancelled.put("stopReason", "cancelled");
        assertThat(projection.project(cancelled, "Partial execution output.").publicStatus()).isEqualTo("CANCELLED");
    }

    @Test
    void partialDataDeliveryCannotBecomeFullSuccess() {
        var metadata = Map.<String, Object>of("dataSupply",
            Map.of("businessDataAvailable", true, "deliveryComplete", false));
        var result = projection.project(metadata, "Analysis of the available data.");
        assertThat(result.publicStatus()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(result.answerStatus()).isEqualTo("PARTIAL");
    }

    @Test
    void planningClarificationRemainsInputRequired() {
        var result = projection.project(Map.of("planningAdmissionFailed", true,
            "executionStatus", "INPUT_REQUIRED"), "Which source should be used?");
        assertThat(result.publicStatus()).isEqualTo("INPUT_REQUIRED");
        assertThat(result.workflowStatus()).isEqualTo("INPUT_REQUIRED");
    }

    @Test
    void successfulRunUsesOneConsistentProjection() {
        assertThat(projection.enrich(Map.of(), "done"))
            .containsEntry("runStatus", "COMPLETED")
            .containsEntry("answerStatus", "SUCCESS")
            .containsEntry("workflowStatus", "COMPLETED")
            .containsEntry("publicStatus", "SUCCESS")
            .containsEntry("contractVersion", "ui_response_v2");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"claimCoverageStatus", "answerClaimAuditPassed"})
    void failedAnswerAuditCannotPublishFullSuccess(String failedSignal) {
        Map<String, Object> metadata = "claimCoverageStatus".equals(failedSignal)
            ? Map.of(failedSignal, "FAIL") : Map.of(failedSignal, false);
        Map<String, Object> enriched = projection.enrich(metadata, "An answer with unverified claims.");

        assertThat(enriched).containsEntry("runStatus", "COMPLETED")
            .containsEntry("answerStatus", "PARTIAL")
            .containsEntry("workflowStatus", "ANSWER_EVIDENCE_AUDIT_FAILED")
            .containsEntry("publicStatus", "PARTIAL_SUCCESS");
        assertThat(((Map<?, ?>) enriched.get("outcomeProjection")).get("publicStatus"))
            .isEqualTo("PARTIAL_SUCCESS");
    }

    @Test
    void priorClaimAuditDoesNotDowngradeDeliveredCodingAnalysis() {
        var metadata = new java.util.LinkedHashMap<String, Object>(Map.of(
            "codingOwnedAnalysisActive", true, "claimCoverageStatus", "FAIL", "answerClaimAuditPassed", false));
        assertThat(projection.project(metadata, "Analysis").publicStatus()).isEqualTo("SUCCESS");
        metadata.put("dataSupply", Map.of("businessDataAvailable", true, "deliveryComplete", false));
        assertThat(projection.project(metadata, "Analysis").publicStatus()).isEqualTo("PARTIAL_SUCCESS");
    }

    @Test
    void failedAnswerAuditWithoutAnswerHasNoPresentableResult() {
        AgentOutcomeProjection.Outcome outcome = projection.project(
            Map.of("claimCoverageStatus", "FAIL"), "");
        assertThat(outcome.publicStatus()).isEqualTo("NO_PRESENTABLE_RESULT");
        assertThat(outcome.answerStatus()).isEqualTo("EMPTY");
    }

    @Test
    void pendingMandatoryWorkflowRemainsRecoverable() {
        AgentOutcomeProjection.Outcome outcome = projection.project(Map.of(
            "mandatoryWorkflowBlocked", true,
            "mandatoryWorkflowPending", true,
            "mandatoryWorkflowTerminal", false,
            "unattemptedMandatoryTools", java.util.List.of("metadata_search")
        ), "Partial evidence is available.");

        assertThat(outcome.runStatus()).isEqualTo("RUNNING");
        assertThat(outcome.answerStatus()).isEqualTo("PARTIAL");
        assertThat(outcome.workflowStatus()).isEqualTo("PENDING_REQUIRED_EVIDENCE");
        assertThat(outcome.publicStatus()).isEqualTo("RUNNING");
    }

    @Test
    void withheldRawAnalysisOutputFailsTheRunEvenWithAnExplanatoryMessage() {
        AgentOutcomeProjection.Outcome outcome = projection.project(Map.of(
            "rawAnalysisOutputWithheld", true,
            "executionStatus", "NO_PRESENTABLE_ANALYSIS"
        ), "Analysis synthesis failed; raw evidence was withheld.");

        assertThat(outcome.runStatus()).isEqualTo("FAILED");
        assertThat(outcome.answerStatus()).isEqualTo("FAILED");
        assertThat(outcome.workflowStatus()).isEqualTo("ANALYSIS_SYNTHESIS_FAILED");
        assertThat(outcome.publicStatus()).isEqualTo("FAILED");
    }
    @Test
    void nativeReportDeliveryFailureIsNotPublishedAsACompletedAnswer() {
        var outcome = projection.project(Map.of(
            "executionStatus", "FAILED",
            "analysisGraphStatus", "FAILED",
            "analysisSynthesisBlocked", true,
            "stopReason", "native_analysis_delivery_failed"
        ), "Analysis report delivery failed.");

        assertThat(outcome.runStatus()).isEqualTo("FAILED");
        assertThat(outcome.publicStatus()).isEqualTo("FAILED");
    }

}
