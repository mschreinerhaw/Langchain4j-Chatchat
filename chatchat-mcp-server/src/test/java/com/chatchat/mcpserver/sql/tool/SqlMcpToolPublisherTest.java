package com.chatchat.mcpserver.sql.tool;

import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import com.chatchat.mcpserver.sql.metadata.SqlMetadataSearchService;
import com.chatchat.mcpserver.sql.execution.SqlQueryExecuteService;
import com.chatchat.mcpserver.sql.execution.SqlScriptExecuteService;
import com.chatchat.mcpserver.sql.execution.SqlScriptResult;
import com.chatchat.mcpserver.sql.template.SqlTemplateService;

import com.chatchat.common.tool.ToolOutput;
import com.chatchat.mcpserver.config.ChatChatMcpServerProperties;
import com.chatchat.mcpserver.database.definition.DatabaseQueryConfig;
import com.chatchat.mcpserver.database.definition.DatabaseQueryConfigService;
import com.chatchat.mcpserver.database.execution.DatabaseQueryInvokeService;
import com.chatchat.mcpserver.routing.asset.AssetMetadataFactory;
import com.chatchat.mcpserver.routing.target.ExecutionTargetRouter;
import com.chatchat.mcpserver.routing.target.TargetKindRegistry;
import com.chatchat.mcpserver.ops.discovery.CommandTemplateDiscoveryService;
import com.chatchat.mcpserver.templatepublication.publisher.TemplateQueryMcpToolPublisher;
import com.chatchat.mcpserver.tool.AgentRuntimeGovernanceFactory;
import com.chatchat.mcpserver.tool.McpToolConcurrencyManager;
import com.chatchat.mcpserver.tool.StandardToolExecutionResultFactory;
import com.chatchat.tools.builtin.DatabaseToolProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SqlMcpToolPublisherTest {
    @Test
    @SuppressWarnings("unchecked")
    void v2DiscoveryUsesAuthenticatedWorkflowWithoutLegacyTopFiveClampOrSqlExecutor() throws Exception {
        var execute = mock(SqlQueryExecuteService.class);
        var discovery = mock(com.chatchat.mcpserver.sql.metadata.SqlMetadataDiscoveryService.class);
        org.mockito.Mockito.doCallRealMethod().when(discovery).validate(org.mockito.ArgumentMatchers.anyMap());
        when(discovery.discover(org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.any())).thenReturn(
            Map.of("contractVersion", "sql-studio.metadata.v2", "status", "SUCCEEDED", "doesNotExecuteSql", true,
                "totalMatched", 503, "hasMore", true, "pageSize", 100));
        var publisher = new SqlMcpToolPublisher(mcpSyncServer, datasourceConfigService, sqlTemplateService, execute,
            scriptExecuteService, metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService,
            executionTargetRouter, assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()), new ChatChatMcpServerProperties(), new ObjectMapper());
        authorizeMetadata(publisher);
        publisher.configureMetadataDiscoveryWorkflow(new com.chatchat.mcpserver.sql.metadata.SqlMetadataDiscoveryWorkflow(discovery));
        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeMetadataSearch", Map.class, String.class, boolean.class);
        method.setAccessible(true);
        Map<String, Object> args = Map.of("contractVersion", "sql-studio.metadata.v2", "operation", "SEARCH", "assetId", "asset", "pageSize", 100);
        var envelope = new com.chatchat.common.mcp.service.McpServiceCall(null, "request", "service", "sql_schema_context_query", args,
            Map.of("tenantId", "tenant", "userId", "user"), 0);
        try (var context = com.chatchat.mcpserver.mcp.McpInvocationContext.openCall(envelope)) {
            var enriched = new java.util.LinkedHashMap<>(args);
            enriched.put("requestId", envelope.requestId()); // Dynamic registry mirror transport envelope.
            com.chatchat.mcpserver.mcp.McpInvocationArguments.enrich(SqlMcpToolPublisher.SQL_METADATA_BRIDGE_TOOL, enriched, Map.of());
            var result = (McpSchema.CallToolResult) method.invoke(publisher, enriched, SqlMcpToolPublisher.SQL_METADATA_BRIDGE_TOOL, true);
            assertThat((Map<String, Object>) result.structuredContent()).containsEntry("totalMatched", 503).containsEntry("pageSize", 100);
            assertThat(result.structuredContent().toString()).contains("SQL_METADATA_DISCOVERY", "requestId=request");
            var forged = new java.util.LinkedHashMap<>(enriched); forged.put("userId", "another-user");
            assertThatThrownBy(() -> method.invoke(publisher, forged, SqlMcpToolPublisher.SQL_METADATA_BRIDGE_TOOL, true))
                .hasRootCauseMessage("Unsupported metadata argument");
            var execution = new java.util.LinkedHashMap<>(enriched); execution.put("sql", "SELECT 1");
            assertThatThrownBy(() -> method.invoke(publisher, execution, SqlMcpToolPublisher.SQL_METADATA_BRIDGE_TOOL, true))
                .hasRootCauseMessage("Unsupported metadata argument");
        }
        verify(discovery).discover(org.mockito.ArgumentMatchers.eq(args), org.mockito.ArgumentMatchers.any());
        verifyNoInteractions(execute, scriptExecuteService, metadataSearchService, executionTargetRouter);
    }
    private void authorizeMetadata(SqlMcpToolPublisher publisher) {
        var authorization = mock(com.chatchat.mcpserver.authorization.McpAuthorizationService.class);
        when(authorization.authorizedAssetDomains(org.mockito.ArgumentMatchers.anyString())).thenReturn(domain -> true);
        publisher.configureMetadataAuthorization(authorization);
    }

    private final McpSyncServer mcpSyncServer = mock(McpSyncServer.class);
    private final SqlDatasourceConfigService datasourceConfigService = mock(SqlDatasourceConfigService.class);
    private final SqlTemplateService sqlTemplateService = mock(SqlTemplateService.class);
    private final SqlScriptExecuteService scriptExecuteService = mock(SqlScriptExecuteService.class);
    private final SqlMetadataSearchService metadataSearchService = mock(SqlMetadataSearchService.class);
    private final DatabaseQueryConfigService databaseQueryConfigService = mock(DatabaseQueryConfigService.class);
    private final DatabaseQueryInvokeService databaseQueryInvokeService = mock(DatabaseQueryInvokeService.class);
    private final ExecutionTargetRouter executionTargetRouter = mock(ExecutionTargetRouter.class);
    private final AssetMetadataFactory assetMetadataFactory = mock(AssetMetadataFactory.class);
    private final AgentRuntimeGovernanceFactory governanceFactory = mock(AgentRuntimeGovernanceFactory.class);
    private final McpToolConcurrencyManager concurrencyManager = mock(McpToolConcurrencyManager.class);

    @Test
    void refreshPublishesOnlyDedicatedSchemaContextBridgeForMetadata() {
        SqlQueryExecuteService executeService = mock(SqlQueryExecuteService.class);
        when(executeService.minRowsLimit()).thenReturn(1);
        when(executeService.maxRowsLimit()).thenReturn(1000);
        McpSchema.Tool retiredScriptTool = mock(McpSchema.Tool.class);
        when(retiredScriptTool.name()).thenReturn("sql_script_execute");
        when(mcpSyncServer.listTools()).thenReturn(List.of(retiredScriptTool));
        when(datasourceConfigService.listAll()).thenReturn(List.of());
        when(datasourceConfigService.listEnabled()).thenReturn(List.of());
        when(databaseQueryConfigService.listEnabled()).thenReturn(List.of());
        when(governanceFactory.toMeta(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyMap(),
            org.mockito.ArgumentMatchers.isNull()
        )).thenReturn(Map.of());

        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, executeService, scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService,
            executionTargetRouter, assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper()
        );

        publisher.refresh();

        ArgumentCaptor<McpServerFeatures.SyncToolSpecification> tools =
            ArgumentCaptor.forClass(McpServerFeatures.SyncToolSpecification.class);
        verify(mcpSyncServer, times(2)).addTool(tools.capture());
        assertThat(tools.getAllValues().stream().map(tool -> tool.tool().name()).toList())
            .containsExactly(
                SqlMcpToolPublisher.SQL_METADATA_BRIDGE_TOOL,
                "sql_query_execute")
            .doesNotContain(SqlMcpToolPublisher.DATA_QUERY_BRIDGE_TOOL, SqlMcpToolPublisher.SQL_METADATA_SEARCH_TOOL, "sql_script_execute");
        verify(mcpSyncServer).removeTool("sql_script_execute");
        assertThat(tools.getAllValues().stream().filter(tool -> tool.tool().name().equals("sql_query_execute"))
            .findFirst().orElseThrow().tool().meta()).containsEntry("templateDiscoveryTool", "database_query_template_query")
            .containsEntry("authorizationScope", Map.of("assetType", "sql_datasource", "capability", "execute", "action", "query"));
        verify(mcpSyncServer).notifyToolsListChanged();
        verify(sqlTemplateService).listEnabled();
    }

    @Test
    @SuppressWarnings("unchecked")
    void schemaContextBridgeNormalizesIntentAndPreservesMetadataResultContract() throws Exception {
        when(metadataSearchService.searchAuthorized(org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.any())).thenReturn(Map.of(
            "schemaVersion", SqlMetadataSearchService.RESULT_SCHEMA_VERSION,
            "count", 0,
            "totalMatched", 0,
            "tableCatalog", List.of(),
            "topTables", List.of(),
            "results", List.of()
        ));
        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, mock(SqlQueryExecuteService.class), scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService, executionTargetRouter,
            assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper());
        Method method = SqlMcpToolPublisher.class.getDeclaredMethod(
            "executeMetadataSearch", Map.class, String.class, boolean.class);
        method.setAccessible(true);

        authorizeMetadata(publisher);
        McpSchema.CallToolResult result = (McpSchema.CallToolResult) method.invoke(publisher,
            Map.of("intent", "find customer order tables", "useCase", "sql_generation"),
            SqlMcpToolPublisher.SQL_METADATA_BRIDGE_TOOL,
            true);

        ArgumentCaptor<Map<String, Object>> arguments = ArgumentCaptor.forClass(Map.class);
        verify(metadataSearchService).searchAuthorized(arguments.capture(), org.mockito.ArgumentMatchers.any());
        assertThat(arguments.getValue())
            .containsEntry("query", "find customer order tables")
            .containsEntry("catalogLimit", SqlMcpToolPublisher.SQL_METADATA_BRIDGE_MAX_TABLES)
            .containsEntry("detailLimit", SqlMcpToolPublisher.SQL_METADATA_BRIDGE_MAX_TABLES)
            .doesNotContainKeys("intent", "useCase");
        assertThat((Map<String, Object>) result.structuredContent())
            .containsEntry("schemaVersion", SqlMetadataSearchService.RESULT_SCHEMA_VERSION)
            .containsEntry("invokedCapability", SqlMcpToolPublisher.SQL_METADATA_SEARCH_TOOL)
            .containsEntry("bridgeTool", SqlMcpToolPublisher.SQL_METADATA_BRIDGE_TOOL)
            .containsEntry("bridgeManaged", true)
            .containsEntry("useCase", "sql_generation")
            .containsEntry("doesNotExecuteSql", true);
    }

    @Test
    void schemaContextBridgeCapsCallerRequestedTableCountsAtTopFive() throws Exception {
        when(metadataSearchService.searchAuthorized(org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.any())).thenReturn(Map.of(
            "schemaVersion", SqlMetadataSearchService.RESULT_SCHEMA_VERSION,
            "count", 0,
            "totalMatched", 0,
            "tableCatalog", List.of(),
            "topTables", List.of(),
            "results", List.of()
        ));
        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, mock(SqlQueryExecuteService.class), scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService, executionTargetRouter,
            assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper());
        Method method = SqlMcpToolPublisher.class.getDeclaredMethod(
            "executeMetadataSearch", Map.class, String.class, boolean.class);
        method.setAccessible(true);

        authorizeMetadata(publisher);
        method.invoke(publisher,
            Map.of("query", "orders", "catalogLimit", 200, "detailLimit", 100, "limit", 500),
            SqlMcpToolPublisher.SQL_METADATA_BRIDGE_TOOL,
            true);

        ArgumentCaptor<Map<String, Object>> arguments = ArgumentCaptor.forClass(Map.class);
        verify(metadataSearchService).searchAuthorized(arguments.capture(), org.mockito.ArgumentMatchers.any());
        assertThat(arguments.getValue())
            .containsEntry("catalogLimit", 5)
            .containsEntry("detailLimit", 5)
            .doesNotContainKey("limit");
    }

    @Test
    void dataQueryBridgeRedirectsLegacyMetadataStageToDedicatedBridge() throws Exception {
        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, mock(SqlQueryExecuteService.class), scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService, executionTargetRouter,
            assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper());
        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeDataQueryBridge", Map.class);
        method.setAccessible(true);

        assertThatThrownBy(() -> method.invoke(publisher, Map.of("stage", "metadata", "query", "orders")))
            .hasRootCauseInstanceOf(IllegalArgumentException.class)
            .hasRootCauseMessage(
                "USE_SQL_SCHEMA_CONTEXT_QUERY: database schema metadata has a dedicated bridge");
        verifyNoInteractions(metadataSearchService);
    }

    @Test
    void dataBridgeReturnsOnlyBusinessTemplatesForModelReview() throws Exception {
        CommandTemplateDiscoveryService discovery = mock(CommandTemplateDiscoveryService.class);
        when(discovery.query(org.mockito.ArgumentMatchers.anyMap())).thenAnswer(invocation -> {
            Map<String, Object> request = invocation.getArgument(0);
            String kind = String.valueOf(request.get("finalDecision"));
            return Map.of("returnedCount", 1, "templates", List.of(Map.of(
                "templateId", kind + "_template", "title", kind)));
        });
        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, mock(SqlQueryExecuteService.class), scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService, executionTargetRouter,
            assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper());
        publisher.configureDataQueryBridge(discovery, new TargetKindRegistry());
        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeDataQueryBridge", Map.class);
        method.setAccessible(true);

        McpSchema.CallToolResult result = (McpSchema.CallToolResult) method.invoke(publisher,
            Map.of("query", "analyze customer trading data"));

        assertThat(result.structuredContent().toString())
            .contains("CANDIDATES_FOUND", "business_database_query_template", "requiresModelReview=true")
            .doesNotContain("database_template");
        verify(discovery).query(org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    void dataBridgeDelegatesCustomQueryThroughBusinessTemplatePublicationPolicy() throws Exception {
        CommandTemplateDiscoveryService discovery = mock(CommandTemplateDiscoveryService.class);
        TemplateQueryMcpToolPublisher dynamic = mock(TemplateQueryMcpToolPublisher.class);
        when(dynamic.queryFromParent(org.mockito.ArgumentMatchers.eq("finance_template_query"),
            org.mockito.ArgumentMatchers.eq(SqlMcpToolPublisher.DATA_QUERY_BRIDGE_TOOL),
            org.mockito.ArgumentMatchers.anyMap())).thenReturn(Map.of(
                "templates", List.of(Map.of("templateId", "finance_summary_v2"))));
        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, mock(SqlQueryExecuteService.class), scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService, executionTargetRouter,
            assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper());
        publisher.configureDataQueryBridge(discovery, new TargetKindRegistry());
        publisher.configureDynamicTemplateQueries(dynamic);
        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeDataQueryBridge", Map.class);
        method.setAccessible(true);

        McpSchema.CallToolResult result = (McpSchema.CallToolResult) method.invoke(publisher, Map.of(
            TemplateQueryMcpToolPublisher.CHILD_TOOL_ARGUMENT, "finance_template_query"));

        assertThat(result.structuredContent().toString())
            .contains("finance_summary_v2", "requiresModelReview=true");
        verify(dynamic).queryFromParent(org.mockito.ArgumentMatchers.eq("finance_template_query"),
            org.mockito.ArgumentMatchers.eq(SqlMcpToolPublisher.DATA_QUERY_BRIDGE_TOOL),
            org.mockito.ArgumentMatchers.anyMap());
        verifyNoInteractions(discovery);
    }

    @Test
    void sqlGatewayRejectsTemplateObjectBeforeLookupOrRouting() throws Exception {
        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, null, scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService,
            executionTargetRouter, assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper()
        );
        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeSqlGateway", Map.class);
        method.setAccessible(true);

        assertThatThrownBy(() -> method.invoke(publisher, Map.of(
            "templateId", Map.of("templateId", "MYSQL_INNODB_STATUS"),
            "parameters", Map.of(),
            "executionContext", Map.of("assetName", "db", "env", "DEV")
        )))
            .hasRootCauseInstanceOf(IllegalArgumentException.class)
            .hasRootCauseMessage("TEMPLATE_ARGUMENT_CONTRACT_FAILED: templateId must be a non-empty scalar string; template objects and arrays are not executable ids");

        verify(databaseQueryConfigService, never()).listEnabled();
        verify(executionTargetRouter, never()).routeSqlQuery(org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    void sqlGatewayRejectsMissingExecutionSourceBeforeDatasourceRouting() throws Exception {
        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, null, scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService,
            executionTargetRouter, assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper()
        );
        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeSqlGateway", Map.class);
        method.setAccessible(true);

        assertThatThrownBy(() -> method.invoke(publisher, Map.of(
            "purpose", "分析融资融券数据",
            "executionContext", Map.of("env", "DEV")
        )))
            .hasRootCauseInstanceOf(IllegalArgumentException.class)
            .hasRootCauseMessage(
                "SQL_EXECUTION_SOURCE_REQUIRED: provide a template/templateId returned by template discovery or an explicit read-only sql/script");

        verify(databaseQueryConfigService, never()).listEnabled();
        verify(executionTargetRouter, never()).routeSqlQuery(org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    void sqlGatewayRejectsConflictingTemplateAndRawSqlBeforeRouting() throws Exception {
        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, null, scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService,
            executionTargetRouter, assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper()
        );
        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeSqlGateway", Map.class);
        method.setAccessible(true);

        assertThatThrownBy(() -> method.invoke(publisher, Map.of(
            "templateId", "query_margin_trade_latest",
            "sql", "select 1",
            "parameters", Map.of(),
            "executionContext", Map.of("assetName", "market-db", "env", "DEV")
        )))
            .hasRootCauseInstanceOf(IllegalArgumentException.class)
            .hasRootCauseMessage(
                "SQL_EXECUTION_SOURCE_CONFLICT: use either template/templateId or sql/script, not both");

        verify(databaseQueryConfigService, never()).listEnabled();
        verify(executionTargetRouter, never()).routeSqlQuery(org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sqlGatewayDelegatesBusinessQueryTemplateToDatabaseQueryExecutor() throws Exception {
        DatabaseQueryConfig config = new DatabaseQueryConfig();
        config.setId("query-1");
        config.setToolName("query_edayQuqtMoni");
        config.setTitle("行情波动提醒");
        config.setInputSchemaJson("""
            {"type":"object","properties":{"limit":{"type":"integer","default":20}},"required":["limit"]}
            """);
        when(databaseQueryConfigService.listEnabled()).thenReturn(List.of(config));
        when(databaseQueryInvokeService.invoke(org.mockito.ArgumentMatchers.eq(config), org.mockito.ArgumentMatchers.anyMap()))
            .thenReturn(ToolOutput.success(Map.of("rows", List.of(Map.of("PD_CODE", "000001")))));

        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer,
            datasourceConfigService,
            sqlTemplateService,
            null,
            scriptExecuteService,
            metadataSearchService,
            databaseQueryConfigService,
            databaseQueryInvokeService,
            executionTargetRouter,
            assetMetadataFactory,
            governanceFactory,
            concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(),
            new ObjectMapper()
        );

        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeSqlGateway", Map.class);
        method.setAccessible(true);
        Object result = method.invoke(publisher, Map.of(
            "templateId", "query_edayQuqtMoni",
            "parameters", Map.of("limit", "10"),
            "executionContext", Map.of("assetName", "达梦测试服务器", "env", "DEV")
        ));

        ArgumentCaptor<Map<String, Object>> argumentsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(databaseQueryInvokeService).invoke(org.mockito.ArgumentMatchers.eq(config), argumentsCaptor.capture());
        verify(executionTargetRouter, never()).routeSqlQuery(org.mockito.ArgumentMatchers.anyMap());
        assertThat(argumentsCaptor.getValue()).containsEntry("limit", 10);
        assertThat(result).isInstanceOf(McpSchema.CallToolResult.class);
        assertThat(((McpSchema.CallToolResult) result).structuredContent().toString())
            .contains("execute.sql-query.v1", "BUSINESS_QUERY", "RESOLVE_BUSINESS_TEMPLATE",
                "resolve.template-parameters.v1", "EXPLICIT_PARAMETERS");
    }

    @Test
    void sqlGatewayRoutesMultiStatementSqlToScriptExecutor() throws Exception {
        when(databaseQueryConfigService.listEnabled()).thenReturn(List.of());
        Map<String, Object> routed = new java.util.LinkedHashMap<>();
        routed.put("datasourceId", "ds-1");
        routed.put("sql", "select 1; select 2");
        routed.put("maxRows", 20);
        when(executionTargetRouter.routeSqlQuery(org.mockito.ArgumentMatchers.anyMap())).thenReturn(routed);
        when(scriptExecuteService.execute(org.mockito.ArgumentMatchers.anyMap()))
            .thenReturn(new SqlScriptResult(
                true,
                "ds-1",
                "db",
                "sql_db",
                "DEV",
                "select 1; select 2",
                5,
                20,
                2,
                List.of(),
                3,
                "analysis",
                "task-1",
                null,
                Map.of()
            ));

        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer,
            datasourceConfigService,
            sqlTemplateService,
            null,
            scriptExecuteService,
            metadataSearchService,
            databaseQueryConfigService,
            databaseQueryInvokeService,
            executionTargetRouter,
            assetMetadataFactory,
            governanceFactory,
            concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(),
            new ObjectMapper()
        );

        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeSqlGateway", Map.class);
        method.setAccessible(true);
        Object result = method.invoke(publisher, Map.of(
            "sql", "select 1; select 2",
            "executionContext", Map.of("assetName", "db", "env", "DEV")
        ));

        ArgumentCaptor<Map<String, Object>> argumentsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(scriptExecuteService).execute(argumentsCaptor.capture());
        assertThat(argumentsCaptor.getValue())
            .containsEntry("script", "select 1; select 2")
            .containsEntry("maxRowsPerStatement", 20);
        assertThat(argumentsCaptor.getValue()).doesNotContainKey("sql");
        assertThat(result).isInstanceOf(McpSchema.CallToolResult.class);
        assertThat(((McpSchema.CallToolResult) result).structuredContent().toString())
            .contains("execute.sql-query.v1", "SQL_SCRIPT", "CLASSIFY_SQL_CARDINALITY");
    }

    @Test
    void sqlGatewayRuntimeLevelUsesTemplateSqlWhenOnlyTemplateIdIsProvided() throws Exception {
        DatabaseQueryConfig config = new DatabaseQueryConfig();
        config.setId("query-1");
        config.setToolName("query_market_overview_kpi_dashboard");
        config.setSqlTemplate("select 1 as total_count; select 2 as detail_count");
        when(databaseQueryConfigService.listEnabled()).thenReturn(List.of(config));
        when(scriptExecuteService.extractStatements(config.getSqlTemplate()))
            .thenReturn(List.of("select 1 as total_count", "select 2 as detail_count"));

        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer,
            datasourceConfigService,
            sqlTemplateService,
            null,
            scriptExecuteService,
            metadataSearchService,
            databaseQueryConfigService,
            databaseQueryInvokeService,
            executionTargetRouter,
            assetMetadataFactory,
            governanceFactory,
            concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(),
            new ObjectMapper()
        );

        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("sqlGatewayRuntimeLevel", Map.class);
        method.setAccessible(true);
        Object level = method.invoke(publisher, Map.of(
            "templateId", "query_market_overview_kpi_dashboard",
            "parameters", Map.of(),
            "executionContext", Map.of("assetName", "dm", "env", "DEV")
        ));

        assertThat(level).isEqualTo("sql_script");
    }

    @Test
    @SuppressWarnings("unchecked")
    void sqlQueryGatewayBridgesBusinessWorkflowTemplateToInternalExecutor() throws Exception {
        DatabaseQueryConfig config = new DatabaseQueryConfig();
        config.setId("query-dag-1");
        config.setToolName("query_business_dag");
        config.setTitle("Business query DAG");
        when(databaseQueryConfigService.listEnabled()).thenReturn(List.of(config));
        when(databaseQueryInvokeService.invoke(org.mockito.ArgumentMatchers.eq(config), org.mockito.ArgumentMatchers.anyMap()))
            .thenReturn(ToolOutput.success(Map.of("execution", Map.of("executionNo", "exec-1"))));

        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer, datasourceConfigService, sqlTemplateService, null, scriptExecuteService,
            metadataSearchService, databaseQueryConfigService, databaseQueryInvokeService,
            executionTargetRouter, assetMetadataFactory, governanceFactory, concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            new ChatChatMcpServerProperties(), new ObjectMapper()
        );

        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("executeSqlGateway", Map.class);
        method.setAccessible(true);
        Object result = method.invoke(publisher, Map.of(
            "template", "query_business_dag",
            "parameters", Map.of("tradeDate", "2026-07-15"),
            "executionContext", Map.of("assetName", "risk-db", "env", "DEV")
        ));

        ArgumentCaptor<Map<String, Object>> argumentsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(databaseQueryInvokeService).invoke(org.mockito.ArgumentMatchers.eq(config), argumentsCaptor.capture());
        verify(executionTargetRouter, never()).routeSqlQuery(org.mockito.ArgumentMatchers.anyMap());
        verify(scriptExecuteService, never()).execute(org.mockito.ArgumentMatchers.anyMap());
        assertThat(argumentsCaptor.getValue()).containsEntry("tradeDate", "2026-07-15");
        assertThat(result).isNotNull();
    }

    @Test
    void metadataSearchSummarySupportsUnlimitedConfiguredLimits() throws Exception {
        ChatChatMcpServerProperties properties = new ChatChatMcpServerProperties();
        properties.getOutput().setSqlMetadataSearchSummaryMaxChars(-1);
        properties.getOutput().setSqlMetadataSearchSummaryMaxColumns(-1);
        SqlMcpToolPublisher publisher = new SqlMcpToolPublisher(
            mcpSyncServer,
            datasourceConfigService,
            sqlTemplateService,
            null,
            scriptExecuteService,
            metadataSearchService,
            databaseQueryConfigService,
            databaseQueryInvokeService,
            executionTargetRouter,
            assetMetadataFactory,
            governanceFactory,
            concurrencyManager,
            new StandardToolExecutionResultFactory(new DatabaseToolProperties()),
            properties,
            new ObjectMapper()
        );

        Method method = SqlMcpToolPublisher.class.getDeclaredMethod("summarizeMetadataSearchResult", Map.class);
        method.setAccessible(true);
        String summary = String.valueOf(method.invoke(publisher, Map.of(
            "results", List.of(Map.of(
                "location", Map.of("schema", "gdp_ads", "table", "ads_ids_secu_ast_liab_d_1"),
                "columnCount", 35,
                "columns", java.util.stream.IntStream.rangeClosed(1, 35)
                    .mapToObj(index -> Map.of(
                        "name", "COL_" + index,
                        "columnType", "varchar(32)",
                        "nullable", true,
                        "comment", "字段" + index
                    ))
                    .toList()
            ))
        )));

        assertThat(summary)
            .contains("`COL_35`")
            .doesNotContain("元数据摘要已截断")
            .doesNotContain("文本摘要仅展示前");
    }
}
