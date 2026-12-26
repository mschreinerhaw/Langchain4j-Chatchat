package com.chatchat.agents.runtime.plan.template;

import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanOptimizer;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.orchestration.retrieval.McpArgumentBindingFieldPolicy;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TemplateWorkflowPluginRegistryTest {
    @Test void selectedPythonChildIsNotReplacedByItsRemoteParent() {
        String family="mcp.python-template.v1";
        var parent=metadata(ToolWorkflowRole.TEMPLATE_DISCOVERY,family,"python_runtime",
            Map.of("serviceId","service","remoteToolName","discover"));
        var child=metadata(ToolWorkflowRole.TEMPLATE_DISCOVERY,"mcp.authorized-template-query.v1","python_runtime",
            Map.of("serviceId","service","remoteToolName","approved","parentRemoteToolName","discover"));
        var execute=metadata(ToolWorkflowRole.TEMPLATE_EXECUTION,family,"python_runtime",
            Map.of("serviceId","service","remoteToolName","run","templateDiscoveryTool","discover"));
        var registry=registry(Map.of("service_discover",parent,"service_approved",child,"service_run",execute));
        var result=new InterpretationPlanOptimizer(registry).optimize(plan(List.of(
            step(1,"service_approved",List.of()),step(2,"service_run",List.of())))).plan();
        assertThat(result.steps()).extracting(InterpretationPlan.Step::toolName)
            .contains("service_approved").doesNotContain("service_discover");
        assertThat(result.plan().bindings()).anyMatch(b->b.from()==1 && b.to()==2);
    }

    @Test void legacyRoleOnlyContractCannotMixFamiliesOrDirectTools() {
        var registry=TemplateWorkflowPluginRegistry.load();
        var execution=new TemplateWorkflowTool("legacy-run",ToolWorkflowRole.TEMPLATE_EXECUTION,null,null);
        var plugin=registry.resolve(execution).orElseThrow();
        assertThat(plugin).isInstanceOf(LegacyRoleOnlyTemplateWorkflowPlugin.class);
        assertThat(plugin.accepts(new TemplateWorkflowTool("legacy-find",ToolWorkflowRole.TEMPLATE_DISCOVERY,null,null),execution)).isTrue();
        assertThat(plugin.accepts(new TemplateWorkflowTool("other",ToolWorkflowRole.TEMPLATE_DISCOVERY,"other.v1",null),execution)).isFalse();
        assertThat(plugin.accepts(new TemplateWorkflowTool("direct",ToolWorkflowRole.DIRECT,null,null),execution)).isFalse();
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "mcp.api-template.v1,api_service,api-template-workflow.v1,$.templateId",
        "mcp.sql-template.v1,database,sql-template-workflow.v1,$.templateId",
        "mcp.python-template.v1,python_analysis,python-template-workflow.v1,$.templateId",
        "mcp.ssh-template.v1,host,ssh-template-workflow.v1,$.template",
        "mcp.http-template.v1,http_endpoint,http-template-workflow.v1,$.template",
        "mcp.business-template.v1,business_system,business-template-workflow.v1,$.template",
        "extension.template.v1,extension,publisher-contract-template-workflow.v1,$.templateId"
    })
    void allFamiliesCompileTheControlledDiscoveryBinding(String family, String assetType,
                                                        String pluginId, String inputPath) {
        var registry = TemplateWorkflowPluginRegistry.load();
        var plugin = registry.resolve(new TemplateWorkflowTool("opaque-executor",
            ToolWorkflowRole.TEMPLATE_EXECUTION, family, assetType)).orElseThrow();
        assertThat(plugin.id()).isEqualTo(pluginId);
        var tools = registry(Map.of(
            "opaque-discovery", metadata(ToolWorkflowRole.TEMPLATE_DISCOVERY, family, assetType),
            "opaque-executor", metadata(ToolWorkflowRole.TEMPLATE_EXECUTION, family, assetType)));
        var optimized = new InterpretationPlanOptimizer(tools).optimize(plan(List.of(
            step(1, "opaque-discovery", List.of()), step(2, "opaque-executor", List.of())))).plan();
        assertThat(optimized.plan().bindings()).singleElement().satisfies(binding -> {
            assertThat(binding.from()).isEqualTo(1);
            assertThat(binding.to()).isEqualTo(2);
            assertThat(binding.inputField()).isEqualTo(inputPath);
        });
        assertThat(optimized.steps().get(1).dependsOn()).contains(1);
    }

    @Test
    void runtimeOwnedInputsFollowPublishedBindingPolicy() {
        McpArgumentBindingFieldPolicy sql = McpArgumentBindingFieldPolicy.from(
            metadata(ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.sql-template.v1", "database"));
        McpArgumentBindingFieldPolicy api = McpArgumentBindingFieldPolicy.from(
            metadata(ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.api-template.v1", "api_service"));

        assertThat(sql.runtimeOwnsExecutionInput("mcp.sql-template.v1", "executionContext")).isTrue();
        assertThat(sql.runtimeOwnsExecutionInput("mcp.sql-template.v1", "mcp_execution_context")).isTrue();
        assertThat(api.runtimeOwnsExecutionInput("mcp.api-template.v1", "executionContext")).isFalse();
        assertThat(api.runtimeOwnsExecutionInput("mcp.api-template.v1", "parameters")).isTrue();
    }

    @Test
    void apiPluginOwnsOnlyItsAssetWorkflowAndInjectsCanonicalBinding() {
        String apiDiscovery = "opaque-api-discovery";
        String sqlDiscovery = "opaque-sql-discovery";
        String apiExecution = "opaque-api-execution";
        ToolRegistry tools = registry(Map.of(
            apiDiscovery, metadata(ToolWorkflowRole.TEMPLATE_DISCOVERY,
                "mcp.api-template-discovery.v1", "api_service"),
            sqlDiscovery, metadata(ToolWorkflowRole.TEMPLATE_DISCOVERY,
                "mcp.sql-template.v1", "database"),
            apiExecution, metadata(ToolWorkflowRole.TEMPLATE_EXECUTION,
                "mcp.api-template.v1", "api_service")
        ));
        InterpretationPlan source = plan(List.of(
            step(1, apiDiscovery, List.of()),
            step(2, sqlDiscovery, List.of()),
            step(3, apiExecution, List.of())
        ));

        InterpretationPlan optimized = new InterpretationPlanOptimizer(tools).optimize(source).plan();

        InterpretationPlan.Step execution = optimized.steps().stream()
            .filter(step -> apiExecution.equals(step.toolName())).findFirst().orElseThrow();
        InterpretationPlan.Step discovery = optimized.steps().stream()
            .filter(step -> apiDiscovery.equals(step.toolName())).findFirst().orElseThrow();
        assertThat(execution.dependsOn()).containsExactly(discovery.id());
        assertThat(optimized.plan().bindings()).singleElement().satisfies(binding -> {
            assertThat(binding.from()).isEqualTo(discovery.id());
            assertThat(binding.to()).isEqualTo(execution.id());
            assertThat(binding.outputPath()).isEqualTo("$.templates[0].templateId");
            assertThat(binding.inputField()).isEqualTo("$.templateId");
        });
    }

    @Test
    void injectedPluginCanOverrideBindingContractWithoutChangingRuntime() {
        TemplateWorkflowPlugin custom = new TemplateWorkflowPlugin() {
            public String id() { return "custom-asset.v1"; }
            public int priority() { return 100; }
            public boolean supports(TemplateWorkflowTool tool) {
                return tool != null && "vendor.custom.v1".equals(tool.protocolFamily());
            }
            public String templateIdOutputPath() { return "$.selection.id"; }
            public String templateIdInputPath() { return "$.contractId"; }
        };
        String asset = "custom-asset";
        String discovery = "custom-discovery";
        String execution = "custom-execution";
        ToolRegistry tools = registry(Map.of(
            asset, metadata(ToolWorkflowRole.ASSET_DISCOVERY, "vendor.custom.v1", "custom"),
            discovery, metadata(ToolWorkflowRole.TEMPLATE_DISCOVERY, "vendor.custom.v1", "custom"),
            execution, metadata(ToolWorkflowRole.TEMPLATE_EXECUTION, "vendor.custom.v1", "custom")
        ));
        TemplateWorkflowPluginRegistry plugins = new TemplateWorkflowPluginRegistry(List.of(custom));

        InterpretationPlan optimized = new InterpretationPlanOptimizer(tools, plugins)
            .optimize(plan(List.of(step(1, asset, List.of()), step(2, discovery, List.of()),
                step(3, execution, List.of())))).plan();

        assertThat(optimized.plan().bindings()).singleElement().satisfies(binding -> {
            assertThat(binding.outputPath()).isEqualTo("$.selection.id");
            assertThat(binding.inputField()).isEqualTo("$.contractId");
        });
        InterpretationPlanValidator.ValidationResult validation =
            new InterpretationPlanValidator(plugins).validate(
                optimized, tools, Set.of(asset, discovery, execution));
        assertThat(validation.issues()).isEmpty();
    }

    @Test
    void keepsSelectedTemplateGroupChildAndAuthorizesItAsParentCompanion() {
        String parent = "api_template_query";
        String child = "customer_service_template_query";
        String executor = "api_template_execute";
        ToolRegistry tools = registry(Map.of(
            parent, metadata(ToolWorkflowRole.TEMPLATE_DISCOVERY,
                "mcp.api-template-discovery.v1", "api_service"),
            child, metadata(ToolWorkflowRole.TEMPLATE_DISCOVERY,
                "mcp.authorized-template-query.v1", "api_service", Map.of(
                    "parentRemoteToolName", parent)),
            executor, metadata(ToolWorkflowRole.TEMPLATE_EXECUTION,
                "mcp.api-template.v1", "api_service", Map.of(
                    "templateDiscoveryTool", parent))
        ));
        InterpretationPlan source = plan(List.of(
            step(1, child, List.of()),
            step(2, executor, List.of())
        ));

        InterpretationPlanOptimizer optimizer = new InterpretationPlanOptimizer(tools);
        InterpretationPlan optimized = optimizer.optimize(source).plan();

        InterpretationPlan.Step execution = optimized.steps().stream()
            .filter(step -> executor.equals(step.toolName())).findFirst().orElseThrow();
        assertThat(execution.dependsOn()).contains(1);
        assertThat(optimized.steps()).noneMatch(step -> parent.equals(step.toolName()));
        assertThat(optimizer.runtimeCompanionTools(optimized)).containsExactly(child);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "database_query_template_query", "trino_query_template_query",
        "neo4j_query_template_query", "opensearch_query_template_query",
        "elasticsearch_query_template_query"
    })
    void databaseQueryFamiliesBindTheirAuthorizedChildToSqlExecution(String parent) {
        String child = "authorized_data_template_query";
        String executor = "sql_query_execute";
        ToolRegistry tools = registry(Map.of(
            child, metadata(ToolWorkflowRole.TEMPLATE_DISCOVERY,
                "mcp.authorized-template-query.v1", "database_query", Map.of(
                    "parentRemoteToolName", parent)),
            executor, metadata(ToolWorkflowRole.TEMPLATE_EXECUTION,
                "mcp.sql-template.v1", "sql_datasource")
        ));
        InterpretationPlan optimized = new InterpretationPlanOptimizer(tools).optimize(
            plan(List.of(step(1, child, List.of()), step(2, executor, List.of(1))))).plan();

        assertThat(optimized.plan().bindings()).singleElement().satisfies(binding -> {
            assertThat(binding.from()).isEqualTo(1);
            assertThat(binding.to()).isEqualTo(2);
            assertThat(binding.outputPath()).isEqualTo("$.templates[0].templateId");
            assertThat(binding.inputField()).isEqualTo("$.templateId");
        });
        assertThat(new InterpretationPlanValidator().validate(
            optimized, tools, Set.of(child, executor)).issues()).isEmpty();
    }

    private ToolRegistry registry(Map<String, ToolMetadata> metadata) {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(metadata.keySet());
        metadata.forEach((name, value) -> {
            when(registry.getToolMetadata(name)).thenReturn(value);
            when(registry.getWorkflowRole(name)).thenReturn(
                ToolWorkflowContract.resolveRole(name, value));
        });
        return registry;
    }

    private ToolMetadata metadata(ToolWorkflowRole role, String family, String assetType) {
        return metadata(role, family, assetType, Map.of());
    }

    private ToolMetadata metadata(ToolWorkflowRole role, String family, String assetType,
                                  Map<String, Object> extra) {
        Map<String, Object> values = new java.util.LinkedHashMap<>(extra);
        values.put(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(role, family, "input"));
        values.put("assetType", assetType);
        if (role == ToolWorkflowRole.TEMPLATE_EXECUTION) {
            values.put("argumentBindingPolicy", bindingPolicy(family));
        }
        return ToolMetadata.builder().metadata(values).build();
    }

    private Map<String, Object> bindingPolicy(String family) {
        return Map.ofEntries(
            Map.entry("logicalContextKeys", List.of("env")),
            Map.entry("concreteTargetFields", List.of("hostId")),
            Map.entry("rawExecutionFields", List.of("command")),
            Map.entry("targetKindFields", List.of("targetKind")),
            Map.entry("filterProtocolFields", List.of("trace")),
            Map.entry("filterFieldAliases", Map.of()),
            Map.entry("logicalFilterFields", List.of("env")),
            Map.entry("identityField", "assetName"),
            Map.entry("semanticField", "intent"),
            Map.entry("executionProtocolBindings", Map.of(family, "SQL_EXECUTION")),
            Map.entry("executionValidationFields", Map.of("SQL_EXECUTION", List.of("sql"))),
            Map.entry("requiredParametersByTemplateSuffix", Map.of()),
            Map.entry("assetIdentityForbiddenParameterFields", List.of("parameters.hostId")),
            Map.entry("requiredExecutionContextFields", Map.of()),
            Map.entry("runtimeOwnedExecutionInputsByProtocol", Map.of(
                "mcp.sql-template.v1", List.of("parameters", "executionContext", "mcpExecutionContext"),
                "mcp.api-template.v1", List.of("parameters"))));
    }

    private InterpretationPlan.Step step(int id, String tool, List<Integer> dependencies) {
        return new InterpretationPlan.Step(id, "mcp_tool", tool, Map.of(), dependencies, null, null);
    }

    private InterpretationPlan plan(List<InterpretationPlan.Step> steps) {
        List<InterpretationPlan.Step> executable = new java.util.ArrayList<>(steps);
        int finalId = steps.stream().map(InterpretationPlan.Step::id).max(Integer::compareTo).orElse(0) + 1;
        Integer terminalId = steps.isEmpty() ? null : steps.get(steps.size() - 1).id();
        executable.add(new InterpretationPlan.Step(finalId, "final_answer", "", Map.of(),
            terminalId == null ? List.of() : List.of(terminalId), null, null));
        return new InterpretationPlan("1.0",
            new InterpretationPlan.Intent("tool_execution", "test", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(executable),
            new InterpretationPlan.ExecutionPolicy(8, false,
                steps.stream().map(InterpretationPlan.Step::toolName).toList(), List.of(), 30_000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(1.0, 0.0, false, List.of()), List.of()));
    }
}
