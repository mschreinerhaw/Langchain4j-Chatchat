package com.chatchat.agents.runtime.plan;

import com.chatchat.agents.tool.DefaultToolRegistry;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.mcp.capability.McpCapabilityHierarchy;
import com.chatchat.common.mcp.capability.McpCapabilityNode;
import com.chatchat.common.mcp.capability.McpTemplateSelectionScope;
import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolOutput;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InterpretationPlanOptimizerTest {

    @Test
    void treatsNullToolNameAsDirectWorkflowRole() {
        assertThat(new InterpretationPlanOptimizer().workflowRoleFor(null))
            .isEqualTo(ToolWorkflowRole.DIRECT);
    }

    @Test
    void removesAbstractTemplateQueryWhenScopedBusinessImplementationIsPresent() {
        String parent = "mcp_chatchat_mcp_server_api_service_query";
        String child = "mcp_chatchat_mcp_server_customer_service_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(Set.of(parent, child, execute));
        when(registry.getToolMetadata(parent)).thenReturn(capabilityMetadata(
            parent, "api_service_query", null));
        when(registry.getToolMetadata(child)).thenReturn(capabilityMetadata(
            child, "customer_service_template_query", "api_service_query"));
        when(registry.getWorkflowRole(parent)).thenReturn(com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(child)).thenReturn(com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(execute)).thenReturn(com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_EXECUTION);
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("tool_execution", "customer analysis", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", parent,
                        Map.of("query", "customer trading analysis"), List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", child,
                        Map.of("filters", Map.of("customerNo", "070200046604")), List.of(), null, null),
                    new InterpretationPlan.Step(3, "mcp_tool", execute,
                        Map.of(), List.of(1), null, null),
                    new InterpretationPlan.Step(4, "final_answer", "", Map.of(), List.of(1, 3), null, null)
                ),
                List.of(new InterpretationPlan.EdgeContract(1, 3, "templateId", "string", true)),
                List.of(new InterpretationPlan.DependencyContract(
                    1, 3, true, null, "template selection", "stop")),
                List.of(new InterpretationPlan.Binding(1, "selectedTemplateId", 3, "templateId", "string", true)),
                null, null, List.of(), List.of()
            ),
            new InterpretationPlan.ExecutionPolicy(
                4, false, List.of(parent, child, execute), List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.9, 0.1, true, List.of()), List.of())
        );

        InterpretationPlanOptimizer.OptimizationResult result =
            new InterpretationPlanOptimizer(registry).optimize(plan);

        assertThat(result.appliedPasses()).contains("BusinessCapabilityScopePass");
        assertThat(result.plan().steps()).extracting(InterpretationPlan.Step::toolName)
            .doesNotContain(parent)
            .contains(child, execute);
        InterpretationPlan.Step scopedQuery = stepByTool(result.plan(), child);
        InterpretationPlan.Step execution = stepByTool(result.plan(), execute);
        assertThat(scopedQuery.input()).containsKey("filters").doesNotContainKey("query");
        assertThat(execution.dependsOn()).containsExactly(scopedQuery.id());
        assertThat(result.plan().plan().edgeContracts()).allMatch(contract ->
            contract.from().equals(scopedQuery.id()));
        assertThat(result.plan().plan().dependencyContracts()).allMatch(contract ->
            contract.from().equals(scopedQuery.id()));
        assertThat(result.plan().plan().bindings()).allMatch(binding ->
            binding.from().equals(scopedQuery.id()));
    }

    @Test
    void fixedBindingScopeReplacesGenericDiscoveryForTheSameAssetFamily() {
        String generic = "mcp_chatchat_mcp_server_api_service_query";
        String transportParent = "mcp_chatchat_mcp_server_api_template_query";
        String child = "mcp_chatchat_mcp_server_customer_service_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(Set.of(generic, transportParent, child, execute));
        when(registry.getToolMetadata(generic)).thenReturn(templateDiscoveryMetadata(
            generic, "api_service_query", "api_service", null));
        when(registry.getToolMetadata(transportParent)).thenReturn(templateDiscoveryMetadata(
            transportParent, "api_template_query", "api_service", null));
        when(registry.getToolMetadata(child)).thenReturn(templateDiscoveryMetadata(
            child, "customer_service_template_query", "api_service", "api_template_query"));
        when(registry.getWorkflowRole(generic)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(transportParent)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(child)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(execute)).thenReturn(ToolWorkflowRole.TEMPLATE_EXECUTION);
        InterpretationPlan plan = new InterpretationPlan(
            "1.0", new InterpretationPlan.Intent("data_query", "customer analysis", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", generic, Map.of("query", "analysis"), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", child, Map.of(), List.of(1), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", execute, Map.of(), List.of(1, 2), null, null),
                new InterpretationPlan.Step(4, "final_answer", "", Map.of(), List.of(3), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                4, false, List.of(generic, child, execute), List.of(), 30_000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.9, 0.1, false, List.of()), List.of())
        );

        InterpretationPlan executable = new InterpretationPlanOptimizer(registry).optimize(plan).plan();

        assertThat(executable.steps()).extracting(InterpretationPlan.Step::toolName)
            .doesNotContain(generic)
            .contains(child, execute);
        assertThat(stepByTool(executable, child).dependsOn()).isEmpty();
        assertThat(stepByTool(executable, execute).dependsOn())
            .containsExactly(stepByTool(executable, child).id());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void fixedTemplateGroupPreservesAssetLookupAndItsExecutionDependency(boolean explicitTarget) {
        String staged = "mcp_chatchat_mcp_server_server_capability_query";
        String fixed = "mcp_chatchat_mcp_server_host_health_template_query";
        String execute = "mcp_chatchat_mcp_server_linux_command_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(Set.of(staged, fixed, execute));
        when(registry.getToolMetadata(staged)).thenReturn(templateDiscoveryMetadata(
            staged, "server_capability_query", "ssh_host", null));
        when(registry.getToolMetadata(fixed)).thenReturn(templateDiscoveryMetadata(
            fixed, "host_health_template_query", "ssh_host", "server_capability_query"));
        when(registry.getWorkflowRole(staged)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(fixed)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(execute)).thenReturn(ToolWorkflowRole.TEMPLATE_EXECUTION);
        InterpretationPlan plan = new InterpretationPlan(
            "1.0", new InterpretationPlan.Intent("ops", "Read host-alpha", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", staged,
                    Map.of("stage", "asset", "filters", explicitTarget
                        ? Map.of("assetName", "host-alpha", "env", "DEV") : Map.of("env", "DEV")),
                    List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", fixed, Map.of(), List.of(), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", staged,
                    Map.of("stage", "template"), List.of(1), null, null),
                new InterpretationPlan.Step(4, "mcp_tool", execute,
                    Map.of("executionContext", Map.of("env", "DEV")), List.of(1, 2, 3), null, null),
                new InterpretationPlan.Step(5, "final_answer", "", Map.of(), List.of(4), null, null))),
            new InterpretationPlan.ExecutionPolicy(5, false, List.of(staged, fixed, execute), List.of(), 30_000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.9, 0.1, false, List.of()), List.of()));

        InterpretationPlan executable = new InterpretationPlanOptimizer(registry).optimize(plan).plan();

        assertThat(executable.steps()).filteredOn(step -> staged.equals(step.toolName()))
            .singleElement().satisfies(asset -> {
                assertThat(asset.input()).containsEntry("stage", "asset")
                    .containsEntry("filters", explicitTarget
                        ? Map.of("assetName", "host-alpha", "env", "DEV") : Map.of("env", "DEV"));
                assertThat(stepByTool(executable, fixed).dependsOn()).contains(asset.id());
                assertThat(stepByTool(executable, execute).dependsOn())
                    .contains(asset.id(), stepByTool(executable, fixed).id());
            });
    }

    @Test
    void canonicalizesAuthoritativeParentChildWorkflowAndAddsRuntimeTemplateBinding() {
        String parent = "mcp_chatchat_mcp_server_api_service_query";
        String child = "mcp_chatchat_mcp_server_customer_service_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(Set.of(parent, child, execute));
        when(registry.getToolMetadata(parent)).thenReturn(capabilityMetadata(
            parent, "api_service_query", null));
        when(registry.getToolMetadata(child)).thenReturn(capabilityMetadata(
            child, "customer_service_template_query", "api_service_query"));
        when(registry.getWorkflowRole(parent)).thenReturn(
            com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(child)).thenReturn(
            com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(execute)).thenReturn(
            com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_EXECUTION);
        InterpretationPlan plan = new InterpretationPlan(
            "1.0", new InterpretationPlan.Intent("data_query", "customer analysis", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", parent,
                    Map.of("filters", Map.of()), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", child,
                    Map.of("filters", Map.of()), List.of(1), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", execute,
                    Map.of("parameters", Map.of("customerId", "070200046604")),
                    List.of(2), null, null),
                new InterpretationPlan.Step(4, "final_answer", "", Map.of(),
                    List.of(3), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                4, false, List.of(parent, child, execute), List.of(), 30_000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.9, 0.1, false, List.of()), List.of())
        );
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", parent, "dependsOnTools", List.of()),
            Map.of("tool", child, "dependsOnTools", List.of(parent)),
            Map.of("tool", execute, "dependsOnTools", List.of(child))
        );

        InterpretationPlanOptimizer.OptimizationResult optimized =
            new InterpretationPlanOptimizer(registry).optimize(plan, authoritativeDag);
        InterpretationPlan executable = optimized.plan();

        assertThat(optimized.appliedPasses())
            .contains("BusinessCapabilityScopePass", "AuthoritativeWorkflowDagPass",
                "TemplateExecutionDagRepairPass");
        assertThat(executable.steps()).extracting(InterpretationPlan.Step::toolName)
            .doesNotContain(parent).contains(child, execute);
        InterpretationPlan.Step childStep = stepByTool(executable, child);
        InterpretationPlan.Step executeStep = stepByTool(executable, execute);
        assertThat(executable.plan().bindings()).anySatisfy(binding -> {
            assertThat(binding.from()).isEqualTo(childStep.id());
            assertThat(binding.to()).isEqualTo(executeStep.id());
            assertThat(binding.outputPath()).contains("templateId");
        });
        assertThat(new InterpretationPlanValidator().validate(
            executable, registry, Set.of(parent, child, execute),
            authoritativeDag, "customer-analysis").valid()).isTrue();
    }

    private ToolMetadata capabilityMetadata(String localName, String remoteName, String parentRemoteName) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("serviceId", "chatchat-mcp-server");
        node.put("toolName", localName);
        node.put("relationType", parentRemoteName == null
            ? McpCapabilityNode.RELATION_ROOT : McpCapabilityNode.RELATION_IMPLEMENTS_ABSTRACT_CAPABILITY);
        if (parentRemoteName != null) node.put("parentToolName", parentRemoteName);
        return ToolMetadata.builder().metadata(Map.of(
            "serviceId", "chatchat-mcp-server",
            "remoteToolName", remoteName,
            McpCapabilityHierarchy.METADATA_KEY, node
        )).build();
    }

    private ToolMetadata templateDiscoveryMetadata(String localName, String remoteName,
                                                   String assetType, String parentRemoteName) {
        Map<String, Object> mcpMeta = new LinkedHashMap<>();
        mcpMeta.put("assetType", assetType);
        if (parentRemoteName != null) {
            mcpMeta.put(McpTemplateSelectionScope.METADATA_KEY,
                McpTemplateSelectionScope.fixedBinding(assetType).toMetadata());
        }
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("serviceId", "chatchat-mcp-server");
        node.put("toolName", localName);
        if (parentRemoteName != null) node.put("parentToolName", parentRemoteName);
        return ToolMetadata.builder().metadata(Map.of(
            "serviceId", "chatchat-mcp-server",
            "remoteToolName", remoteName,
            "mcpToolMeta", Map.copyOf(mcpMeta),
            McpCapabilityHierarchy.METADATA_KEY, Map.copyOf(node)
        )).build();
    }

    @Test
    void preservesSourcePlanAndPublishesStructuredDagRepairAudit() {
        InterpretationPlan source = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("workflow", "repair locally", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(10, "mcp_tool", "load", Map.of(), List.of(30), null, null),
                new InterpretationPlan.Step(20, "mcp_tool", "transform", Map.of(), List.of(), null, null),
                new InterpretationPlan.Step(30, "mcp_tool", "publish", Map.of(), List.of(10), null, null),
                new InterpretationPlan.Step(40, "final_answer", "", Map.of("answer", "done"), List.of(30), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                4, false, List.of("load", "transform", "publish"), List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of())
        );
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", "load", "dependsOnTools", List.of()),
            Map.of("tool", "transform", "dependsOnTools", List.of("load")),
            Map.of("tool", "publish", "dependsOnTools", List.of("transform"))
        );

        InterpretationPlanOptimizer.OptimizationResult result =
            new InterpretationPlanOptimizer().optimize(source, authoritativeDag);
        DagRepairResult repair = result.repairResult();

        assertThat(stepByTool(source, "load").dependsOn()).containsExactly(30);
        assertThat(stepByTool(source, "transform").dependsOn()).isEmpty();
        assertThat(stepByTool(result.plan(), "load").dependsOn()).isEmpty();
        assertThat(stepByTool(result.plan(), "transform").dependsOn())
            .containsExactly(stepByTool(result.plan(), "load").id());
        assertThat(repair.schemaVersion()).isEqualTo(DagRepairResult.SCHEMA_VERSION);
        assertThat(repair.status()).isEqualTo(DagRepairResult.Status.REPAIRED);
        assertThat(repair.sourcePlan()).isSameAs(source);
        assertThat(repair.executablePlan()).isSameAs(result.plan());
        assertThat(repair.sourceFingerprint()).isNotEqualTo(repair.executableFingerprint());
        assertThat(repair.stepIdMappings()).containsKeys(10, 20, 30, 40);
        assertThat(repair.operations())
            .extracting(DagRepairResult.Operation::type)
            .contains(DagRepairResult.Type.DEPENDENCIES_REPLACED);
    }

    @Test
    void interpretationPlanRecursivelyFreezesModelCollections() {
        List<Integer> dependencies = new ArrayList<>(List.of(1));
        List<String> nestedValues = new ArrayList<>(List.of("source"));
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("values", nestedValues);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("nested", nested);
        InterpretationPlan.Step step = new InterpretationPlan.Step(
            2, "mcp_tool", "tool", input, dependencies, null, null);

        dependencies.add(99);
        nestedValues.add("mutated");
        nested.put("other", true);
        input.put("late", true);

        assertThat(step.dependsOn()).containsExactly(1);
        assertThat(step.input()).doesNotContainKey("late");
        Map<?, ?> nestedSnapshot = (Map<?, ?>) step.input().get("nested");
        assertThat(nestedSnapshot.containsKey("other")).isFalse();
        assertThat(nestedSnapshot.get("values")).isEqualTo(List.of("source"));
        assertThatThrownBy(() -> step.dependsOn().add(3))
            .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> step.input().put("x", true))
            .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ((List<Object>) ((Map<?, ?>) step.input().get("nested")).get("values")).add("x"))
            .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void repairsArbitraryNamedWorkflowEntirelyFromPublishedRoles() {
        DefaultToolRegistry registry = new DefaultToolRegistry();
        register(registry, "opaque-a91", "ASSET_DISCOVERY");
        register(registry, "opaque-b27", "TEMPLATE_DISCOVERY");
        register(registry, "opaque-c53", "TEMPLATE_EXECUTION");
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("tool_execution", "metadata driven", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(3, "mcp_tool", "opaque-c53",
                    Map.of("templateId", "invented"), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", "opaque-b27",
                    Map.of(), List.of(), null, null),
                new InterpretationPlan.Step(1, "mcp_tool", "opaque-a91",
                    Map.of(), List.of(), null, null),
                new InterpretationPlan.Step(4, "final_answer", "", Map.of("answer", "done"),
                    List.of(3), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                4, false, List.of("opaque-a91", "opaque-b27", "opaque-c53"), List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of())
        );

        InterpretationPlan optimized = new InterpretationPlanOptimizer(registry).optimize(plan).plan();

        InterpretationPlan.Step asset = stepByTool(optimized, "opaque-a91");
        InterpretationPlan.Step template = stepByTool(optimized, "opaque-b27");
        InterpretationPlan.Step execute = stepByTool(optimized, "opaque-c53");
        assertThat(template.dependsOn()).contains(asset.id());
        assertThat(execute.dependsOn()).contains(template.id());
        assertThat(stepByTool(optimized, "opaque-c53").input())
            .doesNotContainKeys("templateId", "template", "template_id");
    }

    private void register(DefaultToolRegistry registry, String name, String role) {
        ToolMetadata metadata = ToolMetadata.builder()
            .id(name)
            .metadata(Map.of(ToolWorkflowContract.METADATA_KEY, Map.of(
                "schemaVersion", ToolWorkflowContract.SCHEMA_VERSION,
                "workflowRole", role,
                "protocolFamily", "opaque-family"
            )))
            .build();
        registry.registerTool(name, metadata, new ToolRegistry.EnhancedTool() {
            @Override
            public ToolMetadata getMetadata() {
                return metadata;
            }

            @Override
            public ToolOutput execute(ToolInput input) {
                return ToolOutput.builder().success(true).build();
            }
        });
    }

    @Test
    void userDefinedTaskWorkflowOverridesModelToolEdges() {
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("workflow", "run configured workflow", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", "load_asset", Map.of(), List.of(3), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", "select_template", Map.of(), List.of(3), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", "publish_result", Map.of(), List.of(1), null, null),
                new InterpretationPlan.Step(4, "final_answer", "", Map.of("answer", "done"), List.of(3), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                4, false, List.of("load_asset", "select_template", "publish_result"), List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of())
        );
        List<Map<String, Object>> configuredDag = List.of(
            Map.of("tool", "load_asset", "dependsOnTools", List.of()),
            Map.of("tool", "select_template", "dependsOnTools", List.of("load_asset")),
            Map.of("tool", "publish_result", "dependsOnTools", List.of("select_template"))
        );

        InterpretationPlanOptimizer.OptimizationResult result =
            new InterpretationPlanOptimizer().optimize(plan, configuredDag);

        InterpretationPlan.Step load = stepByTool(result.plan(), "load_asset");
        InterpretationPlan.Step select = stepByTool(result.plan(), "select_template");
        InterpretationPlan.Step publish = stepByTool(result.plan(), "publish_result");
        assertThat(result.appliedPasses()).contains("AuthoritativeWorkflowDagPass");
        assertThat(load.dependsOn()).isEmpty();
        assertThat(select.dependsOn()).containsExactly(load.id());
        assertThat(publish.dependsOn()).containsExactly(select.id());
    }

    @Test
    void finalBarrierDependsOnEveryAuthoritativeWorkflowTerminalNode() {
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("workflow", "run configured workflow", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", "asset_search", Map.of(), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", "sql_metadata_search", Map.of(), List.of(1), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", "enterprise_metadata_search", Map.of(), List.of(2), null, null),
                new InterpretationPlan.Step(4, "final_answer", "", Map.of("answer", "done"), List.of(3), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                4, false, List.of(
                    "asset_search", "sql_metadata_search", "enterprise_metadata_search"), List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of())
        );
        List<Map<String, Object>> configuredDag = List.of(
            Map.of("tool", "asset_search", "dependsOnTools", List.of()),
            Map.of("tool", "sql_metadata_search", "dependsOnTools", List.of("asset_search")),
            Map.of("tool", "enterprise_metadata_search", "dependsOnTools", List.of())
        );

        InterpretationPlanOptimizer.OptimizationResult result =
            new InterpretationPlanOptimizer().optimize(plan, configuredDag);

        InterpretationPlan.Step asset = stepByTool(result.plan(), "asset_search");
        InterpretationPlan.Step sqlMetadata = stepByTool(result.plan(), "sql_metadata_search");
        InterpretationPlan.Step enterpriseMetadata = stepByTool(result.plan(), "enterprise_metadata_search");
        InterpretationPlan.Step finalStep = result.plan().steps().stream()
            .filter(InterpretationPlan.Step::finalAnswerAction)
            .findFirst()
            .orElseThrow();
        assertThat(sqlMetadata.dependsOn()).containsExactly(asset.id());
        assertThat(enterpriseMetadata.dependsOn()).isEmpty();
        assertThat(finalStep.dependsOn()).containsExactlyInAnyOrder(
            sqlMetadata.id(), enterpriseMetadata.id());
        assertThat(result.plan().plan().dependencyContracts())
            .anySatisfy(contract -> {
                assertThat(contract.from()).isEqualTo(sqlMetadata.id());
                assertThat(contract.to()).isEqualTo(finalStep.id());
                assertThat(contract.required()).isTrue();
            })
            .anySatisfy(contract -> {
                assertThat(contract.from()).isEqualTo(enterpriseMetadata.id());
                assertThat(contract.to()).isEqualTo(finalStep.id());
                assertThat(contract.required()).isTrue();
            });
    }

    @Test
    void repairsMisorderedTemplateExecutionChainAndRemovesModelOwnedTemplateIds() {
        String assetTool = "mcp_chatchat_mcp_server_api_asset_query";
        String templateTool = "mcp_chatchat_mcp_server_api_template_query";
        String executeTool = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry registry = workflowRegistry(Map.of(
            assetTool, ToolWorkflowRole.ASSET_DISCOVERY,
            templateTool, ToolWorkflowRole.TEMPLATE_DISCOVERY,
            executeTool, ToolWorkflowRole.TEMPLATE_EXECUTION), "mcp.api-template.v1");
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("tool_execution", "Execute the selected API template", "medium"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(20, "mcp_tool", executeTool,
                    Map.of("templateId", "model-invented-id", "parameters", Map.of("query", "x")),
                    List.of(), null, null),
                new InterpretationPlan.Step(30, "mcp_tool", templateTool,
                    Map.of("templateIds", List.of("model-invented-id")), List.of(), null, null),
                new InterpretationPlan.Step(10, "mcp_tool", assetTool,
                    Map.of("query", "x"), List.of(), null, null),
                new InterpretationPlan.Step(40, "final_answer", "", Map.of("answer", "done"),
                    List.of(20), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                4, false, List.of(assetTool, templateTool, executeTool), List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of())
        );

        InterpretationPlanOptimizer.OptimizationResult result = new InterpretationPlanOptimizer(registry).optimize(plan);

        InterpretationPlan.Step asset = stepByTool(result.plan(), assetTool);
        InterpretationPlan.Step template = stepByTool(result.plan(), templateTool);
        InterpretationPlan.Step execute = stepByTool(result.plan(), executeTool);
        assertThat(result.appliedPasses()).contains("TemplateExecutionDagRepairPass");
        assertThat(template.dependsOn()).contains(asset.id());
        assertThat(execute.dependsOn()).contains(template.id());
        assertThat(template.input()).doesNotContainKeys("templateIds", "template_ids");
        assertThat(execute.input()).doesNotContainKeys(
            "templateId", "template_id", "template", "runtimeTemplateBinding");
        assertThat(result.plan().plan().bindings()).anySatisfy(binding -> {
            assertThat(binding.from()).isEqualTo(template.id());
            assertThat(binding.to()).isEqualTo(execute.id());
            assertThat(binding.outputPath()).isEqualTo("$.templates[0].templateId");
            assertThat(binding.inputField()).isEqualTo("$.templateId");
            assertThat(binding.required()).isTrue();
        });
        assertThat(result.plan().plan().dependencyContracts())
            .anySatisfy(contract -> {
                assertThat(contract.from()).isEqualTo(asset.id());
                assertThat(contract.to()).isEqualTo(template.id());
                assertThat(contract.required()).isTrue();
            })
            .anySatisfy(contract -> {
                assertThat(contract.from()).isEqualTo(template.id());
                assertThat(contract.to()).isEqualTo(execute.id());
                assertThat(contract.required()).isTrue();
            });
    }

    @Test
    void preservesExistingCrossDomainBranchWhenRepairingTemplateExecutionBindings() {
        String databaseDiscovery = "mcp_chatchat_mcp_server_database_capability_query";
        String serverDiscovery = "mcp_chatchat_mcp_server_server_capability_query";
        String sqlExecution = "mcp_chatchat_mcp_server_sql_query_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(Set.of(
            databaseDiscovery, serverDiscovery, sqlExecution));
        when(registry.getWorkflowRole(databaseDiscovery)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(serverDiscovery)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(sqlExecution)).thenReturn(ToolWorkflowRole.TEMPLATE_EXECUTION);
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("tool_execution", "database and host health", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", databaseDiscovery,
                    Map.of("query", "DEV database"), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", serverDiscovery,
                    Map.of("query", "DEV host"), List.of(), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", sqlExecution,
                    Map.of(), List.of(1), null, null),
                new InterpretationPlan.Step(4, "final_answer", "", Map.of(),
                    List.of(2, 3), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                4, true, List.of(databaseDiscovery, serverDiscovery, sqlExecution),
                List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.9, 0.1, true, List.of()), List.of())
        );

        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", databaseDiscovery, "dependsOnTools", List.of()),
            Map.of("tool", serverDiscovery, "dependsOnTools", List.of()),
            Map.of("tool", sqlExecution, "dependsOnTools", List.of(databaseDiscovery)));
        InterpretationPlanOptimizer.OptimizationResult result =
            new InterpretationPlanOptimizer(registry).optimize(plan, authoritativeDag);

        InterpretationPlan.Step database = stepByTool(result.plan(), databaseDiscovery);
        InterpretationPlan.Step server = stepByTool(result.plan(), serverDiscovery);
        InterpretationPlan.Step execute = stepByTool(result.plan(), sqlExecution);
        assertThat(execute.dependsOn()).contains(database.id()).doesNotContain(server.id());
        assertThat(result.plan().plan().bindings())
            .anySatisfy(binding -> {
                assertThat(binding.from()).isEqualTo(database.id());
                assertThat(binding.to()).isEqualTo(execute.id());
            })
            .noneSatisfy(binding -> {
                assertThat(binding.from()).isEqualTo(server.id());
                assertThat(binding.to()).isEqualTo(execute.id());
            });
    }

    @Test
    void materializesLockedEdgeContractsForEveryRequiredBindingOnAuthorizedEdge() {
        String assetTool = "mcp_chatchat_mcp_server_ssh_asset_query";
        String templateTool = "mcp_chatchat_mcp_server_ssh_template_query";
        String executeTool = "mcp_chatchat_mcp_server_linux_command_execute";
        List<InterpretationPlan.Binding> bindings = List.of(
            new InterpretationPlan.Binding(2, "$.templates[0].templateId", 3,
                "$.calls[0].arguments.template", "jsonpath", true),
            new InterpretationPlan.Binding(2, "$.templates[1].templateId", 3,
                "$.calls[1].arguments.template", "jsonpath", true),
            new InterpretationPlan.Binding(2, "$.templates[2].templateId", 3,
                "$.calls[2].arguments.template", "jsonpath", true)
        );
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("system_operation", "Run discovered diagnostics", "medium"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", assetTool,
                        Map.of("filters", Map.of("assetName", "host-alias")), List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", templateTool,
                        Map.of("filters", Map.of("assetName", "host-alias")), List.of(1), null, null),
                    new InterpretationPlan.Step(3, "mcp_tool", executeTool,
                        Map.of("calls", List.of()), List.of(2), null, null)
                ),
                List.of(new InterpretationPlan.EdgeContract(
                    2, 3, "$.templates[*].templateId", "array", true)),
                List.of(),
                bindings,
                new InterpretationPlan.Stability(List.of(1, 2, 3),
                    List.of(assetTool, templateTool, executeTool), true, List.of()),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                3, false, List.of(assetTool, templateTool, executeTool), List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of())
        );

        InterpretationPlanOptimizer.OptimizationResult result = new InterpretationPlanOptimizer().optimize(plan);

        assertThat(result.appliedPasses()).contains("LockedBindingEdgeContractRepairPass");
        assertThat(result.plan().plan().edgeContracts())
            .extracting(InterpretationPlan.EdgeContract::field)
            .contains("$.templates[0].templateId", "$.templates[1].templateId", "$.templates[2].templateId");
        assertThat(new InterpretationPlanValidator().validate(result.plan(), null,
            java.util.Set.of(assetTool, templateTool, executeTool)).issues())
            .noneMatch(issue -> issue.message().contains("matching edge_contract"));
    }

    @Test
    void projectedBindingDoesNotInheritItsParentCollectionType() {
        String discover = "mcp_catalog_assets";
        String detail = "mcp_catalog_metadata";
        var steps = List.of(
            new InterpretationPlan.Step(1, "mcp_tool", discover, Map.of(), List.of(), null, null),
            new InterpretationPlan.Step(2, "mcp_tool", detail, Map.of(), List.of(1), null, null));
        var coarseEdge = new InterpretationPlan.EdgeContract(1, 2, "$.assets", "array", true);
        String selectedName = "$.assets[0].asset.name";
        var binding = new InterpretationPlan.Binding(1, selectedName, 2, "$.filters.assetName", "jsonpath", true);
        var graph = new InterpretationPlan.Plan(steps, List.of(coarseEdge), List.of(), List.of(binding),
            new InterpretationPlan.Stability(List.of(1, 2), List.of(discover, detail), true, List.of()), null);
        var plan = new InterpretationPlan("1.0", new InterpretationPlan.Intent("tool_chain", "Read metadata", "low"),
            null, graph, new InterpretationPlan.ExecutionPolicy(2, false, List.of(discover, detail), List.of(), null), null);

        var optimized = new InterpretationPlanOptimizer().optimize(plan).plan();

        assertThat(optimized.plan().edgeContracts()).contains(
            coarseEdge, new InterpretationPlan.EdgeContract(1, 2, selectedName, "any", true));
    }

    @Test
    void classifiesCanonicalContractEnrichmentAsNormalizationAndIsIdempotent() {
        String queryTool = "mcp_chatchat_mcp_server_http_capability_query";
        String executeTool = "mcp_chatchat_mcp_server_http_request_execute";
        ToolRegistry registry = workflowRegistry(Map.of(
            queryTool, ToolWorkflowRole.TEMPLATE_DISCOVERY,
            executeTool, ToolWorkflowRole.TEMPLATE_EXECUTION), "mcp.http-template.v1");
        InterpretationPlan source = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "inspect runtime state", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", queryTool,
                        Map.of("query", "runtime state"), List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", executeTool,
                        Map.of("template", "", "parameters", Map.of()), List.of(1), null, null),
                    new InterpretationPlan.Step(3, "final_answer", "",
                        Map.of("answer", "done"), List.of(2), null, null)),
                List.of(),
                List.of(),
                List.of(new InterpretationPlan.Binding(
                    1, "$.templates[0].templateId", 2, "template", "jsonpath", true)),
                null),
            new InterpretationPlan.ExecutionPolicy(
                3, false, List.of(queryTool, executeTool), List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.8, 0.1, false, List.of()), List.of())
        );
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", queryTool, "dependsOnTools", List.of()),
            Map.of("tool", executeTool, "dependsOnTools", List.of(queryTool)));
        InterpretationPlanOptimizer optimizer = new InterpretationPlanOptimizer(registry);

        InterpretationPlanOptimizer.OptimizationResult first =
            optimizer.optimize(source, authoritativeDag);
        InterpretationPlanOptimizer.OptimizationResult second =
            optimizer.optimize(first.plan(), authoritativeDag);

        assertThat(first.repairResult().status()).isEqualTo(DagRepairResult.Status.NORMALIZED);
        assertThat(first.repairResult().changeKind())
            .isEqualTo(DagRepairResult.ChangeKind.CONTRACT_ENRICHMENT_AND_NORMALIZATION);
        assertThat(first.repairResult().materialTopologyChanged()).isFalse();
        assertThat(first.plan().plan().bindings()).hasSize(1);
        assertThat(first.plan().plan().bindings().get(0).inputField()).isEqualTo("template");
        assertThat(second.appliedPasses()).isEmpty();
        assertThat(second.repairResult().status()).isEqualTo(DagRepairResult.Status.UNCHANGED);
        assertThat(second.repairResult().operations()).isEmpty();
    }

    private InterpretationPlan.Step stepByTool(InterpretationPlan plan, String toolName) {
        return plan.steps().stream()
            .filter(step -> toolName.equals(step.toolName()))
            .findFirst()
            .orElseThrow();
    }

    @Test
    void materializesPublisherDeclaredApiTemplateDiscoveryIntoAuthoritativeDag() {
        String asset = "mcp_chatchat_mcp_server_api_service_query";
        String template = "mcp_chatchat_mcp_server_api_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(Set.of(asset, template, execute));
        when(registry.getWorkflowRole(asset)).thenReturn(ToolWorkflowRole.ASSET_DISCOVERY);
        when(registry.getWorkflowRole(template)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(execute)).thenReturn(ToolWorkflowRole.TEMPLATE_EXECUTION);
        when(registry.getToolMetadata(asset)).thenReturn(workflowMetadata(
            asset, "api_service_query", ToolWorkflowRole.ASSET_DISCOVERY,
            "mcp.api-service-asset.v1", Map.of("assetType", "api_service")));
        when(registry.getToolMetadata(template)).thenReturn(workflowMetadata(
            template, "api_template_query", ToolWorkflowRole.TEMPLATE_DISCOVERY,
            "mcp.api-template-discovery.v1", Map.of("assetType", "api_service")));
        when(registry.getToolMetadata(execute)).thenReturn(workflowMetadata(
            execute, "api_template_execute", ToolWorkflowRole.TEMPLATE_EXECUTION,
            "mcp.api-template.v1", Map.of(
                "assetType", "api_service", "templateDiscoveryTool", "api_template_query",
                "argumentBindingPolicy", apiExecutionBindingPolicy())));
        InterpretationPlan source = new InterpretationPlan(
            "1.0", new InterpretationPlan.Intent("data_query", "customer trading analysis", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", asset,
                    Map.of("query", "查询客户交易和资产并总结偏好"), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", execute,
                    Map.of("templateId", "{{step_1.templateId}}"), List.of(1), null, null),
                new InterpretationPlan.Step(3, "final_answer", "", Map.of(), List.of(2), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                3, false, List.of(asset, execute), List.of(), 30_000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of()));
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", asset, "dependsOnTools", List.of()),
            Map.of("tool", execute, "dependsOnTools", List.of(asset)));

        InterpretationPlanOptimizer optimizer = new InterpretationPlanOptimizer(registry);
        InterpretationPlanOptimizer.OptimizationResult result =
            optimizer.optimize(source, authoritativeDag);
        InterpretationPlan executable = result.plan();
        InterpretationPlan.Step assetStep = stepByTool(executable, asset);
        InterpretationPlan.Step templateStep = stepByTool(executable, template);
        InterpretationPlan.Step executeStep = stepByTool(executable, execute);

        assertThat(result.appliedPasses()).contains("TemplateExecutionDagRepairPass");
        assertThat(templateStep.dependsOn()).containsExactly(assetStep.id());
        assertThat(executeStep.dependsOn()).contains(assetStep.id(), templateStep.id());
        assertThat(templateStep.input()).extractingByKey("filters").asInstanceOf(
            org.assertj.core.api.InstanceOfAssertFactories.MAP)
            .containsEntry("intent", "查询客户交易和资产并总结偏好");
        assertThat(executeStep.input()).doesNotContainKeys("templateId", "template_id");
        assertThat(executable.plan().bindings()).anySatisfy(binding -> {
            assertThat(binding.from()).isEqualTo(templateStep.id());
            assertThat(binding.to()).isEqualTo(executeStep.id());
        });
        assertThat(executable.executionPolicy().maxSteps()).isEqualTo(4);
        assertThat(executable.executionPolicy().allowTool()).contains(template);
        assertThat(optimizer.runtimeCompanionTools(executable)).containsExactly(template);
        var validation = new InterpretationPlanValidator().validate(
            executable, registry, Set.of(asset, template, execute),
            authoritativeDag, "customer-analysis");
        assertThat(validation.valid()).as("%s", validation.issues()).isTrue();
    }

    @Test
    void separatesAssetAndTemplateInvocationsOfTheSamePublishedDiscoveryBridge() {
        assertThat(new com.chatchat.agents.runtime.plan.template.SshTemplateWorkflowPlugin()
            .templateDiscoveryInput(Map.of("query", "single-stage asset lookup"))).isEmpty();
        String discovery = "published_discovery_bridge";
        String execute = "published_template_executor";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(Set.of(discovery, execute));
        when(registry.getWorkflowRole(discovery)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getWorkflowRole(execute)).thenReturn(ToolWorkflowRole.TEMPLATE_EXECUTION);
        when(registry.getToolMetadata(discovery)).thenReturn(workflowMetadata(
            discovery, "remote_discovery", ToolWorkflowRole.TEMPLATE_DISCOVERY,
            "mcp.ssh-template.v1", Map.of("assetType", "host")));
        var executionPolicy = new LinkedHashMap<>(apiExecutionBindingPolicy());
        executionPolicy.put("executionProtocolBindings", Map.of("mcp.ssh-template.v1", "SHELL_EXECUTION"));
        executionPolicy.put("executionValidationFields", Map.of("SHELL_EXECUTION", List.of("command")));
        when(registry.getToolMetadata(execute)).thenReturn(workflowMetadata(
            execute, "remote_executor", ToolWorkflowRole.TEMPLATE_EXECUTION,
            "mcp.ssh-template.v1", Map.of("assetType", "host", "templateDiscoveryTool", discovery,
                "argumentBindingPolicy", executionPolicy)));
        InterpretationPlan source = new InterpretationPlan(
            "1.0", new InterpretationPlan.Intent("data_query", "inspect authorized hosts", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", discovery,
                    Map.of("stage", "asset", "filters", Map.of("env", "DEV")), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", execute, Map.of(), List.of(1), null, null),
                new InterpretationPlan.Step(3, "final_answer", "", Map.of(), List.of(2), null, null))),
            new InterpretationPlan.ExecutionPolicy(3, false, List.of(discovery, execute), List.of(), 30_000),
            new InterpretationPlan.Review(new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of()));
        var optimizer = new InterpretationPlanOptimizer(registry);
        var dag = List.of(Map.of("tool", discovery, "dependsOnTools", List.of()),
            Map.of("tool", execute, "dependsOnTools", List.of(discovery)));
        var result = optimizer.optimize(source, dag).plan();
        var template = result.steps().stream().filter(step -> step.input() != null
            && "template".equals(step.input().get("stage"))).findFirst().orElseThrow();
        assertThat(template.toolName()).isEqualTo(discovery);
        assertThat(template.dependsOn()).containsExactly(1);
        assertThat(template.input()).containsEntry("filters", Map.of("env", "DEV"));
        var execution = stepByTool(result, execute);
        assertThat(execution.dependsOn())
            .contains(template.id());
        assertThat(result.plan().bindings()).anySatisfy(binding -> {
            assertThat(binding.from()).isEqualTo(template.id());
            assertThat(binding.to()).isEqualTo(execution.id());
            assertThat(binding.outputPath()).isEqualTo("$.templates[0].templateId");
        });
        assertThat(result.plan().bindings()).noneSatisfy(binding ->
            assertThat(binding.from()).isEqualTo(1));
        var validation = new InterpretationPlanValidator().validate(result, registry,
            Set.of(discovery, execute), dag, "authorized-inspection");
        assertThat(validation.valid()).as("%s", validation.issues()).isTrue();
        var repeated = optimizer.optimize(result, dag).plan();
        assertThat(repeated.steps()).hasSameSizeAs(result.steps());
        var oldMisbound = new InterpretationPlan(source.version(), source.intent(), source.context(),
            new InterpretationPlan.Plan(source.steps(),
                List.of(new InterpretationPlan.EdgeContract(1, 2, "$.templates[0].templateId", "string", true)),
                List.of(new InterpretationPlan.Binding(1, "$.templates[0].templateId", 2, "$.template", "jsonpath", true)), null),
            source.executionPolicy(), source.review());
        var repaired = optimizer.optimize(oldMisbound, dag).plan();
        assertThat(repaired.plan().bindings()).noneSatisfy(binding -> assertThat(binding.from()).isEqualTo(1));
        assertThat(repaired.plan().edgeContracts()).noneSatisfy(edge -> assertThat(edge.from()).isEqualTo(1));
    }

    @Test
    void compilesPublisherStagedDiscoveryBeforeTemplateBindingIncludingRetryAndDefaultStage() {
        for (String stage : List.of("template", "asset", "asset_selection", "default")) {
            String discovery = "arbitrary_bridge";
            String execute = "arbitrary_executor";
            ToolRegistry registry = mock(ToolRegistry.class);
            when(registry.getAllToolNames()).thenReturn(Set.of(discovery, execute));
            when(registry.getWorkflowRole(discovery)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
            when(registry.getWorkflowRole(execute)).thenReturn(ToolWorkflowRole.TEMPLATE_EXECUTION);
            when(registry.getToolMetadata(discovery)).thenReturn(workflowMetadata(
                discovery, "remote_bridge", ToolWorkflowRole.TEMPLATE_DISCOVERY, "mcp.ssh-template.v1",
                Map.of("assetType", "ssh_host", "executionTool", "remote_executor", "inputSchema",
                    Map.of("properties", Map.of("stage", Map.of("enum", List.of("asset", "template")))))));
            var policy = new LinkedHashMap<>(apiExecutionBindingPolicy());
            policy.put("executionProtocolBindings", Map.of("mcp.ssh-template.v1", "SHELL_EXECUTION"));
            policy.put("executionValidationFields", Map.of("SHELL_EXECUTION", List.of("command")));
            when(registry.getToolMetadata(execute)).thenReturn(workflowMetadata(
                execute, "remote_executor", ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.ssh-template.v1",
                Map.of("argumentBindingPolicy", policy)));
            Map<String, Object> input = new LinkedHashMap<>(Map.of("filters", Map.of("env", "SCOPE_A"),
                "query", "authorized diagnostics"));
            if (!stage.equals("default")) input.put("stage", stage);
            var plan = new InterpretationPlan("1.0", new InterpretationPlan.Intent("data_query", "inspect", "low"),
                new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
                new InterpretationPlan.Plan(List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", discovery, input, List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", execute, Map.of(), List.of(1), null, null),
                    new InterpretationPlan.Step(3, "final_answer", "", Map.of(), List.of(2), null, null))),
                new InterpretationPlan.ExecutionPolicy(3, false, List.of(discovery, execute), List.of(), 30_000),
                new InterpretationPlan.Review(new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of()));
            var dag = List.of(Map.of("tool", discovery, "dependsOnTools", List.of()),
                Map.of("tool", execute, "dependsOnTools", List.of(discovery)));
            var optimizer = new InterpretationPlanOptimizer(registry);
            var compiled = optimizer.optimize(plan, dag).plan();
            assertThat(compiled.steps()).as("stage=%s", stage).hasSize(4);
            var asset = compiled.steps().stream().filter(s -> List.of("asset", "asset_selection")
                .contains(s.input().getOrDefault("stage", ""))).findFirst().orElseThrow();
            var template = compiled.steps().stream().filter(s -> "template".equals(s.input().get("stage")))
                .findFirst().orElseThrow();
            assertThat(template.dependsOn()).contains(asset.id());
            assertThat(asset.input()).containsEntry("filters", Map.of("env", "SCOPE_A"));
            assertThat(template.input()).containsEntry("filters", Map.of("env", "SCOPE_A"));
            assertThat(stepByTool(compiled, execute).dependsOn()).contains(template.id());
            assertThat(compiled.plan().bindings()).anySatisfy(b -> {
                assertThat(b.from()).isEqualTo(template.id());
                assertThat(b.to()).isEqualTo(stepByTool(compiled, execute).id());
            });
            assertThat(compiled.plan().bindings()).noneSatisfy(b -> assertThat(b.from()).isEqualTo(asset.id()));
            assertThat(optimizer.optimize(compiled, dag).plan().steps()).hasSize(4);
            assertThat(optimizer.runtimeCompanionTools(compiled)).containsExactly(discovery);
            var validation = new InterpretationPlanValidator().validate(compiled, registry,
                Set.of(discovery, execute), dag, "inspection");
            assertThat(validation.valid()).as("stage=%s %s", stage, validation.issues()).isTrue();
        }
    }

    @Test
    void doesNotGuessDiscoveryRelationWhenPublisherDeclaresMultipleParents() {
        var registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(Set.of("bridge_a", "bridge_b", "executor"));
        for (String bridge : List.of("bridge_a", "bridge_b")) {
            when(registry.getWorkflowRole(bridge)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
            when(registry.getToolMetadata(bridge)).thenReturn(workflowMetadata(bridge, bridge,
                ToolWorkflowRole.TEMPLATE_DISCOVERY, "mcp.ssh-template.v1", Map.of("executionTool", "executor")));
        }
        when(registry.getWorkflowRole("executor")).thenReturn(ToolWorkflowRole.TEMPLATE_EXECUTION);
        when(registry.getToolMetadata("executor")).thenReturn(workflowMetadata("executor", "executor",
            ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.ssh-template.v1", Map.of()));
        var plan = new InterpretationPlan("1.0", null, null, new InterpretationPlan.Plan(List.of(
            new InterpretationPlan.Step(1, "mcp_tool", "executor", Map.of(), List.of(), null, null))), null, null);
        assertThat(new InterpretationPlanOptimizer(registry).optimize(plan).plan().steps()).hasSize(1);
    }

    private ToolMetadata workflowMetadata(String localName, String remoteName,
                                          ToolWorkflowRole role, String protocolFamily,
                                          Map<String, Object> additions) {
        Map<String, Object> metadata = new LinkedHashMap<>(additions);
        metadata.put("remoteToolName", remoteName);
        metadata.put(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(role, protocolFamily, "parameters"));
        return ToolMetadata.builder().id(localName).metadata(metadata).build();
    }

    private Map<String, Object> apiExecutionBindingPolicy() {
        return Map.ofEntries(
            Map.entry("logicalContextKeys", List.of("assetName")),
            Map.entry("concreteTargetFields", List.of("endpointId")),
            Map.entry("rawExecutionFields", List.of("body")),
            Map.entry("targetKindFields", List.of("targetKind")),
            Map.entry("filterProtocolFields", List.of("trace")),
            Map.entry("filterFieldAliases", Map.of()),
            Map.entry("logicalFilterFields", List.of("assetName")),
            Map.entry("identityField", "assetName"),
            Map.entry("semanticField", "intent"),
            Map.entry("executionProtocolBindings", Map.of("mcp.api-template.v1", "HTTP_EXECUTION")),
            Map.entry("executionValidationFields", Map.of("HTTP_EXECUTION", List.of("body"))),
            Map.entry("requiredParametersByTemplateSuffix", Map.of()),
            Map.entry("assetIdentityForbiddenParameterFields", List.of("parameters.endpointId")),
            Map.entry("requiredExecutionContextFields", Map.of()));
    }

    private ToolRegistry workflowRegistry(Map<String, ToolWorkflowRole> roles, String protocolFamily) {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(roles.keySet());
        roles.forEach((toolName, role) -> {
            when(registry.getWorkflowRole(toolName)).thenReturn(role);
            when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
                .id(toolName)
                .metadata(Map.of(ToolWorkflowContract.METADATA_KEY,
                    ToolWorkflowContract.declaration(role, protocolFamily, "parameters")))
                .build());
        });
        return registry;
    }

    @Test
    void prunesNoopStepsDedupesToolCallsAndEnablesParallelHint() {
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("mixed", "Optimize this plan", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "reasoning", "", Map.of(), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", "web_search", Map.of("query", "x"), List.of(1), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", "web_search", Map.of("query", "x"), List.of(1), null, null),
                new InterpretationPlan.Step(4, "mcp_tool", "document_search", Map.of("query", "y"), List.of(), null, null),
                new InterpretationPlan.Step(5, "final_answer", "", Map.of("answer", "done"), List.of(2, 3, 4), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(5, null, List.of("web_search", "document_search"), List.of(), 30000),
            new InterpretationPlan.Review(new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of())
        );

        InterpretationPlanOptimizer.OptimizationResult result = new InterpretationPlanOptimizer().optimize(plan);

        assertThat(result.appliedPasses())
            .contains("PruneNoopPass", "DedupeToolCallPass", "ParallelHintPass");
        assertThat(result.plan().steps()).hasSize(3);
        assertThat(result.plan().executionPolicy().allowParallel()).isTrue();
        assertThat(result.plan().steps()).extracting(InterpretationPlan.Step::id)
            .containsExactly(1, 2, 3);
        assertThat(result.plan().steps().get(2).dependsOn()).containsExactly(1, 2);
    }

    @Test
    void removesDependencyContractsLeftBehindByDeduplicatedToolSteps() {
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("mixed", "Refine diagnostics", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", "database_capability_query",
                        Map.of("query", "oracle"), List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", "sql_query_execute",
                        Map.of("templateId", "ORACLE_LOCKS", "executionContext",
                            Map.of("assetName", "risk-oracle", "env", "DEV")),
                        List.of(1), null, null),
                    new InterpretationPlan.Step(6, "mcp_tool", "sql_query_execute",
                        Map.of("templateId", "ORACLE_LOCKS", "executionContext",
                            Map.of("assetName", "risk-oracle", "env", "DEV")),
                        List.of(1), null, null),
                    new InterpretationPlan.Step(5, "final_answer", "", Map.of(),
                        List.of(2, 6), null, null)
                ),
                List.of(),
                List.of(
                    new InterpretationPlan.DependencyContract(1, 2, true, null, "discovery", "stop"),
                    new InterpretationPlan.DependencyContract(1, 6, true, null, "refinement", "stop"),
                    new InterpretationPlan.DependencyContract(2, 5, true, null, "evidence", "stop"),
                    new InterpretationPlan.DependencyContract(6, 5, true, null, "refined evidence", "stop")
                ),
                List.of(),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                6, false, List.of("database_capability_query", "sql_query_execute"),
                List.of(), 30000),
            new InterpretationPlan.Review(
                new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of())
        );

        InterpretationPlanOptimizer.OptimizationResult result =
            new InterpretationPlanOptimizer().optimize(plan);

        assertThat(result.appliedPasses()).contains("DedupeToolCallPass");
        assertThat(result.plan().steps()).hasSize(3);
        Set<Integer> executableStepIds = result.plan().steps().stream()
            .map(InterpretationPlan.Step::id)
            .collect(java.util.stream.Collectors.toSet());
        assertThat(result.plan().plan().dependencyContracts()).allSatisfy(contract -> {
            assertThat(executableStepIds).contains(contract.from(), contract.to());
            if (Boolean.TRUE.equals(contract.required())) {
                InterpretationPlan.Step target = result.plan().steps().stream()
                    .filter(step -> step.id().equals(contract.to()))
                    .findFirst().orElseThrow();
                assertThat(target.dependsOn()).contains(contract.from());
            }
        });
        InterpretationPlanValidator.ValidationResult validation =
            new InterpretationPlanValidator().validate(
                result.plan(), null, Set.of("database_capability_query", "sql_query_execute"));
        assertThat(validation.valid()).as("%s", validation.errors()).isTrue();
    }

    @Test
    void stabilityGuardPreventsPruneAndDedupeWhilePolicyOrderingStillApplies() {
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("mixed", "Respect stability", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "reasoning", "", Map.of(), List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", "web_search", Map.of("query", "x"), List.of(), null, null),
                    new InterpretationPlan.Step(3, "mcp_tool", "web_search", Map.of("query", "x"), List.of(), null, null),
                    new InterpretationPlan.Step(4, "mcp_tool", "document_search", Map.of("query", "y"), List.of(), null, null),
                    new InterpretationPlan.Step(5, "final_answer", "", Map.of("answer", "done"), List.of(2, 3, 4), null, null)
                ),
                List.of(new InterpretationPlan.EdgeContract(2, 5, "data.results", "array", false)),
                new InterpretationPlan.Stability(List.of(1), List.of("web_search"), true, List.of("reasoning"))
            ),
            new InterpretationPlan.ExecutionPolicy(
                5,
                null,
                List.of("web_search", "document_search"),
                List.of(),
                30000,
                1,
                "safe_answer",
                Map.of("document_search", 0.9, "web_search", 0.2),
                100.0,
                30000,
                0.7
            ),
            new InterpretationPlan.Review(new InterpretationPlan.SelfCheck(0.8, 0.1, true, List.of()), List.of())
        );

        InterpretationPlanOptimizer.OptimizationResult result = new InterpretationPlanOptimizer().optimize(plan);

        assertThat(result.appliedPasses())
            .doesNotContain("PruneNoopPass", "DedupeToolCallPass")
            .contains("PolicyAwareOrderingPass", "ParallelHintPass");
        assertThat(result.plan().steps()).hasSize(5);
        assertThat(result.plan().steps().get(0).actionType()).isEqualTo("reasoning");
        assertThat(result.plan().steps().get(1).toolName()).isEqualTo("document_search");
        assertThat(result.plan().plan().stability().stableNodes()).contains(1);
        assertThat(result.plan().plan().edgeContracts()).singleElement()
            .satisfies(contract -> assertThat(contract.to()).isNotNull());
    }

    @Test
    void documentRetrievalPlanRemovesNonStrictDocumentIdsAndRelaxesExecutionPolicy() {
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("document_retrieval", "Explain a document", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(
                    1,
                    "mcp_tool",
                    "mcp_chatchat_mcp_server_document_search",
                    Map.of(
                        "query", "跨交易日 任务依赖 执行判断 调度方案",
                        "document_ids", List.of("20260617_c489d851"),
                        "selectedDocumentIds", List.of("20260617_c489d851"),
                        "documentVisibilityEnforced", true,
                        "tags", List.of("agent-bound")
                    ),
                    List.of(),
                    null,
                    null
                ),
                new InterpretationPlan.Step(2, "final_answer", "", Map.of("answer", "done"), List.of(1), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(
                2,
                false,
                List.of("mcp_chatchat_mcp_server_document_search"),
                List.of(),
                30000,
                1,
                "safe_answer"
            ),
            new InterpretationPlan.Review(new InterpretationPlan.SelfCheck(0.9, 0.2, true, List.of()), List.of())
        );

        InterpretationPlanOptimizer.OptimizationResult result = new InterpretationPlanOptimizer().optimize(plan);

        assertThat(result.appliedPasses())
            .contains("DocumentSearchInputSanitizerPass", "RetrievalPolicyGuardPass");
        assertThat(result.plan().steps().get(0).input())
            .containsEntry("query", "跨交易日 任务依赖 执行判断 调度方案")
            .doesNotContainKey("document_ids")
            .doesNotContainKey("selectedDocumentIds")
            .doesNotContainKey("documentVisibilityEnforced")
            .doesNotContainKey("tags");
        assertThat(result.plan().executionPolicy().maxSteps()).isEqualTo(4);
        assertThat(result.plan().executionPolicy().maxRewriteTimes()).isEqualTo(2);
    }

    @Test
    void documentRetrievalPlanKeepsStrictDocumentIds() {
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("document_retrieval", "Explain a scoped document", "low"),
            new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of()),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(
                    1,
                    "mcp_tool",
                    "document_search",
                    Map.of(
                        "query", "跨交易日任务依赖执行判断与调度方案",
                        "document_ids", List.of("20260617_c489d851"),
                        "selectedDocumentIds", List.of("20260617_c489d851"),
                        "documentVisibilityEnforced", true,
                        "tags", List.of("agent-bound"),
                        "strict_document_scope", true
                    ),
                    List.of(),
                    null,
                    null
                )
            )),
            new InterpretationPlan.ExecutionPolicy(4, false, List.of("document_search"), List.of(), 30000, 2, "safe_answer"),
            new InterpretationPlan.Review(new InterpretationPlan.SelfCheck(0.9, 0.2, true, List.of()), List.of())
        );

        InterpretationPlanOptimizer.OptimizationResult result = new InterpretationPlanOptimizer().optimize(plan);

        assertThat(result.appliedPasses()).doesNotContain("DocumentSearchInputSanitizerPass");
        assertThat(result.plan().steps().get(0).input())
            .containsEntry("document_ids", List.of("20260617_c489d851"))
            .containsEntry("selectedDocumentIds", List.of("20260617_c489d851"))
            .containsEntry("documentVisibilityEnforced", true)
            .containsEntry("tags", List.of("agent-bound"))
            .containsEntry("strict_document_scope", true);
    }
}
