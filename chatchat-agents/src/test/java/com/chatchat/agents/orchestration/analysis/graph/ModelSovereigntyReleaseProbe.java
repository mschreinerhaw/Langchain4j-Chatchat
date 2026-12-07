package com.chatchat.agents.orchestration.analysis.graph;

import com.chatchat.agents.orchestration.analysis.model.AnalysisReportContract;
import com.chatchat.agents.orchestration.answer.AgentAnswerFinalizer;
import com.chatchat.agents.protocol.ModelProtocolJson;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Exercises the deployed publication boundary with an authored answer and frozen diagnostics. */
public final class ModelSovereigntyReleaseProbe {
    public static void main(String[] args) {
        String report = "The model chooses to publish its interpretation.";
        var assessment = Map.of("evidenceStatus", "COMPLETE", "missingEvidence", List.of("source#chunk2"));
        var audit = Map.of("assessment", assessment, "publicationEffect", "NONE",
            "diagnostics", List.of(Map.of("code", "FIELD_PATH_NOT_FOUND", "datasetReference", "source")));
        var history = List.of(audit);
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("tenantId", "tenant");
        metadata.put("userId", "user");
        metadata.put("agentRunId", "run");
        metadata.put("modelEvidenceAssessmentAudit", audit);
        metadata.put("modelEvidenceAssessmentHistory", history);
        metadata.put("analysisExecutionStatus", "PARTIALLY_COMPLETED");
        metadata.put("modelNativeHarnessActive", true);
        metadata.put("analysisReportContract", AnalysisReportContract.modelReport(report, 0, 0, 0).toMap());

        var published = new AgentAnswerFinalizer().finishProducedAnswer(
            "Analyze", List.of(), metadata, List.of(), report, () -> false, "completed");
        var summary = (Map<?, ?>) published.metadata().get("analysisSummaryResult");
        var evidence = (Map<?, ?>) summary.get("evidence");
        if (!report.equals(published.answer()) || !audit.equals(evidence.get("modelEvidenceAssessmentAudit"))
            || !history.equals(evidence.get("modelEvidenceAssessmentHistory"))
            || !"PARTIALLY_COMPLETED".equals(published.metadata().get("analysisExecutionStatus"))) {
            throw new IllegalStateException("Final assembly changed authored prose, audit, or partial execution status");
        }
        System.out.println(ModelProtocolJson.compact(Map.of("status", "PASS", "reportPreserved", true,
            "finalSummaryAuditPreserved", true, "executionPartialStatusPreserved", true,
            "fixture", "FROZEN_AUTHORED_ANSWER_AND_AUDIT")));
    }
}
