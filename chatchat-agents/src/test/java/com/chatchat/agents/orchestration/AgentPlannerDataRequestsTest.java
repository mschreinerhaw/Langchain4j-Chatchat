package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.planning.model.PlannerValidationContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AgentPlannerDataRequestsTest {
    private final AgentPlanner planner = new AgentPlanner(null, new ObjectMapper());
    private final PlannerValidationContext context = new PlannerValidationContext(
        List.of(), false, false, null, null, List.of("approved_diagnostic"), "Check the system",
        Map.of(), null, List.of(Map.of("tool", "legacy_step", "required", true)), null, List.of("approved_diagnostic"));

    @Test
    void newInterpretationContractAllowsNarrativeOnlyAndRejectsToolCalls() {
        var frozen = new ObjectMapper().createObjectNode().put("contractVersion", "interpretation-plan-enhancement.v3");
        String explanation = """
            {"user_intent":"Review status","asset_keywords":["system"],"required_data":["service health"]}
            """;
        assertThat(planner.reviewEnhancementCandidate(explanation, frozen).status()).isEqualTo("PASSED");
        assertThat(planner.reviewEnhancementCandidate("""
            {"user_intent":"Review status","asset_keywords":[],"required_data":[],"tool_calls":[]}
            """, frozen).status()).isEqualTo("REJECTED");
        assertThat(planner.reviewEnhancementCandidate("""
            {"user_intent":"Review status","asset_keywords":[],"required_data":[false]}
            """, frozen).status()).isEqualTo("REJECTED");
    }

    @Test
    void javaAssemblyUsesPublishedDependenciesAndOnlyAuthorizedTools() throws Exception {
        var available = List.of("first_source", "dependent_source", "independent_source");
        var query = "Inspect the system";
        var workflow = List.of(Map.of("tool", "first_source", "required", true),
            Map.of("tool", "dependent_source", "required", true, "dependsOnTools", List.of("first_source")));
        var validation = new PlannerValidationContext(List.of("first_source", "dependent_source"), false, false,
            null, null, available, query, Map.of(), null, workflow);
        var interpretation = new ObjectMapper().readTree("""
            {"user_intent":"Review status","asset_keywords":[],"required_data":["service health"]}
            """);
        var result = planner.assembleInterpretation(interpretation, validation, List.of("independent_source"));
        assertThat(result.executionPlan()).containsEntry("interpretationPlanValid", true)
            .containsEntry("runtimeAssembledWorkflow", true).containsEntry("plannerEnhancementPlannedMcpCalls", 3L);
        var steps = result.interpretationPlan().steps();
        assertThat(steps).filteredOn(step -> "dependent_source".equals(step.toolName())).singleElement()
            .satisfies(step -> assertThat(step.dependsOn()).containsExactly(1));
        assertThat(steps).filteredOn(step -> "independent_source".equals(step.toolName())).singleElement()
            .satisfies(step -> assertThat(step.dependsOn()).isEmpty());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> planner.assembleInterpretation(interpretation,
            validation, List.of("unauthorized"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void planningEntrySelectsAndBindsInOrderBeforeJavaAssembly() {
        var registry = org.mockito.Mockito.mock(com.chatchat.agents.tool.ToolRegistry.class);
        String name = "reviewed_status";
        org.mockito.Mockito.when(registry.hasTool(name)).thenReturn(true);
        org.mockito.Mockito.when(registry.getWorkflowRole(name)).thenReturn(com.chatchat.common.tool.ToolWorkflowRole.DIRECT);
        org.mockito.Mockito.when(registry.getToolMetadata(name)).thenReturn(com.chatchat.common.tool.ToolMetadata.builder()
            .description("Read account status")
            .metadata(Map.of("inputSchema", Map.of("type", "object", "properties", Map.of("account", Map.of("type", "string")),
                "required", List.of("account")), "mcpToolMeta", Map.of("templateCapability", true,
                "schemaVersion", "template-capability.v1", "reviewedTemplateRelease", "release-1"))).build());
        var runtime = new AgentPlanner(registry, new ObjectMapper());
        var order = new java.util.ArrayList<String>();
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        runtime.setPlanEnhancement(new com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort() {
            @Override public Result enhance(Request request) {
                order.add("interpret");
                return new Result("DELIVERED", "interpretation-task", "hash", """
                    {"user_intent":"Review the account","asset_keywords":[],"required_data":["account status"]}
                    """, 2, 101);
            }
            @Override public List<String> selectCatalogTools(com.chatchat.common.kernel.KernelDataScope owner, String model,
                    String query, com.fasterxml.jackson.databind.JsonNode explanation, List<Map<String, Object>> candidates,
                    List<Map<String, Object>> workflow,
                    java.util.function.BooleanSupplier cancelled) {
                order.add("select");
                assertThat(owner).isEqualTo(scope);
                assertThat(candidates).extracting(entry -> entry.get("templateId")).containsExactly(name);
                assertThat(explanation.path("required_data").get(0).asText()).isEqualTo("account status");
                return List.of(name);
            }
            @Override public List<Map<String, Object>> bindCatalogTools(com.chatchat.common.kernel.KernelDataScope owner,
                    String model, String query, com.fasterxml.jackson.databind.JsonNode explanation,
                    List<Map<String, Object>> selected, java.util.function.BooleanSupplier cancelled) {
                order.add("bind");
                assertThat(selected).extracting(entry -> entry.get("templateId")).containsExactly(name);
                return List.of(Map.of("protocol_version", "template_parameter_protocol_v2", "template_id", name,
                    "arguments", Map.of("account", Map.of("value", "0001", "source", "user_query",
                    "evidence", Map.of("quote", "0001"))), "unresolved_parameters", List.of()));
            }
        });
        var request = new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
            "Read account 0001", "Read-only assistant", List.of(name), List.of(), List.of(), List.of(), List.of(),
            false, false, null, null, Map.of(), new AgentPlanningRequest.PlanEnhancementContext(scope, "model",
                () -> 60_000, () -> false));
        var decision = runtime.plan(request).decision();
        assertThat(order).containsExactly("interpret", "select", "bind");
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true);
        assertThat(decision.interpretationPlan().steps().get(0).input()).containsEntry("account", "0001")
            .containsEntry(com.chatchat.common.tool.TemplateToolNames.EXPECTED_RELEASE, "release-1");
    }

    @Test
    void dataRequestsCompileWithoutCompatibilityDagOrOptionalAnalysisFields() {
        var decision = planner.parseDecision("""
            {"tool_calls":[{"template_id":"approved_diagnostic","parameters":{"filter":"current"},
                            "purpose":{"notes":[]}}],
             "planning":{"steps":[]},
             "review":{"optional_tool_decisions":[{"tool_name":"approved_diagnostic","decision":"SKIP"}]},
             "authoritativeWorkflowDag":false,
             "analysis_requirement":{"invalid":"optional"},
             "required_data":[false],
             "candidate_answer":[]}
            """, context);

        assertThat(decision).isNotNull();
        assertThat(decision.executionPlan())
            .containsEntry("interpretationPlanValid", true)
            .containsEntry("lightweightDataRequests", true);
        assertThat(decision.interpretationPlan().steps().get(0).input()).containsEntry("filter", "current");
        assertThat(decision.interpretationPlan().review().optionalToolDecisions()).isNullOrEmpty();
    }

    @Test
    void explicitEmptyDataRequestsCanProceedWithoutToolCalls() {
        var decision = planner.parseDecision("{\"tool_calls\":[]}", context);

        assertThat(decision).isNotNull();
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true)
            .containsEntry("plannerEnhancementPlannedMcpCalls", 0L);
        assertThat(decision.interpretationPlan().steps()).hasSize(1);
        assertThat(decision.interpretationPlan().steps().get(0).finalAnswerAction()).isTrue();
    }

    @Test
    void passesGroundedAssetKeywordsOnlyToAssetLookupAndCountsMcpCalls() {
        var registry = org.mockito.Mockito.mock(com.chatchat.agents.tool.ToolRegistry.class);
        for (String name : List.of("registered_lookup", "published_operation")) {
            org.mockito.Mockito.when(registry.hasTool(name)).thenReturn(true);
        }
        org.mockito.Mockito.when(registry.getWorkflowRole("registered_lookup"))
            .thenReturn(com.chatchat.common.tool.ToolWorkflowRole.ASSET_DISCOVERY);
        var scoped = new PlannerValidationContext(List.of(), false, false, null, null,
            List.of("registered_lookup", "published_operation"), "Check the node alpha service",
            Map.of(), null, null, null, List.of());
        var decision = new AgentPlanner(registry, new ObjectMapper()).parseDecision("""
            {"user_intent":"Review the service status",
             "asset_keywords":["node alpha","invented asset","node alpha"],
             "tool_calls":[
               {"template_id":"registered_lookup","parameters":{"query":"service status"}},
               {"template_id":"published_operation","parameters":{"detail":true}}]}
            """, scoped);

        assertThat(decision).isNotNull();
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true)
            .containsEntry("plannerEnhancementUserIntent", "Review the service status")
            .containsEntry("plannerEnhancementAssetSearchKeywords", List.of("node alpha"))
            .containsEntry("plannerEnhancementPlannedMcpCalls", 2L);
        var steps = decision.interpretationPlan().steps();
        assertThat(steps.get(0).input()).containsEntry("query", "node alpha")
            .containsEntry("filters", Map.of("queryTerms", List.of("node alpha")));
        assertThat(steps.get(1).input()).isEqualTo(Map.of("detail", true));
    }

    @Test
    void rejectsRequestsOutsideTheAuthorizedTools() {
        assertThat(planner.parseDecision("""
            {"tool_calls":[{"template_id":"unauthorized","parameters":{}}],
             "authoritativeWorkflowDag":[{"tool":"unauthorized"}]}
            """, context)).isNull();
    }
}
