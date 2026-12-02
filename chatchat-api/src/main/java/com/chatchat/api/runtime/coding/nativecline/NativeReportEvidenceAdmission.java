package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Validates explicit report citations against the task's frozen source inventory. */
final class NativeReportEvidenceAdmission {
    private static final Pattern SNAPSHOT_REF =
        Pattern.compile("dataset://[a-fA-F0-9]{64}(?:#[A-Za-z0-9_=%/+-]+)?");
    private static final Pattern TEMPLATE_REF = Pattern.compile("runtime-template:[a-fA-F0-9]{64}");

    private final Set<String> sources = new HashSet<>();
    private final Set<String> citations = new HashSet<>();
    private final Map<String, Long> verifiedRows = new HashMap<>();

    NativeReportEvidenceAdmission(JsonNode index) {
        if (!index.isArray() || index.isEmpty()) throw new IllegalStateException("Native report evidence index is missing");
        for (var entry : index) {
            String source = entry.path("datasetReference").asText();
            String hash = entry.path("sha256").asText();
            String citation = entry.path("citation").asText();
            if (source.isBlank() || !hash.matches("[a-f0-9]{64}")
                    || !citation.isEmpty() && !citation.equals("dataset://" + hash + "#snapshot"))
                throw new IllegalStateException("Invalid Native report evidence location");
            sources.add(source);
            if (!citation.isEmpty()) {
                citations.add(citation);
                if ("DELIVERED_SNAPSHOT".equals(entry.path("inputStatus").asText())) {
                    long rows = entry.path("rowCount").asLong(-1);
                    if (rows < 0) throw new IllegalStateException("Invalid Native report evidence row count");
                    verifiedRows.merge("dataset://" + hash, rows, Math::min);
                }
            }
        }
    }

    String checkReport(String body) {
        var references = SNAPSHOT_REF.matcher(body);
        while (references.find()) {
            String location = references.group();
            if (!citations.contains(location) && !containsRow(location))
                return "REPORT_EVIDENCE_LOCATION_NOT_AUTHORIZED";
        }
        var templates = TEMPLATE_REF.matcher(body);
        while (templates.find()) {
            if (!sources.contains(templates.group())) return "REPORT_EVIDENCE_SOURCE_NOT_AUTHORIZED";
        }
        return null;
    }

    private boolean containsRow(String location) {
        int selector = location.indexOf("#row=");
        if (selector < 0) return false;
        String row = location.substring(selector + 5);
        if (!row.matches("[1-9][0-9]{0,17}")) return false;
        return Long.parseLong(row) <= verifiedRows.getOrDefault(location.substring(0, selector), 0L);
    }

    String checkResult(JsonNode result) {
        if (result == null || result.isMissingNode()) return "REPORT_EVIDENCE_RESULT_MISSING";
        if (result.isArray()) {
            for (var row : result) {
                String rejection = checkResult(row);
                if (rejection != null) return rejection;
            }
            return null;
        }
        for (var reference : result.path("evidenceReferences")) {
            if (!reference.isTextual() || !sources.contains(reference.asText()))
                return "REPORT_EVIDENCE_SOURCE_NOT_AUTHORIZED";
        }
        return checkReport(result.path("reportMarkdown").asText());
    }
}
