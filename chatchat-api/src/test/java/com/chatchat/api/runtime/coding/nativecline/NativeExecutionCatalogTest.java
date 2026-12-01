package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.api.service.CapabilityAccessService;
import com.chatchat.chat.task.core.AgentTaskLatestEntity;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.tool.ToolMetadata;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NativeExecutionCatalogTest {
    private final AgentTaskLatestRepository business = mock(AgentTaskLatestRepository.class);
    private final CapabilityAccessService policy = mock(CapabilityAccessService.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final NativeExecutionCatalog catalog = new NativeExecutionCatalog(
        registry, policy, null, null, null, new ObjectMapper(), null, business);

    private final KernelDataScope scope = new KernelDataScope("tenant", "user", "request", "session", "attempt", null, Map.of());
    private final byte[] frozenPlan = """
        {"authorizedTools":[{"name":"registered_catalog"},{"name":"unrelated_execution"}]}
        """.getBytes(StandardCharsets.UTF_8);

    @Test
    void freezesOnlyPublishedAndAuthorizedDiscoveryCapabilitiesForTheFormalAttempt() {
        when(business.findByExecutionAttemptId("attempt")).thenReturn(Optional.of(task("tenant")));
        when(registry.getToolMetadata("registered_catalog")).thenReturn(ToolMetadata.builder()
            .description("Published catalog").userVisible(true).agentCompatible(true)
            .metadata(Map.of("mcpToolMeta", Map.of("authorizedAssetCatalog", true, "readOnly", true,
                "runtimeAction", "read_only"), "inputSchema", Map.of("type", "object"))).build());
        when(registry.getToolRevision("registered_catalog")).thenReturn(47L);
        when(policy.allowedRegisteredTool(new CapabilityAccessService.Scope("tenant", "user", "agent"),
            "registered_catalog")).thenReturn(true);
        assertEquals(Map.of("version", "authorized_catalog.v1", "businessTaskId", "business", "agentId", "agent",
            "tools", Map.of("registered_catalog", "47")), catalog.freeze(scope, frozenPlan));
    }

    @Test
    void rejectsAnotherTenantEvenWhenTheAttemptIdentifierMatches() {
        when(business.findByExecutionAttemptId("attempt")).thenReturn(Optional.of(task("another-tenant")));
        assertEquals(Map.of(), catalog.freeze(scope, frozenPlan));
    }

    @Test
    void onlyExplicitExecutionRequestsAndRequiredPublishedToolsNeedAnExecutableRelease() throws Exception {
        var json = new ObjectMapper();
        var optional = json.readTree("{\"mandatoryTools\":[\"registered_catalog\"]}");
        var explicit = json.readTree("{\"requiresPublishedTemplateExecution\":true}");
        var disclosureOnly = Map.<String, Object>of("tools", Map.of("registered_catalog", "47"));
        assertDoesNotThrow(() -> catalog.requirePublishedExecution(optional, disclosureOnly));
        assertThrows(NativeExecutionCatalog.PublishedExecutionUnavailable.class,
            () -> catalog.requirePublishedExecution(explicit, disclosureOnly));

        String tool = "tpl_" + "1".repeat(32);
        var mandatory = json.createObjectNode();
        mandatory.putArray("mandatoryTools").add(tool);
        var permitted = Map.<String, Object>of("tools", Map.of(tool, "47"));
        assertThrows(NativeExecutionCatalog.PublishedExecutionUnavailable.class,
            () -> catalog.requirePublishedExecution(mandatory, permitted));
        when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().userVisible(true)
            .agentCompatible(true).description("Template").metadata(Map.of("inputSchema", Map.of("type", "object"),
                "mcpToolMeta", Map.of("templateCapability", true, "schemaVersion", "template-capability.v1",
                    "reviewedTemplateRelease", "release-a"))).build());
        assertThrows(NativeExecutionCatalog.PublishedExecutionUnavailable.class,
            () -> catalog.requirePublishedExecution(explicit, permitted));
        var mapped = Map.<String, Object>of("tools", Map.of(tool, "47"), "orderedTools", java.util.List.of(tool));
        assertDoesNotThrow(() -> catalog.requirePublishedExecution(explicit, mapped));
        assertDoesNotThrow(() -> catalog.requirePublishedExecution(mandatory, mapped));
    }

    @Test
    void mapsInnoDbToTwoAuthorizedReleasesInJavaOrderAndRejectsModelReordering() throws Exception {
        var json = new ObjectMapper();
        var state = task("tenant");
        when(business.findByExecutionAttemptId("attempt")).thenReturn(Optional.of(state));
        var tools = Map.of("status_tool", "MYSQL_INNODB_STATUS", "trx_tool", "MYSQL_INNODB_TRX");
        for (var tool : tools.entrySet()) {
            when(registry.getToolMetadata(tool.getKey())).thenReturn(ToolMetadata.builder()
                .description(tool.getValue()).userVisible(true).agentCompatible(true)
                .metadata(Map.of("inputSchema", Map.of("type", "object", "properties", Map.of()),
                    "mcpToolMeta", Map.of("templateCapability", true, "schemaVersion", "template-capability.v1",
                        "reviewedTemplateRelease", tool.getKey() + "-release", "reviewedTemplateKey", "sql_datasource:" + tool.getValue()))).build());
            when(registry.getToolRevision(tool.getKey())).thenReturn(47L);
            when(policy.allowedRegisteredTool(new CapabilityAccessService.Scope("tenant", "user", "agent"),
                tool.getKey())).thenReturn(true);
        }
        var source = json.readTree("""
            {"query":"MySQL transaction blocking report","requiresPublishedTemplateExecution":true,
             "authorizedTools":[{"name":"trx_tool"},{"name":"status_tool"}],
             "mandatoryTools":["mcp_chatchat_mcp_server_sql_query_execute"],
             "workflow":[{"tool":"mcp_chatchat_mcp_server_mysql_db_status_template_query"},
                         {"tool":"mcp_chatchat_mcp_server_sql_query_execute",
                          "dependsOnTools":["mcp_chatchat_mcp_server_mysql_db_status_template_query"]}]}
            """);
        var frozen = catalog.freeze(scope, json.writeValueAsBytes(source));
        assertEquals(java.util.List.of("status_tool", "trx_tool"), frozen.get("orderedTools"));
        var contract = mock(com.chatchat.common.runtime.coding.CodingTaskContract.class);
        when(contract.scope()).thenReturn(scope);
        when(contract.runtimeContext()).thenReturn(Map.of(NativeExecutionCatalog.CONTEXT, frozen));
        var plan = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree("""
            {"user_intent":"InnoDB","analysis_requirement":"Examine current state",
             "tool_calls":[{"template_id":"status_tool","parameters":{}},{"template_id":"trx_tool","parameters":{}}],
             "required_data":["Status","trx_id"]}
            """);
        assertDoesNotThrow(() -> catalog.validateExplanation(contract, plan));
        var metadata = registry.getToolMetadata("trx_tool");
        var previousMetadata = metadata.getMetadata();
        var requiring = new java.util.LinkedHashMap<String, Object>(previousMetadata);
        requiring.put("inputSchema", Map.of("type", "object", "required", java.util.List.of("database"),
            "properties", Map.of("database", Map.of("type", "string"))));
        metadata.setMetadata(requiring);
        assertEquals("TEMPLATE_PARAMETERS_REQUIRED: database",
            assertThrows(IllegalArgumentException.class, () -> catalog.validateExplanation(contract, plan)).getMessage());
        ((com.fasterxml.jackson.databind.node.ObjectNode) plan.at("/tool_calls/1/parameters")).put("database", "example");
        assertDoesNotThrow(() -> catalog.validateExplanation(contract, plan));
        ((com.fasterxml.jackson.databind.node.ObjectNode) plan.at("/tool_calls/1/parameters")).remove("database");
        metadata.setMetadata(previousMetadata);
        var calls = (com.fasterxml.jackson.databind.node.ArrayNode) plan.path("tool_calls");
        calls.add(calls.remove(0));
        assertThrows(IllegalArgumentException.class, () -> catalog.validateExplanation(contract, plan));
        calls.add(calls.remove(0));
        plan.put("execution_policy", "model-controlled");
        assertThrows(IllegalArgumentException.class, () -> catalog.validateExplanation(contract, plan));
    }

    @Test
    void javaDispatchBindsCheckpointToThePublishedReleaseAndDoesNotReexecuteOnRecovery() throws Exception {
        var json = new ObjectMapper();
        var tasks = mock(com.chatchat.agents.runtime.coding.DurableCodingTaskService.class);
        var runtime = mock(com.chatchat.agents.runtime.tool.ToolRuntimeService.class);
        var assets = mock(com.chatchat.api.assets.UserAssetService.class);
        var evidence = new NativeS3Evidence(assets, null, json);
        var catalog = new NativeExecutionCatalog(registry, policy, runtime, tasks, evidence, json, null, business);
        String tool = "published";
        when(registry.getToolRevision(tool)).thenReturn(7L);
        when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().userVisible(true)
            .agentCompatible(true).description("Read-only fixture").metadata(Map.of("inputSchema",
                Map.of("type", "object", "properties", Map.of()), "mcpToolMeta",
                Map.of("templateCapability", true, "schemaVersion", "template-capability.v1",
                    "reviewedTemplateRelease", "release-a"))).build());
        var actor = new CapabilityAccessService.Scope("tenant", "user", "agent");
        when(policy.allowedRegisteredTool(actor, tool)).thenReturn(true);
        when(business.findById("business")).thenReturn(Optional.of(task("tenant")));

        var contract = mock(com.chatchat.common.runtime.coding.CodingTaskContract.class);
        when(contract.scope()).thenReturn(scope);
        when(contract.taskId()).thenReturn("planning");
        when(contract.runtimeContext()).thenReturn(Map.of(NativeExecutionCatalog.CONTEXT,
            Map.of("businessTaskId", "business", "agentId", "agent", "orderedTools", java.util.List.of(tool),
                "tools", Map.of(tool, "7"))));
        var lease = new com.chatchat.agents.runtime.coding.CodingJournal.Lease("controller",
            java.time.Instant.now().plusSeconds(60), 11);
        when(tasks.ownership(scope, "planning")).thenReturn(lease);
        var budget = mock(com.chatchat.common.runtime.coding.CodingTaskContract.Budget.class);
        when(contract.budget()).thenReturn(budget);
        when(budget.deadlineAt()).thenReturn(lease.leaseUntil());
        var outcome = mock(com.chatchat.common.runtime.coding.CodingTaskOutcome.class);
        when(tasks.get(scope, "planning")).thenReturn(outcome);
        when(outcome.status()).thenReturn(com.chatchat.common.runtime.coding.CodingTaskOutcome.Status.RUNNING);
        when(outcome.executionControl()).thenReturn(new com.chatchat.common.runtime.coding.CodingTaskOutcome.ExecutionControl(
            null, null, false, false));

        byte[] plan = """
            {"user_intent":"inspect","analysis_requirement":"read data",
             "tool_calls":[{"template_id":"published","parameters":{}}],"required_data":["value"]}
            """.getBytes(StandardCharsets.UTF_8);
        var checkpoint = json.createObjectNode().put("data", java.util.Base64.getEncoder().encodeToString(plan));
        checkpoint.putObject("receipt").put("taskId", "planning").put("status", "PLAN_COMPLETED")
            .put("size", plan.length).put("sha256", com.chatchat.api.assets.UserAssetService.hash(plan));
        checkpoint.putObject("registration").put("runId", "attempt");
        var journal = new java.util.HashMap<String, com.fasterxml.jackson.databind.JsonNode>();
        journal.put(NativeS3CodingAdapter.PLAN_CHECKPOINT, checkpoint);
        when(tasks.privateState(org.mockito.ArgumentMatchers.eq(scope), org.mockito.ArgumentMatchers.eq("planning"),
            org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> journal.get(call.getArgument(2)));
        org.mockito.Mockito.doAnswer(call -> {
            assertEquals(journal.get(call.getArgument(3)), call.getArgument(4));
            journal.put(call.getArgument(3), call.getArgument(5));
            return null;
        }).when(tasks).privateState(org.mockito.ArgumentMatchers.eq(scope), org.mockito.ArgumentMatchers.eq("planning"),
            org.mockito.ArgumentMatchers.eq(lease), org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.nullable(com.fasterxml.jackson.databind.JsonNode.class), org.mockito.ArgumentMatchers.any());

        var execution = mock(com.chatchat.agents.runtime.tool.ToolRuntimeExecution.class);
        var output = mock(com.chatchat.common.tool.ToolOutput.class);
        when(execution.output()).thenReturn(output);
        when(output.isSuccess()).thenReturn(true);
        when(runtime.resolveOutputForEvidenceReview(output)).thenReturn(Map.of("value", 4));
        when(runtime.execute(org.mockito.ArgumentMatchers.any())).thenReturn(execution);
        var asset = mock(com.chatchat.api.assets.UserAssetService.File.class);
        when(asset.id()).thenReturn("raw-asset");
        when(assets.store(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any(byte[].class))).thenReturn(asset);

        var first = catalog.executeCheckpoint(contract, checkpoint, lease);
        var recoveredLease = new com.chatchat.agents.runtime.coding.CodingJournal.Lease("recovered-controller",
            lease.leaseUntil(), lease.fencingToken() + 1);
        when(tasks.ownership(scope, "planning")).thenReturn(recoveredLease);
        assertThrows(SecurityException.class, () -> catalog.executeCheckpoint(contract, checkpoint, lease));
        assertEquals(first, catalog.executeCheckpoint(contract, checkpoint, recoveredLease));
        var request = org.mockito.ArgumentCaptor.forClass(com.chatchat.agents.runtime.tool.ToolRuntimeRequest.class);
        org.mockito.Mockito.verify(runtime).execute(request.capture());
        assertEquals(tool, request.getValue().getToolName());
        assertEquals("release-a", request.getValue().getToolInput().getParameters().get("__expectedTemplateRelease"));
        assertEquals("raw-asset", json.valueToTree(first).at("/receipts/0/response/evidenceRef").asText());
        when(policy.allowedRegisteredTool(actor, tool)).thenReturn(false);
        assertThrows(SecurityException.class, () -> catalog.executeCheckpoint(contract, checkpoint, recoveredLease));
    }

    @Test
    void requiresAReviewedReleaseFromPublisherMetadata() {
        var metadata = ToolMetadata.builder().userVisible(true).agentCompatible(true).description("Template")
            .metadata(Map.of("inputSchema", Map.of("type", "object"), "mcpToolMeta", Map.of(
                "templateCapability", true, "schemaVersion", "template-capability.v1", "reviewedTemplateRelease", "release-a"))).build();
        assertEquals("release-a", NativeExecutionCatalog.publicationId(metadata));
        metadata.setMetadata(Map.of("inputSchema", Map.of("type", "object"), "runtimeAction", "readonly"));
        assertEquals(null, NativeExecutionCatalog.publicationId(metadata));
    }

    @Test
    void validatesTypesConstraintsAndTrustedDefaultsBeforeTemporalDispatch() throws Exception {
        var json = new ObjectMapper();
        var schema = json.readTree("""
            {"type":"object","required":["limit","tenantId"],"properties":{
              "limit":{"type":"integer","maximum":10,"default":3},
              "tenantId":{"type":"string","const":"tenant"}}}
            """);
        assertEquals(true, NativeExecutionCatalog.validPublishedParameters(schema, json.readTree("{}"), scope, "agent"));
        assertEquals(false, NativeExecutionCatalog.validPublishedParameters(schema,
            json.readTree("{\"limit\":11}"), scope, "agent"));
        assertEquals(false, NativeExecutionCatalog.validPublishedParameters(schema,
            json.readTree("{\"limit\":\"3\"}"), scope, "agent"));
    }

    private AgentTaskLatestEntity task(String tenant) {
        var task = new AgentTaskLatestEntity();
        task.setTenantId(tenant);
        task.setUserId("user");
        task.setAgentId("agent");
        task.setTaskId("business");
        task.setExecutionAttemptId("attempt");
        task.setCanonicalState("PLANNING");
        return task;
    }
}
