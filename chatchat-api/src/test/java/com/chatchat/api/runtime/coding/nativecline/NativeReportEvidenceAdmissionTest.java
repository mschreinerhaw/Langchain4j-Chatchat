package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NativeReportEvidenceAdmissionTest {
    @Test void acceptsReasoningWithAnAuthorizedLocationAndRejectsUnknownLocationsAndSources() {
        var json = new ObjectMapper();
        String hash = "a".repeat(64);
        String citation = "dataset://" + hash + "#snapshot";
        var admission = new NativeReportEvidenceAdmission(json.valueToTree(List.of(Map.of(
            "datasetReference", "authorized", "citation", citation, "sha256", hash,
            "inputStatus", "DELIVERED_SNAPSHOT", "rowCount", "1"))));
        assertThat(admission.checkReport("Inference: no active transactions in this sample. " + citation)).isNull();
        assertThat(admission.checkReport(citation.replace("#snapshot", "#row=999")))
            .isEqualTo("REPORT_EVIDENCE_LOCATION_NOT_AUTHORIZED");
        assertThat(admission.checkReport(citation.replace("#snapshot", "#row=1"))).isNull();
        assertThat(admission.checkResult(json.valueToTree(Map.of("reportMarkdown", "See " + citation,
            "evidenceReferences", List.of("another-task"))))).isEqualTo("REPORT_EVIDENCE_SOURCE_NOT_AUTHORIZED");
    }
}
