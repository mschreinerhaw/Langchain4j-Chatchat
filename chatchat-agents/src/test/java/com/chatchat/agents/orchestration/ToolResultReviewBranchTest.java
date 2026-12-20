package com.chatchat.agents.orchestration;

import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.tool.ToolRuntimeProperties;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.config.ModelsConfig;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ToolResultReviewBranchTest {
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

    private final ChatModel model = mock(ChatModel.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final ObjectMapper mapper = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void executionRowsAndTruncationAreNotPromotedByPublicationMetadata(boolean nested) {
        Map<String, Object> publication = Map.of("templateCapability", true, "schemaVersion", "template-capability.v1");
        metadata("opaque_registered_tool", nested ? Map.of("mcpToolMeta", publication) : publication);
        var output = Map.of("rows", List.of(Map.of("amount", "153.17")), "possiblyTruncated", true);
        assertClineRequired(review("opaque_registered_tool", true, output));
        assertThat(output).containsEntry("possiblyTruncated", true);
    }

    @Test
    void failedPublishedExecutionDoesNotAcquireAnInventedParameterBinding() {
        metadata("published_tool", Map.of("mcpToolMeta", Map.of("templateCapability", true,
            "schemaVersion", "template-capability.v1")));
        var review = review("published_tool", false, Map.of("error", "required parameter missing"));
        assertClineRequired(review);
        assertThat(review.metadata()).doesNotContainKeys("missingParameters", "retryInputChanges", "parameterProtocols");
    }

    @Test
    void toolNameAndResultCannotImpersonatePublishedMetadata() {
        assertClineRequired(review("tpl_name_alone", true, Map.of("templateCapability", true,
            "schemaVersion", "template-capability.v1", "rows", List.of())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "template-capability.v2"})
    void unrecognizedPublicationContractGrantsNoNativeApproval(String schemaVersion) {
        metadata("published_tool", Map.of("mcpToolMeta", Map.of("templateCapability", true, "schemaVersion", schemaVersion)));
        assertClineRequired(review("published_tool", true, Map.of("rows", List.of())));
    }

    @Test
    void publicationFlagNeverBypassesAssetSelection() {
        metadata("asset_query", Map.of("templateCapability", true, "schemaVersion", "template-capability.v1",
            ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.ASSET_DISCOVERY, "fixture", "asset_query.v1")));
        var review = review("asset_query", true, Map.of("assets",
            List.of(Map.of("assetId", "asset-a"), Map.of("assetId", "asset-b"))));

        assertClineRequired(review);
        assertThat(review.metadata()).doesNotContainKey("selectedAssetIds");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void clineSearchTermsAndConfirmedAssetsStayInsideRuntimeBindings(boolean authorized) {
        var declaration = ToolWorkflowContract.declaration(ToolWorkflowRole.ASSET_DISCOVERY, "fixture", "asset_query.v1");
        metadata("asset_query", Map.of(ToolWorkflowContract.METADATA_KEY, declaration));
        var port = mock(com.chatchat.agents.orchestration.retrieval.ClineDiscoveryPort.class);
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        when(port.propose(progressScope(scope), eq("model"), eq(1), eq(com.chatchat.agents.orchestration.retrieval.ClineDiscoveryPort.Stage.SEARCH_TERMS), any(), any()))
            .thenReturn(Map.of("queryTerms", List.of("customer warehouse")));
        when(port.propose(progressScope(scope), eq("model"), eq(1), eq(com.chatchat.agents.orchestration.retrieval.ClineDiscoveryPort.Stage.CONFIRM_ASSETS), any(), any()))
            .thenReturn(Map.of("selectedAssetIds", List.of(authorized ? "warehouse" : "outside-scope")));
        var engine = engine();
        engine.setClineDiscoveryPort(port);
        var input = Map.<String,Object>of("filters", Map.of("assetType", "database", "keywords", List.of("old")));
        var step = new InterpretationPlan.Step(1, "mcp_tool", "asset_query", input, List.of(), null, null);
        var enriched = engine.enrichPlanSearchInput("Find the customer warehouse",
            new InterpretationPlanRuntime.StepInputEnrichmentRequest(step, input, Map.of(), null), scope, "model", () -> false);
        assertThat(enriched).containsEntry("filters", Map.of("assetType", "database", "queryTerms", List.of("customer warehouse")));
        var output = Map.of("assets", List.of(Map.of("asset", Map.of("assetId", "warehouse", "name", "warehouse",
            "displayName", "Warehouse display", "environment", "TEST", "endpoint", "internal endpoint"),
            "assetType", "database", "analysisIdentity", Map.of("toolDescription", "Current warehouse",
                "endpoint", "internal endpoint")), Map.of("assetId", "archive")));
        var review = engine.reviewNativeDiscovery("Find the customer warehouse", Map.of(), scope, "model", () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, step, execution("asset_query", true, output), Map.of(), 1, 1));
        verify(port).propose(progressScope(scope), eq("model"), eq(1),
            eq(com.chatchat.agents.orchestration.retrieval.ClineDiscoveryPort.Stage.CONFIRM_ASSETS),
            argThat(payload -> ((List<?>) payload.get("candidates")).get(0).equals(Map.of(
                "assetId", "warehouse", "name", "warehouse", "displayName", "Warehouse display",
                "type", "database", "environment", "TEST", "description", "Current warehouse"))), any());
        if (authorized) assertThat(review.metadata()).containsEntry("selectedAssetIds", List.of("warehouse"));
        else assertThat(review.metadata()).containsEntry("candidateSelectionErrorCode", "CLINE_ASSET_CONFIRMATION_REQUIRED");
        verifyNoInteractions(model);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void catalogCompletenessIsRequiredBeforeClineCanMatchTheFinalAsset(boolean complete) {
        metadata("asset_query", Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.ASSET_DISCOVERY, "fixture", "asset_query.v1")));
        var port = mock(com.chatchat.agents.orchestration.retrieval.ClineDiscoveryPort.class);
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var stage = com.chatchat.agents.orchestration.retrieval.ClineDiscoveryPort.Stage.CONFIRM_ASSETS;
        when(port.propose(any(), eq("model"), eq(1), eq(stage), any(), any()))
            .thenReturn(Map.of("selectedAssetIds", List.of("db-149"), "selectionStatus", "MATCHED"));
        String targetName = "fixture-target-node";
        String originalQuestion = "Analyze " + targetName + ".";
        var candidates = java.util.stream.IntStream.range(0, 150)
            .mapToObj(i -> Map.of("assetId", "db-" + i, "name", i == 149 ? targetName : "Example " + i,
                "toolName", "logical-" + i, "assetType", "sql_datasource")).toList();
        var output = Map.of("catalogMode", "AUTHORIZED_CATALOG", "catalogVersion", "v1", "assetType", "sql_datasource",
            "catalogComplete", complete, "authorizedAssetCount", 150, "assets", candidates);
        var engine = engine();
        engine.setClineDiscoveryPort(port);
        var result = new InterpretationPlanRuntime.StepExecution(1, "mcp_tool", "asset_query", true,
            output, null, null, null, 1L, Map.of("localFactCheckEvidenceType", "asset_discovery",
                "resolvedInput", Map.of("filters", Map.of("assetName", targetName))));
        var review = engine.reviewNativeDiscovery("Summarized intent", Map.of("originalUserQuery", originalQuestion,
                "plannerEnhancementAssetSearchKeywords", List.of(targetName)), scope, "model", () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, result, Map.of(), 1, 1));
        if (complete) {
            verify(port).propose(argThat(owner -> scope.tenantId().equals(owner.tenantId())
                    && scope.userId().equals(owner.userId()) && scope.runId().equals(owner.runId())), eq("model"), eq(1), eq(stage),
                argThat(input -> input.get("candidates") instanceof List<?> delivered && delivered.size() == 150
                    && delivered.get(149) instanceof Map<?, ?> card && targetName.equals(card.get("name"))
                    && "logical-149".equals(card.get("logicalToolName"))
                    && originalQuestion.equals(input.get("question"))
                    && List.of(targetName).equals(input.get("assetSearchTerms"))
                    && "sql_datasource".equals(input.get("catalogAssetType"))), any());
            assertThat(review.metadata()).containsEntry("selectionStatus", "MATCHED")
                .containsEntry("deliveredAssetCount", 150).containsEntry("selectedAssetIds", List.of("db-149"));
        } else {
            verifyNoInteractions(port);
            assertThat(review.metadata()).containsEntry("selectionStatus", "CATALOG_INCOMPLETE")
                .containsEntry("deliveredAssetCount", 0);
        }
    }

    @Test
    void templatePublicationFlagAloneDoesNotAuthorizeSelection() {
        metadata("template_query", Map.of("templateCapability", true, "schemaVersion", "template-capability.v1",
            ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "fixture", "template_query.v1")));

        var review = review("template_query", true, Map.of("templates", List.of(Map.of("templateId", "candidate"))));

        assertClineRequired(review);
        assertThat(review.metadata()).doesNotContainKey("selectedTemplateIds");
    }

    @Test
    void fixedPublicationAdmitsOnlyGovernedTemplatesWithoutBindingParameters() {
        var scope = com.chatchat.common.mcp.capability.McpTemplateSelectionScope.fixedBinding("api");
        metadata("template_query", Map.of(
            ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "fixture", "template_query.v1"),
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.METADATA_KEY, scope.toMetadata()));
        var templates = List.of(
            Map.of("templateId", "assets", "parameterSchema", Map.of("type", "object")),
            Map.of("templateId", "trades", "parameterSchema", Map.of("type", "object")));
        var governed = Map.of("templates", templates, "publicationScope", Map.of("completeSupply", true));
        var parameters = mock(com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.class);
        var engine = engine();
        engine.setClineTemplateParameterPort(parameters);
        when(parameters.selectTemplates(any(), any(), any(Integer.class), any(), any(), any(), any()))
            .thenReturn(List.of(Map.of("templateId", "assets")));
        var review = engine.reviewNativeDiscovery("Inspect", Map.of(), testScope(), "model", () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, execution("template_query", true, Map.of(
            "schemaVersion", com.chatchat.common.mcp.runtime.McpAnalysisPayload.SCHEMA_VERSION,
            "data", governed, "rawData", Map.of("templates", List.of(Map.of("templateId", "transport-only"))))), Map.of(), 1, 1));

        assertThat(review.metadata()).containsEntry("candidateDecisionOwner", "CLINE")
            .containsEntry("selectedTemplateIds", List.of("assets"))
            .doesNotContainKeys("modelSelectedTemplateIds", "parameterProtocols");
        var projected = new com.chatchat.agents.runtime.plan.selection.EvidenceBasedTemplateCandidateEvaluator()
            .evaluate(governed, review.metadata());
        assertThat(projected.selectedIds()).containsExactly("assets");
        var projection = (Map<?, ?>) projected.output();
        assertThat(projection.get("templates")).isEqualTo(List.of(templates.get(0)));
        var selection = (Map<?, ?>) projection.get("runtimeTemplateSelection");
        assertThat(selection.get("selectionAuthority")).isEqualTo("model_selection_validated");
        verifyNoInteractions(model);
    }

    @Test
    void reviewedSubsetScopesTheSupplyCount() {
        metadata("template_query", Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "fixture", "template_query.v1"),
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.METADATA_KEY,
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.fixedBinding("api_service").toMetadata()));
        var output = Map.of("templates",List.of(Map.of("templateId","template-11","supplyMode","REQUIRED"),
            Map.of("templateId","template-1","supplyMode","REQUIRED")),
            "publicationScope",Map.of("completeSupply",true),"dataSupply",Map.of("requiredTemplateCount",2));
        var engine = engine();
        var selector = mock(com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.class);
        engine.setClineTemplateParameterPort(selector);
        when(selector.selectTemplates(any(), any(), any(Integer.class), any(), any(), any(), any()))
            .thenReturn(List.of(Map.of("templateId", "template-11")));
        var review = engine.reviewNativeDiscovery("Query template-11.", Map.of(), testScope(), null, () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, execution("template_query",true,output),Map.of(),1,1));
        assertThat(review.metadata()).containsEntry("selectedTemplateIds",List.of("template-11"))
            .containsEntry("publishedSupplyCounts",Map.of("publicationRequiredTemplateCount",2,"requiredTemplateCount",1));
    }

    @Test
    void fixedPublicationWithoutSelectorCannotSupplyTheCatalog() {
        metadata("template_query", Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "fixture", "template_query.v1"),
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.METADATA_KEY,
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.fixedBinding("api_service").toMetadata()));
        var templates = java.util.stream.IntStream.range(0, 30).mapToObj(i ->
            Map.of("templateId", "template-" + i, "supplyMode", i < 20 ? "REQUIRED" : "OPTIONAL")).toList();
        var output = Map.of("templates", templates, "publicationScope", Map.of("completeSupply", true),
            "dataSupply", Map.of("requiredTemplateCount", 20));
        var review = engine().reviewNativeDiscovery("Analyze", Map.of(), testScope(), null, () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, execution("template_query", true, output),
                Map.of(), 1, 1));
        assertThat(review.metadata()).doesNotContainKeys("publishedDataSupply", "publishedSupplyCounts");
    }

    @Test
    void fixedPublicationDoesNotExecuteAnIncompletePage() {
        metadata("template_query", Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "fixture", "template_query.v1"),
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.METADATA_KEY,
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.fixedBinding("api_service").toMetadata()));
        var output = Map.of("hasMore", true, "templates", List.of(Map.of("templateId", "orders")));
        var review = engine().reviewNativeDiscovery("Show orders", Map.of(), testScope(), null, () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, execution("template_query", true, output),
                Map.of(), 1, 1));
        assertThat(review.metadata()).containsEntry("candidateSelectionErrorCode", "INCOMPLETE_TEMPLATE_PUBLICATION")
            .containsEntry("selectedTemplateIds", List.of());
        verifyNoInteractions(model);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fixedPublicationSelectsBeforeBinding(boolean hasRequiredParameter) {
        metadata("template_query", Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "fixture", "template_query.v1"),
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.METADATA_KEY,
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.fixedBinding("sql_datasource").toMetadata()));
        var parameters = mock(com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.class);
        when(parameters.enabledFor("agent")).thenReturn(true);
        var engine = engine();
        engine.setClineTemplateParameterPort(parameters);
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var schema = hasRequiredParameter
            ? Map.of("type", "object", "properties", Map.of("period", Map.of("type", "string")), "required", List.of("period"))
            : Map.of("type", "object", "properties", Map.of());
        var output = Map.of("publicationScope", Map.of("completeSupply", true),
            "templates", List.of(Map.of("templateId", "innodb", "supplyMode", "REQUIRED",
                "parameterSchema", schema), Map.of("templateId", "buffer_pool", "supplyMode", "REQUIRED")));
        when(parameters.selectTemplates(any(), any(), any(Integer.class), any(), any(), any(), any()))
            .thenReturn(List.of(Map.of("templateId", "innodb"), Map.of("templateId", "buffer_pool")));
        var review = engine.reviewNativeDiscovery("Inspect the supplied metrics.", Map.of("authorizationAgentId", "agent"),
            scope, "model", () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, execution("template_query", true, output),
                Map.of(), 1, 1));
        assertThat(review.metadata()).containsEntry("candidateDecisionOwner", "CLINE")
            .containsEntry("selectedTemplateIds", List.of("innodb", "buffer_pool"))
            .doesNotContainKey("parameterProtocols");
        verifyNoInteractions(model);
    }

    @Test void fixedPublicationRetainsOnlyReviewedIds() {
        metadata("template_query", Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "fixture", "template_query.v1"),
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.METADATA_KEY,
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.fixedBinding("api_service").toMetadata()));
        var parameters = mock(com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.class);
        when(parameters.enabledFor("agent")).thenReturn(true);
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var engine = engine();
        engine.setClineTemplateParameterPort(parameters);
        var templates = java.util.stream.IntStream.range(0, 30)
            .mapToObj(i -> Map.of("templateId", "template-" + i, "supplyMode", i < 20 ? "REQUIRED" : "OPTIONAL")).toList();
        var output = Map.of("templates", templates, "publicationScope", Map.of("completeSupply", true));
        when(parameters.selectTemplates(any(), any(), any(Integer.class), any(), any(), any(), any()))
            .thenReturn(List.of(Map.of("templateId", "template-4")));
        var review = engine.reviewNativeDiscovery("Show orders", Map.of("authorizationAgentId", "agent"), scope, "model", () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, execution("template_query", true, output),
                Map.of(), 1, 1));

        assertThat(review.metadata()).containsEntry("selectedTemplateIds",
            List.of("template-4"))
            .containsEntry("candidateDecisionOwner", "CLINE")
            .doesNotContainKey("parameterProtocols");
        verifyNoInteractions(model);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void clineSelectsOnlyReturnedTemplatesAfterDiscovery(boolean authorized) {
        metadata("template_query", Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "fixture", "template_query.v1")));
        var parameters = mock(com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.class);
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        when(parameters.selectTemplates(progressScope(scope), eq("model"), eq(1), eq("Show orders"), any(), any(), any()))
            .thenReturn(List.of(Map.of("templateId", authorized ? "orders" : "outside-scope")));
        var engine = engine();
        engine.setClineTemplateParameterPort(parameters);
        var output = Map.of("templates", List.of(Map.of("templateId", "orders"), Map.of("templateId", "shipment")));
        var review = engine.reviewNativeDiscovery("Show orders", Map.of(), scope, "model", () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, execution("template_query", true, output),
                Map.of(), 1, 1));
        if (authorized) {
            assertThat(review.metadata()).containsEntry("selectedTemplateIds", List.of("orders"))
                .containsEntry("candidateDecisionOwner", "CLINE");
        } else {
            assertThat(review.metadata()).containsEntry("candidateSelectionErrorCode", "CLINE_TEMPLATE_SELECTION_UNAVAILABLE")
                .containsEntry("selectedTemplateIds", List.of());
        }
        verifyNoInteractions(model);
    }

    @Test
    void downstreamCrawlerReceivesNoUnreviewedUrlSelection() {
        var discovery = new InterpretationPlan.Step(1, "mcp_tool", "web_search", Map.of(), List.of(), null, null);
        var crawler = new InterpretationPlan.Step(2, "mcp_tool", "crawl_url", Map.of(), List.of(1), null, null);
        var plan = new InterpretationPlan("1.0", null, null,
            new InterpretationPlan.Plan(List.of(discovery, crawler)), null, null);
        var execution = execution("web_search", true, Map.of("results",
            List.of(Map.of("url", "https://example.test/a"), Map.of("url", "https://example.test/b"))));

        var review = engine().reviewNativeDiscovery("find the requested source", Map.of(), testScope(), "model", () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(plan, discovery, execution, Map.of(), 1, 1));

        assertClineRequired(review);
        assertThat(review.metadata()).doesNotContainKey("selectedUrls");
    }

    @Test
    void documentEvidenceRetainsItsReferencesWithoutInventingASelection() {
        var output = Map.of("chunks",
            List.of(Map.of("reference", "doc://useful"), Map.of("reference", "doc://irrelevant")));
        assertClineRequired(review("document_search", true, output));
        assertThat(output.get("chunks")).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not a JSON response", "{\"error\":\"provider unavailable\"}"})
    void unavailableNativeReviewDoesNotFallBackToLegacyModel(String response) {
        when(model.chat(anyString())).thenReturn(response);

        var review = review("ordinary_tool", true, Map.of("value", 7));

        assertClineRequired(review);
        assertThat(review.metadata()).doesNotContainKey("toolResultReviewModelCalls");
    }

    @Test
    void cancellationStillPrecedesPublishedExecutionAdmission() {
        metadata("template_query", Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "fixture", "template_query.v1"),
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.METADATA_KEY,
            com.chatchat.common.mcp.capability.McpTemplateSelectionScope.fixedBinding("api_service").toMetadata()));
        var execution = execution("template_query", true, Map.of("publicationScope", Map.of("completeSupply", true),
            "templates", List.of(Map.of("templateId", "authorized"))));
        assertThatThrownBy(() -> engine().reviewNativeDiscovery("question", Map.of(), testScope(), "model", () -> true,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, execution, Map.of(), 1, 1)))
            .isInstanceOf(java.util.concurrent.CancellationException.class);
        verifyNoInteractions(model);
    }

    private void assertClineRequired(InterpretationPlanRuntime.StepReview review) {
        assertThat(review.satisfied()).isFalse();
        assertThat(review.metadata()).containsEntry("completionRequiresCline", true)
            .containsEntry("toolResultReviewUnavailable", true);
        verifyNoInteractions(model);
    }

    private void metadata(String name, Map<String, Object> values) {
        when(registry.getToolMetadata(name)).thenReturn(ToolMetadata.builder().metadata(values).build());
    }

    private InterpretationPlanRuntime.StepExecution execution(String name, boolean success, Object output) {
        var role = ToolWorkflowContract.resolveRole(name, registry.getToolMetadata(name));
        Map<String, Object> facts = switch (role) {
            case ASSET_DISCOVERY -> Map.of("localFactCheckEvidenceType", "asset_discovery");
            case TEMPLATE_DISCOVERY -> Map.of("localFactCheckEvidenceType", "template_discovery");
            default -> Map.of();
        };
        return new InterpretationPlanRuntime.StepExecution(1, "mcp_tool", name, success,
            output, null, null, null, 1L, facts);
    }

    private InterpretationPlanRuntime.StepReview review(String name, boolean success, Object output) {
        return engine().reviewNativeDiscovery("question", Map.of(), testScope(), "model", () -> false,
            new InterpretationPlanRuntime.StepReviewRequest(null, null, execution(name, success, output), Map.of(), 1, 1));
    }

    private com.chatchat.common.kernel.KernelDataScope testScope() {
        return new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
    }

    private AgentOrchestrationEngine engine() {
        return new AgentOrchestrationEngine(model, registry,
            new ToolRuntimeService(registry, mapper, new ToolRuntimeProperties(), List.of(), List.of()),
            mapper, new ModelsConfig());
    }
}
