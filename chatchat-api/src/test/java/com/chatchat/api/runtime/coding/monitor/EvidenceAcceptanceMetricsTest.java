package com.chatchat.api.runtime.coding.monitor;

import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class EvidenceAcceptanceMetricsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OLD_HASH = "a".repeat(64), NEW_HASH = "b".repeat(64);

    @Test void correlatesBoundReceiptAndLaterReplacementButKeepsBusinessFailureSeparate() {
        var result = EvidenceAcceptanceMetrics.summarize(List.of(
            start("old", "cumulative", "01"), check("old", "MISMATCH", OLD_HASH),
            delivery("old", OLD_HASH, "02"), delivery("old", OLD_HASH, "02"),
            start("new", "current", "03"), check("new", "MATCH", NEW_HASH)
        ), completed(), new EvidenceAcceptanceMetrics.Assessment(true, "FAILED"));
        assertThat(result.execution()).isEqualTo(new EvidenceAcceptanceMetrics.Rate(1, 1, 0));
        assertThat(result.delivery()).isEqualTo(new EvidenceAcceptanceMetrics.Rate(1, 2, 1));
        assertThat(result.adjustment()).isEqualTo(new EvidenceAcceptanceMetrics.Rate(1, 1, 0));
        assertThat(result.correctness()).isEqualTo(new EvidenceAcceptanceMetrics.Rate(0, 1, 0));
    }

    @Test void rejectsWrongHashAndDoesNotSubstituteRuntimeValidationForIndependentGrading() {
        var result = EvidenceAcceptanceMetrics.summarize(List.of(start("old", "cumulative", "01"),
            check("old", "UNKNOWN", OLD_HASH), delivery("old", NEW_HASH, "02")), completed(), null);
        assertThat(result.observedCalls()).isOne();
        assertThat(result.execution().denominator()).isZero();
        assertThat(result.delivery()).isEqualTo(new EvidenceAcceptanceMetrics.Rate(0, 1, 1));
        assertThat(result.adjustment().denominator()).isZero();
        assertThat(result.correctness().denominator()).isZero();
    }

    @Test void doesNotCountChangesMadeBeforeDeliveryOrUnresolvedCandidates() {
        var result = EvidenceAcceptanceMetrics.summarize(List.of(start("old", "cumulative", "01"),
            check("old", "UNKNOWN", OLD_HASH), start("early", "current", "02"), check("early", "MATCH", NEW_HASH),
            delivery("old", OLD_HASH, "03"), start("late", "missing", "04"), check("late", "UNKNOWN", NEW_HASH)),
            completed(), null);
        assertThat(result.adjustment()).isEqualTo(new EvidenceAcceptanceMetrics.Rate(0, 1, 1));
    }

    @Test void confirmsExactObservedReceiptAndFindsAReplacementInAResumedSession() {
        var resumed=List.of(start("new","current","04"),check("new","MATCH",NEW_HASH)).stream()
            .map(row->{var copy=(com.fasterxml.jackson.databind.node.ObjectNode)row.deepCopy();return copy.put("session","two");}).toList();
        var timeline=new java.util.ArrayList<JsonNode>(List.of(start("old","cumulative","01"),
            check("old","UNKNOWN",OLD_HASH),delivery("old",NEW_HASH,"02"),delivery("old",OLD_HASH,"03")));
        timeline.addAll(resumed);
        var trace=CodingMonitorMetrics.evidenceTrace(timeline);
        assertThat(trace.get(0)).containsEntry("observedAt","2026-12-06T00:00:03Z");
        assertThat(trace.get(1)).doesNotContainKey("observedAt");
        assertThat(EvidenceAcceptanceMetrics.summarize(timeline,completed(),null).adjustment())
            .isEqualTo(new EvidenceAcceptanceMetrics.Rate(1,1,0));
    }

    @Test void categorizesPythonOnlyWhenProcessReceiptSupportsTheClaim() {
        assertThat(CodingMonitorMetrics.pythonProcess(read("""
            {"executable":"/usr/bin/python3","args":["analyze.py"]}
            """))).isTrue();
        assertThat(CodingMonitorMetrics.pythonProcess(read("""
            {"executable":"/bin/bash","args":["-lc","python3 analyze.py; echo done"]}
            """))).isFalse();
        assertThat(CodingMonitorMetrics.pythonProcess(read("""
            {"executable":"which","args":["python3"]}
            """))).isFalse();
    }

    @Test void independentlyVerifiedCorrectionRequiresTheExactDeliveredAdverseReceipt() {
        var correction = java.util.Map.of("metricId", "reading", "sessionId", "one", "toolCallId", "old",
            "receiptSha256", OLD_HASH, "beforeSourceSha256", OLD_HASH, "afterSourceSha256", NEW_HASH);
        java.util.Map<String,Object> judgment = java.util.Map.of("verifiedCorrections", List.of(correction, correction));
        var evaluated = check("old", "MISMATCH", OLD_HASH);
        assertThat(CodingMonitorMetrics.checkedCorrections(judgment,
            CodingMonitorMetrics.evidenceTrace(List.of(evaluated, delivery("old", NEW_HASH, "02"))))).isEmpty();
        var trace = CodingMonitorMetrics.evidenceTrace(List.of(evaluated, delivery("old", OLD_HASH, "02")));
        assertThat(CodingMonitorMetrics.checkedCorrections(java.util.Map.of(), trace)).isEmpty();
        assertThat(CodingMonitorMetrics.checkedCorrections(judgment, trace)).hasSize(1);
        assertThat(CodingMonitorMetrics.checkedCorrections(judgment, CodingMonitorMetrics.evidenceTrace(
            List.of(check("old", "MATCH", OLD_HASH), delivery("old", OLD_HASH, "02"))))).isEmpty();
    }

    @Test void independentDiagnosticsRequireTheExactOwnerAndResult(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var file=dir.resolve("assessments.json");
        java.nio.file.Files.writeString(file,"""
            {"schemaVersion":"coding-monitor.assessments.v1","assessments":[
             {"tenantId":"t","userId":"u","runId":"r","taskId":"x","inputSnapshotRef":"input",
              "resultDatasetRef":"result","judgmentRef":"check","verdict":"FAILED","evidenceExpected":true,
              "scores":{"evidence":78,"coding":101},"repair":{"entered":2,"passed":1},
              "causes":[{"category":"DATA_QUALITY","evidenceRef":"contract-a"},{"category":"MODEL_REASONING"}]}]}
            """);
        var src=new CodingMonitorAssessment(file.toString(),JSON);
        assertThat(src.lookup("t","another","r","x","input","result",true)).isEmpty();
        assertThat(src.lookup("t","u","r","x","input","different",true)).containsOnlyKeys("evidenceExpected");
        assertThat(src.lookup("t","u","r","x","input","result",true))
            .containsEntry("verdict","FAILED").containsEntry("scores",java.util.Map.of("evidence",78))
            .containsEntry("repair",java.util.Map.of("numerator",1,"denominator",2))
            .containsEntry("causes",List.of("DATA_QUALITY"));
    }

    private static CodingTaskOutcome completed() {
        var outcome = mock(CodingTaskOutcome.class);
        when(outcome.status()).thenReturn(CodingTaskOutcome.Status.COMPLETED);
        when(outcome.validationStatus()).thenReturn(CodingTaskOutcome.ValidationStatus.PASSED);
        return outcome;
    }

    private static JsonNode start(String id, String dataset, String second) {
        return read("""
            {"type":"tool.started","session":"one","occurredAt":"2026-12-06T00:00:%sZ","toolCallId":"%s",
             "input":{"questionId":"q","targetStatisticType":"GAUGE","candidateSources":[{"datasetReference":"%s","fieldName":"count"}]}}
            """.formatted(second,id,dataset));
    }

    private static JsonNode check(String id, String status, String hash) {
        return read("""
            {"type":"evidence.checked","session":"one","toolCallId":"%s","receiptSha256":"%s",
             "result":{"candidates":[{"candidate":1,"status":"%s","evidenceId":"verified","reasonCode":"CONSTRAINT_CHECK"}]}}
            """.formatted(id,hash,status));
    }

    private static JsonNode delivery(String id, String hash, String second) {
        return read("""
            {"type":"model.request.evidence_observed","session":"one","occurredAt":"2026-12-06T00:00:%sZ",
             "receipts":[{"toolCallId":"%s","receiptSha256":"%s"}]}
            """.formatted(second,id,hash));
    }

    private static JsonNode read(String value) {
        try { return JSON.readTree(value); }
        catch (java.io.IOException malformed) { throw new AssertionError(malformed); }
    }
}
