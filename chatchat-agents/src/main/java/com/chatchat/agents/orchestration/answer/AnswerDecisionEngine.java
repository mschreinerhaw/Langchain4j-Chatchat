package com.chatchat.agents.orchestration.answer;


import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Owns the single final-answer write decision for agent runs.
 */
public class AnswerDecisionEngine {

    public static final String CONTRACT_VERSION = "answer_decision_v1";
    public static final String NO_REWRITE = "no_rewrite";
    static final String DOCUMENT_EVIDENCE_REWRITE = "document_evidence_rewrite";
    static final String EMPTY_ANSWER = "empty_answer";

    public AnswerDecision decide(AnswerDecisionRequest request) {
        String candidate = request == null ? "" : blankToEmpty(request.candidateAnswer());
        EvidenceSignal evidence = request == null ? EvidenceSignal.empty() : request.evidenceSignal();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("answerDecisionContractVersion", CONTRACT_VERSION);
        if (!candidate.isBlank()) {
            metadata.put("candidateAnswerPreview", shortText(candidate, 1000));
        }

        if (evidence != null && evidence.confirmationRequired()) {
            return decision(candidate, NO_REWRITE, "confirmation_required", "none", metadata);
        }

        if (evidence != null && evidence.lockedAnswer() != null) {
            DeterministicLockedAnswer locked = evidence.lockedAnswer();
            metadata.put("deterministicAnswerAvailable", true);
            metadata.put("deterministicAnswerContractVersion", evidence.executionContract());
            putIfPresent(metadata, "deterministicAnswerContractHash", locked.contractHash());
            putIfPresent(metadata, "deterministicAnswerGraphViewHash", locked.graphViewHash());
            metadata.put("deterministicAnswerUsedAsEvidence", true);
            metadata.put("deterministicAnswerPresentationSuppressed", true);
        }

        if (governedAnalysisCandidate(request == null ? null : request.metadata())
            && !candidate.isBlank()) {
            return decision(candidate, NO_REWRITE, "governed_analysis_report_retained",
                "analysis_runtime", metadata);
        }

        if (protectedBusinessCandidate(request == null ? null : request.metadata())
            && !candidate.isBlank()
            && (evidence == null || !evidence.shouldReplaceWithGroundedEvidence())) {
            return decision(
                candidate,
                NO_REWRITE,
                "protected_business_result_retained",
                "planner_candidate",
                metadata
            );
        }

        if (evidence != null
            && evidence.groundedDocumentAnswer() != null
            && !evidence.groundedDocumentAnswer().isBlank()
            && evidence.shouldReplaceWithGroundedEvidence()) {
            metadata.put("evidenceForcedAnswer", true);
            metadata.put("evidenceForcedReason", firstNonBlank(
                evidence.replacementReason(),
                candidate.isBlank() ? "empty_answer_with_document_evidence" : "no_match_fallback_with_document_evidence"
            ));
            metadata.put("evidenceForcedCitations", evidence.documentEvidence().stream()
                .map(GroundedDocumentEvidence::citation)
                .filter(value -> value != null && !value.isBlank())
                .toList());
            return decision(
                evidence.groundedDocumentAnswer(),
                DOCUMENT_EVIDENCE_REWRITE,
                stringValue(metadata.get("evidenceForcedReason")),
                "evidence_guard",
                metadata
            );
        }

        if (!candidate.isBlank()) {
            return decision(candidate, NO_REWRITE, "candidate_answer_retained", "none", metadata);
        }

        metadata.put("emptyAnswer", true);
        metadata.put("emptyAnswerReason", "candidate_answer_missing");
        return decision("", EMPTY_ANSWER, "empty_candidate_answer", "none", metadata);
    }

    private AnswerDecision decision(String finalAnswer,
                                    String action,
                                    String reason,
                                    String rewriteSource,
                                    Map<String, Object> metadata) {
        Map<String, Object> values = new LinkedHashMap<>(metadata == null ? Map.of() : metadata);
        values.put("answerDecision", action);
        values.put("answerDecisionReason", reason);
        values.put("answerRewriteSource", rewriteSource);
        if (finalAnswer != null && !finalAnswer.isBlank()) {
            values.put("finalAnswerPreview", shortText(finalAnswer, 1000));
        }
        return new AnswerDecision(
            finalAnswer == null ? "" : finalAnswer,
            action,
            reason,
            rewriteSource,
            Map.copyOf(values)
        );
    }

    private boolean protectedBusinessCandidate(Map<String, Object> metadata) {
        if (metadata == null) {
            return false;
        }
        Object value = metadata.get("protectedCandidateAnswer");
        if (Boolean.TRUE.equals(value)
            || (value != null && Boolean.parseBoolean(String.valueOf(value)))) {
            return true;
        }
        return governedAnalysisCandidate(metadata);
    }

    private boolean governedAnalysisCandidate(Map<String, Object> metadata) {
        if (metadata == null) {
            return false;
        }
        Object rawContract = metadata.get("analysisReportContract");
        if (!(rawContract instanceof Map<?, ?> contract)) {
            return false;
        }
        return "MODEL_REPORT".equals(String.valueOf(contract.get("reportType")));
    }

    private void putIfPresent(Map<String, Object> metadata, String key, String value) {
        if (value != null && !value.isBlank()) {
            metadata.put(key, value);
        }
    }

    private String shortText(String value, int maxChars) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String normalized = value.replaceAll("\\s+", " ").trim();
        int limit = Math.max(80, maxChars);
        return normalized.length() <= limit ? normalized : normalized.substring(0, limit);
    }

    private String blankToEmpty(String value) {
        return value == null ? "" : value;
    }

    private String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? second : first;
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    public record AnswerDecisionRequest(
        String candidateAnswer,
        EvidenceSignal evidenceSignal,
        Map<String, Object> metadata
    ) {
    }

    public record AnswerDecision(
        String finalAnswer,
        String action,
        String reason,
        String rewriteSource,
        Map<String, Object> metadata
    ) {
    }

    public record EvidenceSignal(
        boolean confirmationRequired,
        String executionContract,
        DeterministicLockedAnswer lockedAnswer,
        List<GroundedDocumentEvidence> documentEvidence,
        String groundedDocumentAnswer,
        boolean shouldReplaceWithGroundedEvidence,
        String replacementReason
    ) {
        static EvidenceSignal empty() {
            return new EvidenceSignal(false, null, null, List.of(), null, false, null);
        }
    }

    public record DeterministicLockedAnswer(
        String answer,
        String contractHash,
        String graphViewHash
    ) {
    }

    public record GroundedDocumentEvidence(
        String citation,
        String source,
        String section,
        String content
    ) {
    }
}
