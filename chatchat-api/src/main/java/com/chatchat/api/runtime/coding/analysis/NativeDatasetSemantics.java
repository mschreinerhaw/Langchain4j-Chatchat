package com.chatchat.api.runtime.coding.analysis;

import com.chatchat.api.runtime.coding.data.CodingFieldDefinitions;
import com.chatchat.common.runtime.summary.analysis.semantic.adapter.ProducerSemanticDeclarationProtocol;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Publishes producer declarations and observed types without inferring a business meaning from a key. */
final class NativeDatasetSemantics {
    private NativeDatasetSemantics() {}

    static Map<String, Object> provenanceSummary(Map<String, Object> context, Map<String, Object> semantics) {
        var result = new LinkedHashMap<String, Object>();
        if (context.get("sourceTemplateId") instanceof String id && id.matches("[A-Za-z0-9_.:-]{1,160}")) {
            result.put("templateId", id);
        }
        if (semantics.get("source") instanceof Map<?, ?> source) {
            var declaration = new LinkedHashMap<String, String>();
            strings(source, List.of("type", "displayName", "assetDisplayName", "description"), declaration);
            if (!declaration.isEmpty()) result.put("sourceDeclaration", declaration);
        }
        if (context.get("sourceDescription") instanceof String text && !text.isBlank() && text.length() <= 2048) {
            result.put("description", text);
        }
        if (context.get("sourceComplete") instanceof Boolean complete) result.put("verifiedComplete", complete);
        if (context.get("sourceVerifiedEmpty") instanceof Boolean empty) result.put("verifiedEmpty", empty);
        return result;
    }

    static Map<String, Object> provenanceDetail(Map<String, Object> summary, Map<String, Object> context,
                                               Map<String, Object> semantics, long capturedRows, String persistedAt) {
        var result = new LinkedHashMap<>(summary);
        result.put("capturedRows", capturedRows);
        result.put("snapshotPersistedAt", persistedAt);
        if (context.get("templateParameterBinding") instanceof Map<?, ?> binding
                && binding.get("scopeStatus") instanceof String scope && scope.matches("[A-Z_]{1,80}")) {
            result.put("scopeStatus", scope);
        }
        if (semantics.containsKey("acquisition")) result.put("acquisition", semantics.get("acquisition"));
        return result;
    }

    static Map<String, Object> describe(Map<String, Object> context, Map<String, Object> statistics, String sha256) {
        var result = new LinkedHashMap<String, Object>();
        if (context.get("source") instanceof Map<?, ?> source) {
            var declaredSource = new LinkedHashMap<String, String>();
            strings(source, List.of("id", "type", "displayName", "assetDisplayName", "description", "assetId", "assetVersion"), declaredSource);
            if (!declaredSource.isEmpty()) result.put("source", declaredSource);
        }
        var schema = CodingFieldDefinitions.definition(context);
        var attributes = new LinkedHashMap<String, String>();
        strings(schema, List.of("recordMeaning", "grain", "timeScope", "statisticDefinition"), attributes);
        if (!attributes.containsKey("recordMeaning") && schema.get("description") instanceof String text
                && !text.isBlank() && text.length() <= 2048) attributes.put("recordMeaning", text);
        strings(context, List.of("sourceDescription", "sourceTemplateId", "recordMeaning", "recordType",
            "representation", "snapshotSemantics", "statisticDefinition", "timeStart", "timeEnd", "sampledAt", "grain", "timeScope"), attributes);
        var owner = context.get("analysisContext") instanceof Map<?,?> nested ? nested : context;
        if (owner.get("dataDescription") instanceof String note && !note.isBlank() && note.length() <= 4096)
            attributes.put("dataDescription", note.strip());
        if (!attributes.isEmpty()) result.put("declarations", attributes);
        var coverage = new LinkedHashMap<String, Boolean>();
        for (String key : List.of("sourceComplete", "sourceVerifiedEmpty")) {
            if (context.get(key) instanceof Boolean value) coverage.put(key, value);
        }
        if (!coverage.isEmpty()) result.put("coverage", coverage);
        if (context.get("executionReceipt") instanceof Map<?, ?> receipt) {
            var acquisition = new LinkedHashMap<String, String>();
            strings(receipt, List.of("acquisitionStatus", "startedAt", "finishedAt", "releaseId", "sha256"), acquisition);
            if (!acquisition.isEmpty()) result.put("acquisition", acquisition);
        }
        for (String key : List.of("primaryKeys", "relationshipFields")) {
            if (context.getOrDefault(key, schema.get(key)) instanceof List<?> values && values.size() <= 64 && !values.isEmpty()
                    && values.stream().allMatch(value -> value instanceof String field && !field.isBlank()
                        && field.length() <= 256)) result.put(key, List.copyOf(values));
        }
        var links = CodingFieldDefinitions.relationships(context.getOrDefault("relationships", schema.get("relationships")));
        if (!links.isEmpty()) result.put("relationships", links);
        var fields = new TreeMap<String, Map<String, Object>>();
        Map<String, Object> definitions = new LinkedHashMap<>(CodingFieldDefinitions.fromContext(context));
        definitions.putAll(CodingFieldDefinitions.sanitize(context.get("fieldDefinitions")));
        definitions.forEach((field, definition) -> {
            var declaration = (Map<?, ?>) definition;
            boolean hasMeaning = List.of("description", "title", "valueLabels", "unit", "currency", "statisticDefinition", "timeGrain", "missingValueMeaning", "sampledAt", "timeStart", "timeEnd").stream()
                .anyMatch(declaration::containsKey)
                || declaration.containsKey("statisticKind") && !"UNKNOWN".equals(declaration.get("statisticKind"))
                || declaration.containsKey("versionKind") && !"UNKNOWN".equals(declaration.get("versionKind"))
                || declaration.containsKey("timeScope") && !"UNKNOWN".equals(declaration.get("timeScope"));
            fields.put(field, new LinkedHashMap<>(Map.of(
                "semanticStatus", hasMeaning ? "DECLARED" : "UNKNOWN", "declaration", declaration)));
        });
        if (context.get("columns") instanceof List<?> columns) {
            columns.stream().filter(String.class::isInstance).map(String.class::cast)
                .filter(name -> !name.isBlank() && name.length() <= 256)
                .forEach(name -> fields.computeIfAbsent(name,
                    ignored -> new LinkedHashMap<>(Map.of("semanticStatus", "UNKNOWN"))));
        }
        if (context.get("columnMetadata") instanceof List<?> columns) {
            for (Object item : columns) {
                if (!(item instanceof Map<?, ?> column) || !(column.get("label") instanceof String field)
                    || field.isBlank() || field.length() > 256 || Boolean.TRUE.equals(column.get("masked"))) continue;
                var physical = new LinkedHashMap<String, Object>();
                if (column.get("typeName") instanceof String type && !type.isBlank() && type.length() <= 128)
                    physical.put("typeName", type);
                if (column.get("nullable") instanceof Boolean nullable) physical.put("nullable", nullable);
                if (!physical.isEmpty()) fields.computeIfAbsent(field,
                    ignored -> new LinkedHashMap<>(Map.of("semanticStatus", "UNKNOWN"))).put("physicalType", physical);
            }
        }
        statistics.forEach((name, evidence) -> {
            var field = fields.computeIfAbsent(name, ignored -> new LinkedHashMap<>(Map.of("semanticStatus", "UNKNOWN")));
            if (evidence instanceof Map<?, ?> measurement && measurement.get("observedTypes") instanceof java.util.Collection<?> types) {
                field.put("observedTypes", List.copyOf(types));
                field.put("observationStatus", types.isEmpty() ? "NO_NON_NULL_VALUES" : "OBSERVED");
                if (measurement.get("nonNull") instanceof Long nonNull && nonNull >= 0
                        && measurement.get("nullOrMissing") instanceof Long nullOrMissing && nullOrMissing >= 0) {
                    field.put("valueCoverage", Map.of("nonNull", nonNull, "nullOrMissing", nullOrMissing));
                }
            }
        });
        projectProducer(context, result);
        result.put("fields", fields);
        result.put("evidence", Map.of("snapshotSha256", sha256, "reference", "dataset://" + sha256 + "#snapshot"));
        return result;
    }

    // Preserve both declarations when schema and producer disagree. Only protocol
    // properties cross this boundary, never owner extensions or raw tool inputs.
    private static void projectProducer(Map<String,Object> context, Map<String,Object> result) {
        try {
            var owner = context.get("analysisContext") instanceof Map<?,?> nested ? nested : context;
            var producer = ProducerSemanticDeclarationProtocol.find(owner);
            if (producer == null && owner != context) producer = ProducerSemanticDeclarationProtocol.find(context);
            if (producer == null) return;
            var canonical = new LinkedHashMap<>(producer.toMap());
            canonical.remove("extensions");
            result.put(ProducerSemanticDeclarationProtocol.CONTEXT_KEY, canonical);
        } catch (IllegalArgumentException invalid) {
            result.put("producerDeclarationStatus", "INVALID");
        }
    }

    private static void strings(Map<?, ?> source, List<String> keys, Map<String, String> target) {
        for (String key : keys) {
            if (source.get(key) instanceof String text && !text.isBlank() && text.length() <= 2048) target.put(key, text);
        }
    }
}
