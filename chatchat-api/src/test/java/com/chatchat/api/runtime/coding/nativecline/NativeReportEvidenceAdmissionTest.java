package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NativeReportEvidenceAdmissionTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void refusesUnsupportedZerosBeforeSealingButAcceptsTheMatchingObservation() {
        String digest = "a".repeat(64);
        String citation = "dataset://" + digest + "#snapshot";
        var sources = List.of(Map.of("datasetReference", "authorized", "citation", citation, "sha256", digest,
            "content", "Containers: 11"));
        var rejected = json.valueToTree(Map.of("reportMarkdown", "- **Containers**: 0\n> Source: [" + citation + "]",
            "evidenceReferences", List.of("authorized"), "analysisStatus", "PARTIAL"));
        var accepted = json.valueToTree(Map.of("reportMarkdown", "Containers: 11 [Source](" + citation + ")",
            "evidenceReferences", List.of("authorized"), "analysisStatus", "COMPLETE"));

        assertThat(NativeReportEvidenceAdmission.feedback(rejected, sources))
            .startsWith("REPORT_EVIDENCE_UNVERIFIED").contains("Containers**: 0");
        assertThat(NativeReportEvidenceAdmission.feedback(accepted, sources)).isNull();
    }
}
