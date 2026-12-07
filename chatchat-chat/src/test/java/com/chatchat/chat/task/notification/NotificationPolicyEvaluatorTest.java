package com.chatchat.chat.task.notification;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationPolicyEvaluatorTest {
    private final NotificationPolicyEvaluator evaluator = new NotificationPolicyEvaluator();

    @Test
    void allowsOnlyExistingVerbatimEvidenceInANativeSendDecision() {
        var decision = evaluator.validate(send("market://observed", "Index declined 2.3%"),
            List.of(Map.of("sourceRef", "market://observed", "snippet", "Index declined 2.3%")));

        assertThat(decision.send()).isTrue();
        assertThat(decision.verified()).isTrue();
        assertThat(decision.evidenceMatches()).extracting(NotificationPolicyEvaluator.EvidenceMatch::evidenceId)
            .containsExactly("market://observed");
    }

    @Test
    void rejectsAnInventedIdAndAQuoteNotFoundInTheAuthorizedEvidence() {
        var references = List.<Map<String,Object>>of(Map.of("sourceRef", "web://official/1", "title", "Routine announcement"));
        var inventedId = evaluator.validate(send("invented", "Routine announcement"), references);
        var inventedQuote = evaluator.validate(send("web://official/1", "Emergency action announced"), references);
        assertThat(inventedId.send()).isFalse();
        assertThat(inventedId.verified()).isFalse();
        assertThat(inventedQuote.send()).isFalse();
        assertThat(inventedQuote.verified()).isFalse();
    }

    @Test
    void nativeSendWithNoEvidenceFailsClosed() {
        var decision = evaluator.validate(send("missing", "No observed signal"), List.of());
        assertThat(decision.send()).isFalse();
        assertThat(decision.verified()).isFalse();
        assertThat(decision.evidenceMatches()).isEmpty();
    }

    private Map<String,Object> send(String id, String quote) {
        return Map.of("send", true, "matched_conditions", List.of("configured condition"),
            "evidence_matches", List.of(Map.of("evidence_id", id, "fact_quote", quote)));
    }
}
