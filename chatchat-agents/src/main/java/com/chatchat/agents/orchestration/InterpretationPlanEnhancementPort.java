package com.chatchat.agents.orchestration;

import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.function.BooleanSupplier;

/** Requests one plan-only Native task. Java retains authority to accept and execute the result. */
public interface InterpretationPlanEnhancementPort {
    int MAX_PLAN_BYTES = 128 * 1024;
    String OUTPUT_PATH = "output/interpretation_plan.json";

    record Request(KernelDataScope scope, String model, JsonNode context, Instant deadline,
                   long maxTokens, BooleanSupplier cancelled) {}

    record Result(String status, String taskId, String sha256, String planJson,
                  long modelCalls, long modelTokens) {}

    Result enhance(Request request);
}
