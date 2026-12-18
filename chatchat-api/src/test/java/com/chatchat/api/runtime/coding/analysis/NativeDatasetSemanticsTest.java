package com.chatchat.api.runtime.coding.analysis;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NativeDatasetSemanticsTest {
    @Test
    void projectsSnapshotOriginWithoutCopyingSqlOrBoundParameters() {
        Map<String, Object> context = Map.of(
            "sourceTemplateId", "AUTHORIZED_TEMPLATE",
            "source", Map.of("description", "Declared source", "queryDefinition", "private SQL"),
            "sourceComplete", true,
            "sourceVerifiedEmpty", true,
            "templateParameterBinding", Map.of("scopeStatus", "EXECUTION_VALUES_RECORDED",
                "effectiveParameters", Map.of("name", "private binding")),
            "executionReceipt", Map.of("finishedAt", "2026-12-01T10:01:00Z", "secret", "private receipt"));
        var semantics = NativeDatasetSemantics.describe(context, Map.of(), "a".repeat(64));
        var summary = NativeDatasetSemantics.provenanceSummary(context, semantics);
        var detail = NativeDatasetSemantics.provenanceDetail(summary, context, semantics, 0L, "2026-12-01T10:02:00Z");
        assertThat(summary).containsEntry("templateId", "AUTHORIZED_TEMPLATE")
            .containsEntry("verifiedComplete", true).containsEntry("verifiedEmpty", true);
        assertThat(detail).containsEntry("capturedRows", 0L).containsEntry("scopeStatus", "EXECUTION_VALUES_RECORDED");
        assertThat(detail.toString()).contains("Declared source", "2026-12-01T10:01:00Z", "2026-12-01T10:02:00Z")
            .doesNotContain("private SQL", "private binding", "private receipt");
    }

    @Test
    void preservesVerifiedDeclarationsWithoutPublishingComputedValuesOrInferringMeaning() {
        var semantics = NativeDatasetSemantics.describe(
            Map.of("source", Map.of("displayName", "Observed conditions", "assetDisplayName", "Station A", "assetVersion", "v3", "queryDefinition", "protected"),
                "fieldDefinitions", Map.of("reading", Map.of("unit", "m/s", "description", "Interval peak",
                    "statisticKind", "INTERVAL", "missingValueMeaning", "Unavailable station reading"),
                    "reset_count", Map.of("type", "integer", "statisticKind", "guessed"),
                    "release", Map.of("versionKind", "DATABASE_PRODUCT")),
                "columns", List.of("unobserved"),
                "columnMetadata", List.of(Map.of("label", "unobserved", "typeName", "VARCHAR", "nullable", true,
                    "comment", "private database comment"), Map.of("label", "masked", "typeName", "TEXT", "masked", true)),
                "grain", "one record per interval", "primaryKeys", List.of("id")),
            Map.of("reading", Map.of("observedTypes", List.of("number"), "numeric", Map.of("min", 120)),
                "counter", Map.of("observedTypes", List.of())), "a".repeat(64));

        assertThat(NativeDatasetSemantics.provenanceSummary(Map.of(), semantics).toString()).contains("assetDisplayName=Station A");
        assertThat(semantics.toString()).contains("v3", "Interval peak", "m/s", "one record per interval",
            "statisticKind=INTERVAL", "versionKind=DATABASE_PRODUCT", "VARCHAR", "Unavailable station reading",
            "NO_NON_NULL_VALUES", "dataset://").doesNotContain("protected", "120", "guessed", "private database comment", "masked");
        var fields = (Map<?, ?>) semantics.get("fields");
        assertThat(((Map<?, ?>) fields.get("reset_count")).get("semanticStatus")).isEqualTo("UNKNOWN");
        assertThat(((Map<?, ?>) fields.get("unobserved")).get("semanticStatus")).isEqualTo("UNKNOWN");
        assertThat(((Map<?, ?>) fields.get("release")).get("semanticStatus")).isEqualTo("DECLARED");
    }
}
