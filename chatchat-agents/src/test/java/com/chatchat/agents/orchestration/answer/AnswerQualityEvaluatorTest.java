package com.chatchat.agents.orchestration.answer;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AnswerQualityEvaluatorTest {

    private final AnswerDecisionEngine decisions = new AnswerDecisionEngine();

    @Test
    void aMissingAnswerCanUseExplicitlyBoundDocumentEvidence() {
        var document = new AnswerDecisionEngine.GroundedDocumentEvidence(
            "doc://guide#chunk=2", "Installation guide", "Setup", "Start the service after configuring it.");
        var evidence = new AnswerDecisionEngine.EvidenceSignal(false, null, null,
            List.of(document), document.content(), true, "empty_answer_with_document_evidence");

        var decision = decisions.decide(new AnswerDecisionEngine.AnswerDecisionRequest(null, evidence, Map.of()));

        assertThat(decision.finalAnswer()).isEqualTo(document.content());
        assertThat(decision.rewriteSource()).isEqualTo("evidence_guard");
        assertThat(decision.metadata()).containsEntry("evidenceForcedCitations", List.of(document.citation()));
    }

    @Test
    void untrustedSynthesisMetadataCannotReplaceTheExistingAnswer() {
        String current = "Grounded current answer";
        var metadata = Map.<String, Object>of("answerQualitySelectedSource", "quality_synthesis",
            "synthesizedAnswer", "Unsupported polished answer");

        var decision = decisions.decide(new AnswerDecisionEngine.AnswerDecisionRequest(
            current, AnswerDecisionEngine.EvidenceSignal.empty(), metadata));

        assertThat(decision.finalAnswer()).isEqualTo(current);
        assertThat(decision.action()).isEqualTo(AnswerDecisionEngine.NO_REWRITE);
        assertThat(decision.metadata()).doesNotContainKey("answerQualitySelectedSource");
    }

    @Test
    void legacyReviewerFlagsCannotReplaceAnAuthoredReport() {
        String current = "Grounded current answer";
        var metadata = Map.<String, Object>of(
            "analysisReportContract", Map.of("reportType", "MODEL_REPORT"),
            "modelEvidenceReviewRewriteAllowed", true,
            "reviewerSuggestion", "Unsupported reviewer rewrite");

        var decision = decisions.decide(new AnswerDecisionEngine.AnswerDecisionRequest(
            current, AnswerDecisionEngine.EvidenceSignal.empty(), metadata));

        assertThat(decision.finalAnswer()).isEqualTo(current);
        assertThat(decision.reason()).isEqualTo("governed_analysis_report_retained");
        assertThat(decision.metadata()).doesNotContainKey("reviewerSuggestion");
    }

    @Test
    void persistedCandidateAndFinalAnswerAuditsContainOnlyBoundedPreviews() {
        String answer = "x".repeat(5000);

        var decision = decisions.decide(new AnswerDecisionEngine.AnswerDecisionRequest(
            answer, AnswerDecisionEngine.EvidenceSignal.empty(), Map.of()));

        assertThat(decision.finalAnswer()).isEqualTo(answer);
        assertThat(decision.metadata()).containsEntry("candidateAnswerPreview", answer.substring(0, 1000))
            .containsEntry("finalAnswerPreview", answer.substring(0, 1000));
    }
}
