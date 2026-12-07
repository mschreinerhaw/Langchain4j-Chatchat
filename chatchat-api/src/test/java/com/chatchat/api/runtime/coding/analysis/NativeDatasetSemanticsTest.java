package com.chatchat.api.runtime.coding.analysis;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NativeDatasetSemanticsTest {
    @Test
    void preservesVerifiedDeclarationsWithoutPublishingComputedValuesOrInferringMeaning() {
        var semantics = NativeDatasetSemantics.describe(
            Map.of("source", Map.of("displayName", "Observed conditions", "assetVersion", "v3", "queryDefinition", "protected"),
                "fieldDefinitions", Map.of("reading", Map.of("unit", "m/s", "description", "Interval peak",
                    "statisticKind", "INTERVAL", "missingValueMeaning", "Unavailable station reading"),
                    "reset_count", Map.of("type", "integer", "statisticKind", "guessed"),
                    "release", Map.of("versionKind", "DATABASE_PRODUCT")),
                "columns", List.of("unobserved"),
                "columnMetadata", List.of(Map.of("label", "unobserved", "typeName", "VARCHAR", "nullable", true,
                    "comment", "private database comment"), Map.of("label", "masked", "typeName", "TEXT", "masked", true)),
                "grain", "one record per interval", "primaryKeys", List.of("id"), "sourceComplete", true),
            Map.of("reading", Map.of("observedTypes", List.of("number"), "numeric", Map.of("min", 120),
                    "nonNull", 2L, "nullOrMissing", 1L),
                "counter", Map.of("observedTypes", List.of())), "a".repeat(64));

        assertThat(semantics.toString()).contains("v3", "Interval peak", "m/s", "one record per interval",
            "statisticKind=INTERVAL", "versionKind=DATABASE_PRODUCT", "VARCHAR", "Unavailable station reading",
            "NO_NON_NULL_VALUES", "dataset://").doesNotContain("protected", "120", "guessed", "private database comment", "masked");
        var fields = (Map<?, ?>) semantics.get("fields");
        assertThat(semantics.get("coverage")).isEqualTo(Map.of("sourceComplete", true));
        assertThat(((Map<?, ?>) fields.get("reading")).get("valueCoverage"))
            .isEqualTo(Map.of("nonNull", 2L, "nullOrMissing", 1L));
        assertThat(((Map<?, ?>) fields.get("reset_count")).get("semanticStatus")).isEqualTo("UNKNOWN");
        assertThat(((Map<?, ?>) fields.get("unobserved")).get("semanticStatus")).isEqualTo("UNKNOWN");
        assertThat(((Map<?, ?>) fields.get("release")).get("semanticStatus")).isEqualTo("DECLARED");
    }
}
