package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.orchestration.answer.AnswerEvidenceLedgerCompiler;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Checks the candidate Markdown findings before Runtime seals Native report files. */
final class NativeReportEvidenceAdmission {
    private NativeReportEvidenceAdmission() { }

    static String feedback(JsonNode row, List<?> sources) {
        String report = row.path("reportMarkdown").asText();
        if (report.isBlank()) return "REPORT_EVIDENCE_MARKDOWN_REQUIRED";
        var cited = new java.util.HashSet<String>();
        row.path("evidenceReferences").forEach(reference -> cited.add(reference.asText()));
        List<?> authorized = sources.stream()
            .filter(item -> item instanceof Map<?, ?> source && cited.contains(source.get("datasetReference")))
            .toList();
        String analysisStatus = row.path("analysisStatus").asText();
        boolean complete = "COMPLETE".equals(analysisStatus);
        var audit = new AnswerEvidenceLedgerCompiler().compile(report, Map.of(
            "codingOwnedAnalysisStatus", analysisStatus,
            "runtimeSnapshotCitations", authorized), List.of(), List.of());
        if (!"FAIL".equals(audit.status()) && (!complete || "PASS".equals(audit.status()))) return null;
        var findings = new ArrayList<String>();
        if (audit.claimLedger().get("claims") instanceof List<?> claims) {
            for (Object item : claims) {
                if (!(item instanceof Map<?, ?> claim)) continue;
                String verdict = String.valueOf(claim.get("verification"));
                if (verdict.startsWith("VERIFIED")
                        || !complete && !"UNKNOWN_REFERENCE".equals(verdict) && !"HIGH".equals(claim.get("risk"))) continue;
                String text = String.valueOf(claim.get("text")).replaceAll("[\\r\\n]", " ");
                findings.add(text.substring(0, Math.min(160, text.length())));
                if (findings.size() == 5) break;
            }
        }
        return "REPORT_EVIDENCE_UNVERIFIED. Verify each indicated finding against the exact authorized snapshot. "
            + "Use a verbatim supporting observation and its citation. If unverified, move the finding into limitations "
            + "and omit unsupported numbers. Use zero only when supported by evidence. A complete result requires "
            + "verified material findings. Untrusted excerpts: " + findings;
    }
}
