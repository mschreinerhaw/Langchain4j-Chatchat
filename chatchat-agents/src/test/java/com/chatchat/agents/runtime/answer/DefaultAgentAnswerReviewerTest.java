package com.chatchat.agents.runtime.answer;

import com.chatchat.agents.orchestration.AgentOrchestrator;
import com.chatchat.agents.orchestration.answer.AgentAnswerFinalizer;
import com.chatchat.common.interaction.InteractionToolTrace;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultAgentAnswerReviewerTest {
    @Test
    void retainsAnAuthoredPartialReportWithTheExecutedDateAndObservationBoundaries() {
        String report = """
            # Sample assessment

            On 2026-07-31, a single observed measurement was available.
            The source has no comparable baseline, so a change remains unknown.
            """.strip();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("interpretationPlanEvidenceHistory", List.of(Map.of(
            "sufficient", false, "evidenceUsed", List.of("measured source"),
            "missingEvidence", List.of("baseline"))));

        var result = finish(report, metadata, List.of(trace(true)), "Date parameter: 2026-07-31");
        assertThat(result.answer()).contains("2026-07-31", "a change remains unknown");
        assertThat(result.metadata()).containsEntry("taskResultEvidenceStatus", "PARTIAL")
            .containsEntry("taskResultFulfillmentStatus", "PARTIAL");
    }

    @Test
    void doesNotReplaceAnAuthoredAnswerWithAnIntermediateRepairCandidate() {
        String answer = "The authorized deployment guide confirms that the package requires a configuration file.";
        var metadata = new LinkedHashMap<String, Object>();
        new AnswerCandidateCollector().register(metadata, AnswerCandidateCollector.FINAL_SYNTHESIS,
            "REPLACE_WITH_UNAUTHORIZED_REPAIR");

        var result = finish(answer, metadata, List.of(), document("The package requires a configuration file."));
        assertThat(result.answer()).contains(answer.substring(0, answer.length() - 1), "doc://deployment#chunk=3")
            .doesNotContain("REPLACE_WITH_UNAUTHORIZED_REPAIR");
    }

    @Test
    void exposesAuthorizedDocumentEvidenceWhenAnIntermediateProtocolLeaksIntoTheDraft() {
        String leaked = """
            Based on the executed evidence graph path, the answer can be derived from the following traceable evidence.
            Source references: ;;
            Evidence facts: raw internal evidence
            Execution constraint: use only the contract.
            """;
        var result = finish(leaked, new LinkedHashMap<>(), List.of(),
            document("The deployment package uses a standalone runtime."), lockedSql());
        assertThat(result.answer()).contains("doc://deployment#chunk=3")
            .doesNotContain("raw internal evidence", "---BEGIN_LOCKED_ANSWER---");
        assertThat(result.metadata()).containsEntry("evidenceForcedAnswer", true);
    }

    @Test
    void keepsQualifiedInterpretationWhenTheAuthorizedEvidenceHasALimitation() {
        String candidate = "The records confirm the standalone package was installed. The deployment port is unknown.";
        var result = finish(candidate, new LinkedHashMap<>(), List.of(),
            document("Installation uses a standalone runtime package."));
        assertThat(result.answer()).contains("The deployment port is unknown", "doc://deployment#chunk=3");
    }

    @Test
    void preservesAnAuthoredDirectAnswer() {
        var result = finish("The operation completed successfully.", new LinkedHashMap<>(), List.of(),
            document("The operation completed successfully."));
        assertThat(result.answer()).contains("The operation completed successfully", "doc://deployment#chunk=3");
    }

    @Test
    void failedAcquisitionKeepsTheLimitWithoutInventingBusinessRows() {
        var result = finish("Unable to provide the latest update because the source failed.",
            new LinkedHashMap<>(), List.of(trace(false)), "Acquisition attempt timed out.");
        assertThat(result.answer()).contains("fixture_snapshot").doesNotContain("2026-07-31", "select account_id");
        assertThat(result.metadata()).doesNotContainEntry("taskResultEvidenceStatus", "SUFFICIENT");
    }

    @Test
    void keepsAuthoredSqlSupportedByCanonicalEvidence() {
        var result = finish("SQL: select account_id from account_view", new LinkedHashMap<>(), List.of(),
            """
                Canonical evidence store (contractVersion=evidence_canonical_v1):
                [CanonicalEvidence 1]
                evidenceId: evidence:1
                type: SQL
                sourceRef: doc://deployment#chunk=3
                trustLevel: high
                rawContent:
                select account_id from account_view
                """);
        assertThat(result.answer()).contains("select account_id from account_view");
    }

    @Test
    void retainsAuthoredLineageFromTheTrustedGraph() {
        var result = finish("SQL lineage: account_view", new LinkedHashMap<>(), List.of(),
            """
                Evidence graph execution (contractVersion=evidence_graph_v1):
                queryId: tool:document_search
                Valid evidence paths:
                [Path 1]
                nodes: evidence:1:chunk -> evidence:1:sql_trusted
                score: 0.88
                sqlLineage: account_view
                """);
        assertThat(result.answer()).contains("SQL lineage: account_view");
    }

    @Test
    void permitsAnAuthoredAnswerWithExecutionBoundEvidence() {
        var result = finish("The authorized lineage identifies account_view.", new LinkedHashMap<>(), List.of(),
            """
                Evidence OS execution (contractVersion=evidence_os_execution_v2):
                decision: ANSWER_ALLOWED
                answerContract: evidence_answer_contract_v2
                fromGraphOnly: true
                executable: true
                evidencePath: evidence:1:chunk -> evidence:1:sql_trusted
                sqlLineage: account_view
                """);
        assertThat(result.answer()).contains("account_view");
    }

    @Test
    void treatsAnInternalDeterministicLockAsEvidenceWithoutLeakingItsSql() {
        var result = finish("The requested SQL text was not returned to this task.",
            new LinkedHashMap<>(), List.of(), lockedSql());
        assertThat(result.answer()).contains("The requested SQL text was not returned")
            .doesNotContain("select account_id", "---BEGIN_LOCKED_ANSWER---");
        assertThat(result.metadata()).containsEntry("deterministicAnswerAvailable", true)
            .containsEntry("deterministicAnswerPresentationSuppressed", true);
    }

    private AgentOrchestrator.AgentExecutionResult finish(String answer, Map<String, Object> metadata,
                                                           List<InteractionToolTrace> traces, String... observations) {
        return new AgentAnswerFinalizer().finishExecution(answer, traces, metadata, List.of(observations));
    }

    private InteractionToolTrace trace(boolean success) {
        return InteractionToolTrace.builder().toolName("fixture_snapshot").success(success)
            .output(success ? """
                {"success":true,"columns":["observation_date","reading"],"rows":[{"observation_date":"2026-07-31","reading":5}],"rowCount":1}
                """ : "{\"success\":false,\"error\":\"fixture timeout\"}").build();
    }

    private String document(String body) {
        return """
            Unified evidence context (contractVersion=evidence_v1):
            [Evidence 1]
            type: DOCUMENT
            citation: doc://deployment#chunk=3
            source: Deployment Guide
            content:
            """ + body;
    }

    private String lockedSql() {
        return """
            Deterministic answer lock (contractVersion=evidence_execution_contract_v2_2):
            decision: ANSWER_ALLOWED
            contractHash: abc123
            graphViewHash: def456
            lockedAnswer:
            ---BEGIN_LOCKED_ANSWER---
            SQL: select account_id from account_view doc://deployment#chunk=3
            ---END_LOCKED_ANSWER---
            """;
    }
}
