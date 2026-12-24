package com.chatchat.agents.runtime.tool;

import com.chatchat.agents.runtime.AgentRunRequest;

import com.chatchat.agents.runtime.config.McpWorkflowProperties;
import com.chatchat.agents.runtime.governance.McpEvidenceResult;
import com.chatchat.agents.runtime.governance.McpPolicyProperties;
import com.chatchat.common.runtime.evidence.EvidencePayloadStorePort;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.agents.runtime.batch.ToolCallBatchResult;
import com.chatchat.agents.runtime.batch.ToolCallResult;
import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.mcp.runtime.McpRuntimeKernel;
import com.chatchat.common.mcp.contract.McpTemplateBindingEvidence;
import com.chatchat.common.mcp.service.McpServiceCall;
import com.chatchat.common.mcp.service.McpServiceResult;
import com.chatchat.common.mcp.service.McpServiceResultStatus;
import com.chatchat.common.mcp.service.McpResultKind;
import com.chatchat.common.mcp.service.McpResultProvenance;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolOutput;
import com.chatchat.common.tool.ToolParameter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;

class ToolRuntimeServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void boundDatabaseIsAppliedToSqlBatchPreviewWithoutChangingSshRouting() {
        var registry = mock(ToolRegistry.class);
        for (String family : List.of("sql", "ssh")) {
            String name = "mcp_" + family + "_execute";
            when(registry.getToolMetadata(name)).thenReturn(ToolMetadata.builder().id(name)
                .categories(List.of("mcp")).riskLevel("high").operationType("read")
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"),
                    "workflowContract", com.chatchat.common.tool.ToolWorkflowContract.declaration(
                        com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_EXECUTION,
                        "mcp." + family + "-template.v1", "executionContext"))).build());
        }
        var service = new ToolRuntimeService(registry, new ObjectMapper(), properties(), List.of(), List.of());
        try {
            var request = batchRequest(List.of(batchCall("sql", "mcp_sql_execute", "one"),
                batchCall("ssh", "mcp_ssh_execute", "two")), false,
                Map.of("defaultDataAsset", Map.of("enabled", true, "assetName", "bound-database")));
            var result = service.execute(request);
            assertThat(result.outcome()).isEqualTo("confirmation_required");
            var calls = (List<Map<String,Object>>) result.trace().getInput().get("calls");
            var sql = (Map<String,Object>) calls.get(0).get("arguments");
            var ssh = (Map<String,Object>) calls.get(1).get("arguments");
            assertThat((Map<String,Object>) sql.get("executionContext")).containsEntry("assetName", "bound-database");
            assertThat(ssh).isEqualTo(batchCall("ssh", "mcp_ssh_execute", "two").get("arguments"));
            verify(registry, never()).executeEnhancedTool(any(), any());
        } finally { service.shutdown(); }
    }

    @Test
    void scalarSqlExecutionUsesTheConfiguredDatabaseInsteadOfAModelTarget() {
        var registry = mock(ToolRegistry.class);
        String tool = "mcp_sql_execute";
        when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().id(tool)
            .metadata(Map.of("workflowContract", com.chatchat.common.tool.ToolWorkflowContract.declaration(
                com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.sql-template.v1", "executionContext"))).build());
        when(registry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success(Map.of("rows", List.of(1))));
        var service = new ToolRuntimeService(registry, new ObjectMapper(), properties(), List.of(), List.of());
        try {
            var request = ToolRuntimeRequest.builder().toolName(tool).userId("user")
                .allowedTools(List.of(tool)).attributes(Map.of("defaultDataAsset", Map.of("enabled", true, "assetName", "bound-db")))
                .toolInput(ToolInput.builder().parameters(Map.of("templateId", "one",
                    "executionContext", Map.of("assetName", "model-selected-db", "env", "DEV"))).build()).build();
            assertThat(service.checkRecoveryAdmission(request)).isNull();
            assertThat((Map<?,?>) request.getToolInput().getParameters().get("executionContext"))
                .isEqualTo(Map.of("assetName", "bound-db", "env", "DEV"));
            var result = service.execute(request);
            assertThat(result.output().isSuccess()).isTrue();
            assertThat((Map<?,?>) result.trace().getInput().get("executionContext"))
                .isEqualTo(Map.of("assetName", "bound-db", "env", "DEV"));
        } finally { service.shutdown(); }
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchConfirmationCoversOnlyTheUnchangedBatchAndRechecksChildDenials() {
        String tool = "mcp_sql_execute";
        var registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().id(tool)
            .categories(List.of("mcp")).riskLevel("high").operationType("read_sql")
            .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution")))
            .build());
        when(registry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success(Map.of("rows", List.of(1))));
        var revokeSecond = new java.util.concurrent.atomic.AtomicBoolean();
        ToolRuntimePolicyProvider permissions = (request, metadata) -> ToolRuntimePolicy.builder()
            .allowed(!(revokeSecond.get() && "two".equals(request.getToolInput().getParameters().get("templateCode"))))
            .reason("Current child authorization").build();
        var service = new ToolRuntimeService(registry, new ObjectMapper(), properties(),
            new McpPolicyProperties(), List.of(permissions), List.of());
        var calls = List.of(batchCall("first", tool, "one"), batchCall("second", tool, "two"));
        try {
            var pending = service.execute(batchRequest(calls, false, Map.of()));
            assertThat(pending.outcome()).isEqualTo("confirmation_required");
            verify(registry, never()).executeEnhancedTool(any(), any());
            var confirmation = (Map<String,Object>) pending.audit().get("confirmation");
            var approval = Map.<String,Object>of("mcpConfirmation", Map.of("approved", true, "token", confirmation.get("token")));
            var changed = service.execute(batchRequest(List.of(batchCall("first", tool, "changed")), false, approval));
            assertThat(changed.outcome()).isEqualTo("confirmation_required");
            verify(registry, never()).executeEnhancedTool(any(), any());
            var confirmed = service.execute(batchRequest(calls, false, approval));
            assertThat(confirmed.output().isSuccess()).isTrue();
            verify(registry, times(2)).executeEnhancedTool(any(), any());
            revokeSecond.set(true);
            var revoked = service.execute(batchRequest(calls, false, approval));
            var batch = (ToolCallBatchResult) revoked.output().getData();
            assertThat(batch.results().get(1).evidenceUsable()).isFalse();
            assertThat(batch.results().get(1).invoked()).isFalse();
            verify(registry, times(3)).executeEnhancedTool(any(), any());
        } finally { service.shutdown(); }
    }

    @Test void recoveryAdmissionReusesCurrentGovernanceWithoutInvokingOrRetryingTool() {
        var registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata("read_tool")).thenReturn(ToolMetadata.builder().id("read_tool")
            .operationType("read").agentCompatible(true).build());
        var service = new ToolRuntimeService(registry, new ObjectMapper(), properties(), List.of(), List.of());
        try {
            var request = ToolRuntimeRequest.builder().toolName("read_tool").tenantId("tenant").userId("user")
                .allowedTools(List.of("read_tool")).attributes(Map.of())
                .toolInput(ToolInput.builder().userId("user").parameters(Map.of()).build()).build();
            assertThat(service.checkRecoveryAdmission(request)).isNull();
            request.setAllowedTools(List.of("another_tool"));
            var denied = service.checkRecoveryAdmission(request);
            assertThat(denied).isNotNull(); assertThat(denied.output().isSuccess()).isFalse();
            verify(registry, never()).executeEnhancedTool(any(), any());
        } finally { service.shutdown(); }
    }

    @Test
    void refreshesKernelBeforePlanResourceSnapshotsAreCreated() {
        ToolRuntimeService service = new ToolRuntimeService(
            mock(ToolRegistry.class), new ObjectMapper(), properties(), List.of(), List.of());
        McpRuntimeKernel kernel = mock(McpRuntimeKernel.class);
        service.setMcpRuntimeKernel(kernel);
        try {
            assertThat(service.refreshMcpContractsForPlanPreflight()).isTrue();
            verify(kernel).refresh();
        } finally {
            service.shutdown();
        }
    }

    @Test
    void routesMcpThroughKernelAndExposesLosslessAnalysisPayload() {
        String toolName = "mcp_docker_docker_ps";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title("Docker ps").categories(List.of("mcp"))
            .metadata(Map.of("serviceId", "docker", "remoteToolName", "docker_ps",
                "inputSchema", Map.of("type", "object", "properties", Map.of())))
            .build());
        McpRuntimeKernel kernel = mock(McpRuntimeKernel.class);
        Map<String, Object> raw = Map.of("content", List.of(
            Map.of("type", "text", "text", "CONTAINER ID  NAMES\nabc123  database")));
        when(kernel.execute(any())).thenReturn(new McpServiceResult(null, "kernel-1", "docker", toolName,
            McpServiceResultStatus.SUCCESS, Map.of("stdoutLength", 42), raw,
            null, null, false, null, Map.of("kernelProtocolVersion", "runtime_os_mcp_kernel.v1"),
            McpResultKind.COMMAND_STREAM, "docker.stdout.v1",
            new McpResultProvenance("docker/daemon", "snapshot-1", null, null, Map.of(), Map.of()),
            null, 0));
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), properties(), List.of(), List.of());
        service.setMcpRuntimeKernel(kernel);
        try {
            ToolRuntimeRequest request = ToolRuntimeRequest.builder()
                .toolName(toolName).runtimeMode("agent_chat").requestId("kernel-1")
                .conversationId("conversation-1").tenantId("tenant-1").userId("user-1")
                .attributes(Map.of("authorizationAgentId", "generic-agent",
                    "workflowActivityIdempotencyKey", "operation-1",
                    "planExecutionScope", "scope-1", "planToolStepId", 2))
                .allowedTools(List.of(toolName))
                .toolInput(ToolInput.builder().parameters(Map.of()).userId("spoofed-user")
                    .context(Map.of("userId", "spoofed-user", "tenantId", "spoofed-tenant",
                        "authorizationAgentId", "spoofed-agent",
                        "runtimeOperationIdempotencyKey", "spoofed-operation")).build())
                .build();
            ToolRuntimeExecution execution = service.execute(request);

            assertThat(execution.output().isSuccess()).isTrue();
            assertThat(execution.output().getData()).isInstanceOf(Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> analysisPayload = (Map<String, Object>) execution.output().getData();
            assertThat(analysisPayload)
                .containsEntry("schemaVersion", "mcp_analysis_payload.v1")
                .containsEntry("resultKind", "COMMAND_STREAM")
                .containsEntry("resultSchemaRef", "docker.stdout.v1")
                .containsEntry("rawData", raw);
            assertThat(analysisPayload.get("provenance").toString())
                .contains("docker/daemon", "snapshot-1", "inputFingerprint");
            assertThat(execution.output().getMetadata())
                .containsEntry("mcpRawDataPreserved", true)
                .containsEntry("mcpKernelProtocolVersion", "runtime_os_mcp_kernel.v1");
            assertThat(request.getCanonicalInvocation()).isNotNull();
            assertThat(request.getCanonicalInvocation().schemaVersion())
                .isEqualTo("canonical_tool_invocation.v1");
            assertThat(request.getCanonicalInvocation().arguments().schemaFingerprint()).isNotBlank();
            ArgumentCaptor<McpServiceCall> canonicalCall = ArgumentCaptor.forClass(McpServiceCall.class);
            verify(kernel).execute(canonicalCall.capture());
            assertThat(canonicalCall.getValue().requestId()).isEqualTo("kernel-1");
            assertThat(canonicalCall.getValue().arguments())
                .isEqualTo(request.getCanonicalInvocation().arguments().values());
            assertThat(canonicalCall.getValue().context()).containsEntry("authorizationAgentId", "generic-agent");
            assertThat(canonicalCall.getValue().context())
                .containsEntry("runtimeOperationIdempotencyKey", "operation-1");
            assertThat(execution.trace().getRuntimeMetadata())
                .containsEntry("runtimeOperationIdempotencyKey", "operation-1")
                .containsEntry("planExecutionScope", "scope-1")
                .containsEntry("planToolStepId", 2);
            assertThat(canonicalCall.getValue().context()).containsEntry("userId", "user-1")
                .containsEntry("tenantId", "tenant-1");
            assertThat(canonicalCall.getValue().arguments()).doesNotContainKey("authorizationAgentId");
            verify(registry, never()).executeEnhancedTool(any(), any());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void forwardsOnlyRuntimeOwnedTemplateBindingEvidenceToKernelContext() {
        String toolName = "mcp_python_template_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title("Python execute").categories(List.of("mcp"))
            .metadata(Map.of("serviceId", "python", "inputSchema", Map.of("type", "object")))
            .build());
        McpRuntimeKernel kernel = mock(McpRuntimeKernel.class);
        when(kernel.execute(any())).thenReturn(new McpServiceResult(null, "request-1", "python", toolName,
            McpServiceResultStatus.SUCCESS, Map.of("status", "ok"), Map.of("status", "ok"),
            null, null, false, null, Map.of(), 0));
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), properties(), List.of(), List.of());
        service.setMcpRuntimeKernel(kernel);
        Map<String, Object> binding = new McpTemplateBindingEvidence(
            McpTemplateBindingEvidence.SCHEMA_VERSION, "plan_binding_from_template_discovery",
            "template-123", toolName).toMap();
        try {
            service.execute(ToolRuntimeRequest.builder()
                .toolName(toolName).requestId("request-1").tenantId("tenant-1").userId("user-1")
                .allowedTools(List.of(toolName))
                .toolInput(ToolInput.builder().parameters(Map.of("templateId", "template-123")).build())
                .attributes(Map.of("executionPlan", Map.of("parameters",
                    Map.of(McpTemplateBindingEvidence.CONTEXT_KEY, binding))))
                .build());

            ArgumentCaptor<McpServiceCall> call = ArgumentCaptor.forClass(McpServiceCall.class);
            verify(kernel).execute(call.capture());
            assertThat(call.getValue().context())
                .containsEntry(McpTemplateBindingEvidence.CONTEXT_KEY, binding);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void forwardsDistinctRuntimeOwnedTemplateBindingsForBatchChildren() {
        String toolName = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title("API template execute").categories(List.of("mcp"))
            .metadata(Map.of(
                "serviceId", "chatchat-mcp-server",
                "inputSchema", Map.of(
                    "type", "object",
                    "properties", Map.of("templateId", Map.of("type", "string")),
                    "additionalProperties", false),
                "capabilities", List.of("template_execution", "batch_execution")))
            .build());
        McpRuntimeKernel kernel = mock(McpRuntimeKernel.class);
        when(kernel.execute(any())).thenAnswer(invocation -> {
            McpServiceCall call = invocation.getArgument(0);
            return new McpServiceResult(null, call.requestId(), call.serviceId(), call.toolName(),
                McpServiceResultStatus.SUCCESS, Map.of("status", "ok"), Map.of("status", "ok"),
                null, null, false, null, Map.of(), 0);
        });
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setDefaultRetryAttempts(0);
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), runtimeProperties, List.of(), List.of());
        service.setMcpRuntimeKernel(kernel);
        List<String> templateIds = List.of("customer_orders", "customer_assets");
        List<Map<String, Object>> calls = templateIds.stream().map(templateId -> Map.<String, Object>of(
            "callId", templateId,
            "toolName", toolName,
            "arguments", Map.of(
                "templateId", templateId,
                McpTemplateBindingEvidence.CONTEXT_KEY,
                new McpTemplateBindingEvidence(
                    McpTemplateBindingEvidence.SCHEMA_VERSION,
                    "reviewed_template_discovery_batch", templateId, toolName).toMap()
            )
        )).toList();
        try {
            ToolRuntimeExecution execution = service.execute(batchRequest(
                calls, false, Map.of("runtimeOwnedTemplateBatch", true)));

            assertThat(execution.output().isSuccess()).isTrue();
            ArgumentCaptor<McpServiceCall> captor = ArgumentCaptor.forClass(McpServiceCall.class);
            verify(kernel, times(2)).execute(captor.capture());
            assertThat(captor.getAllValues()).allSatisfy(call -> {
                assertThat(call.arguments()).doesNotContainKey(McpTemplateBindingEvidence.CONTEXT_KEY);
                String templateId = String.valueOf(call.arguments().get("templateId"));
                assertThat(call.context().get(McpTemplateBindingEvidence.CONTEXT_KEY))
                    .isInstanceOfSatisfying(Map.class, binding ->
                        assertThat(binding)
                            .containsEntry("templateId", templateId)
                            .containsEntry("executorTool", toolName));
            });
            clearInvocations(kernel);
            Map<String, Object> mismatchedCall = Map.of(
                "callId", "mismatched",
                "toolName", toolName,
                "arguments", Map.of(
                    "templateId", "customer_orders",
                    McpTemplateBindingEvidence.CONTEXT_KEY,
                    new McpTemplateBindingEvidence(McpTemplateBindingEvidence.SCHEMA_VERSION,
                        "reviewed_template_discovery_batch", "different_template", toolName).toMap()));

            service.execute(batchRequest(List.of(mismatchedCall), false,
                Map.of("runtimeOwnedTemplateBatch", true)));

            ArgumentCaptor<McpServiceCall> rejected = ArgumentCaptor.forClass(McpServiceCall.class);
            verify(kernel).execute(rejected.capture());
            assertThat(rejected.getValue().context())
                .containsEntry(McpTemplateBindingEvidence.INVALID_REASON_KEY,
                    "binding does not authorize batch child templateId/executorTool");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void rejectsExecutionWhenPublishedRegistryRevisionChangedMidWorkflow() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getRevision()).thenReturn(12L);
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), properties(), List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName("opaque-tool")
                .attributes(Map.of("toolRegistryRevision", 11L))
                .toolInput(ToolInput.builder().parameters(Map.of()).build())
                .build());

            assertThat(execution.outcome()).isEqualTo("denied");
            assertThat(execution.output().getExceptionType()).isEqualTo("TOOL_REGISTRY_SNAPSHOT_STALE");
            verify(registry, never()).executeEnhancedTool(any(), any());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void permitsUnrelatedRegistryChangesWhenTheInvokedToolContractIsStillPinned() {
        String toolName = "opaque-tool";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getRevision()).thenReturn(12L);
        when(registry.getToolRevision(toolName)).thenReturn(7L);
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title("Opaque tool").metadata(Map.of()).build());
        when(registry.executeEnhancedTool(eq(toolName), any()))
            .thenReturn(ToolOutput.success(Map.of("status", "ok")));
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), properties(), List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName(toolName)
                .attributes(Map.of(
                    "toolRegistryRevision", 11L,
                    "toolRegistryRevisions", Map.of(toolName, 7L)))
                .toolInput(ToolInput.builder().parameters(Map.of()).build())
                .build());

            assertThat(execution.outcome()).isNotEqualTo("denied");
            verify(registry).executeEnhancedTool(eq(toolName), any());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void runtimeCompilesPublishedToolContractForEveryExecutionPath() {
        String toolName = "mcp_dynamic_metadata_search";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName)
            .title("Dynamic metadata search")
            .categories(List.of("mcp"))
            .metadata(Map.of("inputSchema", Map.of(
                "type", "object",
                "properties", Map.of(
                    "query", Map.of("type", "string"),
                    "queryTerms", Map.of(
                        "type", "array",
                        "items", Map.of("type", "string"),
                        "aliases", List.of("keywords")
                    ),
                    "limit", Map.of("type", "integer")
                ),
                "additionalProperties", false
            )))
            .build());
        AtomicReference<ToolInput> capturedInput = new AtomicReference<>();
        when(registry.executeEnhancedTool(eq(toolName), any())).thenAnswer(invocation -> {
            capturedInput.set(invocation.getArgument(1));
            return ToolOutput.success(Map.of("results", List.of()));
        });
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), properties(), List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName(toolName)
                .runtimeMode("agent_chat")
                .requestId("contract-compile-1")
                .conversationId("conversation-1")
                .tenantId("tenant-1")
                .userId("user-1")
                .allowedTools(List.of(toolName))
                .toolInput(ToolInput.builder().parameters(Map.of(
                    "filters", Map.of(
                        "query", "discover metadata",
                        "keywords", List.of("position", "market value")
                    ),
                    "limit", "100"
                )).build())
                .build());

            assertThat(execution.output().isSuccess()).isTrue();
            assertThat(capturedInput.get().getParameters())
                .containsEntry("query", "discover metadata")
                .containsEntry("queryTerms", List.of("position", "market value"))
                .containsEntry("limit", 100)
                .doesNotContainKey("filters");
            assertThat(capturedInput.get().getContext())
                .containsKey("runtimeToolArgumentRepairs");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void runtimeRepairsStructuredInputContractFailureExactlyOnce() {
            String toolName = "mcp_dynamic_contract_search";
            ToolRegistry registry = mock(ToolRegistry.class);
            when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
                .id(toolName)
                .title("Dynamic contract search")
                .categories(List.of("mcp"))
                .metadata(Map.of("inputSchema", Map.of(
                    "type", "object",
                    "properties", Map.of(
                        "query", Map.of("type", "string"),
                        "queryTerms", Map.of(
                            "type", "array",
                            "items", Map.of("type", "string"),
                            "aliases", List.of("keywords")
                        )
                    ),
                    "additionalProperties", false
                )))
                .build());
            AtomicReference<ToolInput> secondInput = new AtomicReference<>();
            java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
            when(registry.executeEnhancedTool(eq(toolName), any())).thenAnswer(invocation -> {
                int call = calls.incrementAndGet();
                if (call == 1) {
                    ToolOutput failure = ToolOutput.failure("Input contract rejected");
                    failure.setExceptionType("MCP_TOOL_ERROR");
                    failure.setData(Map.of(
                        "category", "INPUT_CONTRACT_ERROR",
                        "errorCode", "METADATA_INPUT_REQUIRED"
                    ));
                    failure.setMetadata(new LinkedHashMap<>(Map.of("retryable", false)));
                    return failure;
                }
                secondInput.set(invocation.getArgument(1));
                return ToolOutput.success(Map.of("results", List.of()));
            });
            ToolRuntimeProperties runtimeProperties = properties();
            runtimeProperties.setDefaultRetryAttempts(0);
            ToolRuntimeService service = new ToolRuntimeService(
                registry, new ObjectMapper(), runtimeProperties, List.of(), List.of());
            try {
                ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                    .toolName(toolName)
                    .runtimeMode("agent_chat")
                    .requestId("contract-repair-1")
                    .conversationId("conversation-1")
                    .tenantId("tenant-1")
                    .userId("user-1")
                    .allowedTools(List.of(toolName))
                    .toolInput(ToolInput.builder().parameters(Map.of(
                        "filters", Map.of(
                            "query", "discover metadata",
                            "keywords", List.of("position")
                        )
                    )).build())
                    .build());

                assertThat(execution.output().isSuccess()).isTrue();
                assertThat(calls).hasValue(2);
                assertThat(secondInput.get().getParameters())
                    .containsEntry("query", "discover metadata")
                    .containsEntry("queryTerms", List.of("position"))
                    .doesNotContainKey("filters");
                assertThat(secondInput.get().getContext())
                    .containsKey("runtimeContractRepair");
            } finally {
                service.shutdown();
        }
    }

    @Test
    void runtimeAppliesConfiguredRequiredParameterWhenDeclaredByToolSchema() {
        String toolName = "mcp_dynamic_service_search";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title("Dynamic search").categories(List.of("mcp"))
            .parameters(List.of(ToolParameter.builder().name("strict_mode").type("boolean").build()))
            .build());
        AtomicReference<ToolInput> capturedInput = new AtomicReference<>();
        when(registry.executeEnhancedTool(any(), any())).thenAnswer(invocation -> {
            capturedInput.set(invocation.getArgument(1));
            return ToolOutput.success(Map.of("results", List.of()));
        });
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), properties(), List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName(toolName).runtimeMode("agent_chat").requestId("required-parameter-1")
                .conversationId("conversation-1").tenantId("tenant-1").userId("user-1")
                .allowedTools(List.of(toolName))
                .attributes(Map.of("requiredToolParameters", Map.of(
                    toolName, Map.of("strict_mode", true))))
                .toolInput(ToolInput.builder().parameters(Map.of(
                    "query", "original query",
                    "strict_mode", false
                )).build())
                .build());

            assertThat(capturedInput.get().getParameters())
                .containsEntry("strict_mode", true);
            assertThat(capturedInput.get().getContext())
                .containsEntry("runtimeRequiredToolParametersApplied", List.of("strict_mode"));
            assertThat(execution.audit())
                .containsEntry("runtimeRequiredToolParametersApplied", List.of("strict_mode"));
            assertThat(execution.output().getMetadata())
                .containsEntry("mcpEvidenceResultSchemaVersion", "mcp_evidence_result.v1");
            assertThat(execution.output().getMetadata().get("mcpEvidenceResult").toString())
                .contains("tenantId=tenant-1", "requestId=required-parameter-1")
                .contains("crossTenantMergeAllowed=false");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void runtimeInjectsRequiredParameterBeforePublishedContractValidation() {
        String toolName = "mcp_runtime_governed_search";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title("Governed search").categories(List.of("mcp"))
            .parameters(List.of(ToolParameter.builder()
                .name("strict_mode").type("boolean").required(true).build()))
            .metadata(Map.of("inputSchema", Map.of(
                "type", "object",
                "properties", Map.of(
                    "query", Map.of("type", "string"),
                    "strict_mode", Map.of("type", "boolean")
                ),
                "required", List.of("query", "strict_mode"),
                "additionalProperties", false
            )))
            .build());
        AtomicReference<ToolInput> capturedInput = new AtomicReference<>();
        when(registry.executeEnhancedTool(eq(toolName), any())).thenAnswer(invocation -> {
            capturedInput.set(invocation.getArgument(1));
            return ToolOutput.success(Map.of("results", List.of()));
        });
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), properties(), List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName(toolName).runtimeMode("agent_chat").requestId("runtime-injection-1")
                .conversationId("conversation-1").tenantId("tenant-1").userId("user-1")
                .allowedTools(List.of(toolName))
                .attributes(Map.of("requiredToolParameters", Map.of(
                    toolName, Map.of("strict_mode", true))))
                .toolInput(ToolInput.builder().parameters(Map.of("query", "governed query")).build())
                .build());

            assertThat(execution.output().isSuccess()).isTrue();
            assertThat(capturedInput.get().getParameters())
                .containsEntry("query", "governed query")
                .containsEntry("strict_mode", true);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void runtimeDoesNotInjectConfiguredParameterMissingFromToolSchema() {
        String webTool = "mcp_dynamic_service_search";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(webTool)).thenReturn(ToolMetadata.builder()
            .id(webTool).title("Dynamic web search").categories(List.of("mcp")).build());
        AtomicReference<ToolInput> capturedInput = new AtomicReference<>();
        when(registry.executeEnhancedTool(any(), any())).thenAnswer(invocation -> {
            capturedInput.set(invocation.getArgument(1));
            return ToolOutput.success(Map.of("results", List.of()));
        });
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), properties(), List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName(webTool).runtimeMode("agent_chat").requestId("unsupported-parameter-1")
                .conversationId("conversation-1").tenantId("tenant-1").userId("user-1")
                .allowedTools(List.of(webTool))
                .attributes(Map.of("requiredToolParameters", Map.of(
                    webTool, Map.of("undeclared_parameter", true))))
                .toolInput(ToolInput.builder().parameters(Map.of(
                    "query", "original query"
                )).build())
                .build());

            assertThat(capturedInput.get().getParameters())
                .doesNotContainKey("undeclared_parameter");
            assertThat(capturedInput.get().getContext())
                .doesNotContainKey("runtimeRequiredToolParametersApplied");
            assertThat(execution.audit())
                .doesNotContainKey("runtimeRequiredToolParametersApplied");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void oversizedToolOutputRemainsCompleteAcrossRuntimeEvidenceBoundary() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata("large_tool")).thenReturn(ToolMetadata.builder()
            .id("large_tool").title("Large Tool").build());
        when(registry.executeEnhancedTool(any(), any()))
            .thenReturn(ToolOutput.success(Map.of("rows", "x".repeat(100_000))));
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setMaxOutputBytes(16_384);
        runtimeProperties.setMaxOutputPreviewChars(2_000);
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), runtimeProperties, List.of(), List.of());
        AtomicReference<String> stored = new AtomicReference<>();
        service.setEvidenceStore(new EvidencePayloadStorePort() {
            @Override public boolean isEnabled() { return true; }
            @Override public void put(String documentId, String tenantId, String runId,
                                      String evidenceId, String json) { stored.set(json); }
            @Override public java.util.Optional<String> get(String documentId) {
                return java.util.Optional.ofNullable(stored.get());
            }
            @Override public void delete(String documentId) { stored.set(null); }
        });
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName("large_tool").runtimeMode("agent_chat").requestId("large-output-1")
                .conversationId("conversation-1").tenantId("tenant-1").userId("user-1")
                .allowedTools(List.of("large_tool"))
                .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build()).build());

            assertThat(stored.get()).isNull();
            assertThat(execution.output().getData()).isInstanceOfSatisfying(Map.class, reference ->
                assertThat(reference).containsEntry("rows", "x".repeat(100_000)));
            assertThat(execution.trace().getOutput())
                .hasSizeGreaterThan(100_000)
                .contains("x".repeat(10_000));
            assertThat(execution.output().getMetadata()).doesNotContainKeys(
                "outputTruncated", "outputDocumentId", "outputEvidenceId", "outputOriginalBytes");
            assertThat(service.resolveOutputForEvidenceReview(execution.output()))
                .isInstanceOfSatisfying(Map.class, resolved ->
                    assertThat(resolved).containsEntry("rows", "x".repeat(100_000)));

            ToolCallResult child = new ToolCallResult(
                "large-output-1", "linux_command_execute", "CHECK_PROCESS", "host-1",
                "SUCCESS", 20L, "audit-evidence", execution.output().getData(), Map.of());
            ToolCallBatchResult batch = new ToolCallBatchResult(
                "diagnostic-step-3", "SEQUENTIAL", "start", "end", "SUCCESS",
                new ToolCallBatchResult.Summary(1, 1, 0, 0, 0, 1), List.of(child));

            assertThat(service.resolveBatchOutputForEvidenceReview(batch).results().get(0).output())
                .isInstanceOfSatisfying(Map.class, resolved ->
                    assertThat(resolved).containsEntry("rows", "x".repeat(100_000)));

            ToolCallResult mismatchedChild = new ToolCallResult(
                "other_call", "linux_command_execute", "CHECK_PROCESS", "host-1",
                "SUCCESS", 20L, "audit-evidence", execution.output().getData(), Map.of());
            ToolCallBatchResult mismatchedBatch = new ToolCallBatchResult(
                "diagnostic-step-3", "SEQUENTIAL", "start", "end", "SUCCESS",
                new ToolCallBatchResult.Summary(1, 1, 0, 0, 0, 1), List.of(mismatchedChild));
            assertThat(service.resolveBatchOutputForEvidenceReview(mismatchedBatch).results().get(0).output())
                .isSameAs(execution.output().getData());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void oversizedAssetDiscoveryPreservesRedactedRoutingProjection() {
        ToolRegistry registry = mock(ToolRegistry.class);
        String toolName = "tenant_registered_asset_discovery";
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title("Asset discovery").build());
        Map<String, Object> asset = Map.of(
            "id", "asset-17",
            "name", "docker-database-simulator",
            "displayName", "Docker 数据库模拟服务器",
            "environment", "DEV",
            "toolName", "ssh_container_test_service",
            "description", "x".repeat(100_000)
        );
        when(registry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success(Map.of(
            "schemaVersion", "asset_query_result.v1",
            "assets", List.of(Map.of("asset", asset))
        )));
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setMaxOutputBytes(16_384);
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), runtimeProperties, List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName(toolName).runtimeMode("agent_chat").requestId("asset-output-1")
                .conversationId("conversation-1").tenantId("tenant-1").userId("user-1")
                .allowedTools(List.of(toolName))
                .toolInput(ToolInput.builder().parameters(Map.of()).build()).build());

            assertThat(execution.output().getData()).isInstanceOfSatisfying(Map.class, reference -> {
                List<?> assets = (List<?>) reference.get("assets");
                Map<?, ?> projected = (Map<?, ?>) ((Map<?, ?>) assets.get(0)).get("asset");
                assertThat(projected.get("id")).isEqualTo("asset-17");
                assertThat(projected.get("name")).isEqualTo("docker-database-simulator");
                assertThat(projected.get("environment")).isEqualTo("DEV");
                assertThat(projected.get("description")).isEqualTo("x".repeat(100_000));
            });
        } finally {
            service.shutdown();
        }
    }

    @Test
    void oversizedTemplateDiscoveryPreservesExecutableContractProjection() throws Exception {
        ToolRegistry registry = mock(ToolRegistry.class);
        String toolName = "tenant_database_query_template_query";
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title("Template discovery").build());
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("templateId", "sample_margin_trade_latest");
        template.put("name", "Latest margin trading observations");
        template.put("description", "x".repeat(100_000));
        template.put("parameterSchema", Map.of(
            "type", "object", "properties", Map.of(), "required", List.of()));
        template.put("sqlExecutionBinding", Map.of(
            "toolName", "sql_query_execute",
            "templateId", "sample_margin_trade_latest",
            "executionContext", Map.of(
                "assetName", "financial-market-runtime", "env", "RUNTIME")));
        template.put("templateDsl", Map.of("sql", "select secret implementation body"));
        when(registry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success(Map.of(
            "schemaVersion", "template_query_result.v3",
            "queryIr", Map.of("asset", Map.of("scoped", true, "selected", Map.of(
                "id", "host-41", "name", "tenant-runtime-host", "environment", "DEV",
                "password", "must-not-leak"))),
            "templates", List.of(template)
        )));
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setMaxOutputBytes(16_384);
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), runtimeProperties, List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName(toolName).runtimeMode("agent_chat").requestId("template-output-1")
                .conversationId("conversation-1").tenantId("tenant-1").userId("user-1")
                .allowedTools(List.of(toolName))
                .toolInput(ToolInput.builder().parameters(Map.of()).build()).build());

            assertThat(execution.output().getData()).isInstanceOfSatisfying(Map.class, reference -> {
                List<?> templates = (List<?>) reference.get("templates");
                Map<?, ?> projected = (Map<?, ?>) templates.get(0);
                assertThat(projected.get("templateId")).isEqualTo("sample_margin_trade_latest");
                assertThat(projected.containsKey("parameterSchema")).isTrue();
                assertThat(projected.containsKey("sqlExecutionBinding")).isTrue();
                assertThat(projected.get("description").toString()).hasSize(100_000);
                assertThat(projected.containsKey("templateDsl")).isTrue();
                Map<?, ?> selected = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) reference
                    .get("queryIr")).get("asset")).get("selected");
                assertThat(selected.get("id")).isEqualTo("host-41");
                assertThat(selected.get("name")).isEqualTo("tenant-runtime-host");
                assertThat(selected.get("environment")).isEqualTo("DEV");
                assertThat(selected.get("password")).isEqualTo("must-not-leak");
            });
            Map<?, ?> traceOutput = new ObjectMapper().readValue(execution.trace().getOutput(), Map.class);
            assertThat(((Map<?, ?>) ((List<?>) traceOutput.get("templates")).get(0)).get("description"))
                .isEqualTo("x".repeat(100_000));
            assertThat(((Map<?, ?>) ((List<?>) traceOutput.get("templates")).get(0)).get("templateDsl"))
                .isEqualTo(Map.of("sql", "select secret implementation body"));
            Map<?, ?> traceSelected = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) traceOutput
                .get("queryIr")).get("asset")).get("selected");
            assertThat(traceSelected.get("password")).isEqualTo("***");
            assertThat(traceOutput.get("routingProjection")).isInstanceOfSatisfying(Map.class, projection -> {
                List<?> templates = (List<?>) projection.get("templates");
                assertThat(templates).singleElement().isInstanceOfSatisfying(Map.class, projected ->
                    assertThat(projected)
                        .containsEntry("templateId", "sample_margin_trade_latest")
                        .containsKey("sqlExecutionBinding")
                        .doesNotContainKeys("templateDsl", "sql"));
                Map<?, ?> assetEnvelope = (Map<?, ?>) ((Map<?, ?>) projection.get("queryIr")).get("asset");
                assertThat(assetEnvelope.get("scoped")).isEqualTo(true);
            });
        } finally {
            service.shutdown();
        }
    }

    @Test
    void blockedAuditPersistenceCannotBlockToolResponse() throws Exception {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("fast_tool")).thenReturn(ToolMetadata.builder()
            .id("fast_tool").title("Fast Tool").build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        CountDownLatch auditStarted = new CountDownLatch(1);
        CountDownLatch releaseAudit = new CountDownLatch(1);
        ToolRuntimeProperties properties = properties();
        properties.setAuditSinkTimeoutMs(100);
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties, new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of(), List.of(record -> {
                auditStarted.countDown();
                try {
                    releaseAudit.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    // Simulate a database driver that does not promptly honor cancellation.
                    try {
                        releaseAudit.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException second) {
                        Thread.currentThread().interrupt();
                    }
                }
            }));
        long started = System.nanoTime();
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName("fast_tool").runtimeMode("agent_chat").requestId("audit-timeout")
                .userId("user-1").allowedTools(List.of("fast_tool"))
                .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build()).build());

            assertThat(execution.output().isSuccess()).isTrue();
            assertThat(auditStarted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1_000);
        } finally {
            releaseAudit.countDown();
            service.shutdown();
        }
    }

    @Test
    void diagnosticHasNoImplicitDeadlineWhileToolTimeoutRemainsBounded() {
        assertThat(AgentRunRequest.DEFAULT_TIMEOUT_MS).isZero();
        assertThat(new ToolRuntimeProperties().safeDefaultToolTimeoutMs()).isEqualTo(1_800_000L);
    }

    @Test
    void defaultsToThreeToolRetries() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("unstable_tool")).thenReturn(ToolMetadata.builder()
            .id("unstable_tool")
            .title("Unstable Tool")
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.failure("temporary failure"));
        ToolRuntimeProperties retryProperties = new ToolRuntimeProperties();
        retryProperties.setCircuitBreakerFailureThreshold(10);
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            retryProperties,
            List.of(),
            List.of()
        );

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("unstable_tool")
            .runtimeMode("agent_chat")
            .requestId("req-default-tool-retry")
            .conversationId("conv-default-tool-retry")
            .userId("user-1")
            .allowedTools(List.of("unstable_tool"))
            .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build())
            .build());

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.output().getMetadata())
            .containsEntry("toolRetryAttempts", 3)
            .containsEntry("toolCallAttempt", 4)
            .containsEntry("toolCallMaxAttempts", 4);
        verify(toolRegistry, times(4)).executeEnhancedTool(any(), any());
    }

    @Test
    void doesNotRetryNonRetryableMcpContractRejection() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("mcp_contract_tool")).thenReturn(ToolMetadata.builder()
            .id("mcp_contract_tool")
            .title("MCP Contract Tool")
            .build());
        ToolOutput rejection = ToolOutput.failure("contract preflight failed");
        rejection.setMetadata(new java.util.LinkedHashMap<>(Map.of("mcpRetryable", false)));
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(rejection);
        ToolRuntimeProperties runtimeProperties = new ToolRuntimeProperties();
        runtimeProperties.setCircuitBreakerFailureThreshold(1);
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), runtimeProperties, List.of(), List.of());

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("mcp_contract_tool")
            .runtimeMode("interpretation_plan")
            .requestId("req-contract-rejection")
            .userId("user-1")
            .allowedTools(List.of("mcp_contract_tool"))
            .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build())
            .build());

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.output().getMetadata()).containsEntry("toolCallAttempt", 1);
        ToolRuntimeExecution second = service.execute(ToolRuntimeRequest.builder()
            .toolName("mcp_contract_tool")
            .runtimeMode("interpretation_plan")
            .requestId("req-contract-rejection-2")
            .userId("user-1")
            .allowedTools(List.of("mcp_contract_tool"))
            .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build())
            .build());
        assertThat(second.outcome()).isEqualTo("failed");
        assertThat(service.snapshot().openCircuits()).isZero();
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void workflowPageConfigurationControlsToolRetries() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("recovering_tool")).thenReturn(ToolMetadata.builder()
            .id("recovering_tool")
            .title("Recovering Tool")
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(
            ToolOutput.failure("temporary failure"),
            ToolOutput.success("recovered")
        );
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            new ToolRuntimeProperties(),
            List.of(),
            List.of()
        );

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("recovering_tool")
            .runtimeMode("agent_chat")
            .requestId("req-configured-tool-retry")
            .conversationId("conv-configured-tool-retry")
            .userId("user-1")
            .allowedTools(List.of("recovering_tool"))
            .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build())
            .attributes(Map.of(
                "mcpWorkflow", Map.of(
                    "enabled", true,
                    "workflow", "retry_workflow",
                    "executionStrategy", Map.of(
                        "mode", "sequential",
                        "stopOnError", true,
                        "toolRetryAttempts", 1
                    ),
                    "steps", List.of(
                        Map.of("step", 1, "tool", "recovering_tool", "required", true)
                    )
                )
            ))
            .build());

        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(execution.output().getDataAsString()).isEqualTo("recovered");
        assertThat(execution.output().getMetadata())
            .containsEntry("toolRetryAttempts", 1)
            .containsEntry("toolCallAttempt", 2)
            .containsEntry("toolCallMaxAttempts", 2);
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void deniesToolOutsideAllowedPolicy() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("sql_query")).thenReturn(ToolMetadata.builder()
            .id("sql_query")
            .title("SQL Query")
            .build());
        ToolRuntimeService service = new ToolRuntimeService(toolRegistry, new ObjectMapper(), properties(), List.of(), List.of());

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("sql_query")
            .runtimeMode("agent_chat")
            .requestId("req-1")
            .conversationId("conv-1")
            .userId("user-1")
            .allowedTools(List.of("document_search"))
            .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of("sql", "select 1")).build())
            .build());

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.output().getErrorMessage()).contains("not allowed");
        assertThat(execution.trace().getRuntimeMetadata()).containsEntry("outcome", "denied");
        assertThat(service.snapshot().deniedCalls()).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void attachesUnifiedGovernanceToReadonlyToolTraceAndAudit() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("db_read")).thenReturn(ToolMetadata.builder()
            .id("db_read")
            .title("DB Read")
            .riskLevel("low")
            .operationType("read")
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("rows"));
        List<ToolRuntimeAuditRecord> audits = new ArrayList<>();
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            List.of(),
            List.of(audits::add)
        );

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("db_read")
            .runtimeMode("agent_chat")
            .requestId("req-governance-read")
            .conversationId("conv-governance-read")
            .tenantId("tenant-a")
            .userId("user-a")
            .allowedTools(List.of("db_read"))
            .toolInput(ToolInput.builder().userId("user-a").parameters(Map.of("sql", "select 1")).build())
            .attributes(Map.of("roles", List.of("analyst"), "auditId", "audit-read-1"))
            .build());

        Map<String, Object> governance = (Map<String, Object>) execution.audit().get("governance");
        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(governance)
            .containsEntry("contractVersion", "tool_governance_v1")
            .containsEntry("tenantId", "tenant-a")
            .containsEntry("userId", "user-a")
            .containsEntry("riskLevel", "readonly")
            .containsEntry("policyDecision", "ALLOW")
            .containsEntry("confirmRequired", false)
            .containsEntry("auditId", "audit-read-1");
        assertThat((List<String>) governance.get("roles")).containsExactly("analyst");
        assertThat(execution.trace().getRuntimeMetadata().get("governance")).isEqualTo(governance);
        assertThat(audits).hasSize(1);
        assertThat(audits.get(0).runtimeMetadata().get("governance")).isEqualTo(governance);
    }

    @Test
    @SuppressWarnings("unchecked")
    void requiresConfirmationForNonMcpWriteToolThroughUnifiedGovernance() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("http_post")).thenReturn(ToolMetadata.builder()
            .id("http_post")
            .title("HTTP POST")
            .riskLevel("low")
            .operationType("write")
            .build());
        ToolRuntimeService service = new ToolRuntimeService(toolRegistry, new ObjectMapper(), properties(), List.of(), List.of());

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("http_post")
            .runtimeMode("agent_chat")
            .requestId("req-governance-write")
            .conversationId("conv-governance-write")
            .tenantId("tenant-a")
            .userId("user-a")
            .allowedTools(List.of("http_post"))
            .toolInput(ToolInput.builder().userId("user-a").parameters(Map.of("url", "https://example.com", "body", "{}")).build())
            .build());

        Map<String, Object> governance = (Map<String, Object>) execution.audit().get("governance");
        assertThat(execution.outcome()).isEqualTo("confirmation_required");
        assertThat(governance)
            .containsEntry("contractVersion", "tool_governance_v1")
            .containsEntry("riskLevel", "confirm_required")
            .containsEntry("policyDecision", "REQUIRE_CONFIRM")
            .containsEntry("confirmRequired", true)
            .containsEntry("confirmed", false);
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    void rateLimitRejectsSecondCallWithinWindow() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("web_search")).thenReturn(ToolMetadata.builder()
            .id("web_search")
            .title("Web Search")
            .isRateLimited(true)
            .maxCallsPerMinute(1)
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeService service = new ToolRuntimeService(toolRegistry, new ObjectMapper(), properties(), List.of(), List.of());

        ToolRuntimeRequest request = ToolRuntimeRequest.builder()
            .toolName("web_search")
            .runtimeMode("tool_direct")
            .requestId("req-2")
            .conversationId("conv-2")
            .userId("user-2")
            .allowedTools(List.of("web_search"))
            .toolInput(ToolInput.builder().userId("user-2").parameters(Map.of("query", "weather")).build())
            .build();

        ToolRuntimeExecution first = service.execute(request);
        ToolRuntimeExecution second = service.execute(request);

        assertThat(first.output().isSuccess()).isTrue();
        assertThat(second.output().isSuccess()).isFalse();
        assertThat(second.trace().getRuntimeMetadata()).containsEntry("outcome", "rate_limited");
        assertThat(service.snapshot().rateLimitedCalls()).isEqualTo(1);
        verify(toolRegistry, times(1)).executeEnhancedTool(any(), any());
    }

    @Test
    void timesOutLongRunningToolExecution() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("slow_tool")).thenReturn(ToolMetadata.builder()
            .id("slow_tool")
            .title("Slow Tool")
            .timeoutMillis(50L)
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenAnswer(invocation -> {
            Thread.sleep(250);
            return ToolOutput.success("late");
        });
        ToolRuntimeService service = new ToolRuntimeService(toolRegistry, new ObjectMapper(), properties(), List.of(), List.of());

        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName("slow_tool")
                .runtimeMode("agent_chat")
                .requestId("req-timeout-tool")
                .conversationId("conv-timeout-tool")
                .tenantId("tenant-1")
                .userId("user-timeout")
                .allowedTools(List.of("slow_tool"))
                .toolInput(ToolInput.builder().userId("user-timeout").parameters(Map.of()).build())
                .build());

            assertThat(execution.output().isSuccess()).isFalse();
            assertThat(execution.output().getExceptionType()).isEqualTo("TOOL_TIMEOUT");
            assertThat(execution.output().getErrorMessage()).contains("timed out");
            assertThat(execution.output().getMetadata()).containsEntry("retryable", false);
            assertThat(execution.outcome()).isEqualTo("failed");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void mcpToolExecutionHonorsConfiguredTimeout() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_web_search")).thenReturn(ToolMetadata.builder()
            .id("mcp_chatchat_mcp_server_web_search")
            .title("MCP Web Search")
            .categories(List.of("mcp"))
            .timeoutMillis(10L)
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenAnswer(invocation -> {
            Thread.sleep(80);
            return ToolOutput.success("search result");
        });
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setDefaultRetryAttempts(0);
        runtimeProperties.setCircuitBreakerFailureThreshold(10);
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), runtimeProperties, List.of(), List.of());

        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName("mcp_chatchat_mcp_server_web_search")
                .runtimeMode("agent_chat")
                .requestId("req-mcp-no-timeout")
                .conversationId("conv-mcp-no-timeout")
                .tenantId("tenant-1")
                .userId("user-mcp")
                .allowedTools(List.of("mcp_chatchat_mcp_server_web_search"))
                .toolInput(ToolInput.builder().userId("user-mcp").parameters(Map.of("query", "market")).build())
                .build());

            assertThat(execution.output().isSuccess()).isFalse();
            assertThat(execution.output().getExceptionType()).isEqualTo("TOOL_TIMEOUT");
            assertThat(execution.output().getErrorMessage()).contains("timed out");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void opensCircuitAfterRepeatedFailures() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("mcp_finance_quotes")).thenReturn(ToolMetadata.builder()
            .id("mcp_finance_quotes")
            .title("Finance Quotes")
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(
            ToolOutput.failure("boom-1"),
            ToolOutput.failure("boom-2")
        );
        ToolRuntimeProperties properties = properties();
        properties.setCircuitBreakerFailureThreshold(2);
        properties.setCircuitBreakerOpenSeconds(60);
        ToolRuntimeService service = new ToolRuntimeService(toolRegistry, new ObjectMapper(), properties, List.of(), List.of());

        ToolRuntimeRequest request = ToolRuntimeRequest.builder()
            .toolName("mcp_finance_quotes")
            .runtimeMode("agent_chat")
            .requestId("req-3")
            .conversationId("conv-3")
            .userId("user-3")
            .allowedTools(List.of("mcp_finance_quotes"))
            .toolInput(ToolInput.builder().userId("user-3").parameters(Map.of("query", "AAPL")).build())
            .build();

        ToolRuntimeExecution first = service.execute(request);
        ToolRuntimeExecution second = service.execute(request);
        ToolRuntimeExecution third = service.execute(request);

        assertThat(first.output().isSuccess()).isFalse();
        assertThat(second.output().isSuccess()).isFalse();
        assertThat(third.output().isSuccess()).isFalse();
        assertThat(third.trace().getRuntimeMetadata()).containsEntry("outcome", "circuit_open");
        assertThat(service.snapshot().openCircuits()).isEqualTo(1);
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void requiresConfirmationBeforeMediumRiskMcpToolExecutes() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("mcp_customer_asset")).thenReturn(ToolMetadata.builder()
            .id("mcp_customer_asset")
            .title("Customer Asset")
            .riskLevel("medium")
            .operationType("read")
            .categories(List.of("mcp"))
            .build());
        ToolRuntimeService service = new ToolRuntimeService(toolRegistry, new ObjectMapper(), properties(), List.of(), List.of());

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("mcp_customer_asset")
            .runtimeMode("agent_chat")
            .requestId("req-4")
            .conversationId("conv-4")
            .tenantId("tenant-1")
            .userId("user-4")
            .allowedTools(List.of("mcp_customer_asset"))
            .toolInput(ToolInput.builder().userId("user-4").parameters(Map.of("customer_id", "c-001")).build())
            .build());

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.outcome()).isEqualTo("confirmation_required");
        assertThat(execution.audit()).containsEntry("policyResult", "ask_before_execute");
        assertThat(execution.audit()).containsKey("confirmation");
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    void runtimeLevelForbiddenDeniesToolBeforeExecution() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("server_restart")).thenReturn(ToolMetadata.builder()
            .id("server_restart")
            .title("Server Restart")
            .runtimeLevel("forbidden")
            .riskLevel("high")
            .operationType("write")
            .build());
        ToolRuntimeService service = new ToolRuntimeService(toolRegistry, new ObjectMapper(), properties(), List.of(), List.of());

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("server_restart")
            .runtimeMode("agent_chat")
            .requestId("req-forbidden")
            .conversationId("conv-forbidden")
            .tenantId("tenant-ops")
            .userId("ops-user")
            .allowedTools(List.of("server_restart"))
            .toolInput(ToolInput.builder().userId("ops-user").parameters(Map.of("service", "nginx")).build())
            .build());

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.outcome()).isEqualTo("denied");
        assertThat(execution.audit()).containsEntry("runtimeLevel", "forbidden");
        assertThat(execution.audit().get("matchedPolicyRules").toString()).contains("runtime_level.forbidden=deny");
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    void requestRuntimeLevelCanRequireConfirmationForReadonlyTool() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("log_search")).thenReturn(ToolMetadata.builder()
            .id("log_search")
            .title("Log Search")
            .riskLevel("low")
            .operationType("read")
            .build());
        ToolRuntimeService service = new ToolRuntimeService(toolRegistry, new ObjectMapper(), properties(), List.of(), List.of());

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("log_search")
            .runtimeMode("agent_chat")
            .requestId("req-confirm-level")
            .conversationId("conv-confirm-level")
            .tenantId("tenant-ops")
            .userId("ops-user")
            .allowedTools(List.of("log_search"))
            .toolInput(ToolInput.builder().userId("ops-user").parameters(Map.of("query", "error")).build())
            .attributes(Map.of("runtimeLevel", "confirm_required"))
            .build());

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.outcome()).isEqualTo("confirmation_required");
        assertThat(execution.audit()).containsEntry("runtimeLevel", "confirm_required");
        assertThat(execution.audit()).containsKey("confirmation");
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void rememberedUserAllowOverridesAskToolAndParameterPolicies() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("document_search")).thenReturn(ToolMetadata.builder()
            .id("document_search")
            .title("Document Search")
            .riskLevel("low")
            .operationType("read")
            .categories(List.of("mcp"))
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(
            ToolOutput.success("ok-1"),
            ToolOutput.success("ok-2")
        );

        McpPolicyProperties mcpPolicy = new McpPolicyProperties();
        mcpPolicy.setToolPolicy(Map.of("document_search", "ask_before_execute"));
        mcpPolicy.setParameterPolicy(Map.of(
            "document_search",
            Map.of("document_ids", "ask_before_execute")
        ));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            mcpPolicy,
            List.of(),
            List.of()
        );

        ToolRuntimeRequest firstRequest = documentSearchRequest(Map.of());
        ToolRuntimeExecution first = service.execute(firstRequest);
        Map<String, Object> confirmation = (Map<String, Object>) first.audit().get("confirmation");
        String token = String.valueOf(confirmation.get("token"));

        ToolRuntimeExecution confirmed = service.execute(documentSearchRequest(Map.of(
            "mcpConfirmation",
            Map.of(
                "token", token,
                "approved", true,
                "remember", "tool_auto_execute"
            )
        )));
        ToolRuntimeExecution remembered = service.execute(firstRequest);

        assertThat(first.outcome()).isEqualTo("confirmation_required");
        assertThat(confirmed.output().isSuccess()).isTrue();
        assertThat(remembered.output().isSuccess()).isTrue();
        assertThat(remembered.audit().get("matchedPolicyRules").toString()).contains("user_tool_policy=auto_execute");
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void legacyWorkflowStepBudgetDoesNotCountIndependentToolCalls() {
        ToolRegistry registry = mock(ToolRegistry.class);
        String tool = "query_customer_basic_info";
        when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().id(tool).title("Lookup").build());
        when(registry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeService service = new ToolRuntimeService(registry, new ObjectMapper(), properties(),
            new McpPolicyProperties(), new McpWorkflowProperties(), List.of(), List.of());
        for (String key : List.of("maxSteps", "max_steps")) {
            var workflow = Map.of("enabled", true, "workflow", "lookup_" + key,
                "executionStrategy", Map.of(key, 6, "stopOnError", true),
                "steps", List.of(Map.of("step", 1, "tool", tool, "required", true)));
            for (int i = 0; i < 8; i++) {
                var request = agentWorkflowRequest(tool, workflow);
                request.getToolInput().setParameters(Map.of("index", i));
                assertThat(service.execute(request).output().isSuccess()).as("%s call %d", key, i+1).isTrue();
            }
        }
        verify(registry, times(16)).executeEnhancedTool(any(), any());
    }

    @Test
    void workflowDeniesSkippedRequiredStepAndAllowsAfterDependencyCompletes() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("query_customer_basic_info")).thenReturn(ToolMetadata.builder()
            .id("query_customer_basic_info")
            .title("Basic Info")
            .build());
        when(toolRegistry.getToolMetadata("query_customer_asset_summary")).thenReturn(ToolMetadata.builder()
            .id("query_customer_asset_summary")
            .title("Asset Summary")
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));

        McpWorkflowProperties workflowProperties = new McpWorkflowProperties();
        McpWorkflowProperties.WorkflowSpec workflow = new McpWorkflowProperties.WorkflowSpec();
        McpWorkflowProperties.WorkflowStep first = new McpWorkflowProperties.WorkflowStep();
        first.setStep(1);
        first.setTool("query_customer_basic_info");
        first.setRequired(true);
        McpWorkflowProperties.WorkflowStep second = new McpWorkflowProperties.WorkflowStep();
        second.setStep(2);
        second.setTool("query_customer_asset_summary");
        second.setRequired(true);
        workflow.setSteps(List.of(first, second));
        workflowProperties.setWorkflows(Map.of("customer_asset_analysis", workflow));

        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            new McpPolicyProperties(),
            workflowProperties,
            List.of(),
            List.of()
        );

        ToolRuntimeRequest skipped = workflowRequest("query_customer_asset_summary", Map.of());
        ToolRuntimeExecution denied = service.execute(skipped);
        assertThat(denied.output().isSuccess()).isFalse();
        assertThat(denied.output().getErrorMessage()).contains("required previous steps");
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());

        ToolRuntimeExecution firstExecution = service.execute(workflowRequest("query_customer_basic_info", Map.of()));
        ToolRuntimeExecution secondExecution = service.execute(skipped);

        assertThat(firstExecution.output().isSuccess()).isTrue();
        assertThat(secondExecution.output().isSuccess()).isTrue();
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void agentWorkflowConfigDeniesSkippedStepWithoutGlobalWorkflow() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("query_customer_basic_info")).thenReturn(ToolMetadata.builder()
            .id("query_customer_basic_info")
            .title("Basic Info")
            .build());
        when(toolRegistry.getToolMetadata("query_customer_asset_summary")).thenReturn(ToolMetadata.builder()
            .id("query_customer_asset_summary")
            .title("Asset Summary")
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));

        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            new McpPolicyProperties(),
            new McpWorkflowProperties(),
            List.of(),
            List.of()
        );

        Map<String, Object> workflowConfig = Map.of(
            "enabled", true,
            "workflow", "ops_agent_workflow",
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", true, "maxSteps", 4),
            "steps", List.of(
                Map.of("step", 1, "tool", "query_customer_basic_info", "required", true),
                Map.of("step", 2, "tool", "query_customer_asset_summary", "required", true)
            )
        );

        ToolRuntimeExecution denied = service.execute(agentWorkflowRequest(
            "query_customer_asset_summary",
            workflowConfig
        ));
        assertThat(denied.output().isSuccess()).isFalse();
        assertThat(denied.output().getErrorMessage()).contains("required previous steps");

        ToolRuntimeExecution firstExecution = service.execute(agentWorkflowRequest(
            "query_customer_basic_info",
            workflowConfig
        ));
        ToolRuntimeExecution secondExecution = service.execute(agentWorkflowRequest(
            "query_customer_asset_summary",
            workflowConfig
        ));

        assertThat(firstExecution.output().isSuccess()).isTrue();
        assertThat(secondExecution.output().isSuccess()).isTrue();
        assertThat(secondExecution.audit().get("matchedPolicyRules").toString()).contains("workflow.ops_agent_workflow.active");
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void runtimeSettingsOnlyDoNotBecomeEmptyInterpretationPlanWorkflow() {
        String toolName = "mcp_chatchat_mcp_server_data_query_query";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName)
            .title("Data query discovery")
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            new McpPolicyProperties(),
            new McpWorkflowProperties(),
            List.of(),
            List.of()
        );
        Map<String, Object> settingsOnly = Map.of(
            "enabled", true,
            "runtimeEnvironment", "DEV",
            "resultHandlingPolicy", Map.of("mode", "SUMMARIZE_AVAILABLE")
        );
        ToolRuntimeRequest request = ToolRuntimeRequest.builder()
            .toolName(toolName)
            .runtimeMode("interpretation_plan")
            .requestId("req-dynamic-plan")
            .conversationId("conv-dynamic-plan")
            .tenantId("tenant-1")
            .userId("user-1")
            .allowedTools(List.of(toolName))
            .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build())
            .attributes(Map.of(
                "mcpWorkflow", settingsOnly,
                "executionPlan", Map.of("workflow", "interpretation_plan", "tool", toolName)
            ))
            .build();

        ToolRuntimeExecution execution = service.execute(request);

        assertThat(execution.output().isSuccess()).isTrue();
        verify(toolRegistry).executeEnhancedTool(any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void dagFailureIsolationAllowsIndependentBranchButStillBlocksDependentBranch(boolean hasEdges) {
        List<String> names = List.of("source_read", "independent_read", "dependent_read");
        ToolRegistry registry = mock(ToolRegistry.class);
        names.forEach(tool -> when(registry.getToolMetadata(tool)).thenReturn(
            ToolMetadata.builder().id(tool).title(tool).build()));
        when(registry.executeEnhancedTool(any(), any()))
            .thenReturn(ToolOutput.failure("source unavailable"), ToolOutput.success("independent evidence"));
        ToolRuntimeService service = new ToolRuntimeService(registry, new ObjectMapper(), properties(),
            new McpPolicyProperties(), new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> workflow = Map.of("enabled", true,
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", true),
            "steps", List.of(Map.of("step", 1, "tool", names.get(0), "required", true),
                Map.of("step", 2, "tool", names.get(1), "required", true),
                Map.of("step", 3, "tool", names.get(2), "required", true)));
        List<Map<String, Object>> dag = List.of(
            Map.of("tool", names.get(0), "dependsOnTools", List.of()),
            Map.of("tool", names.get(1), "dependsOnTools", List.of()),
            Map.of("tool", names.get(2), "dependsOnTools", hasEdges ? List.of(names.get(0)) : List.of()));
        java.util.function.Function<String, ToolRuntimeRequest> request = tool -> ToolRuntimeRequest.builder()
            .toolName(tool).runtimeMode("interpretation_plan").requestId("req-isolated")
            .conversationId("conv-isolated").tenantId("tenant-1").userId("user-1").allowedTools(names)
            .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build())
            .attributes(Map.of("mcpWorkflow", workflow, "authoritativeWorkflowDag", dag,
                "dagDependencyIsolation", true)).build();

        assertThat(service.execute(request.apply(names.get(0))).output().isSuccess()).isFalse();
        assertThat(service.execute(request.apply(names.get(1))).output().isSuccess()).isTrue();
        if (hasEdges) {
            assertThat(service.execute(request.apply(names.get(2))).output().isSuccess()).isFalse();
        }
        verify(registry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void authoritativeDagOverridesStaleSequentialOrderForTemplateProtocol() {
        String asset = "mcp_chatchat_mcp_server_api_asset_query";
        String query = "mcp_chatchat_mcp_server_api_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String tool : List.of(asset, query, execute)) {
            when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
                .id(tool).title(tool).build());
        }
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> staleWorkflow = Map.of(
            "enabled", true,
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", true),
            "steps", List.of(
                Map.of("step", 1, "tool", asset, "required", true),
                Map.of("step", 2, "tool", execute, "required", true),
                Map.of("step", 3, "tool", query, "required", true)
            )
        );
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", asset, "dependsOnTools", List.of()),
            Map.of("tool", query, "dependsOnTools", List.of(asset)),
            Map.of("tool", execute, "dependsOnTools", List.of(query))
        );
        java.util.function.Function<String, ToolRuntimeRequest> request = tool -> ToolRuntimeRequest.builder()
            .toolName(tool)
            .runtimeMode("interpretation_plan")
            .requestId("req-authoritative-template-workflow")
            .conversationId("conv-authoritative-template-workflow")
            .tenantId("tenant-1")
            .userId("user-1")
            .allowedTools(List.of(asset, query, execute))
            .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build())
            .attributes(Map.of(
                "mcpWorkflow", staleWorkflow,
                "authoritativeWorkflowDag", authoritativeDag
            ))
            .build();

        ToolRuntimeExecution assetExecution = service.execute(request.apply(asset));
        ToolRuntimeExecution queryExecution = service.execute(request.apply(query));

        assertThat(assetExecution.output().isSuccess()).isTrue();
        assertThat(queryExecution.output().isSuccess()).isTrue();
        assertThat(queryExecution.audit().get("matchedPolicyRules").toString())
            .contains("authoritative_workflow_dag." + query + "=[" + asset + "]");
    }

    @Test
    @SuppressWarnings("unchecked")
    void agentWorkflowArrayDeniesDatabaseExecuteUntilDependenciesAndConfirmation() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String tool : List.of("asset_query", "template_query", "database_query", "database_execute")) {
            when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
                .id(tool)
                .title(tool)
                .riskLevel("low")
                .operationType("database_execute".equals(tool) ? "write" : "read")
                .categories(List.of("mcp"))
                .build());
        }
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));

        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            new McpPolicyProperties(),
            new McpWorkflowProperties(),
            List.of(),
            List.of()
        );

        List<Map<String, Object>> workflow = List.of(
            Map.of("step", "asset_discovery", "tool", "asset_query", "required", true, "dependsOn", List.of(),
                "confirmation", "none", "executionStrategy", "deterministic_first"),
            Map.of("step", "template_retrieval", "tool", "template_query", "required", true,
                "dependsOn", List.of("asset_discovery"), "confirmation", "none", "executionStrategy", "retrieve_rank_then_plan"),
            Map.of("step", "database_diagnosis", "tool", "database_query", "required", true,
                "dependsOn", List.of("asset_discovery", "template_retrieval"), "confirmation", "none", "executionStrategy", "read_only_query"),
            Map.of("step", "database_change", "tool", "database_execute", "required", false,
                "dependsOn", List.of("asset_discovery", "template_retrieval", "database_diagnosis"),
                "confirmation", "required_for_write", "executionStrategy", "confirm_then_execute")
        );
        List<String> tools = List.of("asset_query", "template_query", "database_query", "database_execute");

        ToolRuntimeExecution denied = service.execute(agentWorkflowRequest(
            "database_execute",
            workflow,
            tools,
            "req-db-workflow",
            "conv-db-workflow"
        ));
        assertThat(denied.output().isSuccess()).isFalse();
        assertThat(denied.output().getErrorMessage())
            .contains("required previous steps")
            .contains("asset_query", "template_query", "database_query");

        assertThat(service.execute(agentWorkflowRequest("asset_query", workflow, tools,
            "req-db-workflow", "conv-db-workflow")).output().isSuccess()).isTrue();
        assertThat(service.execute(agentWorkflowRequest("template_query", workflow, tools,
            "req-db-workflow", "conv-db-workflow")).output().isSuccess()).isTrue();
        assertThat(service.execute(agentWorkflowRequest("database_query", workflow, tools,
            "req-db-workflow", "conv-db-workflow")).output().isSuccess()).isTrue();

        ToolRuntimeExecution needsConfirmation = service.execute(agentWorkflowRequest(
            "database_execute",
            workflow,
            tools,
            "req-db-workflow",
            "conv-db-workflow"
        ));
        assertThat(needsConfirmation.outcome()).isEqualTo("confirmation_required");
        assertThat(needsConfirmation.audit().get("matchedPolicyRules").toString())
            .contains("workflow.agent_workflow.database_execute.confirmation=ask_before_execute");
        Map<String, Object> confirmation = (Map<String, Object>) needsConfirmation.audit().get("confirmation");
        String token = String.valueOf(confirmation.get("token"));

        ToolRuntimeExecution confirmed = service.execute(ToolRuntimeRequest.builder()
            .toolName("database_execute")
            .runtimeMode("agent_chat")
            .requestId("req-db-workflow")
            .conversationId("conv-db-workflow")
            .tenantId("tenant-1")
            .userId("user-agent-workflow")
            .allowedTools(tools)
            .toolInput(ToolInput.builder().userId("user-agent-workflow").parameters(Map.of()).build())
            .attributes(Map.of(
                "mcpWorkflow", workflow,
                "mcpConfirmation", Map.of(
                    "token", token,
                    "approved", true,
                    "decision", "allow_once"
                )
            ))
            .build());

        assertThat(confirmed.output().isSuccess()).isTrue();
        verify(toolRegistry, times(4)).executeEnhancedTool(any(), any());
    }

    @Test
    void agentWorkflowAutoExecuteOverridesParameterConfirmation() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("document_search")).thenReturn(ToolMetadata.builder()
            .id("document_search")
            .title("Document Search")
            .riskLevel("low")
            .operationType("read")
            .categories(List.of("mcp"))
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));

        McpPolicyProperties mcpPolicy = new McpPolicyProperties();
        mcpPolicy.setToolPolicy(Map.of("document_search", "ask_before_execute"));
        mcpPolicy.setParameterPolicy(Map.of(
            "document_search",
            Map.of("document_ids", "ask_before_execute")
        ));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            mcpPolicy,
            new McpWorkflowProperties(),
            List.of(),
            List.of()
        );

        Map<String, Object> workflowConfig = Map.of(
            "enabled", true,
            "workflow", "live_data_workflow",
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", true, "maxSteps", 6),
            "steps", List.of(
                Map.of(
                    "step", 1,
                    "tool", "mcp_chatchat_mcp_server_document_search",
                    "required", true,
                    "confirmation", "auto_execute"
                )
            )
        );

        ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
            .toolName("document_search")
            .runtimeMode("agent_chat")
            .requestId("req-agent-workflow-auto")
            .conversationId("conv-agent-workflow-auto")
            .tenantId("tenant-1")
            .userId("user-agent-workflow")
            .allowedTools(List.of("document_search"))
            .toolInput(ToolInput.builder()
                .userId("user-agent-workflow")
                .parameters(Map.of("query", "Kafka Connect", "document_ids", List.of("doc-1")))
                .build())
            .attributes(Map.of("mcpWorkflow", workflowConfig))
            .build());

        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(execution.audit().get("matchedPolicyRules").toString())
            .contains("tool_policy.document_search=ask_before_execute")
            .contains("workflow.live_data_workflow.document_search.confirmation=auto_execute");
        verify(toolRegistry, times(1)).executeEnhancedTool(any(), any());
    }

    @Test
    void hybridWorkflowAllowsParallelStageInAnyOrderBeforeNextStage() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(any())).thenReturn(ToolMetadata.builder().title("Tool").build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));

        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            new McpPolicyProperties(),
            new McpWorkflowProperties(),
            List.of(),
            List.of()
        );
        Map<String, Object> workflowConfig = Map.of(
            "enabled", true,
            "workflow", "hybrid_research",
            "executionStrategy", Map.of("mode", "hybrid", "stopOnError", true),
            "steps", List.of(
                Map.of(
                    "step", 1,
                    "name", "internal_retrieval",
                    "parallelSteps", List.of("mcp_xxx_document_search", "mcp_xxx_knowledge_search"),
                    "required", true
                ),
                Map.of("step", 2, "name", "external_verify", "tool", "mcp_xxx_web_search", "required", true)
            )
        );

        ToolRuntimeExecution deniedWeb = service.execute(agentWorkflowRequest(
            "mcp_xxx_web_search",
            workflowConfig,
            List.of("mcp_xxx_document_search", "mcp_xxx_knowledge_search", "mcp_xxx_web_search")
        ));
        assertThat(deniedWeb.output().isSuccess()).isFalse();
        assertThat(deniedWeb.output().getErrorMessage())
            .contains("mcp_xxx_document_search")
            .contains("mcp_xxx_knowledge_search");

        ToolRuntimeExecution knowledgeFirst = service.execute(agentWorkflowRequest(
            "mcp_xxx_knowledge_search",
            workflowConfig,
            List.of("mcp_xxx_document_search", "mcp_xxx_knowledge_search", "mcp_xxx_web_search")
        ));
        ToolRuntimeExecution webStillDenied = service.execute(agentWorkflowRequest(
            "mcp_xxx_web_search",
            workflowConfig,
            List.of("mcp_xxx_document_search", "mcp_xxx_knowledge_search", "mcp_xxx_web_search")
        ));
        ToolRuntimeExecution documentSecond = service.execute(agentWorkflowRequest(
            "mcp_xxx_document_search",
            workflowConfig,
            List.of("mcp_xxx_document_search", "mcp_xxx_knowledge_search", "mcp_xxx_web_search")
        ));
        ToolRuntimeExecution webAllowed = service.execute(agentWorkflowRequest(
            "mcp_xxx_web_search",
            workflowConfig,
            List.of("mcp_xxx_document_search", "mcp_xxx_knowledge_search", "mcp_xxx_web_search")
        ));

        assertThat(knowledgeFirst.output().isSuccess()).isTrue();
        assertThat(webStillDenied.output().isSuccess()).isFalse();
        assertThat(webStillDenied.output().getErrorMessage()).contains("mcp_xxx_document_search");
        assertThat(documentSecond.output().isSuccess()).isTrue();
        assertThat(webAllowed.output().isSuccess()).isTrue();
        verify(toolRegistry, times(3)).executeEnhancedTool(any(), any());
    }

    @Test
    void workflowFailureDoesNotLeakAcrossRequestsInSameConversation() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata("mcp_chatchat_mcp_server_web_search")).thenReturn(ToolMetadata.builder()
            .id("mcp_chatchat_mcp_server_web_search")
            .title("Web Search")
            .categories(List.of("mcp"))
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(
            ToolOutput.failure("network failed"),
            ToolOutput.success("fresh result")
        );

        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            new McpPolicyProperties(),
            new McpWorkflowProperties(),
            List.of(),
            List.of()
        );
        Map<String, Object> workflowConfig = Map.of(
            "enabled", true,
            "workflow", "live_data_workflow",
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", true),
            "steps", List.of(
                Map.of("step", 1, "tool", "mcp_chatchat_mcp_server_web_search", "required", true)
            )
        );

        ToolRuntimeExecution failed = service.execute(agentWorkflowRequest(
            "mcp_chatchat_mcp_server_web_search",
            workflowConfig,
            List.of("mcp_chatchat_mcp_server_web_search"),
            "req-live-data-1",
            "conv-live-data"
        ));
        ToolRuntimeExecution nextRequest = service.execute(agentWorkflowRequest(
            "mcp_chatchat_mcp_server_web_search",
            workflowConfig,
            List.of("mcp_chatchat_mcp_server_web_search"),
            "req-live-data-2",
            "conv-live-data"
        ));

        assertThat(failed.output().isSuccess()).isFalse();
        assertThat(nextRequest.output().isSuccess()).isTrue();
        assertThat(nextRequest.output().getDataAsString()).isEqualTo("fresh result");
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void workflowFailureDoesNotBlockRewrittenPlanAttemptInSameRun() {
        String toolName = "mcp_chatchat_mcp_server_database_asset_search";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName)
            .title("Database asset search")
            .categories(List.of("mcp"))
            .build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(
            ToolOutput.failure("invalid planner input"),
            ToolOutput.success("repaired asset result")
        );
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            new McpPolicyProperties(),
            new McpWorkflowProperties(),
            List.of(),
            List.of()
        );
        Map<String, Object> workflowConfig = Map.of(
            "enabled", true,
            "workflow", "database_fact_workflow",
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", true),
            "steps", List.of(Map.of("step", 1, "tool", toolName, "required", true))
        );

        ToolRuntimeExecution failed = service.execute(agentWorkflowAttemptRequest(toolName, workflowConfig, 0));
        ToolRuntimeExecution stoppedInSameAttempt = service.execute(agentWorkflowAttemptRequest(toolName, workflowConfig, 0));
        ToolRuntimeExecution rewrittenAttempt = service.execute(agentWorkflowAttemptRequest(toolName, workflowConfig, 1));

        assertThat(failed.output().isSuccess()).isFalse();
        assertThat(stoppedInSameAttempt.output().getErrorMessage()).contains("previous required step failed");
        assertThat(rewrittenAttempt.output().isSuccess()).isTrue();
        assertThat(rewrittenAttempt.output().getDataAsString()).isEqualTo("repaired asset result");
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void successfulWorkflowDependenciesAreInheritedAcrossPlanAttemptsInSameRun() {
        List<String> tools = List.of("database_asset_search", "database_ops_template_search", "sql_query_execute");
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        tools.forEach(tool -> when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
            .id(tool).title(tool).categories(List.of("mcp")).build()));
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> workflow = diagnosticWorkflow(tools);

        ToolRuntimeExecution asset = service.execute(diagnosticAttemptRequest(
            tools.get(0), workflow, tools, 0, "asset-a"));
        ToolRuntimeExecution templates = service.execute(diagnosticAttemptRequest(
            tools.get(1), workflow, tools, 1, "asset-a"));
        ToolRuntimeExecution sql = service.execute(diagnosticAttemptRequest(
            tools.get(2), workflow, tools, 2, "asset-a"));

        assertThat(asset.output().isSuccess()).isTrue();
        assertThat(templates.output().isSuccess()).isTrue();
        assertThat(sql.output().isSuccess()).isTrue();
        verify(toolRegistry, times(3)).executeEnhancedTool(any(), any());
    }

    @Test
    void workflowDependenciesMatchConfiguredFullMcpNamesToRuntimeShortNames() {
        List<String> runtimeTools = List.of(
            "database_asset_search",
            "database_ops_template_search",
            "sql_query_execute"
        );
        List<String> configuredTools = runtimeTools.stream()
            .map(tool -> "mcp_chatchat_mcp_server_" + tool)
            .toList();
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        runtimeTools.forEach(tool -> when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
            .id(tool).title(tool).categories(List.of("mcp")).build()));
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> workflow = diagnosticWorkflow(configuredTools);

        ToolRuntimeExecution asset = service.execute(diagnosticAttemptRequest(
            runtimeTools.get(0), workflow, runtimeTools, 0, "asset-a"));
        ToolRuntimeExecution templates = service.execute(diagnosticAttemptRequest(
            runtimeTools.get(1), workflow, runtimeTools, 1, "asset-a"));
        ToolRuntimeExecution sql = service.execute(diagnosticAttemptRequest(
            runtimeTools.get(2), workflow, runtimeTools, 2, "asset-a"));

        assertThat(asset.output().isSuccess()).isTrue();
        assertThat(templates.output().isSuccess()).isTrue();
        assertThat(sql.output().isSuccess()).isTrue();
        verify(toolRegistry, times(3)).executeEnhancedTool(any(), any());
    }

    @Test
    void workflowDependenciesMatchAnUnseenRuntimeNamespaceWithoutServerSpecificRules() {
        List<String> runtimeTools = List.of(
            "database_asset_search",
            "database_ops_template_search",
            "sql_query_execute"
        );
        String namespace = "mcp_tenant_" + System.nanoTime() + "_capability_gateway_";
        List<String> configuredTools = runtimeTools.stream().map(namespace::concat).toList();
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        runtimeTools.forEach(tool -> when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
            .id(tool).title(tool).categories(List.of("mcp")).build()));
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> workflow = diagnosticWorkflow(configuredTools);

        for (int index = 0; index < runtimeTools.size(); index++) {
            ToolRuntimeExecution execution = service.execute(diagnosticAttemptRequest(
                runtimeTools.get(index), workflow, runtimeTools, index, "asset-dynamic"));
            assertThat(execution.output().isSuccess()).isTrue();
        }

        verify(toolRegistry, times(3)).executeEnhancedTool(any(), any());
    }

    @Test
    void completedWorkflowFactForOneAssetCannotSatisfyAnotherAsset() {
        List<String> tools = List.of("database_asset_search", "database_ops_template_search", "sql_query_execute");
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        tools.forEach(tool -> when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
            .id(tool).title(tool).categories(List.of("mcp")).build()));
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> workflow = diagnosticWorkflow(tools);

        assertThat(service.execute(diagnosticAttemptRequest(
            tools.get(0), workflow, tools, 0, "asset-a")).output().isSuccess()).isTrue();
        ToolRuntimeExecution blocked = service.execute(diagnosticAttemptRequest(
            tools.get(1), workflow, tools, 1, "asset-b"));
        ToolRuntimeExecution sameAsset = service.execute(diagnosticAttemptRequest(
            tools.get(1), workflow, tools, 1, "asset-a"));

        assertThat(blocked.output().isSuccess()).isFalse();
        assertThat(blocked.output().getErrorMessage()).contains("required previous steps");
        assertThat(blocked.audit())
            .containsEntry("executionStatus", "BLOCKED")
            .containsEntry("blockedBeforeInvocation", true)
            .containsEntry("blockedReason", "workflow_dependency_unsatisfied")
            .containsEntry("remoteToolInvoked", false);
        assertThat(sameAsset.output().isSuccess()).isTrue();
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void canonicalAssetIdCanContinueAWorkflowWhenDagPreservesTheDiscoveredAlias() {
        List<String> tools = List.of("generated_asset_search", "generated_template_search");
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        tools.forEach(tool -> when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
            .id(tool).title(tool).categories(List.of("mcp")).build()));
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> workflow = Map.of(
            "enabled", true,
            "workflow", "generated_diagnostic",
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", true, "maxSteps", 4),
            "steps", List.of(
                Map.of("step", 1, "tool", tools.get(0), "required", true),
                Map.of("step", 2, "tool", tools.get(1), "required", true)
            )
        );

        ToolRuntimeExecution discovered = service.execute(diagnosticAliasRequest(
            tools.get(0), workflow, tools, 0,
            Map.of("executionContext", Map.of("assetName", "generated-target-alias")),
            Map.of()
        ));
        ToolRuntimeExecution dependent = service.execute(diagnosticAliasRequest(
            tools.get(1), workflow, tools, 1,
            Map.of("executionContext", Map.of("assetId", "generated-canonical-id")),
            Map.of("workflowContext", Map.of("workflowTargetRef", "generated-target-alias"))
        ));

        assertThat(discovered.output().isSuccess()).isTrue();
        assertThat(dependent.output().isSuccess()).isTrue();
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void sequentialBatchPreservesOrderAndContinuesAfterOneFailure() throws Exception {
        String shortName = "sql_query_execute";
        String fullName = "mcp_chatchat_mcp_server_sql_query_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String tool : List.of(shortName, fullName)) {
            when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
                .id(tool).title(tool).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        }
        List<String> executedTemplates = new ArrayList<>();
        when(toolRegistry.executeEnhancedTool(any(), any())).thenAnswer(invocation -> {
            ToolInput input = invocation.getArgument(1);
            String template = String.valueOf(input.getParameters().get("templateCode"));
            executedTemplates.add(template);
            return "ORACLE_LOCKS".equals(template)
                ? ToolOutput.failure("lock query failed")
                : ToolOutput.success(Map.of("template", template));
        });
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setDefaultRetryAttempts(0);
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), runtimeProperties, new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        List<Map<String, Object>> calls = List.of(
            batchCall("instance", shortName, "ORACLE_INSTANCE_STATUS"),
            batchCall("sessions", fullName, "ORACLE_SESSION_OVERVIEW"),
            batchCall("locks", shortName, "ORACLE_LOCKS"),
            batchCall("events", fullName, "ORACLE_SYSTEM_EVENTS"),
            batchCall("tablespace", shortName, "ORACLE_TABLESPACE_SIZE")
        );

        ToolRuntimeExecution execution = service.execute(batchRequest(calls, false, Map.of()));
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(result.status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(result.summary().success()).isEqualTo(4);
        assertThat(result.summary().failed()).isEqualTo(1);
        assertThat(result.summary().remoteToolInvocations()).isEqualTo(5);
        assertThat(result.summary().total()).isEqualTo(result.results().size()).isEqualTo(5);
        assertThat(execution.audit())
            .containsEntry("declaredCheckCount", 5)
            .containsEntry("compiledCallCount", 5)
            .containsEntry("executedCallCount", 5)
            .containsEntry("resultCount", 5)
            .containsEntry("batchResultCountConsistent", true);
        assertThat(result.results()).extracting(item -> item.callId())
            .containsExactly("instance", "sessions", "locks", "events", "tablespace");
        assertThat(result.results()).extracting(item -> item.assetId())
            .containsOnly("asset-a");
        assertThat(result.results()).extracting(item -> item.assetDisplayName())
            .containsOnly("Oracle DEV");
        assertThat(result.results()).extracting(item -> item.assetToolName())
            .containsOnly("db_query_oracle_dev");
        assertThat(result.results()).extracting(item -> item.sequence())
            .containsExactly(1, 2, 3, 4, 5);
        assertThat(executedTemplates).containsExactly(
            "ORACLE_INSTANCE_STATUS",
            "ORACLE_SESSION_OVERVIEW",
            "ORACLE_LOCKS",
            "ORACLE_SYSTEM_EVENTS",
            "ORACLE_TABLESPACE_SIZE"
        );
        assertThat(execution.trace().getOutput())
            .startsWith("{")
            .contains("\"batchId\"")
            .contains("\"templateCode\":\"ORACLE_INSTANCE_STATUS\"")
            .contains("\"templateCode\":\"ORACLE_TABLESPACE_SIZE\"")
            .doesNotContain("ToolCallBatchResult[");
        assertThat(new ObjectMapper().readTree(execution.trace().getOutput()).path("results"))
            .hasSize(5);
    }

    @Test
    void allFailedBatchCannotReportSuccessfulOuterExecution() {
        String toolName = "api_template_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(registry.executeEnhancedTool(any(), any()))
            .thenReturn(ToolOutput.failure("local contract rejection"));
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setDefaultRetryAttempts(0);
        runtimeProperties.setCircuitBreakerFailureThreshold(10);
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), runtimeProperties, List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(batchRequest(List.of(
                batchCall("orders", toolName, "ORDERS"),
                batchCall("assets", toolName, "ASSETS")
            ), false, Map.of()));
            ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

            assertThat(result.status()).isEqualTo("FAILED");
            assertThat(result.summary().success()).isZero();
            assertThat(result.summary().failed()).isEqualTo(2);
            assertThat(execution.output().isSuccess()).isFalse();
            assertThat(execution.output().getExceptionType()).isEqualTo("FAILED");
            assertThat(execution.output().getErrorMessage())
                .contains("Tool call batch completed with status FAILED")
                .contains("orders[TOOL_FAILED]: local contract rejection")
                .contains("assets[TOOL_FAILED]: local contract rejection");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void qpsLimitIsSharedWithinTenantButIsolatedAcrossTenants() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata("shared_tool")).thenReturn(ToolMetadata.builder()
            .id("shared_tool").title("Shared Tool").build());
        when(registry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success("ok"));
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setDefaultMaxCallsPerSecond(1);
        ToolRuntimeService service = new ToolRuntimeService(registry, new ObjectMapper(), runtimeProperties, List.of(), List.of());
        try {
            java.util.function.BiFunction<String, String, ToolRuntimeExecution> call = (tenant, user) ->
                service.execute(ToolRuntimeRequest.builder().toolName("shared_tool").runtimeMode("tool_direct")
                    .requestId(tenant + user).conversationId("conv").tenantId(tenant).userId(user)
                    .allowedTools(List.of("shared_tool"))
                    .toolInput(ToolInput.builder().userId(user).parameters(Map.of()).build()).build());

            assertThat(call.apply("tenant-a", "user-1").output().isSuccess()).isTrue();
            assertThat(call.apply("tenant-a", "user-2").output().isSuccess()).isFalse();
            assertThat(call.apply("tenant-b", "user-1").output().isSuccess()).isTrue();
            verify(registry, times(2)).executeEnhancedTool(any(), any());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void oversizedBatchChildRemainsFullyReviewableWhenExternalStoreIsDisabled() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata("large_tool")).thenReturn(ToolMetadata.builder()
            .id("large_tool").title("Large Tool").build());
        when(registry.executeEnhancedTool(any(), any()))
            .thenReturn(ToolOutput.success(Map.of("stdout", "container-row\n".repeat(20_000))));
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setMaxOutputBytes(16_384);
        ToolRuntimeService service = new ToolRuntimeService(
            registry, new ObjectMapper(), runtimeProperties, List.of(), List.of());
        try {
            ToolRuntimeExecution execution = service.execute(ToolRuntimeRequest.builder()
                .toolName("large_tool").runtimeMode("agent_chat").requestId("run-1:container_status")
                .conversationId("conversation-1").tenantId("tenant-1").userId("user-1")
                .allowedTools(List.of("large_tool"))
                .toolInput(ToolInput.builder().userId("user-1").parameters(Map.of()).build()).build());
            assertThat(execution.output().getData()).isInstanceOfSatisfying(Map.class, reference ->
                assertThat(reference.get("stdout").toString()).hasSize("container-row\n".length() * 20_000));

            ToolCallResult child = new ToolCallResult(
                "container_status", "large_tool", "CHECK_CONTAINERS", "host-1",
                "SUCCESS", 20L, "audit-evidence", execution.output().getData(), Map.of());
            ToolCallBatchResult batch = new ToolCallBatchResult(
                "diagnostic-step-3", "SEQUENTIAL", "start", "end", "SUCCESS",
                new ToolCallBatchResult.Summary(1, 1, 0, 0, 0, 1), List.of(child));

            assertThat(service.resolveBatchOutputForEvidenceReview(batch).results().get(0).output())
                .isInstanceOfSatisfying(Map.class, resolved ->
                    assertThat(resolved.get("stdout")).asString().contains("container-row"));
        } finally {
            service.shutdown();
        }
    }

    @Test
    void optionalNonTemplateToolDoesNotInheritUnrelatedMandatorySequence() {
        String query = "mcp_chatchat_mcp_server_api_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        String independent = "mcp_chatchat_mcp_server_financial_data_search";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(independent)).thenReturn(ToolMetadata.builder()
            .id(independent).title("financial data").categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(toolRegistry.executeEnhancedTool(eq(independent), any()))
            .thenReturn(ToolOutput.success(Map.of("records", List.of())));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> workflow = Map.of(
            "enabled", true,
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", false),
            "steps", List.of(
                Map.of("step", 1, "tool", query, "required", true),
                Map.of("step", 2, "tool", execute, "required", true),
                Map.of("step", 3, "tool", independent, "required", false)
            )
        );
        List<Map<String, Object>> mandatoryDag = List.of(
            Map.of("tool", query, "dependsOnTools", List.of()),
            Map.of("tool", execute, "dependsOnTools", List.of(query))
        );
        ToolRuntimeRequest request = ToolRuntimeRequest.builder()
            .toolName(independent)
            .runtimeMode("interpretation_plan")
            .requestId("optional-independent")
            .conversationId("optional-independent-conversation")
            .tenantId("tenant-1")
            .userId("user-1")
            .allowedTools(List.of(query, execute, independent))
            .toolInput(ToolInput.builder().parameters(Map.of("query", "market context")).build())
            .attributes(Map.of("mcpWorkflow", workflow, "authoritativeWorkflowDag", mandatoryDag))
            .build();

        ToolRuntimeExecution result = service.execute(request);

        assertThat(result.output().isSuccess()).isTrue();
        assertThat(result.audit().get("matchedPolicyRules")).asString()
            .contains("authoritative_workflow_dag.optional_tool." + independent);
        verify(toolRegistry).executeEnhancedTool(eq(independent), any());
    }

    @Test
    void preflightBlockedTemplateIsRecordedAndDoesNotStopExecutableTemplates() {
        String toolName = "api_template_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        List<String> invoked = new ArrayList<>();
        when(toolRegistry.executeEnhancedTool(any(), any())).thenAnswer(invocation -> {
            ToolInput input = invocation.getArgument(1);
            invoked.add(String.valueOf(input.getParameters().get("templateCode")));
            return ToolOutput.success(Map.of("records", List.of()));
        });
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> first = batchCall("orders", toolName, "orders");
        Map<String, Object> blocked = new LinkedHashMap<>(batchCall("positions", toolName, "positions"));
        blocked.put("preflightErrorCode", "TEMPLATE_REQUIRED_PARAMETERS_MISSING");
        blocked.put("preflightMessage", "Required template parameters are unavailable: [accountId]");
        Map<String, Object> third = batchCall("balance", toolName, "balance");

        ToolRuntimeExecution execution = service.execute(
            batchRequest(List.of(first, blocked, third), false,
                Map.of("runtimeOwnedTemplatePreflight", true)));
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(result.status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(result.summary().success()).isEqualTo(2);
        assertThat(result.summary().blocked()).isEqualTo(1);
        assertThat(result.summary().remoteToolInvocations()).isEqualTo(2);
        assertThat(result.results()).extracting(ToolCallResult::callId)
            .containsExactly("orders", "positions", "balance");
        assertThat(result.results().get(1).status()).isEqualTo("BLOCKED");
        assertThat(result.results().get(1).invoked()).isFalse();
        assertThat(result.results().get(1).error())
            .containsEntry("code", "TEMPLATE_REQUIRED_PARAMETERS_MISSING");
        assertThat(invoked).containsExactly("orders", "balance");
    }

    @Test
    @SuppressWarnings("unchecked")
    void templateDeclaredRequiredFieldsReduceQualityWithoutReducingExecutionCoverage() {
        String toolName = "sql_query_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenAnswer(invocation -> {
            ToolInput input = invocation.getArgument(1);
            String template = String.valueOf(input.getParameters().get("templateCode"));
            return "ORACLE_INSTANCE_STATUS".equals(template)
                ? ToolOutput.success(Map.of("rows", List.of(Map.of("INSTANCE_NAME", "oraclewind", "STATUS", "OPEN"))))
                : ToolOutput.success(Map.of("rows", List.of(Map.of("TABLESPACE_NAME", "USERS", "SIZE_MB", 500))));
        });
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> instance = new LinkedHashMap<>(
            batchCall("instance_status", toolName, "ORACLE_INSTANCE_STATUS"));
        instance.put("requiredFields", List.of("INSTANCE_NAME", "STATUS"));
        Map<String, Object> tablespace = new LinkedHashMap<>(
            batchCall("tablespace", toolName, "ORACLE_TABLESPACE_HEALTH"));
        tablespace.put("requiredMetrics", List.of(
            "TABLESPACE_NAME", "TOTAL_MB", "USED_MB", "FREE_MB", "USED_PERCENT"));
        tablespace.put("purpose", "capacity_health");
        tablespace.put("healthCapability", true);

        ToolRuntimeExecution execution = service.execute(
            batchRequest(List.of(instance, tablespace), false, Map.of()));
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(result.status()).isEqualTo("SUCCESS");
        assertThat(result.summary().success()).isEqualTo(2);
        assertThat(result.summary().failed()).isZero();
        assertThat(result.results()).extracting(ToolCallResult::status)
            .containsExactly("SUCCESS", "SUCCESS");
        assertThat(result.results().get(1).evidencePolicy().requiredMetrics())
            .containsExactly("TABLESPACE_NAME", "TOTAL_MB", "USED_MB", "FREE_MB", "USED_PERCENT");
        assertThat(result.results().get(1).error()).isEmpty();
    }

    @Test
    void batchResultCannotClaimSuccessWhenDeclaredAndReturnedCountsDiffer() {
        ToolCallBatchResult result = new ToolCallBatchResult(
            "incomplete-batch",
            "SEQUENTIAL",
            "start",
            "end",
            "SUCCESS",
            new ToolCallBatchResult.Summary(5, 1, 0, 0, 0, 1),
            List.of(new ToolCallResult(
                "instance_status",
                "sql_query_execute",
                "ORACLE_INSTANCE_STATUS",
                "asset-a",
                "SUCCESS",
                10,
                "evidence-1",
                Map.of("STATUS", "OPEN"),
                Map.of()
            ))
        );

        assertThat(result.status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(result.summary().total()).isEqualTo(5);
        assertThat(result.results()).hasSize(1);
    }

    @Test
    void compilationGapProducesExplicitNotExecutedResultAndCardinality() {
        String toolName = "sql_query_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(toolRegistry.executeEnhancedTool(any(), any()))
            .thenReturn(ToolOutput.success(Map.of("ok", true)));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        List<Map<String, Object>> calls = List.of(
            batchCall("instance_status", toolName, "ORACLE_INSTANCE_STATUS"),
            batchCall("current_sessions", toolName, "ORACLE_SESSION_OVERVIEW"),
            batchCall("lock_wait", toolName, "ORACLE_LOCKS"),
            batchCall("system_wait_events", toolName, "ORACLE_SYSTEM_EVENTS")
        );
        Map<String, Object> attributes = Map.of(
            "diagnosticRunId", "run-oracle",
            "diagnosticDeclaredCheckCount", 5,
            "diagnosticCompiledCallCount", 4,
            "diagnosticMissingAuthorizedCheckIds", List.of("tablespace_usage")
        );

        ToolRuntimeExecution execution = service.execute(batchRequest(calls, false, attributes));
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(result.status()).isEqualTo("BATCH_COMPILATION_INCOMPLETE");
        assertThat(result.cardinality())
            .isEqualTo(new ToolCallBatchResult.Cardinality(5, 4, 4, 4));
        assertThat(result.results()).hasSize(5);
        assertThat(result.results().get(4)).satisfies(missing -> {
            assertThat(missing.callId()).isEqualTo("tablespace_usage");
            assertThat(missing.checkId()).isEqualTo("tablespace_usage");
            assertThat(missing.status()).isEqualTo("NOT_EXECUTED");
            assertThat(missing.invoked()).isFalse();
            assertThat(missing.error()).containsEntry("code", "AUTHORIZED_TEMPLATE_NOT_FOUND");
        });
    }

    @Test
    void diagnosticBatchRejectsDuplicateCallsMissingAssetAndCrossAssetMixing() {
        String toolName = "sql_query_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> diagnostic = Map.of("diagnosticDeclaredCheckCount", 2);

        ToolRuntimeExecution duplicate = service.execute(batchRequest(List.of(
            batchCall("same", toolName, "ONE"),
            batchCall("same", toolName, "TWO")
        ), false, diagnostic));
        ToolRuntimeExecution missingAsset = service.execute(batchRequest(List.of(
            Map.of(
                "callId", "one",
                "toolName", toolName,
                "arguments", Map.of("templateCode", "ONE")
            )
        ), false, Map.of("diagnosticDeclaredCheckCount", 1)));
        ToolRuntimeExecution crossAsset = service.execute(batchRequest(List.of(
            batchCall("one", toolName, "ONE"),
            Map.of(
                "callId", "two",
                "toolName", toolName,
                "arguments", Map.of(
                    "templateCode", "TWO",
                    "executionContext", Map.of("assetId", "asset-b")
                )
            )
        ), false, diagnostic));

        assertThat(duplicate.output().getExceptionType()).isEqualTo("BATCH_CALL_ID_INVALID");
        assertThat(missingAsset.output().getExceptionType()).isEqualTo("BATCH_ASSET_ID_REQUIRED");
        assertThat(crossAsset.output().getExceptionType()).isEqualTo("BATCH_ASSET_MISMATCH");
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    void diagnosticBatchChildrenInheritCanonicalAssetFromOuterExecutionContext() {
        String toolName = "sql_query_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(toolRegistry.executeEnhancedTool(any(), any()))
            .thenReturn(ToolOutput.success(Map.of("status", "ok")));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        List<Map<String, Object>> calls = List.of(
            Map.of("callId", "innodb_status", "toolName", toolName,
                "arguments", Map.of("templateCode", "MYSQL_INNODB_STATUS")),
            Map.of("callId", "global_status", "toolName", toolName,
                "arguments", Map.of("templateCode", "MYSQL_GLOBAL_STATUS"))
        );
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("batchId", "mysql-innodb-health");
        parameters.put("executionMode", "SEQUENTIAL");
        parameters.put("stopOnFailure", false);
        parameters.put("executionContext", Map.of(
            "assetId", "asset-livedata-223",
            "assetDisplayName", "LiveData测试库_223"));
        parameters.put("calls", calls);
        ToolRuntimeRequest request = ToolRuntimeRequest.builder()
            .toolName(toolName)
            .runtimeMode("interpretation_plan")
            .requestId("req-innodb-batch")
            .conversationId("conv-innodb-batch")
            .tenantId("tenant-1")
            .userId("user-batch")
            .allowedTools(List.of(toolName))
            .toolInput(ToolInput.builder().userId("user-batch").parameters(parameters).build())
            .attributes(Map.of("diagnosticDeclaredCheckCount", 2))
            .build();

        ToolRuntimeExecution execution = service.execute(request);

        assertThat(execution.output().isSuccess()).isTrue();
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();
        assertThat(result.results()).extracting(ToolCallResult::assetId)
            .containsOnly("asset-livedata-223");
        assertThat(result.results()).extracting(ToolCallResult::assetDisplayName)
            .containsOnly("LiveData测试库_223");
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void diagnosticBatchAllowsMultipleEndpointAssetsOnlyThroughDiscoveryTemplateAuthorization() {
        String toolName = "http_request_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(toolRegistry.executeEnhancedTool(any(), any()))
            .thenReturn(ToolOutput.success(Map.of("ok", true)));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        List<Map<String, Object>> calls = List.of(
            Map.of(
                "callId", "cluster_metrics",
                "toolName", toolName,
                "arguments", Map.of(
                    "templateId", "HTTP_CLUSTER_METRICS",
                    "executionContext", Map.of("assetId", "endpoint-cluster"))),
            Map.of(
                "callId", "node_metrics",
                "toolName", toolName,
                "arguments", Map.of(
                    "templateId", "HTTP_NODE_METRICS",
                    "executionContext", Map.of("assetId", "endpoint-nodes")))
        );
        Map<String, Object> attributes = Map.of(
            "diagnosticDeclaredCheckCount", 2,
            "diagnosticTemplateAssetAuthorizationRequired", true,
            "diagnosticAuthorizedTemplateAssets", Map.of(
                "HTTP_CLUSTER_METRICS", "endpoint-cluster",
                "HTTP_NODE_METRICS", "endpoint-nodes")
        );

        ToolRuntimeExecution execution = service.execute(batchRequest(calls, false, attributes));

        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(((ToolCallBatchResult) execution.output().getData()).results()).hasSize(2);
        verify(toolRegistry, times(2)).executeEnhancedTool(any(), any());
    }

    @Test
    void diagnosticBatchRejectsEndpointAssetThatDoesNotMatchItsDiscoveredTemplate() {
        String toolName = "http_request_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        List<Map<String, Object>> calls = List.of(Map.of(
            "callId", "cluster_metrics",
            "toolName", toolName,
            "arguments", Map.of(
                "templateId", "HTTP_CLUSTER_METRICS",
                "executionContext", Map.of("assetId", "endpoint-injected"))
        ));
        Map<String, Object> attributes = Map.of(
            "diagnosticDeclaredCheckCount", 1,
            "diagnosticTemplateAssetAuthorizationRequired", true,
            "diagnosticAuthorizedTemplateAssets", Map.of(
                "HTTP_CLUSTER_METRICS", "endpoint-cluster")
        );

        ToolRuntimeExecution execution = service.execute(batchRequest(calls, false, attributes));

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.output().getExceptionType()).isEqualTo("BATCH_TEMPLATE_ASSET_MISMATCH");
        assertThat(execution.output().getErrorMessage()).contains("asset authorized for template");
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    void emptyDiagnosticResultUsesPerCheckTemplatePolicy() {
        String toolName = "sql_query_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.success(List.of()));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> emptyIsHealthy = new LinkedHashMap<>(batchCall("locks", toolName, "ORACLE_LOCKS"));
        emptyIsHealthy.put("emptyResultIsSuccess", true);
        Map<String, Object> emptyNeedsRows =
            new LinkedHashMap<>(batchCall("sessions", toolName, "ORACLE_SESSION_OVERVIEW"));
        emptyNeedsRows.put("emptyResultIsSuccess", false);

        ToolRuntimeExecution execution = service.execute(batchRequest(
            List.of(emptyIsHealthy, emptyNeedsRows),
            false,
            Map.of("diagnosticDeclaredCheckCount", 2)
        ));
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

        assertThat(result.status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(result.results()).extracting(ToolCallResult::status)
            .containsExactly("SUCCESS", "RESULT_MISSING");
        assertThat(result.results()).extracting(ToolCallResult::evidenceUsable)
            .containsExactly(true, false);
    }

    @Test
    void failureIsolatedBatchLayerIgnoresLegacyStopFlagAndReturnsEveryFailure() {
        String toolName = "sql_query_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.failure("first failed"));
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setDefaultRetryAttempts(0);
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), runtimeProperties, new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        List<Map<String, Object>> calls = List.of(
            batchCall("first", toolName, "ONE"),
            batchCall("second", toolName, "TWO"),
            batchCall("third", toolName, "THREE")
        );

        ToolRuntimeExecution execution = service.execute(batchRequest(calls, true, Map.of()));
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.output().getExceptionType()).isEqualTo("FAILED");
        assertThat(result.status()).isEqualTo("FAILED");
        assertThat(result.summary().failed()).isEqualTo(3);
        assertThat(result.summary().skipped()).isZero();
        assertThat(result.results()).extracting(item -> item.status())
            .containsExactly("FAILED", "FAILED", "FAILED");
        assertThat(result.results()).allSatisfy(item ->
            assertThat(item.error()).containsEntry("message", "first failed"));
        assertThat(execution.audit())
            .containsEntry("failureIsolatedBatchExecution", true)
            .containsEntry("templateExecutionLayer", true)
            .containsEntry("failureIsolation", true)
            .containsEntry("requestedStopOnFailureIgnored", true);
        verify(toolRegistry, times(3)).executeEnhancedTool(any(), any());
    }

    @Test
    void explicitUnlockedStrictPolicyCanRejectACompletedFailedBatch() {
        String toolName = "sql_query_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(ToolOutput.failure("child failed"));
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setDefaultRetryAttempts(0);
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), runtimeProperties, new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> strictPolicy = Map.of(
            "resultHandlingPolicy", Map.of(
                "overrideAllowed", true,
                "mode", "STRICT_BATCH_SUCCESS",
                "continueOnPartialSuccess", false,
                "failRunWhenAnyChildFails", true
            )
        );

        ToolRuntimeExecution execution = service.execute(batchRequest(
            List.of(batchCall("first", toolName, "ONE")), false, strictPolicy));

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.output().getExceptionType()).isEqualTo("FAILED");
        assertThat(execution.audit()).containsEntry("resultHandlingPolicy", "STRICT_BATCH_SUCCESS");
    }

    @Test
    void batchResolvesSemanticChildToolNameToRegisteredExecutor() {
        String registeredTool = "mcp_chatchat_mcp_server_api_template_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(registeredTool)).thenReturn(ToolMetadata.builder()
            .id(registeredTool).title("API template executor").categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(toolRegistry.executeEnhancedTool(eq(registeredTool), any()))
            .thenReturn(ToolOutput.success(Map.of("records", List.of())));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        ToolRuntimeRequest request = ToolRuntimeRequest.builder()
            .toolName(registeredTool)
            .runtimeMode("interpretation_plan")
            .requestId("semantic-batch")
            .conversationId("semantic-conversation")
            .tenantId("tenant-1")
            .userId("user-1")
            .allowedTools(List.of(registeredTool))
            .toolInput(ToolInput.builder().parameters(Map.of(
                "executionMode", "SEQUENTIAL",
                "stopOnFailure", false,
                "calls", List.of(Map.of(
                    "callId", "customer-orders",
                    "toolName", "api_template_execute",
                    "arguments", Map.of("templateId", "runtime-selected-template", "parameters", Map.of())
                ))
            )).build())
            .build();

        ToolRuntimeExecution execution = service.execute(request);
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(result.summary().success()).isEqualTo(1);
        assertThat(result.results()).singleElement().satisfies(child ->
            assertThat(child.toolName()).isEqualTo(registeredTool));
        verify(toolRegistry).executeEnhancedTool(eq(registeredTool), any());
    }

    @Test
    void executesBatchForCapabilityDeclaredExecutorWithNoKnownToolFamilyName() {
        String toolName = "tenant_operation_gateway";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName)
            .title("Tenant operation gateway")
            .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution")))
            .build());
        when(toolRegistry.executeEnhancedTool(eq(toolName), any()))
            .thenReturn(ToolOutput.success(Map.of("records", List.of(Map.of("status", "ok")))));
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        ToolRuntimeRequest request = ToolRuntimeRequest.builder()
            .toolName(toolName)
            .runtimeMode("interpretation_plan")
            .requestId("capability-batch")
            .conversationId("capability-conversation")
            .tenantId("tenant-1")
            .userId("user-1")
            .allowedTools(List.of(toolName))
            .toolInput(ToolInput.builder().parameters(Map.of(
                "executionMode", "SEQUENTIAL",
                "calls", List.of(Map.of(
                    "callId", "operation-1",
                    "toolName", toolName,
                    "arguments", Map.of("templateId", "maintained-contract")
                ))
            )).build())
            .build();

        ToolRuntimeExecution execution = service.execute(request);
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

        assertThat(execution.output().isSuccess()).isTrue();
        assertThat(result.summary().success()).isEqualTo(1);
        assertThat(result.results()).singleElement().satisfies(child ->
            assertThat(child.toolName()).isEqualTo(toolName));
        verify(toolRegistry).executeEnhancedTool(eq(toolName), any());
    }

    @Test
    void expiredDiagnosticDeadlineBlocksWholeBatchWithoutRemoteCalls() {
        String toolName = "sql_query_execute";
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(toolName)).thenReturn(ToolMetadata.builder()
            .id(toolName).title(toolName).categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        List<Map<String, Object>> calls = List.of(
            batchCall("first", toolName, "ONE"),
            batchCall("second", toolName, "TWO")
        );

        ToolRuntimeExecution execution = service.execute(batchRequest(
            calls, false, Map.of("__agentDeadlineAt", System.currentTimeMillis() - 1)));
        ToolCallBatchResult result = (ToolCallBatchResult) execution.output().getData();

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(result.status()).isEqualTo("TIME_BUDGET_EXHAUSTED");
        assertThat(result.summary().remoteToolInvocations()).isZero();
        assertThat(result.results()).extracting(item -> item.status())
            .containsExactly("TIME_BUDGET_EXHAUSTED", "NOT_EXECUTED");
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    void rejectsOversizedBatchBeforeAnyRemoteInvocation() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(any())).thenReturn(ToolMetadata.builder()
            .id("sql_query_execute").categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setMaxBatchPayloadBytes(1024);
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), runtimeProperties, new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        Map<String, Object> oversized = Map.of(
            "callId", "large",
            "toolName", "sql_query_execute",
            "arguments", Map.of("templateCode", "CHECK", "value", "x".repeat(2_000))
        );

        ToolRuntimeExecution execution = service.execute(batchRequest(List.of(oversized), false, Map.of()));

        assertThat(execution.output().isSuccess()).isFalse();
        assertThat(execution.output().getExceptionType()).isEqualTo("BATCH_PAYLOAD_TOO_LARGE");
        assertThat(execution.audit())
            .containsEntry("blockedBeforeInvocation", true)
            .containsEntry("remoteToolInvoked", false);
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    void requiredPublicationExecutesAllWindowsAndRetainsBlockedChild() {
        String tool = "sql_query_execute";
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().id(tool)
            .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        when(registry.executeEnhancedTool(eq(tool), any()))
            .thenReturn(ToolOutput.success(Map.of("records", List.of(Map.of("amount", 1)))));
        var policy = properties();
        policy.setMaxBatchCalls(10);
        var service = new ToolRuntimeService(registry, new ObjectMapper(), policy, new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        var calls = java.util.stream.IntStream.range(0, 20)
            .mapToObj(i -> batchCall("call-" + i, tool, "CHECK_" + i))
            .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        var blocked = new LinkedHashMap<>(calls.get(3));
        blocked.put("preflightErrorCode", "TEMPLATE_PARAMETER_PROTOCOL_INVALID");
        calls.set(3, blocked);
        var request = batchRequest(calls, false, Map.of("runtimeRequiredPublicationBatch", true,
            "runtimeOwnedTemplatePreflight", true, "runtimeParallelReadOnlyBatchAuthorized", true));
        var input = new LinkedHashMap<>(request.getToolInput().getParameters());
        input.put("executionMode", "PARALLEL_READ_ONLY");
        request.getToolInput().setParameters(input);
        var result = (ToolCallBatchResult) service.execute(request).output().getData();

        assertThat(result.results()).extracting(child -> child.callId())
            .containsExactlyElementsOf(java.util.stream.IntStream.range(0, 20).mapToObj(i -> "call-" + i).toList());
        assertThat(result.results().get(3).status()).isEqualTo("BLOCKED");
        assertThat(result.results().get(3).error()).containsEntry("code", "TEMPLATE_PARAMETER_PROTOCOL_INVALID");
        verify(registry, times(19)).executeEnhancedTool(eq(tool), any());
    }

    @Test
    void rejectsCallLimitAndNestedBatchBeforeAnyRemoteInvocation() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(any())).thenReturn(ToolMetadata.builder()
            .id("sql_query_execute").categories(List.of("mcp"))
                .metadata(Map.of("capabilities", List.of("template_execution", "batch_execution"))).build());
        ToolRuntimeProperties runtimeProperties = properties();
        runtimeProperties.setMaxBatchCalls(1);
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), runtimeProperties, new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());

        ToolRuntimeExecution tooMany = service.execute(batchRequest(List.of(
            batchCall("one", "sql_query_execute", "ONE"),
            batchCall("two", "sql_query_execute", "TWO")
        ), false, Map.of()));
        Map<String, Object> nested = Map.of(
            "callId", "nested",
            "toolName", "sql_query_execute",
            "arguments", Map.of(
                "executionMode", "SEQUENTIAL",
                "calls", List.of(batchCall("inner", "sql_query_execute", "INNER"))
            )
        );
        ToolRuntimeExecution nestedResult = service.execute(batchRequest(List.of(nested), false, Map.of()));

        assertThat(tooMany.output().getExceptionType()).isEqualTo("BATCH_CALL_LIMIT_EXCEEDED");
        assertThat(nestedResult.output().getExceptionType()).isEqualTo("BATCH_NESTING_NOT_ALLOWED");
        assertThat(tooMany.audit()).containsEntry("remoteToolInvoked", false);
        assertThat(nestedResult.audit()).containsEntry("remoteToolInvoked", false);
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    void rejectsNonWhitelistedOuterOrChildBatchTool() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getToolMetadata(any())).thenReturn(ToolMetadata.builder().build());
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry, new ObjectMapper(), properties(), new McpPolicyProperties(),
            new McpWorkflowProperties(), List.of(), List.of());
        ToolRuntimeRequest invalidOuter = batchRequest(
            List.of(batchCall("one", "sql_query_execute", "ONE")), false, Map.of());
        invalidOuter.setToolName("document_search");
        Map<String, Object> invalidChild = Map.of(
            "callId", "unsafe",
            "toolName", "document_search",
            "arguments", Map.of("query", "not allowed in batch")
        );

        ToolRuntimeExecution outer = service.execute(invalidOuter);
        ToolRuntimeExecution child = service.execute(batchRequest(List.of(invalidChild), false, Map.of()));

        assertThat(outer.output().getExceptionType()).isEqualTo("BATCH_TOOL_NOT_ALLOWED");
        assertThat(child.output().getExceptionType()).isEqualTo("BATCH_TOOL_NOT_ALLOWED");
        verify(toolRegistry, never()).executeEnhancedTool(any(), any());
    }

    @Test
    void failedSequentialStepCountsAsAttemptSoFallbackCanContinueWhenStopOnErrorIsDisabled() {
        String assetSearch = "database_asset_search";
        String templateSearch = "database_template_search";
        String hostFallback = "host_resource_query";
        List<String> tools = List.of(assetSearch, templateSearch, hostFallback);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (String tool : tools) {
            when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
                .id(tool)
                .title(tool)
                .categories(List.of("mcp"))
                .build());
        }
        when(toolRegistry.executeEnhancedTool(any(), any())).thenReturn(
            ToolOutput.success(Map.of("asset", "DEV database")),
            ToolOutput.failure("invalid optional selector"),
            ToolOutput.success(Map.of("cpuPct", 22, "memoryPct", 48, "diskPct", 61))
        );
        ToolRuntimeService service = new ToolRuntimeService(
            toolRegistry,
            new ObjectMapper(),
            properties(),
            new McpPolicyProperties(),
            new McpWorkflowProperties(),
            List.of(),
            List.of()
        );
        Map<String, Object> workflowConfig = Map.of(
            "enabled", true,
            "workflow", "environment_health_analysis",
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", false),
            "steps", List.of(
                Map.of("step", 1, "tool", assetSearch, "required", true),
                Map.of("step", 2, "tool", templateSearch, "required", true),
                Map.of("step", 3, "tool", hostFallback, "required", true)
            )
        );

        ToolRuntimeExecution assetResult = service.execute(agentWorkflowRequest(
            assetSearch, workflowConfig, tools, "req-health-fallback", "conv-health-fallback"));
        ToolRuntimeExecution templateResult = service.execute(agentWorkflowRequest(
            templateSearch, workflowConfig, tools, "req-health-fallback", "conv-health-fallback"));
        ToolRuntimeExecution fallbackResult = service.execute(agentWorkflowRequest(
            hostFallback, workflowConfig, tools, "req-health-fallback", "conv-health-fallback"));

        assertThat(assetResult.output().isSuccess()).isTrue();
        assertThat(templateResult.output().isSuccess()).isFalse();
        assertThat(fallbackResult.output().isSuccess()).isTrue();
        assertThat(fallbackResult.output().getData()).isEqualTo(
            Map.of("cpuPct", 22, "memoryPct", 48, "diskPct", 61));
        verify(toolRegistry, times(3)).executeEnhancedTool(any(), any());
    }

    private ToolRuntimeProperties properties() {
        ToolRuntimeProperties properties = new ToolRuntimeProperties();
        properties.setEnforceAllowedTools(true);
        properties.setCircuitBreakerFailureThreshold(3);
        properties.setCircuitBreakerOpenSeconds(30);
        properties.setDefaultRetryAttempts(0);
        return properties;
    }

    private ToolRuntimeRequest workflowRequest(String toolName, Map<String, Object> parameters) {
        return ToolRuntimeRequest.builder()
            .toolName(toolName)
            .runtimeMode("agent_chat")
            .requestId("req-workflow")
            .conversationId("conv-workflow")
            .tenantId("tenant-1")
            .userId("user-workflow")
            .allowedTools(List.of("query_customer_basic_info", "query_customer_asset_summary"))
            .toolInput(ToolInput.builder().userId("user-workflow").parameters(parameters).build())
            .attributes(Map.of("executionPlan", Map.of("workflow", "customer_asset_analysis")))
            .build();
    }

    private ToolRuntimeRequest agentWorkflowRequest(String toolName, Object workflowConfig) {
        return agentWorkflowRequest(toolName, workflowConfig, List.of("query_customer_basic_info", "query_customer_asset_summary"));
    }

    private ToolRuntimeRequest agentWorkflowRequest(String toolName, Object workflowConfig, List<String> allowedTools) {
        return agentWorkflowRequest(toolName, workflowConfig, allowedTools, "req-agent-workflow", "conv-agent-workflow");
    }

    private ToolRuntimeRequest agentWorkflowRequest(String toolName,
                                                    Object workflowConfig,
                                                    List<String> allowedTools,
                                                    String requestId,
                                                    String conversationId) {
        return ToolRuntimeRequest.builder()
            .toolName(toolName)
            .runtimeMode("agent_chat")
            .requestId(requestId)
            .conversationId(conversationId)
            .tenantId("tenant-1")
            .userId("user-agent-workflow")
            .allowedTools(allowedTools)
            .toolInput(ToolInput.builder().userId("user-agent-workflow").parameters(Map.of()).build())
            .attributes(Map.of("mcpWorkflow", workflowConfig))
            .build();
    }

    private ToolRuntimeRequest agentWorkflowAttemptRequest(String toolName,
                                                           Object workflowConfig,
                                                           int attempt) {
        return ToolRuntimeRequest.builder()
            .toolName(toolName)
            .runtimeMode("interpretation_plan")
            .requestId("req-rewrite-attempt")
            .conversationId("conv-rewrite-attempt")
            .tenantId("tenant-1")
            .userId("user-agent-workflow")
            .allowedTools(List.of(toolName))
            .toolInput(ToolInput.builder().userId("user-agent-workflow").parameters(Map.of()).build())
            .attributes(Map.of(
                "mcpWorkflow", workflowConfig,
                "__agentRunId", "run-rewrite-attempt",
                "workflowExecutionAttempt", attempt
            ))
            .build();
    }

    private Map<String, Object> diagnosticWorkflow(List<String> tools) {
        return Map.of(
            "enabled", true,
            "workflow", "database_diagnostic",
            "executionStrategy", Map.of("mode", "sequential", "stopOnError", true, "maxSteps", 8),
            "steps", List.of(
                Map.of("step", 1, "tool", tools.get(0), "required", true),
                Map.of("step", 2, "tool", tools.get(1), "required", true),
                Map.of("step", 3, "tool", tools.get(2), "required", true)
            )
        );
    }

    private ToolRuntimeRequest diagnosticAttemptRequest(String toolName,
                                                        Object workflowConfig,
                                                        List<String> allowedTools,
                                                        int attempt,
                                                        String assetId) {
        return ToolRuntimeRequest.builder()
            .toolName(toolName)
            .runtimeMode("interpretation_plan")
            .requestId("req-diagnostic-" + attempt + "-" + toolName)
            .conversationId("conv-diagnostic")
            .tenantId("tenant-1")
            .userId("user-diagnostic")
            .allowedTools(allowedTools)
            .toolInput(ToolInput.builder()
                .userId("user-diagnostic")
                .parameters(Map.of("executionContext", Map.of("assetId", assetId)))
                .build())
            .attributes(Map.of(
                "mcpWorkflow", workflowConfig,
                "__agentRunId", "run-diagnostic",
                "workflowExecutionAttempt", attempt
            ))
            .build();
    }

    private ToolRuntimeRequest diagnosticAliasRequest(String toolName,
                                                      Object workflowConfig,
                                                      List<String> allowedTools,
                                                      int attempt,
                                                      Map<String, Object> parameters,
                                                      Map<String, Object> additionalAttributes) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("mcpWorkflow", workflowConfig);
        attributes.put("__agentRunId", "run-generated-alias");
        attributes.put("workflowExecutionAttempt", attempt);
        attributes.putAll(additionalAttributes);
        return ToolRuntimeRequest.builder()
            .toolName(toolName)
            .runtimeMode("interpretation_plan")
            .requestId("req-generated-alias-" + attempt)
            .conversationId("conv-generated-alias")
            .tenantId("tenant-generated-alias")
            .userId("user-generated-alias")
            .allowedTools(allowedTools)
            .toolInput(ToolInput.builder()
                .userId("user-generated-alias")
                .parameters(parameters)
                .build())
            .attributes(attributes)
            .build();
    }

    private Map<String, Object> batchCall(String callId, String toolName, String templateCode) {
        return Map.of(
            "callId", callId,
            "toolName", toolName,
            "arguments", Map.of(
                "executionContext", Map.of(
                    "assetId", "asset-a",
                    "assetDisplayName", "Oracle DEV",
                    "assetToolName", "db_query_oracle_dev"
                ),
                "templateCode", templateCode
            )
        );
    }

    private ToolRuntimeRequest batchRequest(List<Map<String, Object>> calls,
                                            boolean stopOnFailure,
                                            Map<String, Object> attributes) {
        List<String> allowedTools = calls.stream()
            .map(call -> String.valueOf(call.get("toolName")))
            .distinct()
            .toList();
        return ToolRuntimeRequest.builder()
            .toolName(allowedTools.get(0))
            .runtimeMode("interpretation_plan")
            .requestId("req-batch")
            .conversationId("conv-batch")
            .tenantId("tenant-1")
            .userId("user-batch")
            .allowedTools(allowedTools)
            .toolInput(ToolInput.builder()
                .userId("user-batch")
                .parameters(Map.of(
                    "batchId", "oracle-health",
                    "executionMode", "SEQUENTIAL",
                    "stopOnFailure", stopOnFailure,
                    "calls", calls
                ))
                .build())
            .attributes(attributes)
            .build();
    }

    private ToolRuntimeRequest documentSearchRequest(Map<String, Object> attributes) {
        return ToolRuntimeRequest.builder()
            .toolName("document_search")
            .runtimeMode("agent_chat")
            .requestId("req-document-search")
            .conversationId("conv-document-search")
            .tenantId("tenant-1")
            .userId("user-document-search")
            .allowedTools(List.of("document_search"))
            .toolInput(ToolInput.builder()
                .userId("user-document-search")
                .parameters(Map.of("query", "PushGateway Prometheus", "document_ids", List.of("doc-1")))
                .build())
            .attributes(attributes)
            .build();
    }
}
