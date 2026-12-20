package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.retrieval.ClineDiscoveryPort;
import com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.tool.ToolRuntimeProperties;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.config.ModelsConfig;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.mcp.capability.McpTemplateSelectionScope;
import com.chatchat.common.tool.ToolMetadata;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NativeDiscoveryReviewTest {
    private static com.chatchat.common.kernel.KernelDataScope progressScope(
            com.chatchat.common.kernel.KernelDataScope original) {
        return org.mockito.ArgumentMatchers.argThat(actual -> {
            if (actual == null) return false;
            var attributes = new java.util.LinkedHashMap<>(actual.attributes());
            var observer = attributes.remove(com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.PROGRESS_OBSERVER);
            return observer instanceof java.util.function.Consumer<?> &&
                original.equals(new com.chatchat.common.kernel.KernelDataScope(actual.tenantId(),actual.userId(),
                    actual.requestId(),actual.conversationId(),actual.runId(),actual.environment(),attributes));
        });
    }


    private static final Map<String, Object> TEMPLATE = Map.of(
        "templateId", "approved", "title", "Capacity", "description", "Read capacity",
        "parameterSchema", Map.of("type", "object"));
    private final ChatModel legacyModel = mock(ChatModel.class);
    private final ClineTemplateParameterPort cline = mock(ClineTemplateParameterPort.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final KernelDataScope scope = new KernelDataScope("tenant", "user", "request", "conversation",
        "run", null, Map.of());
    private final BooleanSupplier cancelled = () -> false;

    @Test
    void extractsMissingLiteralAssetTermsBeforeAnUnboundCatalogBridgeSelectsAssets() {
        String name = "published_catalog_bridge";
        String question = "请分析节点 blue集群_223 的运行状态";
        when(registry.getToolMetadata(name)).thenReturn(ToolMetadata.builder().id(name).metadata(Map.of(
            "authorizedAssetCatalog", true,
            com.chatchat.common.tool.ToolWorkflowContract.METADATA_KEY,
            com.chatchat.common.tool.ToolWorkflowContract.declaration(
                com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY, "published-protocol", "catalog-result.v1")
        )).build());
        var discovery = mock(ClineDiscoveryPort.class);
        when(discovery.propose(any(), eq("model"), eq(1), eq(ClineDiscoveryPort.Stage.SEARCH_TERMS), any(), eq(cancelled)))
            .thenAnswer(call -> {
                assertThat(call.<Map<String, Object>>getArgument(4)).containsEntry("question", question);
                return Map.of("queryTerms", List.of("blue集群_223", "invented target"));
            });
        var json = new ObjectMapper();
        var runtime = new ToolRuntimeService(registry, json, new ToolRuntimeProperties(), List.of(), List.of());
        var engine = new AgentOrchestrationEngine(legacyModel, registry, runtime, json, new ModelsConfig());
        engine.setClineDiscoveryPort(discovery);
        var step = new InterpretationPlan.Step(1, "mcp_tool", name, Map.of(), List.of(), null, null);
        var input = Map.<String, Object>of("catalogMode", "AUTHORIZED_CATALOG", "stage", "template");
        var execution = new InterpretationPlanRuntime.ExecutionRequest(null, registry, List.of(name), "tenant",
            "request", "conversation", "user", Map.of("originalUserQuery", question));
        var request = new InterpretationPlanRuntime.StepInputEnrichmentRequest(step, input, Map.of(), execution);

        var enriched = engine.enrichPlanSearchInput("unrelated summary", request, scope, "model", cancelled);
        assertThat(enriched).containsEntry("filters", Map.of("queryTerms", List.of("blue集群_223")))
            .containsEntry("catalogMode", "AUTHORIZED_CATALOG").containsEntry("stage", "template");
        var known = new InterpretationPlanRuntime.StepInputEnrichmentRequest(step, enriched, Map.of(), execution);
        assertThat(engine.enrichPlanSearchInput(question, known, scope, "model", cancelled)).isEqualTo(enriched);
        var interpreted = new InterpretationPlanRuntime.ExecutionRequest(null, registry, List.of(name), "tenant",
            "request", "conversation", "user", Map.of("originalUserQuery", question,
                "plannerEnhancementAssetSearchKeywords", List.of("blue集群_223")));
        var reuse = new InterpretationPlanRuntime.StepInputEnrichmentRequest(step, input, Map.of(), interpreted);
        assertThat(engine.enrichPlanSearchInput("unrelated summary", reuse, scope, "model", cancelled)).isEqualTo(enriched);
        var bound = Map.<String, Object>of("catalogMode", "AUTHORIZED_CATALOG", "stage", "asset",
            "filters", Map.of("assetIds", List.of("catalog-asset")));
        var afterSelection = new InterpretationPlanRuntime.StepInputEnrichmentRequest(step, bound, Map.of(), execution);
        assertThat(engine.enrichPlanSearchInput(question, afterSelection, scope, "model", cancelled)).isEqualTo(bound);
        var templateStage = Map.<String, Object>of("catalogMode", "AUTHORIZED_CATALOG", "stage", "template",
            "filters", Map.of("assetIds", List.of("catalog-asset"), "queryTerms", List.of("runtime metrics")));
        var templateRequest = new InterpretationPlanRuntime.StepInputEnrichmentRequest(step, templateStage, Map.of(), execution);
        assertThat(engine.enrichPlanSearchInput(question, templateRequest, scope, "model", cancelled)).isEqualTo(templateStage);
        verify(discovery).propose(any(), eq("model"), eq(1), eq(ClineDiscoveryPort.Stage.SEARCH_TERMS), any(), eq(cancelled));
        verifyNoInteractions(legacyModel);
    }

    @Test
    void selectsAuthorizedCandidatesWithoutExtractingParameters() {
        when(cline.selectTemplates(progressScope(scope), eq("model"), eq(2), eq("Show capacity"),
            eq(List.of(TEMPLATE)), any(),
            eq(cancelled))).thenReturn(List.of(TEMPLATE));

        var review = review(false);

        assertThat(review.satisfied()).isTrue();
        assertThat(review.metadata()).containsEntry("selectedTemplateIds", List.of("approved"))
            .containsEntry("toolResultReviewMode", "CLINE_TEMPLATE_SELECTION")
            .containsEntry("toolResultReviewModelCalls", 0)
            .doesNotContainKey("parameterProtocols");
        verify(cline, org.mockito.Mockito.never()).propose(any(), any(), eq(2), any(), any(), any(), any());
        verifyNoInteractions(legacyModel);
    }

    @Test
    void rejectsAChoiceOutsideTheAuthorizedCatalog() {
        when(cline.selectTemplates(progressScope(scope), eq("model"), eq(2), eq("Show capacity"),
            any(), any(),
            eq(cancelled))).thenReturn(List.of(Map.of("templateId", "unknown")));

        assertThat(review(false).metadata())
            .containsEntry("candidateSelectionErrorCode", "CLINE_TEMPLATE_SELECTION_UNAVAILABLE")
            .containsEntry("selectedTemplateIds", List.of());
        verifyNoInteractions(legacyModel);
    }

    @Test
    void surfacesEvidencePublicationFailureWithoutAdmittingTemplates() {
        when(cline.selectTemplates(progressScope(scope), eq("model"), eq(2), eq("Show capacity"),
            any(), any(),
            eq(cancelled))).thenThrow(new ClineTemplateParameterPort.EvidencePublicationException());

        assertThat(review(false).metadata())
            .containsEntry("candidateSelectionErrorCode", "EVIDENCE_COMMIT_FAILED")
            .containsEntry("selectedTemplateIds", List.of())
            .containsEntry("mcpDiscoverySucceeded", true)
            .doesNotContainKey("parameterProtocols");
        verifyNoInteractions(legacyModel);
    }

    @Test
    void sendsTheCurrentAuthorizedCatalogPageToCline() {
        when(cline.selectTemplates(progressScope(scope), eq("model"), eq(2), eq("Show capacity"),
            eq(List.of(TEMPLATE)), eq(Map.of("publicationScope", Map.of("completeSupply", false),
                "hasMoreTemplates", true)),
            eq(cancelled))).thenReturn(List.of(TEMPLATE));

        assertThat(review(true).metadata()).containsEntry("selectedTemplateIds", List.of("approved"));
        verifyNoInteractions(legacyModel);
    }

    @Test
    void preservesCompletenessForAFixedRequiredPublication() {
        var tool = mock(ToolMetadata.class);
        when(tool.getMetadata()).thenReturn(Map.of(McpTemplateSelectionScope.METADATA_KEY,
            McpTemplateSelectionScope.fixedBinding("sql_datasource").toMetadata()));
        when(registry.getToolMetadata("authorized_template_search")).thenReturn(tool);

        assertThat(review(true).metadata()).containsEntry("candidateSelectionErrorCode", "INCOMPLETE_TEMPLATE_PUBLICATION");
        verifyNoInteractions(cline, legacyModel);
    }

    @Test
    void scopesFixedSupplyToModelSelection() {
        var candidates = fixedCandidates();
        when(cline.selectTemplates(progressScope(scope), eq("model"), eq(2), eq("Show capacity"),
            any(), any(), eq(cancelled))).thenReturn(List.of(TEMPLATE));
        assertThat(review(false, candidates, true).metadata())
            .containsEntry("selectedTemplateIds", List.of("approved"))
            .containsEntry("candidateDecisionOwner", "CLINE")
            .containsEntry("publishedDataSupply", true)
            .doesNotContainKey("publishedOptionalTemplateIds");
    }

    @Test
    void emptyOrForeignSelectionNeverFallsBackToPublication() {
        var candidates = fixedCandidates();
        when(cline.selectTemplates(any(), any(), eq(2), any(), any(), any(), any()))
            .thenReturn(List.of()).thenReturn(List.of(Map.of("templateId", "foreign")));
        for (int i = 0; i < 2; i++) {
            assertThat(review(false, candidates, true).metadata())
                .containsEntry("selectedTemplateIds", List.of())
                .containsKey("candidateSelectionErrorCode")
                .doesNotContainKey("publishedDataSupply");
        }
    }

    private List<Map<String, Object>> fixedCandidates() {
        var tool = mock(ToolMetadata.class);
        when(tool.getMetadata()).thenReturn(Map.of(McpTemplateSelectionScope.METADATA_KEY,
            McpTemplateSelectionScope.fixedBinding("sql_datasource").toMetadata()));
        when(registry.getToolMetadata("authorized_template_search")).thenReturn(tool);
        return List.of(TEMPLATE, Map.of("templateId", "extra", "supplyMode", "OPTIONAL"),
            Map.of("templateId", "required", "supplyMode", "REQUIRED"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"terms,true", "query,true", "terms,false", "query,false",
        "empty,false", "echo,false"})
    void analyzesDirectKnowledgeRetrievalBeforeMcpDispatch(String channel, boolean valid) {
        String tool = "opaque_search";
        String question = "Compare evidence on the two approaches";
        var inputProperties = new java.util.LinkedHashMap<String, Object>();
        inputProperties.put("query", Map.of("type", "string"));
        if (!"query".equals(channel)) inputProperties.put("queryTerms", Map.of("type", "array"));
        when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().id(tool).metadata(Map.of(
            "inputSchema", Map.of("type", "object", "properties", inputProperties),
            "mcpToolMeta", Map.of("capabilityManifest", Map.of(
                "version", "capability_manifest.v1", "operations", List.of("search"))))).build());
        var discovery = mock(ClineDiscoveryPort.class);
        when(discovery.propose(progressScope(scope), eq("model"), eq(1), eq(ClineDiscoveryPort.Stage.SEARCH_TERMS),
            any(), eq(cancelled))).thenAnswer(call -> {
                assertThat(call.<Map<String, Object>>getArgument(4)).containsEntry("retrievalPurpose", "KNOWLEDGE");
                if ("echo".equals(channel)) return Map.of("queryTerms", List.of(question + "?"));
                if ("empty".equals(channel)) return Map.of("queryTerms", List.of());
                if (!valid) throw new IllegalStateException("Expansion unavailable");
                return Map.of("queryTerms", List.of("comparative evidence"));
            });
        var json = new ObjectMapper();
        var tools = new ToolRuntimeService(registry, json, new ToolRuntimeProperties(), List.of(), List.of());
        var engine = new AgentOrchestrationEngine(legacyModel, registry, tools, json, new ModelsConfig());
        engine.setClineDiscoveryPort(discovery);
        engine.setClineTemplateParameterPort(cline);
        var step = new InterpretationPlan.Step(1, "mcp_tool", tool, Map.of(), List.of(), null, null);
        var request = new InterpretationPlanRuntime.StepInputEnrichmentRequest(step, Map.of("query", question),
            Map.of(), null);

        if (valid) {
            var actual = engine.enrichPlanSearchInput(question, request, scope, "model", cancelled);
            assertThat(actual).isEqualTo("terms".equals(channel)
                ? Map.of("query", "comparative evidence", "queryTerms", List.of("comparative evidence"))
                : Map.of("query", "comparative evidence"));
        } else {
            assertThatThrownBy(() -> engine.enrichPlanSearchInput(question, request, scope, "model", cancelled))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("CLINE_SEARCH_TERMS_UNAVAILABLE");
        }
        verify(discovery).propose(progressScope(scope), eq("model"), eq(1), eq(ClineDiscoveryPort.Stage.SEARCH_TERMS), any(), eq(cancelled));
        verifyNoInteractions(cline, legacyModel);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void clineChoosesWhetherSearchIncludesCollectedFinancialObservations(boolean required) {
        String tool = "published_search";
        String question = "Explain the development and look for evidence";
        when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().id(tool).metadata(Map.of(
            "inputSchema", Map.of("type", "object", "properties", Map.of(
                "query", Map.of("type", "string"), "queryTerms", Map.of("type", "array"),
                "financial_data_required", Map.of("type", "boolean"))),
            "mcpToolMeta", Map.of("capabilityManifest", Map.of("version", "capability_manifest.v1",
                "operations", List.of("search", "read_dataset"))))).build());
        var discovery = mock(ClineDiscoveryPort.class);
        when(discovery.propose(progressScope(scope), eq("model"), eq(1), eq(ClineDiscoveryPort.Stage.SEARCH_TERMS),
            any(), eq(cancelled))).thenAnswer(call -> {
                assertThat(call.<Map<String, Object>>getArgument(4)).containsEntry("includeFinancialDataDecision", true)
                    .containsEntry("question", question);
                return Map.of("queryTerms", List.of("relevant evidence"), "financial_data_required", required);
            });
        var json = new ObjectMapper();
        var tools = new ToolRuntimeService(registry, json, new ToolRuntimeProperties(), List.of(), List.of());
        var engine = new AgentOrchestrationEngine(legacyModel, registry, tools, json, new ModelsConfig());
        engine.setClineDiscoveryPort(discovery);
        var step = new InterpretationPlan.Step(1, "mcp_tool", tool, Map.of(), List.of(), null, null);
        var input = new InterpretationPlanRuntime.StepInputEnrichmentRequest(step,
            Map.of("query", question, "financial_data_required", !required), Map.of(), null);

        assertThat(engine.enrichPlanSearchInput(question, input, scope, "model", cancelled))
            .containsEntry("query", "relevant evidence")
            .containsEntry("financial_data_required", required);
        verify(discovery).propose(progressScope(scope), eq("model"), eq(1), eq(ClineDiscoveryPort.Stage.SEARCH_TERMS), any(), eq(cancelled));
        verifyNoInteractions(cline, legacyModel);
    }

    private InterpretationPlanRuntime.StepReview review(boolean hasMore) {
        return review(hasMore, List.of(TEMPLATE), false);
    }

    private InterpretationPlanRuntime.StepReview review(boolean hasMore, List<Map<String, Object>> candidates, boolean complete) {
        var json = new ObjectMapper();
        var runtime = new ToolRuntimeService(registry, json, new ToolRuntimeProperties(), List.of(), List.of());
        var engine = new AgentOrchestrationEngine(legacyModel, registry, runtime, json, new ModelsConfig());
        engine.setClineTemplateParameterPort(cline);
        var result = Map.of("schemaVersion", "template_query_result.v1", "success", true,
            "returnedCount", candidates.size(), "templates", candidates, "hasMore", hasMore,
            "publicationScope", Map.of("completeSupply", complete));
        var execution = new InterpretationPlanRuntime.StepExecution(2, "tool", "authorized_template_search", true,
            result, null, null, null, 0L, Map.of("localFactCheckEvidenceType", "template_discovery"));
        var request = new InterpretationPlanRuntime.StepReviewRequest(null, null, execution, Map.of(), 1, 1, "run");
        return engine.reviewNativeDiscovery("Show capacity", Map.of(), scope, "model", cancelled, request);
    }
}
