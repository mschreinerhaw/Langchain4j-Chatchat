package com.chatchat.agents.orchestration.planning.generation;

import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

/** Requests one plan-only Native task. Java retains authority to accept and execute the result. */
public interface InterpretationPlanEnhancementPort {
    int MAX_PLAN_BYTES = 128 * 1024;
    String PLAN_COMPLETED = "PLAN_COMPLETED";
    String EXECUTION_TURN_COMPLETED = "EXECUTION_TURN_COMPLETED";
    String JAVA_EXECUTION_COMPLETED = "JAVA_EXECUTION_COMPLETED";
    String OUTPUT_PATH = "output/interpretation_plan.json";
    String INTERPRETATION_CONTRACT = "interpretation-plan-enhancement.v5";
    String NARRATIVE_INTERPRETATION_CONTRACT = "interpretation-plan-enhancement.v4";
    String LEGACY_INTERPRETATION_CONTRACT = "interpretation-plan-enhancement.v3";

    static String analysisRequirement(JsonNode value) {
        if (value.isTextual()) return value.textValue().strip();
        if (!value.isArray() || value.isEmpty()) return "";
        var requirements = new java.util.StringJoiner("\n");
        for (var item : value) {
            if (!item.isTextual() || item.textValue().isBlank()) return "";
            requirements.add(item.textValue().strip());
        }
        return requirements.toString();
    }

    record Limits(long modelCalls, long tokens, long timeoutMs, int planBytes) {
        public Limits {
            boolean finite = modelCalls >= 1 && modelCalls <= 32 && tokens >= 1 && tokens <= 1_000_000
                && timeoutMs >= 1 && timeoutMs <= 600_000;
            if ((!finite && !userManaged(modelCalls, tokens, timeoutMs))
                    || planBytes < 1024 || planBytes > MAX_PLAN_BYTES) {
                throw new IllegalArgumentException("Invalid interpretation plan enhancement limits");
            }
        }

        public boolean userManaged() { return userManaged(modelCalls, tokens, timeoutMs); }

        private static boolean userManaged(long calls, long tokens, long timeout) {
            return calls == -1 && tokens == -1 && timeout == -1;
        }
    }

    default Limits limits() {
        return new Limits(8, 96_000, 180_000, MAX_PLAN_BYTES);
    }

    record Request(KernelDataScope scope, String model, JsonNode context, Instant deadline,
                   long maxTokens, Limits limits, BooleanSupplier cancelled,
                   Consumer<Map<String, Object>> progress) {}

    record Result(String status, String taskId, String sha256, String planJson,
                  long modelCalls, long modelTokens, boolean legacyInterpretation) {
        public Result(String status, String taskId, String sha256, String planJson, long modelCalls, long modelTokens) {
            this(status, taskId, sha256, planJson, modelCalls, modelTokens, false);
        }

        public boolean retainsExecutionSession() {
            return (PLAN_COMPLETED.equals(status) || EXECUTION_TURN_COMPLETED.equals(status))
                && taskId != null && planJson != null;
        }
    }

    Result enhance(Request request);

    default boolean supportsPlanningInput() { return false; }

    default java.util.List<String> selectCatalogTools(KernelDataScope scope, String model, String query,
            JsonNode interpretation, java.util.List<java.util.Map<String, Object>> candidates,
            java.util.List<java.util.Map<String, Object>> workflow,
            BooleanSupplier cancelled, Consumer<Map<String, Object>> progress) {
        throw new IllegalStateException("Native Catalog selection is unavailable");
    }

    default java.util.List<java.util.Map<String, Object>> bindCatalogTools(KernelDataScope scope, String model,
            String query, JsonNode interpretation, java.util.List<java.util.Map<String, Object>> selected,
            BooleanSupplier cancelled, Consumer<Map<String, Object>> progress) {
        throw new IllegalStateException("Native Catalog parameter binding is unavailable");
    }

    default Map<String,Object> autonomousBusiness(KernelDataScope scope, String query,
            Map<String,Object> attributes, Map<String,Object> metadata, BooleanSupplier cancelled,
            Consumer<Map<String,Object>> observer) {
        throw new IllegalStateException("OpenCode business execution unavailable");
    }

    default java.util.Map<String, Object> analyzeJavaExecution(KernelDataScope scope, String planningTaskId,
            String query, java.util.Map<String, Object> attributes, java.util.Map<String, Object> metadata,
            BooleanSupplier cancelled, java.util.function.Consumer<java.util.Map<String, Object>> observer) {
        throw new IllegalStateException("Java execution analysis is unavailable");
    }
}
