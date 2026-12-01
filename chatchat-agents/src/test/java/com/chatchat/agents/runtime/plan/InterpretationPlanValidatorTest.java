package com.chatchat.agents.runtime.plan;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolParameter;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InterpretationPlanValidatorTest {

    private final InterpretationPlanValidator validator = new InterpretationPlanValidator();

    @Test
    void rejectsComputedEdgeFieldsFromAnInstructionOnlyAggregationStepBeforeToolExecution() {
        var steps = List.of(new InterpretationPlan.Step(1, "aggregation", null,
            Map.of("description", "Aggregate runtime readings"), List.of(), null, null), finalStep(2, List.of(1)));
        var plan = new InterpretationPlan("1.0", new InterpretationPlan.Intent("mixed", "Analyze evidence", "low"),
            context(), new InterpretationPlan.Plan(steps,
                List.of(new InterpretationPlan.EdgeContract(1, 2, "aggregated_data", "object", true))),
            new InterpretationPlan.ExecutionPolicy(2, false, List.of(), List.of(), 30_000), review(true));

        var result = validator.validate(plan, mock(ToolRegistry.class), Set.of());

        assertThat(result.valid()).isFalse();
        assertThat(result.issues()).anySatisfy(issue -> {
            assertThat(issue.path()).isEqualTo("plan.edge_contracts[0].field");
            assertThat(issue.message()).contains("does not produce aggregated_data");
        });
    }

    @Test
    void bindingProtocolAcceptsCamelCaseAliasesFromModelRewrite() throws Exception {
        InterpretationPlan.Binding binding = new ObjectMapper().readValue("""
            {"from":1,"outputPath":"$.templates[0].templateId","to":2,
             "inputField":"$.calls[0].arguments.templateId","type":"jsonpath","required":true}
            """, InterpretationPlan.Binding.class);

        assertThat(binding.outputPath()).isEqualTo("$.templates[0].templateId");
        assertThat(binding.inputField()).isEqualTo("$.calls[0].arguments.templateId");
    }

    @Test
    void validatesBatchFromDeclaredCapabilityWithoutRecognizedToolName() {
        String toolName = "tenant_operation_gateway";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool(toolName)).thenReturn(true);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName)
            .riskLevel("low")
            .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution")))
            .build());
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("operation", "Run maintained contracts", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", toolName, Map.of(
                        "executionMode", "SEQUENTIAL",
                        "calls", List.of(Map.of(
                            "callId", "one",
                            "toolName", toolName,
                            "arguments", Map.of("templateId", "contract-1")
                        ))
                    ), List.of(), null, null),
                    finalStep(2, List.of(1))
                ),
                List.of(), List.of(), null
            ),
            new InterpretationPlan.ExecutionPolicy(2, false, List.of(toolName), List.of(), 30_000),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, toolRegistry, Set.of(toolName));

        assertThat(result.valid()).isTrue();
    }

    @Test
    void acceptsFirstClassExclusiveBranchWithoutOptionalDependencyHack() {
        List<InterpretationPlan.Step> steps = List.of(
            new InterpretationPlan.Step(1, "reasoning", null, Map.of(), List.of(), null, null),
            new InterpretationPlan.Step(2, "reasoning", null, Map.of(), List.of(), null, null),
            finalStep(3, List.of())
        );
        InterpretationPlan plan = new InterpretationPlan(
            "1.0", new InterpretationPlan.Intent("routing", "choose evidence path", "low"), context(),
            new InterpretationPlan.Plan(steps, List.of(), List.of(), List.of(), null, null,
                List.of(
                    new InterpretationPlan.ConditionalEdge(1, 3, "evidence-route", "internal evidence available", 1, false),
                    new InterpretationPlan.ConditionalEdge(2, 3, "evidence-route", null, 2, true)),
                List.of(new InterpretationPlan.BranchGroup(
                    "evidence-route", List.of(1, 2), 3, "exclusive", "llm"))),
            new InterpretationPlan.ExecutionPolicy(3, false, List.of(), List.of(), 30_000), review(true));

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, mock(ToolRegistry.class), Set.of());

        assertThat(result.valid()).isTrue();
        assertThat(plan.plan().dependencyContracts()).isEmpty();
    }

    @Test
    void rejectsPlanThatOmitsUserDefinedTaskWorkflowNode() {
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("workflow", "run configured task", "low"),
            context(),
            new InterpretationPlan.Plan(List.of(finalStep(1, List.of()))),
            new InterpretationPlan.ExecutionPolicy(1, false, List.of(), List.of(), 30000),
            review(true)
        );
        List<Map<String, Object>> configuredDag = List.of(
            Map.of("tool", "mcp_server_asset_query", "dependsOnTools", List.of())
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, mock(ToolRegistry.class), Set.of(), configuredDag, "task-42");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("task-42")
                && message.contains("mcp_server_asset_query")
                && message.contains("found 0"));
    }

    @Test
    void acceptsFocusedParallelCallsForOneConfiguredRetrievalCapability() {
        String webSearch = "mcp_chatchat_mcp_server_web_search";
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("market_analysis", "build a market report", "low"),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", webSearch,
                    Map.of("query", "market quotes and volume"), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", webSearch,
                    Map.of("query", "financial news and policy"), List.of(), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", webSearch,
                    Map.of("query", "company announcements"), List.of(), null, null),
                finalStep(4, List.of(1, 2, 3))
            )),
            new InterpretationPlan.ExecutionPolicy(
                4, true, List.of(webSearch), List.of(), 30_000),
            review(true)
        );
        List<Map<String, Object>> configuredDag = List.of(
            Map.of("tool", webSearch, "dependsOnTools", List.of())
        );
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.hasTool(webSearch)).thenReturn(true);

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, registry, Set.of(webSearch), configuredDag, "market-close-report");

        assertThat(result.valid()).isTrue();
    }

    @Test
    void rejectsDisconnectedApiAssetTemplateExecutionChain() {
        String asset = "mcp_chatchat_mcp_server_api_asset_query";
        String query = "mcp_chatchat_mcp_server_api_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "customer analysis", "low"),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", asset, Map.of("filters", Map.of()), List.of(), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", query,
                    Map.of("templateIds", List.of("model-invented-id")), List.of(), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", execute,
                    Map.of("templateId", "", "parameters", Map.of()), List.of(2), null, null),
                finalStep(4, List.of(3))
            )),
            new InterpretationPlan.ExecutionPolicy(4, false, List.of(asset, query, execute), List.of(), 30000),
            review(true)
        );

        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(asset)).thenReturn(
            workflowMetadata(asset, ToolWorkflowRole.ASSET_DISCOVERY, "mcp.api-template.v1"));
        when(toolRegistry.getToolMetadata(query)).thenReturn(
            workflowMetadata(query, ToolWorkflowRole.TEMPLATE_DISCOVERY, "mcp.api-template.v1"));
        when(toolRegistry.getToolMetadata(execute)).thenReturn(
            workflowMetadata(execute, ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.api-template.v1"));

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, toolRegistry, Set.of(asset, query, execute));

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("must depend on asset discovery"))
            .anyMatch(message -> message.contains("Runtime-owned scalar templateId binding"));

        var nativeProposal = validator.validateClinePlan(plan, toolRegistry, Set.of(asset, query, execute), null);
        assertThat(nativeProposal.valid()).isFalse();
        assertThat(nativeProposal.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("must depend on asset discovery"))
            .noneMatch(message -> message.contains("Runtime-owned scalar templateId binding"));
    }

    @Test
    void acceptsAuthoritativeApiBridgeWorkflowWithoutLegacyAssetQuery() {
        String bridge = "mcp_chatchat_mcp_server_api_service_query";
        String publishedQuery = "mcp_chatchat_mcp_server_customer_service_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        Set<String> availableTools = Set.of(bridge, publishedQuery, execute);
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("customer_query", "Query governed customer facts", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", bridge,
                        Map.of("query", "customer analysis"), List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", publishedQuery,
                        Map.of("query", "customer analysis"), List.of(), null, null),
                    new InterpretationPlan.Step(3, "mcp_tool", execute,
                        Map.of("parameters", Map.of("customerNo", "070200046604")),
                        List.of(2), null, null),
                    finalStep(4, List.of(1, 3))
                ),
                List.of(),
                List.of(new InterpretationPlan.Binding(
                    2, "$.templates[0].templateId", 3, "templateId", "jsonpath", true)),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(4, false, List.copyOf(availableTools), List.of(), 30000),
            review(true)
        );
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", bridge, "dependsOnTools", List.of()),
            Map.of("tool", publishedQuery, "dependsOnTools", List.of()),
            Map.of("tool", execute, "dependsOnTools", List.of(publishedQuery))
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, mock(ToolRegistry.class), availableTools, authoritativeDag, "customer-analysis");

        assertThat(result.valid()).isTrue();
    }

    @Test
    void acceptsRuntimeOwnedDiagnosticBatchWithoutModelSelectedTemplateId() {
        String discovery = "mcp_chatchat_mcp_server_server_capability_query";
        String execute = "mcp_chatchat_mcp_server_linux_command_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String tool : List.of(discovery, execute)) {
            when(toolRegistry.hasTool(tool)).thenReturn(true);
        }
        when(toolRegistry.getToolMetadata(discovery)).thenReturn(workflowMetadata(
            discovery, ToolWorkflowRole.TEMPLATE_DISCOVERY, "mcp.ssh-template.v1"));
        when(toolRegistry.getToolMetadata(execute)).thenReturn(ToolMetadata.builder()
            .id(execute)
            .metadata(Map.of(
                "capabilities", List.of("template_execution", "batch_execution"),
                "argumentBindingPolicy", bindingPolicy(),
                ToolWorkflowContract.METADATA_KEY,
                ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_EXECUTION,
                    "mcp.ssh-template.v1", "parameters")))
            .build());
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("host_diagnostic", "inspect registered host", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", discovery,
                        Map.of("filters", Map.of("env", "DEV", "assetName", "registered-host")),
                        List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", execute,
                        Map.of("executionMode", "SEQUENTIAL", "calls", List.of(
                            Map.of("callId", "inventory", "toolName", execute,
                                "arguments", Map.of("template", "{{step1.templates[0].templateId}}")),
                            Map.of("callId", "status", "toolName", execute,
                                "arguments", Map.of("template", "{{step1.templates[0].templateId}}"))
                        )), List.of(1), null, null),
                    finalStep(3, List.of(2))
                ),
                List.of(),
                List.of(new InterpretationPlan.DependencyContract(
                    1, 2, true, null, "discover governed templates", "stop")),
                List.of(),
                null,
                new InterpretationPlan.DiagnosticProfile(
                    "registered-host-diagnostic", "host", List.of(
                        new InterpretationPlan.DiagnosticCheck(
                            "inventory", "inventory", "inventory", true, 1, List.of(2), null),
                        new InterpretationPlan.DiagnosticCheck(
                            "status", "status", "status", true, 1, List.of(2), null)
                    ), null),
                List.of(), List.of()
            ),
            new InterpretationPlan.ExecutionPolicy(
                3, false, List.of(discovery, execute), List.of(), 30_000),
            review(true)
        );
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", discovery, "dependsOnTools", List.of()),
            Map.of("tool", execute, "dependsOnTools", List.of(discovery))
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, toolRegistry, Set.of(discovery, execute), authoritativeDag, "host-diagnostic");

        assertThat(result.valid()).as("%s", result.issues()).isTrue();
    }

    @Test
    void validPlanIsExecutableAndTopologicallyOrdered() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("document_search")).thenReturn(true);
        when(toolRegistry.getToolMetadata("document_search")).thenReturn(ToolMetadata.builder()
            .id("document_search")
            .riskLevel("low")
            .build());

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            validPlan("low", List.of("document_search"), List.of()),
            toolRegistry,
            Set.of("document_search")
        );

        assertThat(result.valid()).isTrue();
        assertThat(result.executable()).isTrue();
        assertThat(result.approvalRequired()).isFalse();
        assertThat(result.orderedSteps()).extracting(InterpretationPlan.Step::id)
            .containsExactly(1, 2);
    }

    @Test
    void rejectsRegisteredToolThatIsNotRequestScopedAvailable() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_sql_datasource_template_query")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_sql_datasource_template_query"))
            .thenReturn(ToolMetadata.builder()
                .id("mcp_chatchat_mcp_server_sql_datasource_template_query")
                .riskLevel("low")
                .build());

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("sql_metadata", "Discover SQL templates", "low"),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(
                    1,
                    "mcp_tool",
                    "mcp_chatchat_mcp_server_sql_datasource_template_query",
                    Map.of("filters", Map.of("assetName", "248测试数据库")),
                    List.of(),
                    null,
                    null
                ),
                finalStep(2, List.of(1))
            )),
            new InterpretationPlan.ExecutionPolicy(
                2,
                false,
                List.of("mcp_chatchat_mcp_server_sql_metadata_search", "mcp_chatchat_mcp_server_sql_query_execute"),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("mcp_chatchat_mcp_server_sql_metadata_search", "mcp_chatchat_mcp_server_sql_query_execute")
        );

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Tool is not registered or available"));
    }

    @Test
    void highRiskPlanRequiresExplicitAllowApproval() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("sql_query")).thenReturn(true);
        when(toolRegistry.getToolMetadata("sql_query")).thenReturn(ToolMetadata.builder()
            .id("sql_query")
            .riskLevel("high")
            .build());

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("sql_query", "Run a governed SQL query", "high"),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", "sql_query", Map.of("sql", "select 1"), List.of(), null, null),
                finalStep(2, List.of(1))
            )),
            new InterpretationPlan.ExecutionPolicy(3, false, List.of(), List.of(), 30000),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(plan, toolRegistry);

        assertThat(result.valid()).isTrue();
        assertThat(result.executable()).isFalse();
        assertThat(result.approvalRequired()).isTrue();
        assertThat(result.approvalRequests())
            .singleElement()
            .satisfies(issue -> assertThat(issue.message()).contains("High-risk tool requires explicit allow_tool approval"));
    }

    @Test
    void rejectsDeniedToolMissingDependencyCycleAndMissingFinalAnswer() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("document_search")).thenReturn(true);

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("tool_chain", "Use document evidence", "low"),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", "document_search", Map.of("query", "x"), List.of(2), null, null),
                new InterpretationPlan.Step(2, "mcp_tool", "document_search", Map.of("query", "y"), List.of(1), null, null),
                new InterpretationPlan.Step(3, "mcp_tool", "document_search", Map.of("query", "z"), List.of(99), null, null)
            )),
            new InterpretationPlan.ExecutionPolicy(5, false, List.of(), List.of("document_search"), 30000),
            review(false)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(plan, toolRegistry);

        assertThat(result.valid()).isFalse();
        assertThat(result.executable()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("denied"))
            .anyMatch(message -> message.contains("Dependency step does not exist: 99"))
            .anyMatch(message -> message.contains("Plan must be a DAG"))
            .anyMatch(message -> message.contains("Exactly one final_answer step is required"));
    }

    @Test
    void rejectsToolStepMissingRequiredMetadataInput() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("web_crawler")).thenReturn(true);
        when(toolRegistry.getToolMetadata("web_crawler")).thenReturn(ToolMetadata.builder()
            .id("web_crawler")
            .riskLevel("low")
            .parameters(List.of(ToolParameter.builder()
                .name("url")
                .type("string")
                .required(true)
                .build()))
            .build());

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("web_search", "Fetch a selected page", "low"),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", "web_crawler", Map.of("query", "鍒嗘瀽浠婂ぉ甯傚満鐑偣"), List.of(), null, null),
                finalStep(2, List.of(1))
            )),
            new InterpretationPlan.ExecutionPolicy(3, false, List.of("web_crawler"), List.of(), 30000),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(plan, toolRegistry, Set.of("web_crawler"));

        assertThat(result.valid()).isFalse();
        assertThat(result.executable()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Required tool input is missing for web_crawler: url"));
    }

    @Test
    void acceptsRuntimeOwnedRoutingFieldsMissingFromDiscoveryPlan() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String toolName : List.of(
            "mcp_chatchat_mcp_server_database_asset_search",
            "mcp_chatchat_mcp_server_database_ops_template_search"
        )) {
            when(toolRegistry.hasTool(toolName)).thenReturn(true);
            ToolWorkflowRole role = toolName.contains("asset_search")
                ? ToolWorkflowRole.ASSET_DISCOVERY : ToolWorkflowRole.TEMPLATE_DISCOVERY;
            when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
                .id(toolName)
                .riskLevel("low")
                .metadata(Map.of(ToolWorkflowContract.METADATA_KEY,
                    ToolWorkflowContract.declaration(role, "mcp.sql-template.v1", "filters")))
                .parameters(List.of(
                    requiredParameter("filters", "object"),
                    requiredParameter("filtersSchemaVersion", "string"),
                    requiredParameter("trace", "object")
                ))
                .build());

            InterpretationPlan plan = new InterpretationPlan(
                "1.0",
                new InterpretationPlan.Intent("discovery", "Find a governed runtime candidate", "low"),
                context(),
                new InterpretationPlan.Plan(List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", toolName, Map.of(), List.of(), null, null),
                    finalStep(2, List.of(1))
                )),
                new InterpretationPlan.ExecutionPolicy(2, false, List.of(toolName), List.of(), 30000),
                review(true)
            );

            InterpretationPlanValidator.ValidationResult result = validator.validate(
                plan, toolRegistry, Set.of(toolName));

            assertThat(result.valid()).as(toolName).isTrue();
        }
    }

    @Test
    void acceptsEmptyRuntimeOwnedParametersContainerAfterTemplateDiscovery() {
        String asset = "mcp_chatchat_mcp_server_api_asset_query";
        String template = "mcp_chatchat_mcp_server_customer_service_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String toolName : List.of(asset, template, execute)) {
            when(toolRegistry.hasTool(toolName)).thenReturn(true);
            ToolMetadata.ToolMetadataBuilder metadata = ToolMetadata.builder()
                .id(toolName)
                .riskLevel("low");
            ToolWorkflowRole role = asset.equals(toolName) ? ToolWorkflowRole.ASSET_DISCOVERY
                : template.equals(toolName) ? ToolWorkflowRole.TEMPLATE_DISCOVERY
                : ToolWorkflowRole.TEMPLATE_EXECUTION;
            metadata.metadata(Map.of(
                "argumentBindingPolicy", bindingPolicy(),
                ToolWorkflowContract.METADATA_KEY,
                ToolWorkflowContract.declaration(role, "mcp.api-template.v1", "parameters")));
            if (execute.equals(toolName)) {
                metadata.parameters(List.of(
                    requiredParameter("templateId", "string"),
                    requiredParameter("parameters", "object")
                ));
            }
            when(toolRegistry.getToolMetadata(toolName)).thenReturn(metadata.build());
        }

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("customer_query", "Query governed customer facts", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", asset, Map.of(), List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", template, Map.of(), List.of(1), null, null),
                    new InterpretationPlan.Step(3, "mcp_tool", execute,
                        Map.of("parameters", Map.of()), List.of(2), null, null),
                    finalStep(4, List.of(3))
                ),
                List.of(),
                List.of(new InterpretationPlan.Binding(
                    2, "$.templates[0].templateId", 3, "templateId", "jsonpath", true)),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                4, false, List.of(asset, template, execute), List.of(), 30000),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, toolRegistry, Set.of(asset, template, execute));

        assertThat(result.valid()).isTrue();
    }

    @Test
    void rejectsEmptyParametersContainerWithoutTemplateDiscoveryProvenance() {
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool(execute)).thenReturn(true);
        when(toolRegistry.getToolMetadata(execute)).thenReturn(ToolMetadata.builder()
            .id(execute)
            .riskLevel("low")
            .parameters(List.of(
                requiredParameter("templateId", "string"),
                requiredParameter("parameters", "object")
            ))
            .build());

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("api_execution", "Execute an unproven API template", "low"),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", execute,
                    Map.of("templateId", "model-literal", "parameters", Map.of()), List.of(), null, null),
                finalStep(2, List.of(1))
            )),
            new InterpretationPlan.ExecutionPolicy(2, false, List.of(execute), List.of(), 30000),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, toolRegistry, Set.of(execute));

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains(
                "Required tool input is missing for mcp_chatchat_mcp_server_api_template_execute: parameters"));
    }

    @Test
    void doesNotExemptRuntimeFieldNamesForNonDiscoveryTools() {
        String toolName = "custom_contract_tool";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool(toolName)).thenReturn(true);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName)
            .riskLevel("low")
            .parameters(List.of(requiredParameter("trace", "object")))
            .build());

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("custom", "Run custom contract", "low"),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", toolName, Map.of(), List.of(), null, null),
                finalStep(2, List.of(1))
            )),
            new InterpretationPlan.ExecutionPolicy(2, false, List.of(toolName), List.of(), 30000),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, toolRegistry, Set.of(toolName));

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Required tool input is missing for custom_contract_tool: trace"));
    }

    @Test
    void allowsRequiredToolInputProvidedByBinding() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("web_search")).thenReturn(true);
        when(toolRegistry.hasTool("web_crawler")).thenReturn(true);
        when(toolRegistry.getToolMetadata("web_search")).thenReturn(ToolMetadata.builder()
            .id("web_search")
            .riskLevel("low")
            .parameters(List.of(ToolParameter.builder()
                .name("query")
                .type("string")
                .required(true)
                .build()))
            .build());
        when(toolRegistry.getToolMetadata("web_crawler")).thenReturn(ToolMetadata.builder()
            .id("web_crawler")
            .riskLevel("low")
            .parameters(List.of(ToolParameter.builder()
                .name("url")
                .type("string")
                .required(true)
                .build()))
            .build());

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("web_search", "Search then crawl", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", "web_search", Map.of("query", "浠婂ぉ甯傚満鐑偣"), List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", "web_crawler", Map.of(), List.of(1), null, null),
                    finalStep(3, List.of(2))
                ),
                List.of(),
                List.of(new InterpretationPlan.Binding(1, "$.results[0].url", 2, "url", "jsonpath", true)),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(3, false, List.of("web_search", "web_crawler"), List.of(), 30000),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("web_search", "web_crawler")
        );

        assertThat(result.valid()).isTrue();
        assertThat(result.executable()).isTrue();
    }

    @Test
    void validatesRequiredAndOptionalDependencyContracts() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("asset_query")).thenReturn(true);
        when(toolRegistry.hasTool("template_query")).thenReturn(true);
        when(toolRegistry.hasTool("execute_tool")).thenReturn(true);
        when(toolRegistry.getToolMetadata("asset_query"))
            .thenReturn(ToolMetadata.builder().id("asset_query").riskLevel("low").build());
        when(toolRegistry.getToolMetadata("template_query"))
            .thenReturn(ToolMetadata.builder().id("template_query").riskLevel("low").build());
        when(toolRegistry.getToolMetadata("execute_tool"))
            .thenReturn(ToolMetadata.builder().id("execute_tool").riskLevel("low").build());

        InterpretationPlan valid = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("tool_chain", "Execute governed workflow", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", "asset_query", Map.of("query", "db"), List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool", "template_query", Map.of("query", "metadata"), List.of(1), null, null),
                    new InterpretationPlan.Step(3, "mcp_tool", "execute_tool", Map.of("template", "T1"), List.of(2), null, null),
                    finalStep(4, List.of(3))
                ),
                List.of(),
                List.of(
                    new InterpretationPlan.DependencyContract(1, 2, true, null, "template discovery requires asset context", "stop"),
                    new InterpretationPlan.DependencyContract(1, 3, false, "only when execution needs refreshed asset context", "optional context refresh", "skip")
                ),
                List.of(),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(4, false, List.of("asset_query", "template_query", "execute_tool"), List.of(), 30000),
            review(true)
        );

        assertThat(validator.validate(valid, toolRegistry, Set.of("asset_query", "template_query", "execute_tool")).valid())
            .isTrue();

        InterpretationPlan invalid = new InterpretationPlan(
            valid.version(),
            valid.intent(),
            valid.context(),
            new InterpretationPlan.Plan(
                valid.steps(),
                List.of(),
                List.of(
                    new InterpretationPlan.DependencyContract(1, 3, true, null, "required but missing from depends_on", "stop"),
                    new InterpretationPlan.DependencyContract(2, 3, false, null, null, "skip")
                ),
                List.of(),
                null
            ),
            valid.executionPolicy(),
            valid.review()
        );

        InterpretationPlanValidator.ValidationResult result =
            validator.validate(invalid, toolRegistry, Set.of("asset_query", "template_query", "execute_tool"));

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Required dependency contract must also appear in target depends_on"))
            .anyMatch(message -> message.contains("Optional dependency contract requires condition or reason"));
    }

    @Test
    void rejectsRawSqlNestedInsideSqlTemplateParameters() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_sql_query_execute")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_sql_query_execute"))
            .thenReturn(executionMetadata("mcp_chatchat_mcp_server_sql_query_execute", "mcp.sql-template.v1"));

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "Analyze table metadata", "low"),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(
                    1,
                    "mcp_tool",
                    "mcp_chatchat_mcp_server_sql_query_execute",
                    Map.of(
                        "templateId", "MYSQL_INNODB_TRX",
                        "parameters", Map.of("sql", "SHOW CREATE TABLE rdsm_ad.t_ad_dict_entr_supn")
                    ),
                    List.of(),
                    null,
                    null
                ),
                finalStep(2, List.of(1))
            )),
            new InterpretationPlan.ExecutionPolicy(
                3,
                false,
                List.of("mcp_chatchat_mcp_server_sql_query_execute"),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("mcp_chatchat_mcp_server_sql_query_execute")
        );

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Raw execution fields are not template parameters"));
    }


    @Test
    void rejectsAssetNameSchemaBindingForSqlExecute() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_sql_datasource_asset_query")).thenReturn(true);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_sql_query_execute")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_sql_datasource_asset_query"))
            .thenReturn(workflowMetadata("mcp_chatchat_mcp_server_sql_datasource_asset_query",
                ToolWorkflowRole.ASSET_DISCOVERY, "mcp.sql-template.v1"));
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_sql_query_execute"))
            .thenReturn(workflowMetadata("mcp_chatchat_mcp_server_sql_query_execute",
                ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.sql-template.v1"));

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "Analyze table metadata", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(
                        1,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_sql_datasource_asset_query",
                        Map.of("filters", Map.of("assetName", "test_db_248"), "trace", Map.of("plannerVersion", "v1")),
                        List.of(),
                        null,
                        null
                    ),
                    new InterpretationPlan.Step(
                        2,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_sql_query_execute",
                        Map.of(
                            "templateId", "MYSQL_TABLE_METADATA",
                            "parameters", Map.of("tableName", "lbappdeploydetail")
                        ),
                        List.of(1),
                        null,
                        null
                    ),
                    finalStep(3, List.of(2))
                ),
                List.of(),
                List.of(new InterpretationPlan.Binding(
                    1,
                    "$.assets[0].asset.name",
                    2,
                    "parameters.schemaName",
                    "jsonpath",
                    false
                )),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                4,
                false,
                List.of(
                    "mcp_chatchat_mcp_server_sql_datasource_asset_query",
                    "mcp_chatchat_mcp_server_sql_query_execute"
                ),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of(
                "mcp_chatchat_mcp_server_sql_datasource_asset_query",
                "mcp_chatchat_mcp_server_sql_query_execute"
            )
        );

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Asset identity cannot be bound"));
    }

    @Test
    void rejectsSchemaToParametersBindingAndNonCanonicalAssetNamePath() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String toolName : List.of(
            "mcp_chatchat_mcp_server_database_asset_search",
            "mcp_chatchat_mcp_server_database_ops_template_search",
            "mcp_chatchat_mcp_server_sql_query_execute"
        )) {
            when(toolRegistry.hasTool(toolName)).thenReturn(true);
            ToolWorkflowRole role = toolName.contains("asset_search") ? ToolWorkflowRole.ASSET_DISCOVERY
                : toolName.contains("template_search") ? ToolWorkflowRole.TEMPLATE_DISCOVERY
                : ToolWorkflowRole.TEMPLATE_EXECUTION;
            when(toolRegistry.getToolMetadata(toolName)).thenReturn(
                workflowMetadata(toolName, role, "mcp.sql-template.v1"));
        }
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "Analyze Oracle tablespace usage", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool",
                        "mcp_chatchat_mcp_server_database_asset_search",
                        Map.of("filters", Map.of("assetName", "risk-oracle", "env", "DEV")),
                        List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool",
                        "mcp_chatchat_mcp_server_database_ops_template_search",
                        Map.of("filters", Map.of("intent", "tablespace usage")),
                        List.of(1), null, null),
                    new InterpretationPlan.Step(3, "mcp_tool",
                        "mcp_chatchat_mcp_server_sql_query_execute",
                        Map.of(
                            "templateId", "",
                            "parameters", Map.of(),
                            "executionContext", Map.of("assetName", "", "env", "DEV")
                        ),
                        List.of(1, 2), null, null),
                    finalStep(4, List.of(3))
                ),
                List.of(),
                List.of(
                    new InterpretationPlan.Binding(1, "$.assets[0].assetName", 3,
                        "executionContext.assetName", "jsonpath", true),
                    new InterpretationPlan.Binding(2, "$.templates[0].templateId", 3,
                        "templateId", "jsonpath", true),
                    new InterpretationPlan.Binding(2, "$.templates[0].parameterSchema", 3,
                        "parameters", "jsonpath", false)
                ),
                new InterpretationPlan.Stability(List.of(1, 2, 3), List.of(), true, List.of())
            ),
            new InterpretationPlan.ExecutionPolicy(
                5, false,
                List.of(
                    "mcp_chatchat_mcp_server_database_asset_search",
                    "mcp_chatchat_mcp_server_database_ops_template_search",
                    "mcp_chatchat_mcp_server_sql_query_execute"
                ),
                List.of(), 30000
            ),
            review(false)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of(
                "mcp_chatchat_mcp_server_database_asset_search",
                "mcp_chatchat_mcp_server_database_ops_template_search",
                "mcp_chatchat_mcp_server_sql_query_execute"
            )
        );

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("must use the canonical asset discovery path"))
            .anyMatch(message -> message.contains("read-only discovery metadata"))
            .anyMatch(message -> message.contains("must have a matching edge_contract"));
    }

    @Test
    void acceptsCanonicalAssetNameAndConcreteEmptyParametersContract() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String toolName : List.of(
            "mcp_chatchat_mcp_server_database_asset_search",
            "mcp_chatchat_mcp_server_database_ops_template_search",
            "mcp_chatchat_mcp_server_sql_query_execute"
        )) {
            when(toolRegistry.hasTool(toolName)).thenReturn(true);
            when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
                .id(toolName).riskLevel("low").build());
        }
        InterpretationPlan plan = new InterpretationPlan(
            "1.0", new InterpretationPlan.Intent("data_query", "Analyze Oracle tablespace usage", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool",
                        "mcp_chatchat_mcp_server_database_asset_search",
                        Map.of("filters", Map.of("assetName", "risk-oracle", "env", "DEV")),
                        List.of(), null, null),
                    new InterpretationPlan.Step(2, "mcp_tool",
                        "mcp_chatchat_mcp_server_database_ops_template_search",
                        Map.of("filters", Map.of("intent", "tablespace usage")),
                        List.of(1), null, null),
                    new InterpretationPlan.Step(3, "mcp_tool",
                        "mcp_chatchat_mcp_server_sql_query_execute",
                        Map.of("templateId", "", "parameters", Map.of(),
                            "executionContext", Map.of("assetName", "", "env", "DEV")),
                        List.of(1, 2), null, null),
                    finalStep(4, List.of(3))
                ),
                List.of(
                    new InterpretationPlan.EdgeContract(1, 3, "$.assets[0].asset.name", "string", true),
                    new InterpretationPlan.EdgeContract(2, 3, "$.templates[0].templateId", "string", true)
                ),
                List.of(
                    new InterpretationPlan.Binding(1, "$.assets[0].asset.name", 3,
                        "executionContext.assetName", "jsonpath", true),
                    new InterpretationPlan.Binding(2, "$.templates[0].templateId", 3,
                        "templateId", "jsonpath", true)
                ),
                new InterpretationPlan.Stability(List.of(1, 2, 3), List.of(), true, List.of())
            ),
            new InterpretationPlan.ExecutionPolicy(5, false,
                List.of(
                    "mcp_chatchat_mcp_server_database_asset_search",
                    "mcp_chatchat_mcp_server_database_ops_template_search",
                    "mcp_chatchat_mcp_server_sql_query_execute"
                ), List.of(), 30000),
            review(false)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, toolRegistry,
            Set.of(
                "mcp_chatchat_mcp_server_database_asset_search",
                "mcp_chatchat_mcp_server_database_ops_template_search",
                "mcp_chatchat_mcp_server_sql_query_execute"
            )
        );

        assertThat(result.valid()).isTrue();
    }

    @Test
    void rejectsSqlExecuteWithoutAnyExecutionContextSource() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_sql_query_execute")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_sql_query_execute"))
            .thenReturn(executionMetadata("mcp_chatchat_mcp_server_sql_query_execute", "mcp.sql-template.v1"));

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "Analyze table metadata", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(
                        1,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_sql_query_execute",
                        Map.of(
                            "templateId", "MYSQL_TABLE_METADATA",
                            "parameters", Map.of("tableName", "lbappdeploydetail")
                        ),
                        List.of(),
                        null,
                        null
                    ),
                    finalStep(2, List.of(1))
                ),
                List.of(),
                List.of(),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                3,
                false,
                List.of("mcp_chatchat_mcp_server_sql_query_execute"),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("mcp_chatchat_mcp_server_sql_query_execute")
        );

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Template executor requires logical executionContext"));
    }

    @Test
    void allowsAssetBackedBusinessTemplateBridgeWithoutDatasourceExecutionContext() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_api_asset_query")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_api_asset_query"))
            .thenReturn(workflowMetadata("mcp_chatchat_mcp_server_api_asset_query",
                ToolWorkflowRole.ASSET_DISCOVERY, "mcp.api-template.v1"));
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_database_query_template_query")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_database_query_template_query"))
            .thenReturn(workflowMetadata("mcp_chatchat_mcp_server_database_query_template_query",
                ToolWorkflowRole.TEMPLATE_DISCOVERY, "mcp.sql-template.v1"));
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_sql_query_execute")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_sql_query_execute"))
            .thenReturn(workflowMetadata("mcp_chatchat_mcp_server_sql_query_execute",
                ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.sql-template.v1"));

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "分析行情数据发生较大波动时异常提醒数据", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(
                        1,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_api_asset_query",
                        Map.of("query", "market anomaly alert"),
                        List.of(),
                        null,
                        null
                    ),
                    new InterpretationPlan.Step(
                        2,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_database_query_template_query",
                        Map.of("filters", Map.of("intent", "行情数据大幅波动时异常提醒")),
                        List.of(1),
                        null,
                        null
                    ),
                    new InterpretationPlan.Step(
                        3,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_sql_query_execute",
                        Map.of("parameters", Map.of("etl_date", "20260601")),
                        List.of(2),
                        null,
                        null
                    ),
                    finalStep(4, List.of(3))
                ),
                List.of(),
                List.of(new InterpretationPlan.Binding(
                    2, "$.templates[0].templateId", 3, "$.templateId", "jsonpath", true)),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                4,
                false,
                List.of("mcp_chatchat_mcp_server_api_asset_query",
                    "mcp_chatchat_mcp_server_database_query_template_query",
                    "mcp_chatchat_mcp_server_sql_query_execute"),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("mcp_chatchat_mcp_server_api_asset_query",
                "mcp_chatchat_mcp_server_database_query_template_query",
                "mcp_chatchat_mcp_server_sql_query_execute")
        );

        assertThat(result.valid()).isTrue();
    }

    @Test
    void allowsDatabaseOpsTemplateBridgeToResolveAssetContextAtRuntime() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String toolName : List.of(
            "mcp_chatchat_mcp_server_database_asset_search",
            "mcp_chatchat_mcp_server_database_ops_template_search",
            "mcp_chatchat_mcp_server_sql_query_execute")) {
            when(toolRegistry.hasTool(toolName)).thenReturn(true);
            ToolWorkflowRole role = toolName.contains("asset_search") ? ToolWorkflowRole.ASSET_DISCOVERY
                : toolName.contains("template_search") ? ToolWorkflowRole.TEMPLATE_DISCOVERY
                : ToolWorkflowRole.TEMPLATE_EXECUTION;
            when(toolRegistry.getToolMetadata(toolName)).thenReturn(
                workflowMetadata(toolName, role, "mcp.sql-template.v1"));
        }

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("tool_chain", "Analyze DEV Oracle health", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(
                        1, "mcp_tool", "mcp_chatchat_mcp_server_database_asset_search",
                        Map.of("filters", Map.of("env", "DEV")), List.of(), null, null),
                    new InterpretationPlan.Step(
                        2, "mcp_tool", "mcp_chatchat_mcp_server_database_ops_template_search",
                        Map.of("filters", Map.of("env", "DEV")), List.of(1), null, null),
                    new InterpretationPlan.Step(
                        3, "mcp_tool", "mcp_chatchat_mcp_server_sql_query_execute",
                        Map.of("parameters", Map.of(), "executionContext", Map.of("env", "DEV")),
                        List.of(2), null, null),
                    finalStep(4, List.of(3))
                ),
                List.of(),
                List.of(new InterpretationPlan.Binding(
                    2, "$.templates[0].templateId", 3, "$.templateId", "jsonpath", true)),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                4, false,
                List.of(
                    "mcp_chatchat_mcp_server_database_asset_search",
                    "mcp_chatchat_mcp_server_database_ops_template_search",
                    "mcp_chatchat_mcp_server_sql_query_execute"),
                List.of(), 30000),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan, toolRegistry,
            Set.of(
                "mcp_chatchat_mcp_server_database_asset_search",
                "mcp_chatchat_mcp_server_database_ops_template_search",
                "mcp_chatchat_mcp_server_sql_query_execute")
        );

        assertThat(result.valid()).isTrue();
    }

    @Test
    void rejectsTableMetadataTemplateWithEmptyParameters() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_sql_query_execute")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_sql_query_execute"))
            .thenReturn(executionMetadata("mcp_chatchat_mcp_server_sql_query_execute", "mcp.sql-template.v1"));

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "Analyze table metadata", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(
                        1,
                        "reasoning",
                        "",
                        Map.of("tableName", "lbappdeploydetail"),
                        List.of(),
                        null,
                        null
                    ),
                    new InterpretationPlan.Step(
                        2,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_sql_query_execute",
                        Map.of(
                            "templateId", "MYSQL_TABLE_METADATA",
                            "executionContext", Map.of("assetName", "248-test-db", "env", "DEV"),
                            "parameters", Map.of()
                        ),
                        List.of(),
                        null,
                        null
                    ),
                    finalStep(2, List.of(1))
                ),
                List.of(),
                List.of(),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                2,
                false,
                List.of("mcp_chatchat_mcp_server_sql_query_execute"),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("mcp_chatchat_mcp_server_sql_query_execute")
        );

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("requires parameters.tableName"));
    }

    @Test
    void allowsTableMetadataTemplateWhenTableNameBindingExists() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_sql_query_execute")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_sql_query_execute"))
            .thenReturn(executionMetadata("mcp_chatchat_mcp_server_sql_query_execute", "mcp.sql-template.v1"));

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "Analyze table metadata", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(
                        1,
                        "reasoning",
                        "",
                        Map.of("tableName", "lbappdeploydetail"),
                        List.of(),
                        null,
                        null
                    ),
                    new InterpretationPlan.Step(
                        2,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_sql_query_execute",
                        Map.of(
                            "templateId", "MYSQL_TABLE_METADATA",
                            "executionContext", Map.of("assetName", "248-test-db", "env", "DEV"),
                            "parameters", Map.of()
                        ),
                        List.of(1),
                        null,
                        null
                    ),
                    finalStep(3, List.of(2))
                ),
                List.of(),
                List.of(new InterpretationPlan.Binding(
                    1,
                    "$.tableName",
                    2,
                    "parameters.tableName",
                    "jsonpath",
                    true
                )),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                3,
                false,
                List.of("mcp_chatchat_mcp_server_sql_query_execute"),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("mcp_chatchat_mcp_server_sql_query_execute")
        );

        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .noneMatch(message -> message.contains("requires parameters.tableName"));
    }

    @Test
    void rejectsHttpTemplateExecutionWithRawRequestFields() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_http_request_execute")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_http_request_execute"))
            .thenReturn(executionMetadata("mcp_chatchat_mcp_server_http_request_execute", "mcp.http-template.v1"));

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("http_request", "Call governed HTTP endpoint", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(
                        1,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_http_request_execute",
                        Map.of(
                            "template", "SERVICE_HEALTH",
                            "executionContext", Map.of("assetName", "service-api", "env", "DEV"),
                            "parameters", Map.of("serviceId", "demo", "url", "https://example.invalid/health"),
                            "body", Map.of("unsafe", true)
                        ),
                        List.of(),
                        null,
                        null
                    ),
                    finalStep(2, List.of(1))
                ),
                List.of(),
                List.of(),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                2,
                false,
                List.of("mcp_chatchat_mcp_server_http_request_execute"),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("mcp_chatchat_mcp_server_http_request_execute")
        );

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Raw request fields are not template parameters")
                || message.contains("HTTP template execution must use a returned template id"));
    }

    @Test
    void rejectsSshTemplateExecutionWithRawCommandFields() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_linux_command_execute")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_linux_command_execute"))
            .thenReturn(executionMetadata("mcp_chatchat_mcp_server_linux_command_execute", "mcp.ssh-template.v1"));

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("ssh_command", "Inspect host", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(
                        1,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_linux_command_execute",
                        Map.of(
                            "template", "CHECK_DISK",
                            "executionContext", Map.of("assetName", "app-host", "env", "DEV"),
                            "parameters", Map.of("path", "/data", "command", "rm -rf /tmp/x"),
                            "host", "192.168.1.10"
                        ),
                        List.of(),
                        null,
                        null
                    ),
                    finalStep(2, List.of(1))
                ),
                List.of(),
                List.of(),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                2,
                false,
                List.of("mcp_chatchat_mcp_server_linux_command_execute"),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("mcp_chatchat_mcp_server_linux_command_execute")
        );

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Raw command or target fields are not template parameters")
                || message.contains("SSH template execution must use a returned template id"));
    }

    @Test
    void rejectsSqlExecuteWithOnlyInlineJsonPathExecutionContext() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("mcp_chatchat_mcp_server_sql_query_execute")).thenReturn(true);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_sql_query_execute"))
            .thenReturn(executionMetadata("mcp_chatchat_mcp_server_sql_query_execute", "mcp.sql-template.v1"));

        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("data_query", "Analyze table metadata", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(
                        1,
                        "mcp_tool",
                        "mcp_chatchat_mcp_server_sql_query_execute",
                        Map.of(
                            "templateId", "MYSQL_TABLE_METADATA",
                            "executionContext", Map.of(
                                "assetName", "$.assets[0].asset.name",
                                "env", "$.assets[0].asset.environment"
                            ),
                            "parameters", Map.of("tableName", "lbappdeploydetail")
                        ),
                        List.of(),
                        null,
                        null
                    ),
                    finalStep(2, List.of(1))
                ),
                List.of(),
                List.of(),
                null
            ),
            new InterpretationPlan.ExecutionPolicy(
                2,
                false,
                List.of("mcp_chatchat_mcp_server_sql_query_execute"),
                List.of(),
                30000
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(
            plan,
            toolRegistry,
            Set.of("mcp_chatchat_mcp_server_sql_query_execute")
        );

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("Template executor requires logical executionContext"));
    }

    @Test
    void deserializesSnakeCaseJsonPlan() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();

        InterpretationPlan plan = objectMapper.readValue("""
            {
              "version": "1.0",
              "intent": {"type": "document_retrieval", "goal": "Find evidence", "risk_level": "low"},
              "context": {"key_facts": [], "constraints": []},
              "plan": {
                "steps": [
                  {"id": 1, "action_type": "final_answer", "tool_name": "", "input": {"answer": "done"}, "depends_on": []}
                ]
              },
              "review": {
                "self_check": {"completeness_score": 0.9, "hallucination_risk": 0.1, "tool_sufficiency": true, "missing_steps": []}
              }
            }
            """, InterpretationPlan.class);

        assertThat(plan.intent().riskLevel()).isEqualTo("low");
        assertThat(plan.steps()).singleElement()
            .satisfies(step -> {
                assertThat(step.actionType()).isEqualTo("final_answer");
                assertThat(step.input()).containsEntry("answer", "done");
            });
        assertThat(InterpretationPlanJsonSchema.SCHEMA).contains(
            "final_answer", "deny_tool", "self_check", "evidence_requirement",
            "REQUIRED", "IMPORTANT", "OPTIONAL");
    }

    @Test
    void validatesPolicyBoundsAndStabilityReferences() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.hasTool("document_search")).thenReturn(true);
        InterpretationPlan plan = new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("document_retrieval", "Find evidence", "low"),
            context(),
            new InterpretationPlan.Plan(
                List.of(
                    new InterpretationPlan.Step(1, "mcp_tool", "document_search", Map.of("query", "x"), List.of(), null, null),
                    finalStep(2, List.of(1))
                ),
                List.of(),
                new InterpretationPlan.Stability(List.of(99), List.of("document_search"), false, List.of("unknown_action"))
            ),
            new InterpretationPlan.ExecutionPolicy(
                3,
                false,
                List.of("document_search"),
                List.of(),
                30000,
                -1,
                "unsafe_mode",
                Map.of("document_search", 1.5),
                -1.0,
                0,
                1.2
            ),
            review(true)
        );

        InterpretationPlanValidator.ValidationResult result = validator.validate(plan, toolRegistry);

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(InterpretationPlanValidator.ValidationIssue::message)
            .anyMatch(message -> message.contains("max_rewrite_times"))
            .anyMatch(message -> message.contains("fallback_mode"))
            .anyMatch(message -> message.contains("cost_budget"))
            .anyMatch(message -> message.contains("latency_budget_ms"))
            .anyMatch(message -> message.contains("accuracy_vs_speed"))
            .anyMatch(message -> message.contains("tool priority"))
            .anyMatch(message -> message.contains("Stable node does not exist"))
            .anyMatch(message -> message.contains("Unsupported mutable action_type"));
    }

    @Test
    void pythonParametersRequireCompatibleDiscoveryAndRejectSourceOrMalformedArguments() {
        String discovery = "mcp_python_discovery";
        String executor = "mcp_python_executor";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.hasTool(discovery)).thenReturn(true);
        when(registry.hasTool(executor)).thenReturn(true);
        when(registry.getToolMetadata(executor)).thenReturn(ToolMetadata.builder().id(executor).riskLevel("low")
            .parameters(List.of(requiredParameter("templateId", "string"), requiredParameter("parameters", "object")))
            .metadata(Map.of("argumentBindingPolicy", bindingPolicy(), ToolWorkflowContract.METADATA_KEY,
                ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.python-template.v1", "parameters")))
            .build());
        for (String discoveryProtocol : List.of("mcp.python-template.v1", "mcp.http-template.v1")) {
            when(registry.getToolMetadata(discovery)).thenReturn(workflowMetadata(discovery,
                ToolWorkflowRole.TEMPLATE_DISCOVERY, discoveryProtocol));
            for (Map<String, Object> input : List.of(Map.<String, Object>of("parameters", Map.of()),
                    Map.<String, Object>of("parameters", List.of("wrong-type")),
                    Map.<String, Object>of("parameters", Map.of("sourceCode", "print(1)")))) {
                InterpretationPlan plan = new InterpretationPlan("1.0",
                    new InterpretationPlan.Intent("data_analysis", "Analyze actual rows", "low"), context(),
                    new InterpretationPlan.Plan(List.of(
                        new InterpretationPlan.Step(1, "mcp_tool", discovery, Map.of(), List.of(), null, null),
                        new InterpretationPlan.Step(2, "mcp_tool", executor, input, List.of(1), null, null),
                        finalStep(3, List.of(2))), List.of(),
                        List.of(new InterpretationPlan.Binding(1, "$.templates[0].templateId", 2, "templateId", "jsonpath", true)), null),
                    new InterpretationPlan.ExecutionPolicy(3, false, List.of(discovery, executor), List.of(), 30000), review(true));
                var result = validator.validate(plan, registry, Set.of(discovery, executor));
                assertThat(result.valid()).as("%s %s: %s", discoveryProtocol, input, result.issues())
                    .isEqualTo(discoveryProtocol.equals("mcp.python-template.v1") && input.get("parameters").equals(Map.of()));
            }
        }
    }

    private InterpretationPlan validPlan(String riskLevel, List<String> allowTools, List<String> denyTools) {
        return new InterpretationPlan(
            "1.0",
            new InterpretationPlan.Intent("document_retrieval", "Answer from internal docs", riskLevel),
            context(),
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", "document_search", Map.of("query", "internal definition"), List.of(), null, null),
                finalStep(2, List.of(1))
            )),
            new InterpretationPlan.ExecutionPolicy(5, false, allowTools, denyTools, 30000),
            review(true)
        );
    }

    private ToolParameter requiredParameter(String name, String type) {
        return ToolParameter.builder()
            .name(name)
            .type(type)
            .required(true)
            .build();
    }

    private ToolMetadata workflowMetadata(String toolName,
                                          ToolWorkflowRole role,
                                          String protocolFamily) {
        return ToolMetadata.builder()
            .id(toolName)
            .riskLevel("low")
            .metadata(Map.of(
                "argumentBindingPolicy", bindingPolicy(),
                ToolWorkflowContract.METADATA_KEY,
                ToolWorkflowContract.declaration(role, protocolFamily, "parameters")))
            .build();
    }

    private ToolMetadata executionMetadata(String toolName, String protocolFamily) {
        return workflowMetadata(toolName, ToolWorkflowRole.TEMPLATE_EXECUTION, protocolFamily);
    }

    private Map<String, Object> bindingPolicy() {
        return Map.ofEntries(
            Map.entry("logicalContextKeys", List.of("env")),
            Map.entry("concreteTargetFields", List.of("hostId")),
            Map.entry("rawExecutionFields", List.of("command")),
            Map.entry("targetKindFields", List.of("targetKind")),
            Map.entry("filterProtocolFields", List.of("trace")),
            Map.entry("filterFieldAliases", Map.of("environment", "env")),
            Map.entry("logicalFilterFields", List.of("env")),
            Map.entry("identityField", "assetName"),
            Map.entry("semanticField", "intent"),
            Map.entry("requiredParametersByTemplateSuffix", Map.of("_TABLE_METADATA", List.of("tableName"))),
            Map.entry("assetIdentityForbiddenParameterFields", List.of("parameters.schemaName")),
            Map.entry("requiredExecutionContextFields", Map.of("SQL_EXECUTION", List.of("assetName", "env"))),
            Map.entry("runtimeOwnedExecutionInputsByProtocol", Map.of(
                "mcp.sql-template.v1", List.of("parameters", "params", "arguments", "executionContext", "mcpExecutionContext"),
                "mcp.ssh-template.v1", List.of("parameters", "params", "arguments", "executionContext", "mcpExecutionContext"),
                "mcp.http-template.v1", List.of("parameters", "params", "arguments"),
                "mcp.api-template.v1", List.of("parameters", "params", "arguments"),
                "mcp.python-template.v1", List.of("parameters"))),
            Map.entry("executionProtocolBindings", Map.of("mcp.sql-template.v1", "SQL_EXECUTION",
                "mcp.http-template.v1", "HTTP_EXECUTION", "mcp.api-template.v1", "HTTP_EXECUTION",
                "mcp.ssh-template.v1", "SHELL_EXECUTION", "mcp.python-template.v1", "PARAMETER_EXECUTION")),
            Map.entry("executionValidationFields", Map.of(
                "PARAMETER_EXECUTION", List.of("code", "sourcecode", "script", "assetid"),
                "SQL_EXECUTION", List.of("sql", "rawsql", "raw_sql", "statement", "query"),
                "HTTP_EXECUTION", List.of("url", "uri", "method", "headers", "body", "bodytemplate",
                    "body_template", "endpointid", "endpoint_id", "host", "hostname", "ip", "ipaddress",
                    "ip_address", "address"),
                "SHELL_EXECUTION", List.of("command", "rawcommand", "raw_command", "shell", "script",
                    "hostid", "host_id", "host", "hostname", "ip", "ipaddress", "ip_address", "address"))));
    }

    private InterpretationPlan.Context context() {
        return new InterpretationPlan.Context(List.of(), List.of(), List.of(), List.of("Use registered MCP tools only"));
    }

    private InterpretationPlan.Step finalStep(int id, List<Integer> dependsOn) {
        return new InterpretationPlan.Step(id, "final_answer", "", Map.of("answer", "done"), dependsOn, null, null);
    }

    private InterpretationPlan.Review review(boolean toolSufficiency) {
        return new InterpretationPlan.Review(
            new InterpretationPlan.SelfCheck(0.9, 0.1, toolSufficiency, List.of()),
            List.of()
        );
    }
}
