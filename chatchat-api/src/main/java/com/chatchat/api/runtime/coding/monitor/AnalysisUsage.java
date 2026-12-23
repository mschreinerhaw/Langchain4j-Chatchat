package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

/** Telemetry only. Never retain prompts, SQL, paths or error text in the monitoring view. */
public final class AnalysisUsage {
    private static final Set<String> DOCS = Set.of("runtime_python_analysis_search_docs",
        "runtime_python_analysis_get_api", "runtime_python_analysis_get_examples",
        "runtime_python_analysis_search_error", "runtime_python_analysis_docs");
    private static final Set<String> GENERATORS = Set.of("runtime_python_frontend_generate_report",
        "runtime_python_frontend_generate_chart", "runtime_python_dashboard");
    private static final Set<String> ANALYSIS = Set.of("runtime_python_execute",
        "runtime_python_analysis_query", "runtime_python_analysis_explore", "runtime_browser_test");

    public static String lookup(ObjectMapper json, String output) {
        try {
            JsonNode value = json.readTree(output);
            if (value == null || !value.isObject()) return "unknown";
            String status = value.path("status").asText();
            if (Set.of("NOT_INSTALLED","NO_MATCH").contains(status)) return "miss";
            if (value.hasNonNull("api") || value.hasNonNull("topic") ||
                ("OK".equals(status) && value.path("matches").isArray() && !value.path("matches").isEmpty()))
                return "hit";
            // Direct API lookup can return spelling suggestions, not a matching signature.
            if (value.has("hint") && value.has("matches")) return "miss";
        } catch (java.io.IOException | RuntimeException ignored) {
            // Incomplete receipts must not silently depress hit rate.
        }
        return "unknown";
    }

    public static boolean document(String tool) { return DOCS.contains(tool); }

    public static String target(String tool, JsonNode input) {
        if (!GENERATORS.contains(tool) && !ANALYSIS.contains(tool)) return "";
        for (String key : List.of("resultPath","reportPath","fileName","path","title")) {
            if (input.path(key).isTextual() && !input.path(key).asText().isBlank())
                return key + ":" + input.path(key).asText();
        }
        if (tool.equals("runtime_python_frontend_generate_chart") && input.path("data").hasNonNull("tableRef"))
            return input.path("data").toString();
        return "";
    }

    private record Attempt(List<String> target, long start) {}
    private record Failure(String digest, long end) {}
    private final Map<List<String>,Attempt> started = new HashMap<>();
    private final Map<List<String>,Failure> failed = new HashMap<>();
    private final Map<String,Long> counts;

    AnalysisUsage(Map<String,Long> counts) { this.counts=counts; }
    private void count(String key) { counts.merge(key,1L,Long::sum); }

    void observe(String view, long seq, String type, Map<String,Object> event) {
        String tool = CodingMonitorMetrics.string(event.get("tool"));
        boolean error = "tool.failed".equals(type);
        boolean start = "tool.started".equals(type);
        if (DOCS.contains(tool) && !start) {
            count("docCalls");
            if (error) count("docErrors");
            else switch (CodingMonitorMetrics.string(event.get("docLookup"))) {
                case "hit" -> count("docHits");
                case "miss" -> count("docMisses");
                default -> count("docUnknown");
            }
        }
        if (!GENERATORS.contains(tool) && !ANALYSIS.contains(tool)) return;
        if (!start && !error && "runtime_python_frontend_generate_report".equals(tool)) count("reportsBuilt");
        String call = CodingMonitorMetrics.string(event.get("toolCallId"));
        String session = CodingMonitorMetrics.string(event.get("sessionId"));
        if (call.isBlank() || session.isBlank()) return;
        var invocation = List.of(view,session,tool,call);
        if (start) {
            String key = CodingMonitorMetrics.string(event.get("retryTarget"));
            if (!key.isBlank()) started.putIfAbsent(invocation,new Attempt(List.of(view,session,tool,key),seq));
            return;
        }
        var attempt = started.remove(invocation);
        if (attempt == null) return;
        var prior = failed.get(attempt.target());
        boolean retry = prior != null && prior.end() < attempt.start();
        if (retry) {
            count("repairAttempts");
            if (!error) {
                count("repairSucceeded");
                failed.remove(attempt.target());
            }
        }
        if (error) {
            String digest = CodingMonitorMetrics.string(event.get("failureDigest"));
            if (retry && !digest.isBlank() && digest.equals(prior.digest())) count("repeatFailures");
            failed.put(attempt.target(),new Failure(digest,seq));
        }
    }
}
