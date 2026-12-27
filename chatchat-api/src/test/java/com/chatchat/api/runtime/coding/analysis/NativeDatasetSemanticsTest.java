package com.chatchat.api.runtime.coding.analysis;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NativeDatasetSemanticsTest {
    @Test void authorNotesRemainSeparateFromProducerRulesAndRowValues() {
        var note = "confirmed scope ".repeat(240).strip();
        var result = NativeDatasetSemantics.describe(Map.of("analysisContext", Map.of("dataDescription", note)),
            Map.of(), "b".repeat(64));
        assertThat(result.get("declarations")).isEqualTo(Map.of("dataDescription", note));
        assertThat(result).doesNotContainKey("producerSemanticDeclaration");
        assertThat(NativeDatasetSemantics.describe(Map.of("rows", List.of(Map.of("dataDescription", note))),
            Map.of(), "b".repeat(64))).doesNotContainKey("declarations");
    }

    @Test void mapsOwnerScopeWithoutLeakingExtensionsOrOverwritingSchema() {
        var declaration=Map.of("schemaVersion","producer_semantic_declaration.v1",
            "capabilityId","generic","allowedOperations",List.of("OBSERVE"),
            "evidenceScope",Map.of("grain","producer grain"),
            "fields",List.of(Map.of("name","x","meaning","long ".repeat(90),"unit","units")),
            "extensions",Map.of("hiddenKey","do-not-publish"));
        var actual=NativeDatasetSemantics.describe(Map.of("analysisContext",
            Map.of("producer_semantic_declaration",declaration),"grain","schema grain"),Map.of(),"a".repeat(64));
        assertThat(actual).containsKey("producerSemanticDeclaration");
        assertThat(actual.toString()).contains("producer grain","schema grain","long ".repeat(80))
            .doesNotContain("hiddenKey","do-not-publish");
        var invalid=NativeDatasetSemantics.describe(Map.of("producerSemanticDeclaration",
            Map.of("schemaVersion","unknown")),Map.of(),"a".repeat(64));
        assertThat(invalid).containsEntry("producerDeclarationStatus","INVALID")
            .doesNotContainKey("producerSemanticDeclaration");
    }

    @Test
    void retainsOnlyDeclaredDictionaryAndRelationshipAttributes() {
        var schema = Map.of("recordMeaning","shipment", "grain","one parcel", "primaryKeys",List.of("id"),
            "relationships",List.of(Map.of("field","route","targetTemplateId","routes","targetField","id","token","hidden")),
            "properties",Map.of("cost",Map.of("currency","USD","unit","cent","statisticDefinition","net of rebates"),
                "route",Map.of("enum",List.of("01","02"),"enumNames",List.of("East","West")),
                "bad",Map.of("enum",List.of("1",1),"enumNames",List.of("X","Y")),
                "raw",Map.of("enum",List.of("X","Y"))));
        var data = describeDictionary(schema);
        assertThat(data.toString()).contains("shipment","one parcel","01=East","net of rebates","USD","cent",
            "targetTemplateId=routes").doesNotContain("hidden","1=X","bad={semanticStatus=DECLARED","raw={semanticStatus=DECLARED");
    }

    private Map<String,Object> describeDictionary(Map<String,Object> definition) {
        return NativeDatasetSemantics.describe(Map.of("schema",Map.of("definition",definition)),Map.of(),"a".repeat(64));
    }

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
