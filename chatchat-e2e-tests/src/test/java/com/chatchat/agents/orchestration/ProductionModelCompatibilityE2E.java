package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.AgentPlanner;

import com.chatchat.agents.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;
import com.chatchat.common.kernel.KernelDataScope;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ProductionModelCompatibilityE2E {

    @TestFactory
    Stream<DynamicTest> nativeInterpretationDeliveryCompatibilityMatrix() {
        String valid = "{\"user_intent\":\"Explain available evidence\",\"required_data\":[],"
            + "\"analysis_requirement\":\"Describe evidence limits\"}";
        return Stream.of(
            new CompatibilityCase("canonical-json", valid, true),
            new CompatibilityCase("surrounding-whitespace", "  " + valid + "\n", true),
            new CompatibilityCase("invalid-response", "I refuse to return JSON", false),
            new CompatibilityCase("truncated-response", "{\"user_intent\":", false)
        ).map(testCase -> DynamicTest.dynamicTest(testCase.name(), () -> verify(testCase)));
    }

    private void verify(CompatibilityCase testCase) {
        AtomicInteger calls = new AtomicInteger();
        var planner = new AgentPlanner(mock(ToolRegistry.class), new ObjectMapper());
        planner.setPlanEnhancement(request -> {
            calls.incrementAndGet();
            return new InterpretationPlanEnhancementPort.Result("PLAN_COMPLETED", "task", null,
                testCase.response(), 1, 42);
        });
        var scope = new KernelDataScope("tenant", "user", "request", null, "compatibility", null, Map.of());
        var request = new AgentPlanningRequest(new NativePlanningBudget(new LinkedHashMap<>(), 96_000, 0),
            "Analyse only verified evidence.", "Require evidence.", List.of(), List.of(), List.of(), List.of(),
            List.of(), false, false, null, null, Map.of("taskType", "QA"),
            new AgentPlanningRequest.PlanEnhancementContext(scope, "model", () -> 60_000, () -> false));

        var result = planner.plan(request);
        var audit = result.decision().executionPlan();
        if (testCase.accepted()) {
            assertThat(audit).containsEntry("plannerEnhancementStatus", "PLAN_ACCEPTED")
                .doesNotContainKey("plannerEnhancementInterpretationFailure");
        } else {
            assertThat(audit).containsEntry("plannerEnhancementInterpretationFailure", "INVALID_INTERPRETATION")
                .containsEntry("plannerEnhancementPlannedMcpCalls", 0L);
        }
        assertThat(calls).hasValue(1);
    }

    private record CompatibilityCase(String name, String response, boolean accepted) {}
}
