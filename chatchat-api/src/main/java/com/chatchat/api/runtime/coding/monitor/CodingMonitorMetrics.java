package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

public final class CodingMonitorMetrics {
    private CodingMonitorMetrics() {}

    static long number(Object value) { return value instanceof Number n ? n.longValue() : 0; }
    static Map<?, ?> map(Object value) { return value instanceof Map<?, ?> m ? m : Map.of(); }
    static String string(Object value) { return Objects.toString(value, ""); }

    /** Based on the asynchronous journal projection. Older incomplete telemetry stays absent. */
    static Map<String, Object> observed(Collection<Map<String, Object>> events) {
        var requests = new HashMap<List<String>, Map<String, Object>>();
        var excludedRequests = new HashSet<List<String>>();
        var tools = new HashSet<List<String>>();
        var successful = new HashSet<List<String>>();
        var terminal = new HashSet<List<String>>();
        var edits = new HashSet<List<String>>();
        var failedEdits = new HashSet<List<String>>();
        var models = new TreeSet<String>();
        var versions = new TreeSet<String>();
        var skills = new TreeSet<String>();
        long python = 0, checkedBindings = 0, passedBindings = 0;
        for (var row : events) {
            String type = string(row.get("nativeEventType")), session = string(row.get("sessionId"));
            String request = string(row.get("requestId")), call = string(row.get("toolCallId"));
            if (!request.isBlank() && Set.of("model.request.started", "model.request.completed").contains(type)) {
                var key = List.of(session, request);
                if (Boolean.FALSE.equals(row.get("providerDispatched"))) excludedRequests.add(key);
                else if ("model.request.completed".equals(type)) requests.put(key, row);
                else requests.putIfAbsent(key, row);
            }
            if (!call.isBlank() && Set.of("tool.started", "tool.completed", "tool.failed").contains(type)) {
                var key = List.of(session, call);
                tools.add(key);
                if (!"tool.started".equals(type)) terminal.add(key);
                if ("tool.completed".equals(type)) successful.add(key);
                if (Set.of("editor","apply_patch").contains(string(row.get("tool")))) {
                    if ("tool.completed".equals(type)) edits.add(key);
                    if ("tool.failed".equals(type)) failedEdits.add(key);
                }
            }
            if ("delivery.evidence_binding.checked".equals(type)) {
                String status=string(row.get("observedStatus"));
                if (Set.of("PASSED","FAILED").contains(status)) {
                    checkedBindings++;
                    if ("PASSED".equals(status)) passedBindings++;
                }
            }
            if ("command.completed".equals(type) && Boolean.TRUE.equals(row.get("pythonObserved"))) python++;
            if (row.get("runtimeVersion") instanceof String version && !version.isBlank()) versions.add(version);
            if (type.startsWith("skills.") && row.get("version") instanceof String version && !"ON_DEMAND".equals(version)) {
                String name = string(row.getOrDefault("skillId", row.get("name")));
                if (!name.isBlank() && !version.isBlank()) skills.add(name + "@" + version);
            }
        }
        excludedRequests.forEach(requests::remove);
        successful.retainAll(terminal);
        var counts = new LinkedHashMap<String, Object>();
        if (!requests.isEmpty()) {
            counts.put("gatewayRequests", requests.size());
            var byModel = new TreeMap<String,long[]>();
            long total = 0, covered = 0;
            for (var row : requests.values()) {
                String model = string(row.getOrDefault("providerModel", row.get("model")));
                var usage=byModel.computeIfAbsent(model,ignored->new long[3]);
                usage[0]++;
                if (!model.isBlank()) models.add(model);
                if (map(row.get("usage")).get("totalTokens") instanceof Number n) {
                    total += n.longValue(); covered++;
                    usage[1]+=n.longValue();usage[2]++;
                }
            }
            if (covered > 0) counts.put("providerTokens", total);
            counts.put("meteredRequests", covered);
            var groups=new TreeMap<String,Map<String,Long>>();
            byModel.forEach((model,data)->{if(!model.isBlank())groups.put(model,Map.of(
                "gatewayRequests",data[0],"providerTokens",data[1],"meteredRequests",data[2]));});
            counts.put("modelUsage",groups);
        }
        if (!tools.isEmpty()) counts.put("toolCalls", tools.size());
        if (!terminal.isEmpty()) counts.put("toolRate", rate(successful.size(), terminal.size()));
        if (!edits.isEmpty() || !failedEdits.isEmpty()) {
            counts.put("successfulEdits", edits.size());
            counts.put("failedEdits", failedEdits.size());
        }
        if (checkedBindings>0) counts.put("bindingRate", rate(passedBindings,checkedBindings));
        if (python > 0) counts.put("pythonExecutions", python);
        counts.put("models", models); counts.put("runtimeVersions", versions); counts.put("skillVersions", skills);
        return counts;
    }

    static Map<String, Object> rate(long numerator, long denominator) {
        return Map.of("numerator", numerator, "denominator", denominator);
    }

    public static boolean pythonProcess(JsonNode command) {
        String executable = command.path("executable").asText().replace('\\','/');
        var args = command.path("args");
        if (executable.matches("(?:.*/)?python(?:3(?:\\.\\d+)?)?(?:\\.exe)?"))
            return args.size()>0 && !Set.of("-V","--version","-h","--help").contains(args.path(0).asText());
        if (!executable.matches("(?:.*/)?(?:ba)?sh") || args.size()<2 || !args.path(0).asText().matches("-[a-z]*c")) return false;
        String statement = args.path(1).asText().strip();
        return statement.matches("(?:[^\\s;&|<>$`()]+/)?python(?:3(?:\\.\\d+)?)?\\s+[^;&|<>$`()\\r\\n]+")
            && !statement.matches(".*\\s(?:--version|-V|--help|-h)\\s*$");
    }

    public static List<Map<String, Object>> evidenceTrace(List<JsonNode> rows) {
        var delivered = new HashMap<List<String>, JsonNode>();
        for (var row : rows) {
            if (!"model.request.evidence_observed".equals(row.path("type").asText())) continue;
            for (var receipt : row.path("receipts")) {
                var key = receiptKey(row, receipt);
                if (key != null) delivered.merge(key, row, (left, right) ->
                    left.path("occurredAt").asText().compareTo(right.path("occurredAt").asText()) <= 0 ? left : right);
            }
        }
        var result = new ArrayList<Map<String, Object>>();
        for (var row : rows) {
            if (!"evidence.checked".equals(row.path("type").asText())) continue;
            var key = receiptKey(row, row);
            if (key == null) continue;
            var view = new LinkedHashMap<String, Object>();
            view.put("sessionId", key.get(0)); view.put("toolCallId", key.get(1)); view.put("receiptSha256", key.get(2));
            view.put("occurredAt", row.path("occurredAt").asText());
            view.put("status", row.path("result").path("status").asText());
            var candidates = new ArrayList<Map<String,String>>();
            for (var candidate : row.path("result").path("candidates")) {
                String status = candidate.path("status").asText(), reason = candidate.path("reasonCode").asText();
                String reference = candidate.path("evidenceId").asText();
                if (!Set.of("MATCH","MISMATCH","UNKNOWN").contains(status) || !reason.matches("[A-Z0-9_]{1,96}")) continue;
                candidates.add(Map.of("status",status,"reason",reason,"reference",
                    reference.matches("dataset://[a-f0-9]{64}#snapshot")?reference:""));
            }
            view.put("candidates",candidates);
            var next = delivered.get(key);
            if (next != null) {
                view.put("observedAt", next.path("occurredAt").asText());
                if (next.hasNonNull("requestId")) view.put("requestId", next.path("requestId").asText());
            }
            result.add(view);
        }
        return result;
    }

    /** A source hash change alone is not a verified correction. */
    public static List<Map<?,?>> checkedCorrections(Map<String,Object> judgment,List<Map<String,Object>> trace){
        if(!(judgment.get("verifiedCorrections") instanceof List<?> corrections))return List.of();
        var eligible=new HashSet<List<Object>>();
        for(var row:trace)if(row.containsKey("observedAt")&&
            row.get("candidates") instanceof List<?> candidates&&candidates.stream().anyMatch(candidate->
                Set.of("UNKNOWN","MISMATCH").contains(string(map(candidate).get("status")))))
            eligible.add(List.of(row.get("sessionId"),row.get("toolCallId"),row.get("receiptSha256")));
        var selected=new LinkedHashMap<String,Map<?,?>>();
        for(var raw:corrections){
            var item=map(raw);
            if(!item.isEmpty()&&eligible.contains(List.of(item.get("sessionId"),item.get("toolCallId"),item.get("receiptSha256"))))
                selected.putIfAbsent(string(item.get("metricId")),item);
        }
        return List.copyOf(selected.values());
    }

    private static List<String> receiptKey(JsonNode scope, JsonNode receipt) {
        String session = scope.path("session").asText(), call = receipt.path("toolCallId").asText();
        String hash = receipt.path("receiptSha256").asText();
        return session.isBlank() || call.isBlank() || !hash.matches("[a-f0-9]{64}") ? null : List.of(session, call, hash);
    }
}
