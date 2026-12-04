package com.chatchat.agents.runtime.stage;

import com.chatchat.common.tool.ToolLogSummarizer;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class StageQueryProjection {
    private static final int ROW_LIMIT = 10;
    private static final int COLUMN_LIMIT = 10;
    private static final int CELL_LIMIT = 160;
    private static final int RESULT_LIMIT = 4;
    private static final List<String> ROW_FIELDS = List.of("rows", "records", "items", "results", "observations");
    private static final List<String> ENVELOPES = List.of("data", "result", "body", "parsedBody", "responseBody",
        "structuredContent", "structured_content", "output", "payload", "datasets", "resultSets");
    private static final Set<String> INTERNAL = Set.of("audit", "diagnostics", "metadata", "execution", "operation",
        "headers", "request", "input", "parameters", "trace", "error", "debug", "query", "statement", "sql",
        "stdout", "stderr", "rawbody", "rawpayload", "stacktrace", "governance", "commandcontext");
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private StageQueryProjection() {}

    public static StageQueryResult projectTablePage(String title, List<?> records) {
        var sections = new ArrayList<StageQueryResult>(1);
        addRows(clip(title, 180), records, Map.of(), false, false, sections);
        return sections.isEmpty() ? null : sections.get(0);
    }

    public static List<StageQueryResult> project(String title, Object output, boolean documents) {
        var sections = new ArrayList<StageQueryResult>();
        collect(clip(title, 180), decode(output), documents, sections, 0);
        boolean hasData = sections.stream().anyMatch(section -> section.count() > 0);
        return sections.stream().filter(section -> !hasData || section.count() > 0).distinct().toList();
    }

    private static void collect(String title, Object value, boolean documents, List<StageQueryResult> sections, int depth) {
        if (depth > 6 || sections.size() >= RESULT_LIMIT) return;
        if (value instanceof List<?> rows) {
            addRows(title, rows, Map.of(), documents, sections);
            return;
        }
        if (!(value instanceof Map<?, ?> envelope) || failed(envelope)) return;
        for (String key : ROW_FIELDS) {
            if (sections.size() >= RESULT_LIMIT) return;
            if (envelope.get(key) instanceof List<?> rows) addRows(title, rows, envelope, documents, sections);
        }
        if (documents && sections.stream().noneMatch(result -> result.count() > 0)
                && envelope.get("documents") instanceof List<?> hits) {
            addRows(title, hits, envelope, true, sections);
        }
        for (String field : ENVELOPES) {
            if (sections.size() >= RESULT_LIMIT) return;
            Object child = decode(envelope.get(field));
            if (("datasets".equals(field) || "resultSets".equals(field)) && child instanceof List<?> groups) {
                for (Object group : groups.stream().limit(RESULT_LIMIT).toList()) {
                    collect(title, decode(group), documents, sections, depth + 1);
                }
            } else if (child instanceof List<?> rows) {
                addRows(title, rows, envelope, documents, sections);
            } else if (child instanceof Map<?, ?> facts) {
                int prior = sections.size();
                collect(title, child, documents, sections, depth + 1);
                if (prior == sections.size() && !documents
                    && ("body".equals(field) || "parsedBody".equals(field) || "responseBody".equals(field)
                        || "data".equals(field) && !hasResultEnvelope(facts)) && !failed(facts)) {
                    addRows(title, List.of(facts), Map.of(), false, sections);
                }
            }
        }
    }

    private static boolean hasResultEnvelope(Map<?, ?> value) {
        return ENVELOPES.stream().anyMatch(value::containsKey) || ROW_FIELDS.stream().anyMatch(value::containsKey)
            || value.containsKey("schemaVersion") || value.containsKey("status") || value.containsKey("success");
    }

    private static boolean failed(Map<?, ?> value) {
        return Boolean.FALSE.equals(value.get("success"))
            || value.get("status") instanceof String status
                && Set.of("FAILED", "ERROR", "BLOCKED", "SKIPPED", "TIMEOUT", "UNAVAILABLE").contains(status.toUpperCase(Locale.ROOT));
    }

    private static void addRows(String title, List<?> records, Map<?, ?> envelope, boolean documents,
                                List<StageQueryResult> sections) {
        addRows(title, records, envelope, documents, true, sections);
    }

    private static void addRows(String title, List<?> records, Map<?, ?> envelope, boolean documents,
                                boolean inferSources, List<StageQueryResult> sections) {
        long count = envelope.get("rowCount") instanceof Number n ? Math.max(n.longValue(), records.size()) : records.size();
        if (documents && records.isEmpty()) {
            sections.add(new StageQueryResult(title, List.of(), List.of(), List.of(), count, count > 0));
            return;
        }
        if (documents || inferSources && looksLikeSources(records)) {
            var sources = records.stream().limit(ROW_LIMIT).map(StageQueryProjection::source)
                .filter(source -> source != null && (!documents || source.documentId() != null)).toList();
            if (!sources.isEmpty()) sections.add(new StageQueryResult(title, List.of(), List.of(), sources,
                count, count > sources.size()));
            return;
        }
        var sample = new ArrayList<Map<String, Object>>();
        var columns = new LinkedHashSet<String>();
        var declaredColumns = envelope.get("columns") instanceof List<?> names ? names : List.of();
        declaredColumns.stream().filter(String.class::isInstance).map(String.class::cast)
            .filter(StageQueryProjection::displayField).limit(COLUMN_LIMIT).forEach(columns::add);
        boolean truncated = count > ROW_LIMIT || Boolean.TRUE.equals(envelope.get("possiblyTruncated"))
            || Boolean.TRUE.equals(envelope.get("truncated")) || Boolean.FALSE.equals(envelope.get("complete"));
        for (Object item : records.stream().limit(ROW_LIMIT).toList()) {
            var record = new LinkedHashMap<String, Object>();
            if (item instanceof Map<?, ?> object) {
                flattenFields(object, "", 0, record);
            } else if (item != null && scalar(item) && declaredColumns.isEmpty()) {
                record.put("值", item);
            } else {
                record.putAll(positionalRow(item, declaredColumns));
            }
            var row = new LinkedHashMap<String, Object>();
            for (var entry : record.entrySet()) {
                String key = entry.getKey();
                if (!displayField(key) || !scalar(entry.getValue())) continue;
                if (!columns.contains(key) && columns.size() >= COLUMN_LIMIT) {
                    truncated = true;
                    continue;
                }
                columns.add(key);
                Object value = entry.getValue();
                if (value instanceof String text && (text.length() > CELL_LIMIT || text.contains("runtime-evidence:knowledge:"))) {
                    truncated = true;
                }
                row.put(key, value instanceof String text && text.contains("runtime-evidence:knowledge:") ? null
                    : value instanceof String text ? clip(text, CELL_LIMIT)
                    : value instanceof Number number ? number.toString() : value);
            }
            if (!row.isEmpty()) {
                @SuppressWarnings("unchecked")
                var redacted = (Map<String, Object>) ToolLogSummarizer.redactComplete(row);
                sample.add(redacted);
            }
        }
        if (records.isEmpty() || !sample.isEmpty()) {
            var rows = sample.stream().map(row -> columns.stream().map(row::get).toList()).toList();
            sections.add(new StageQueryResult(title, columns.stream().map(key -> clip(key, 80)).toList(),
                rows, List.of(), count, truncated || count > rows.size()));
        }
    }

    private static void flattenFields(Map<?, ?> fields, String prefix, int depth, Map<String, Object> row) {
        for (var entry : fields.entrySet()) {
            if (row.size() > COLUMN_LIMIT) return;
            if (!(entry.getKey() instanceof String name) || !displayField(name)) continue;
            String key = prefix + name;
            if (entry.getValue() instanceof Map<?, ?> nested && depth < 3) {
                flattenFields(nested, key + ".", depth + 1, row);
            } else if (scalar(entry.getValue())) {
                row.put(key, entry.getValue());
            }
        }
    }

    private static Map<String, Object> positionalRow(Object item, List<?> names) {
        var row = new LinkedHashMap<String, Object>();
        if (item instanceof List<?> values) {
            for (int index = 0; index < Math.min(names.size(), values.size()) && row.size() < COLUMN_LIMIT; index++) {
                if (names.get(index) instanceof String key && displayField(key)) row.put(key, values.get(index));
            }
        }
        return row;
    }

    private static boolean looksLikeSources(List<?> records) {
        return !records.isEmpty() && records.stream().limit(ROW_LIMIT).allMatch(value ->
            value instanceof Map<?, ?> item && (item.get("title") instanceof String && publicUrl(item) != null
                || firstText(item, "fileId", "documentId", "docId") != null
                    && firstText(item, "title", "fileName") != null && firstText(item, "content", "excerpt", "snippet") != null));
    }

    private static StageQueryResult.Source source(Object candidate) {
        if (!(candidate instanceof Map<?, ?> item)) return null;
        String id = firstText(item, "fileId", "documentId", "docId");
        String url = publicUrl(item);
        String title = firstText(item, "title", "fileName", "name");
        if ((id == null && url == null) || title == null) return null;
        if (id != null && id.length() > 256) return null;
        String excerpt = firstText(item, "snippet", "excerpt", "summary", "content", "description");
        return new StageQueryResult.Source(clip(title, 180), excerpt == null ? null : clip(excerpt, 450), url, id);
    }

    private static String publicUrl(Map<?, ?> item) {
        String url = firstText(item, "url", "link", "sourceUrl");
        if (url == null || url.length() > 1024) return null;
        try {
            var uri = java.net.URI.create(url);
            return uri.getHost() != null && uri.getUserInfo() == null
                && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) ? url : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static String firstText(Map<?, ?> item, String... keys) {
        for (String key : keys) {
            if (item.get(key) instanceof String text && !text.isBlank()) return text;
        }
        return null;
    }

    private static boolean displayField(String key) {
        return !key.isBlank() && !INTERNAL.contains(key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""));
    }

    private static boolean scalar(Object value) {
        return value == null || value instanceof String || value instanceof Number || value instanceof Boolean;
    }

    private static Object decode(Object value) {
        if (value instanceof String text && text.length() <= 512_000) {
            String stripped = text.stripLeading();
            if (stripped.startsWith("{") || stripped.startsWith("[")) {
                try { return JSON.readValue(text, Object.class); }
                catch (java.io.IOException malformed) { return null; }
            }
        }
        if (value != null && value.getClass().isRecord()) return ToolLogSummarizer.redactComplete(value);
        return value;
    }

    private static String clip(String text, int max) {
        if (text.length() <= max) return text;
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end) + "…";
    }
}
