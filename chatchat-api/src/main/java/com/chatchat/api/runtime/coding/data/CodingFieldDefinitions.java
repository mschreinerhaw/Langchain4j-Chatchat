package com.chatchat.api.runtime.coding.data;

import java.util.*;

/** Carries producer-declared field semantics, never record values or inferred meanings. */
public final class CodingFieldDefinitions {
    private static final Set<String> STATISTIC_KINDS = Set.of(
        "GAUGE", "COUNTER", "INTERVAL", "SNAPSHOT", "HISTOGRAM", "UNKNOWN");
    private static final Set<String> VERSION_KINDS = Set.of(
        "INSTANCE_RUNTIME", "DATABASE_PRODUCT", "DATA_STRUCTURE", "SCHEMA", "ASSET", "SNAPSHOT", "TEMPLATE", "UNKNOWN");
    private static final Set<String> TIME_SCOPES = Set.of("CURRENT", "REALTIME", "CUMULATIVE", "INTERVAL", "SNAPSHOT", "UNKNOWN");

    private CodingFieldDefinitions() {}

    public static Map<String,Object> sourceFromContext(Map<String,Object> context) {
        return sanitizeSource(context.get("source"));
    }

    public static Map<String,Object> sanitizeSource(Object value) {
        if (!(value instanceof Map<?,?> source)) return Map.of();
        var result=new LinkedHashMap<String,Object>();
        for (String key:List.of("type","id","displayName","toolName","description")) {
            if (source.get(key) instanceof String text && !text.isBlank() && text.length()<=4096)
                result.put(key,text);
        }
        if(source.get("queryDefinition") instanceof String sql && !sql.isBlank() && sql.length()<=16000
            && "MCP_SQL_EXECUTION_RECEIPT".equals(source.get("queryDefinitionOrigin"))) {
            result.put("queryDefinition",sql);result.put("queryDefinitionOrigin","MCP_SQL_EXECUTION_RECEIPT");
        }
        if(source.get("resultComplete") instanceof Boolean complete)result.put("resultComplete",complete);
        if(source.get("returnedRowCount") instanceof Number count)result.put("returnedRowCount",count);
        return Map.copyOf(result);
    }

    public static Map<String,Object> fromContext(Map<String,Object> context) {
        return sanitize(definition(context).get("properties"));
    }

    // Retain producer definitions, never manufacture a meaning from a raw enum.
    private static Map<String,String> labels(Map<?,?> declaration) {
        var labels = new LinkedHashMap<String,String>();
        if (declaration.get("valueLabels") instanceof Map<?,?> direct) {
            if (direct.size() > 64) return Map.of();
            for (var pair : direct.entrySet())
                if (!addLabel(labels, pair.getKey(), pair.getValue())) return Map.of();
        } else if (declaration.get("enum") instanceof List<?> values
                && declaration.get("enumNames") instanceof List<?> names) {
            if (values.size() > 64 || values.size() != names.size()) return Map.of();
            for (int i = 0; i < values.size(); i++)
                if (!addLabel(labels, values.get(i), names.get(i))) return Map.of();
        }
        return Collections.unmodifiableMap(labels);
    }

    private static boolean addLabel(Map<String,String> labels, Object code, Object value) {
        if (!(code instanceof String || code instanceof Integer || code instanceof Long)) return false;
        String key = code.toString();
        return !key.isBlank() && key.length() <= 48 && value instanceof String text
            && !text.isBlank() && text.length() <= 96 && labels.putIfAbsent(key, text) == null;
    }

    public static Map<?,?> definition(Map<String,Object> context) {
        return context.get("schema") instanceof Map<?,?> schema && schema.get("definition") instanceof Map<?,?> d
            ? d : Map.of();
    }

    public static List<Map<String,String>> relationships(Object raw) {
        if (!(raw instanceof List<?> links) || links.size() > 32) return List.of();
        var results = new ArrayList<Map<String,String>>();
        for (var item : links) {
            if (!(item instanceof Map<?,?> link)) continue;
            var clean = new LinkedHashMap<String,String>();
            for (String key : List.of("field","targetTemplateId","targetField")) {
                if (link.get(key) instanceof String text && !text.isBlank() && text.length() <= 160)
                    clean.put(key, text);
            }
            if (clean.size() == 3) results.add(Map.copyOf(clean));
        }
        return List.copyOf(results);
    }

    public static Map<String,Object> sanitize(Object value) {
        if (!(value instanceof Map<?,?> fields)) return Map.of();
        var result=new LinkedHashMap<String,Object>();
        for (var entry:fields.entrySet()) {
            if (result.size()>=256) break;
            if (!(entry.getKey() instanceof String name) || name.isBlank() || name.length()>256
                || !(entry.getValue() instanceof Map<?,?> declaration)) continue;
            var attributes=new LinkedHashMap<String,Object>();
            for (String key:List.of("type","title","description","format","unit","currency","statisticDefinition","timeGrain","missingValueMeaning",
                "sampledAt","timeStart","timeEnd")) {
                if (declaration.get(key) instanceof String text && !text.isBlank() && text.length()<=2048)
                    attributes.put(key,text);
            }
            if (declaration.get("statisticKind") instanceof String kind && STATISTIC_KINDS.contains(kind))
                attributes.put("statisticKind",kind);
            if (declaration.get("versionKind") instanceof String kind && VERSION_KINDS.contains(kind))
                attributes.put("versionKind",kind);
            if (declaration.get("timeScope") instanceof String scope && TIME_SCOPES.contains(scope))
                attributes.put("timeScope",scope);
            var labels = labels(declaration);
            if (!labels.isEmpty()) attributes.put("valueLabels", labels);
            if (!attributes.isEmpty()) result.put(name,Map.copyOf(attributes));
        }
        return Map.copyOf(result);
    }
}
