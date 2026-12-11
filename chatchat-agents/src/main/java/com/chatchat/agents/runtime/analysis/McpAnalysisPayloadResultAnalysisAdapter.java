package com.chatchat.agents.runtime.analysis;

import com.chatchat.agents.orchestration.analysis.dataset.StructuredDataProjector;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.protocol.RuntimeResultAnalysisAdapter;
import com.chatchat.common.mcp.runtime.McpAnalysisPayload;
import com.chatchat.common.mcp.service.McpResultKind;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Projects the canonical governed data from a lossless MCP envelope.
 *
 * <p>{@code rawData} may mirror the same response through text and structured MCP representations.
 * It is therefore a recovery source only, never an additional analysis source.</p>
 */
final class McpAnalysisPayloadResultAnalysisAdapter implements RuntimeResultAnalysisAdapter {

    private static final int MAX_DEPTH = 12;
    private static final List<String> ENVELOPE_KEYS = List.of(
        "data", "result", "payload", "structuredContent", "structured_content");
    private static final List<String> BODY_KEYS = List.of(
        "body", "parsedBody", "responseBody", "response_body");
    private static final List<String> RECORD_KEYS = List.of("records", "rows", "results");
    private static final java.util.Set<String> NON_BUSINESS_COLLECTION_KEYS = java.util.Set.of(
        "analysiscontext", "commandcontext", "execution", "executiongraph", "rawdata",
        "runtimemetadata", "preflightaudit", "postflightaudit", "audit", "auditevidence",
        "provenance", "schema", "diagnostics", "trace", "routingtrace");
    private final StructuredDataProjector structuredDataProjector = new StructuredDataProjector();
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON=new com.fasterxml.jackson.databind.ObjectMapper()
        .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
        .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @Override
    public String id() {
        return "mcp_analysis_payload_records.v1";
    }

    @Override
    public int priority() {
        return 900;
    }

    @Override
    public boolean supports(AnalysisRequest request) {
        return McpAnalysisPayload.SCHEMA_VERSION.equals(
            string(envelope(request.payload(),0).get("schemaVersion")));
    }

    @Override
    public AnalysisResult adapt(AnalysisRequest request) {
        Map<String, Object> envelope = envelope(request.payload(),0);
        Object governedData = envelope.get("data");
        McpResultKind resultKind = McpResultKind.parse(envelope.get("resultKind"));
        Map<String, Object> contractContext = resultContractContext(envelope, resultKind);
        if (resultKind == McpResultKind.EMPTY
                && java.util.Set.of("SUCCESS","EMPTY_RESULT").contains(string(envelope.get("status")))
                && Boolean.TRUE.equals(map(envelope.get("completeness")).get("complete"))
                && envelope.get("errorCode")==null && envelope.get("errorMessage")==null) {
            var emptyContext=new LinkedHashMap<String,Object>(contractContext);
            emptyContext.put("sourceVerifiedEmpty",true);
            return new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION,"EMPTY",
                List.of(new AnalysisDataset(request.datasetReference(),emptyContext,List.of())));
        }
        if (resultKind == McpResultKind.EMPTY || resultKind == McpResultKind.ERROR_PAGE) {
            return new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION, resultKind.name(), List.of());
        }
        var commandStreams = new CommandStreamResultAnalysisAdapter();
        var governedCommand = new AnalysisRequest(request.datasetReference(),
            normalizeJson(governedData), request.maximumRecordChars());
        if (resultKind == McpResultKind.COMMAND_STREAM
            || resultKind == McpResultKind.UNDECLARED && commandStreams.supports(governedCommand)) {
            // Legacy gateways can omit resultKind while retaining the command protocol schema.
            // Reuse the existing protocol projection; execution graphs are not source records.
            Map<String, Object> command = map(governedCommand.payload());
            Map<String, Object> root = command;
            if (!command.containsKey("data")) {
                root = new LinkedHashMap<>();
                if (envelope.get("resultSchemaRef") != null) root.put("dataSchema", envelope.get("resultSchemaRef"));
                root.put("data", command);
            }
            AnalysisResult projected = commandStreams.adapt(
                new AnalysisRequest(request.datasetReference(), root, request.maximumRecordChars()));
            return withContext(projected, contractContext, resultKind == McpResultKind.UNDECLARED
                ? "PROTOCOL_SCHEMA_COMPATIBILITY" : "DECLARED_RESULT_KIND");
        }
        if (resultKind == McpResultKind.DOCUMENT) {
            if (governedData == null) return new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION,
                "MCP_DECLARED_DOCUMENT", List.of());
            return documentResult(request, governedData, contractContext);
        }
        if (resultKind == McpResultKind.CALCULATION) {
            if (governedData == null) return new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION,
                "MCP_DECLARED_CALCULATION", List.of());
            Map<String, Object> row = map(normalizeJson(governedData));
            if (row.isEmpty()) row = Map.of("value", governedData);
            return new AnalysisResult(string(envelope.get("resultSchemaRef")), "MCP_DECLARED_CALCULATION",
                List.of(new AnalysisDataset(request.datasetReference(), contractContext, List.of(row))));
        }
        // Older MCP gateways may lose resultKind while retaining the document
        // contract in data. Project actual evidence or document candidates,
        // never a sliced JSON transport envelope as if it were source text.
        AnalysisResult documentProjection = projectDocumentEvidence(request, governedData, contractContext);
        if (documentProjection != null) return documentProjection;
        List<AnalysisDataset> stdoutDatasets = new PythonStdoutRecordProjector().project(
            request.datasetReference(), governedData);
        if (!stdoutDatasets.isEmpty()) return withContext(new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION,
            "MCP_CANONICAL_BUSINESS_DATA", stdoutDatasets), contractContext,
            resultKind == McpResultKind.UNDECLARED ? "HEURISTIC_COMPATIBILITY" : "DECLARED_RESULT_KIND");
        boolean governedBodyPresent = hasCanonicalBody(governedData);
        List<Candidate> candidates = canonicalCandidates(governedData, "$.data");
        var media = imageContent(governedData);
        if (!media.isEmpty()) {
            var mixed = new ArrayList<>(candidates);
            mixed.add(new Candidate("$.data.imageContent", media, List.of()));
            candidates = deduplicate(mixed);
        }
        if (candidates.isEmpty() && resultKind == McpResultKind.RAW_RECORDS
                && "SUCCESS".equals(string(envelope.get("status")))
                && Boolean.TRUE.equals(map(envelope.get("completeness")).get("complete"))
                && envelope.get("errorCode") == null && envelope.get("errorMessage") == null
                && !map(analysisContext(governedData).get("schema")).isEmpty()) {
            List<Candidate> bodies = new ArrayList<>();
            findBodies(normalizeJson(governedData), "$.data", 0, bodies);
            for (Candidate body : bodies) for (String key : RECORD_KEYS) {
                Map<String,Object> value = map(normalizeJson(body.value()));
                if (!(value.get(key) instanceof Collection<?> rows) || !rows.isEmpty()) continue;
                var context = new LinkedHashMap<>(merge(analysisContext(governedData), contractContext));
                context.put("sourceVerifiedEmpty", true);
                context.put("canonicalPath", body.path() + "." + key);
                context.put("projectionSource", "governed_data");
                // Preserve response status fields for model interpretation; they are not rows.
                var responseMetadata = new LinkedHashMap<String,Object>();
                value.forEach((name,item) -> { if (item instanceof String || item instanceof Number || item instanceof Boolean)
                    responseMetadata.put(name,item); });
                context.put("sourceResponseMetadata", responseMetadata);
                return new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION, "EMPTY",
                    List.of(new AnalysisDataset(request.datasetReference(), context, List.of())));
            }
        }
        if (candidates.isEmpty() && "SUCCESS".equals(string(envelope.get("status")))) {
            candidates = httpObjectCandidates(governedData);
        }
        String source = "governed_data";
        if (candidates.isEmpty() && !governedBodyPresent) {
            candidates = canonicalCandidates(envelope.get("rawData"), "$.rawData");
            source = "raw_data_recovery";
        }
        List<AnalysisDataset> datasets = toDatasets(
            request.datasetReference(), candidates, source, merge(analysisContext(governedData), contractContext));
        if (datasets.isEmpty() && governedBodyPresent) {
            List<Candidate> bodies = new ArrayList<>();
            findBodies(normalizeJson(governedData), "$.data", 0, bodies);
            List<AnalysisDataset> textBodies = new ArrayList<>();
            for (Candidate body : bodies) {
                if (!(body.value() instanceof String text) || text.isBlank()) continue;
                textBodies.add(payloadDataset(request, text,
                    request.datasetReference() + "#" + body.path(),
                    Map.of("projectionMode", "CANONICAL_MCP_TEXT", "canonicalPath", body.path(),
                        "contentType", "text/plain", "recordMeaning", "CONTENT_CHUNK_NOT_BUSINESS_ROW")));
            }
            datasets = List.copyOf(textBodies);
        }
        if (datasets.isEmpty() && governedData != null && !governedBodyPresent) {
            datasets = List.of(canonicalPayloadDataset(request, governedData));
        }
        return withContext(new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION,
            "MCP_CANONICAL_BUSINESS_DATA", datasets), contractContext,
            resultKind == McpResultKind.UNDECLARED ? "HEURISTIC_COMPATIBILITY" : "DECLARED_RESULT_KIND");
    }

    private AnalysisResult documentResult(AnalysisRequest request, Object governedData,
                                          Map<String, Object> contractContext) {
        AnalysisResult documentProjection = projectDocumentEvidence(request, governedData, contractContext);
        if (documentProjection != null) return documentProjection;
        Map<String, Object> value = map(normalizeJson(governedData));
        Object document = value.get("text");
        if (document == null) document = value.get("content");
        String content = document == null ? ModelProtocolJson.compact(governedData) : String.valueOf(document);
        if (content.isBlank()) return new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION,
            "MCP_DECLARED_DOCUMENT", List.of());
        int chunkChars = Math.max(1_000, request.maximumRecordChars());
        List<Map<String, Object>> records = new ArrayList<>();
        for (int from = 0, index = 1; from < content.length(); from += chunkChars, index++) {
            int to = Math.min(content.length(), from + chunkChars);
            records.add(Map.of("chunkIndex", index, "fromChar", from, "toChar", to,
                "sourceComplete", true, "content", content.substring(from, to)));
        }
        return new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION, "MCP_DECLARED_DOCUMENT",
            List.of(new AnalysisDataset(request.datasetReference() + "#document", contractContext, records)));
    }

    private AnalysisResult projectDocumentEvidence(AnalysisRequest request, Object governedData,
                                                   Map<String, Object> contractContext) {
        Map<String, Object> documentEvidence = findDocumentEvidence(governedData, 0);
        if (documentEvidence.isEmpty()) return null;
        List<Map<String, Object>> rows = objectRows(documentEvidence.get("results"));
        String source = "results";
        boolean hasBody = rows != null && rows.stream().anyMatch(row ->
            (row.get("content") != null && !String.valueOf(row.get("content")).isBlank())
                || (row.get("text") != null && !String.valueOf(row.get("text")).isBlank()));
        if (!hasBody) {
            List<Map<String, Object>> documents = objectRows(documentEvidence.get("documents"));
            if (documents != null && !documents.isEmpty()) {
                rows = documents;
                source = "documents";
            }
        }
        if (rows == null || rows.isEmpty()) {
            return new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION, "MCP_DOCUMENT_EVIDENCE", List.of());
        }
        Map<String, Object> context = new LinkedHashMap<>(contractContext);
        context.put("projectionMode", "DOCUMENT_EVIDENCE");
        context.put("evidenceBodyPresent", hasBody);
        context.put("canonicalPath", "$.data." + source);
        return new AnalysisResult(McpAnalysisPayload.SCHEMA_VERSION, "MCP_DOCUMENT_EVIDENCE",
            List.of(new AnalysisDataset(request.datasetReference() + "#" + source, Map.copyOf(context), rows)));
    }

    private AnalysisResult withContext(AnalysisResult source, Map<String, Object> contractContext, String routing) {
        List<AnalysisDataset> datasets = source.datasets().stream().map(dataset -> {
            Map<String, Object> context = merge(dataset.analysisContext(), contractContext);
            context = new LinkedHashMap<>(context);
            context.put("resultRouting", routing);
            return new AnalysisDataset(dataset.datasetReference(), Map.copyOf(context), dataset.handle());
        }).toList();
        return new AnalysisResult(source.sourceSchemaVersion(), source.evidenceRole(), datasets);
    }

    private Map<String, Object> resultContractContext(Map<String, Object> envelope, McpResultKind kind) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("resultKind", kind.name());
        context.put("resultSemanticsDeclared", kind != McpResultKind.UNDECLARED);
        if (envelope.get("resultSchemaRef") != null) context.put("resultSchemaRef", envelope.get("resultSchemaRef"));
        if (envelope.get("provenance") != null) context.put("provenance", envelope.get("provenance"));
        if (envelope.get("pagination") != null) context.put("pagination", envelope.get("pagination"));
        if (envelope.get("completeness") != null) context.put("completeness", envelope.get("completeness"));
        return Map.copyOf(context);
    }

    private Map<String, Object> merge(Map<String, Object> left, Map<String, Object> right) {
        Map<String, Object> result = new LinkedHashMap<>(left == null ? Map.of() : left);
        if (right != null) result.putAll(right);
        result.values().removeIf(java.util.Objects::isNull);
        return Map.copyOf(result);
    }

    private Map<String, Object> findDocumentEvidence(Object value, int depth) {
        if (depth > 5) return Map.of();
        Map<String, Object> current = map(normalizeJson(value));
        if (current.isEmpty()) return Map.of();
        if ("document_evidence_v1".equals(string(current.get("contractVersion")))
            && (current.containsKey("results") || current.containsKey("documents"))) {
            return current;
        }
        for (String key : ENVELOPE_KEYS) {
            Map<String, Object> nested = findDocumentEvidence(current.get(key), depth + 1);
            if (!nested.isEmpty()) return nested;
        }
        return Map.of();
    }

    private List<Candidate> httpObjectCandidates(Object governedData) {
        Map<String, Object> receipt = map(governedData);
        if (!"http_response.v1".equals(receipt.get("dataSchema")) || !Boolean.TRUE.equals(receipt.get("success"))) {
            return List.of();
        }
        Map<String, Object> response = map(receipt.get("data"));
        if (!(response.get("statusCode") instanceof Number status) || status.intValue() / 100 != 2
            || !(normalizeJson(response.get("body")) instanceof Map<?, ?> body)) {
            return List.of();
        }
        return structuredDataProjector.projectForAnalysis(Map.of("body", body)).stream()
            .map(dataset -> new Candidate("$.data.data" + dataset.path().substring(1), dataset.rows(), List.of()))
            .toList();
    }

    private List<Map<String, Object>> imageContent(Object value) {
        Object normalized = normalizeJson(value);
        Object content = normalized instanceof Collection<?> ? normalized : map(normalized).get("content");
        Collection<?> items = content instanceof Collection<?> list ? list : List.of(map(normalized));
        return items.stream().map(this::map).filter(item -> "image".equals(item.get("type"))
            && item.get("mimeType") instanceof String && item.get("data") instanceof String).toList();
    }

    private List<Candidate> canonicalCandidates(Object value, String path) {
        Object normalized = normalizeJson(value);
        List<Candidate> bodies = new ArrayList<>();
        findBodies(normalized, path, 0, bodies);
        if (!bodies.isEmpty()) {
            List<Candidate> records = new ArrayList<>();
            for (Candidate body : bodies) {
                collectBusinessCollections(body.value(), body.path(), 0, records);
            }
            if (!records.isEmpty()) return deduplicate(records);
        }
        List<Candidate> records = new ArrayList<>();
        findNamedRecords(normalized, path, 0, records);
        return deduplicate(records);
    }

    private boolean hasCanonicalBody(Object value) {
        List<Candidate> bodies = new ArrayList<>();
        findBodies(normalizeJson(value), "$.data", 0, bodies);
        return !bodies.isEmpty();
    }

    private void findBodies(Object value, String path, int depth, List<Candidate> bodies) {
        if (value == null || depth > MAX_DEPTH) return;
        Map<String, Object> current = map(normalizeJson(value));
        if (current.isEmpty()) return;
        for (String key : BODY_KEYS) {
            if (current.containsKey(key) && current.get(key) != null) {
                bodies.add(new Candidate(path + "." + key, normalizeJson(current.get(key)), List.of()));
            }
        }
        if (!bodies.isEmpty()) return;
        for (String key : ENVELOPE_KEYS) {
            if (current.containsKey(key)) {
                findBodies(current.get(key), path + "." + key, depth + 1, bodies);
                if (!bodies.isEmpty()) return;
            }
        }
    }

    private void findNamedRecords(Object value, String path, int depth, List<Candidate> records) {
        if (value == null || depth > MAX_DEPTH) return;
        Object normalized = normalizeJson(value);
        if (objectRows(normalized) != null) {
            records.add(new Candidate(path, normalized, List.of()));
            return;
        }
        Map<String, Object> current = map(normalized);
        if (current.isEmpty()) return;
        for (String key : RECORD_KEYS) {
            Object candidate = current.get(key);
            if (objectRows(candidate) != null) {
                records.add(new Candidate(path + "." + key, candidate, List.of()));
                // RECORD_KEYS is ordered by canonical preference. Once a response
                // exposes records, compatibility mirrors such as results must not
                // become a second analysis dataset (for example an asset catalog).
                return;
            }
        }
        for (String key : ENVELOPE_KEYS) {
            if (current.containsKey(key)) {
                findNamedRecords(current.get(key), path + "." + key, depth + 1, records);
                if (!records.isEmpty()) return;
            }
        }
    }

    private void collectBusinessCollections(Object value,
                                            String path,
                                            int depth,
                                            List<Candidate> records) {
        if (value == null || depth > MAX_DEPTH) return;
        Object normalized = normalizeJson(value);
        List<Map<String, Object>> rows = bodyRows(normalized);
        if (rows != null) {
            records.add(new Candidate(path, rows, List.of()));
            return;
        }
        Map<String, Object> current = map(normalized);
        if (current.isEmpty()) return;
        for (Map.Entry<String, Object> entry : current.entrySet()) {
            if (NON_BUSINESS_COLLECTION_KEYS.contains(normalizeKey(entry.getKey()))) continue;
            Object child = normalizeJson(entry.getValue());
            String childPath = path + "." + entry.getKey();
            if (child instanceof Map<?, ?> || child instanceof Collection<?>) {
                collectBusinessCollections(child, childPath, depth + 1, records);
            }
        }
    }

    private List<Map<String, Object>> bodyRows(Object value) {
        if (!(value instanceof Collection<?> collection) || collection.isEmpty()) return null;
        List<Map<String, Object>> rows = objectRows(collection);
        if (rows != null) return rows;
        return collection.stream().map(item -> Collections.<String, Object>singletonMap("value", item)).toList();
    }

    private String normalizeKey(String value) {
        return value == null ? "" : value.replace("_", "")
            .replace("-", "").toLowerCase(java.util.Locale.ROOT);
    }

    private List<Candidate> deduplicate(List<Candidate> candidates) {
        Map<String, Candidate> unique = new LinkedHashMap<>();
        Map<String, LinkedHashSet<String>> aliases = new LinkedHashMap<>();
        for (Candidate candidate : candidates) {
            List<Map<String, Object>> rows = objectRows(candidate.value());
            if (rows == null || rows.isEmpty()) continue;
            String fingerprint = ModelProtocolJson.sha256Hex(ModelProtocolJson.compact(rows));
            unique.putIfAbsent(fingerprint, new Candidate(candidate.path(), rows, List.of()));
            aliases.computeIfAbsent(fingerprint, ignored -> new LinkedHashSet<>())
                .add(candidate.path());
        }
        List<Candidate> result = new ArrayList<>();
        unique.forEach((fingerprint, candidate) -> result.add(new Candidate(
            candidate.path(), candidate.value(), List.copyOf(aliases.get(fingerprint)))));
        return List.copyOf(result);
    }

    private List<AnalysisDataset> toDatasets(String reference,
                                             List<Candidate> candidates,
                                             String source,
                                             Map<String, Object> rootContext) {
        List<AnalysisDataset> datasets = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            Candidate candidate = candidates.get(index);
            List<Map<String, Object>> rows = objectRows(candidate.value());
            if (rows == null || rows.isEmpty()) continue;
            Map<String, Object> context = new LinkedHashMap<>(rootContext);
            context.put("projectionMode", "CANONICAL_MCP_DATA");
            context.put("canonicalPath", candidate.path());
            context.put("projectionSource", source);
            if (candidate.aliases().size() > 1) {
                context.put("sourceAliases", candidate.aliases());
            }
            context.values().removeIf(value -> value == null);
            String datasetReference = candidates.size() == 1
                ? reference : reference + "#dataset-" + (index + 1);
            datasets.add(new AnalysisDataset(datasetReference, context, rows));
        }
        return List.copyOf(datasets);
    }

    private AnalysisDataset canonicalPayloadDataset(AnalysisRequest request, Object governedData) {
        String content = governedData instanceof String text ? text : ModelProtocolJson.compact(governedData);
        return payloadDataset(request, content, request.datasetReference() + "#payload", Map.of(
            "projectionMode", "CANONICAL_MCP_PAYLOAD", "source", "governed_data",
            "recordMeaning", "CONTENT_CHUNK_NOT_BUSINESS_ROW",
            "contentType", governedData instanceof String ? "text/plain" : "application/json",
            "analysisPolicy", Map.of("mode", "PRESERVE_ONLY")));
    }

    private AnalysisDataset payloadDataset(AnalysisRequest request, String content,
                                          String reference, Map<String, Object> context) {
        boolean sourceComplete = !Boolean.FALSE.equals(
            map(map(request.payload()).get("completeness")).get("complete"));
        int chunkChars = Math.max(1_000, request.maximumRecordChars());
        List<Map<String, Object>> records = new ArrayList<>();
        for (int from = 0, index = 1; from < content.length(); from += chunkChars, index++) {
            int to = Math.min(content.length(), from + chunkChars);
            records.add(Map.of(
                "chunkIndex", index,
                "fromChar", from,
                "toChar", to,
                "sourceComplete", sourceComplete,
                "content", content.substring(from, to)));
        }
        return new AnalysisDataset(reference, context, records);
    }

    private Map<String, Object> analysisContext(Object governedData) {
        Map<String, Object> current = map(normalizeJson(governedData));
        Map<String, Object> context = map(current.get("analysisContext"));
        return context.isEmpty() ? Map.of() : context;
    }

    private List<Map<String, Object>> objectRows(Object value) {
        if (!(normalizeJson(value) instanceof Collection<?> collection) || collection.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object item : collection) {
            Map<String, Object> row = map(normalizeJson(item));
            if (row.isEmpty()) return null;
            // SQL NULL is valid business data. Map.copyOf rejects null values,
            // so retain them in an immutable null-tolerant row representation.
            rows.add(Collections.unmodifiableMap(new LinkedHashMap<>(row)));
        }
        return List.copyOf(rows);
    }

    private Object normalizeJson(Object value) {
        if (!(value instanceof String text)) return value;
        String trimmed = text.trim();
        if (!((trimmed.startsWith("{") && trimmed.endsWith("}"))
            || (trimmed.startsWith("[") && trimmed.endsWith("]")))) return value;
        try {
            return JSON.readerFor(Object.class)
                .without(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .readValue(trimmed);
        } catch (java.io.IOException ignored) {
            return value;
        }
    }

    private Map<String,Object> envelope(Object value,int depth) {
        if(depth>12)throw new IllegalArgumentException("MCP envelope nesting exceeds contract limit");
        if(value==null)return Map.of();
        Map<String,Object> fields=map(value);
        if(fields.isEmpty())return Map.of();
        if(McpAnalysisPayload.SCHEMA_VERSION.equals(fields.get("schemaVersion")))return fields;
        if(fields.containsKey("schemaVersion"))return Map.of();
        for(String key:ENVELOPE_KEYS) {
            Map<String,Object> nested=envelope(fields.get(key),depth+1);
            if(!nested.isEmpty())return nested;
        }
        return Map.of();
    }

    private Map<String, Object> map(Object value) {
        if(value instanceof McpAnalysisPayload declared)value=declared.toMap();
        if(value instanceof com.chatchat.common.tool.ToolOutput tool)value=tool.isSuccess()?tool.getData():null;
        if(value instanceof com.fasterxml.jackson.databind.JsonNode || value instanceof String) {
            try {
                var reader=JSON.readerFor(Object.class);
                value=value instanceof com.fasterxml.jackson.databind.JsonNode node?reader.readValue(node.traverse()):reader.readValue((String)value);
            } catch(java.io.IOException invalid){return Map.of();}
        }
        if (!(value instanceof Map<?, ?> source)) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> {
            if (key != null) result.put(String.valueOf(key), item);
        });
        return result;
    }

    private String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private record Candidate(String path, Object value, List<String> aliases) { }
}
