package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NativeDiscoveryReviewTest {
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
    void asksClineToSelectAndBindTheAuthorizedCandidates() {
        when(cline.proposeFromCatalog(eq(scope), eq("model"), eq(2), eq("Show capacity"),
            eq(List.of(TEMPLATE)), any(), eq(ClineTemplateParameterPort.Selection.MATCHING_CANDIDATES),
            eq(cancelled))).thenReturn(List.of(Map.of("template_id", "approved", "parameters", Map.of())));

        var review = review(false);

        assertThat(review.satisfied()).isTrue();
        assertThat(review.metadata()).containsEntry("selectedTemplateIds", List.of("approved"))
            .containsEntry("toolResultReviewMode", "CLINE_TEMPLATE_PARAMETERS")
            .containsEntry("toolResultReviewModelCalls", 0);
        verifyNoInteractions(legacyModel);
    }

    @Test
    void rejectsAChoiceOutsideTheAuthorizedCatalog() {
        when(cline.proposeFromCatalog(eq(scope), eq("model"), eq(2), eq("Show capacity"),
            any(), any(), eq(ClineTemplateParameterPort.Selection.MATCHING_CANDIDATES),
            eq(cancelled))).thenReturn(List.of(Map.of("template_id", "unknown")));

        assertThat(review(false).metadata())
            .containsEntry("candidateSelectionErrorCode", "CLINE_TEMPLATE_PARAMETERS_UNAVAILABLE")
            .containsEntry("selectedTemplateIds", List.of());
        verifyNoInteractions(legacyModel);
    }

    @Test
    void surfacesEvidencePublicationFailureWithoutAdmittingTemplates() {
        when(cline.proposeFromCatalog(eq(scope), eq("model"), eq(2), eq("Show capacity"),
            any(), any(), eq(ClineTemplateParameterPort.Selection.MATCHING_CANDIDATES),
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
        when(cline.proposeFromCatalog(eq(scope), eq("model"), eq(2), eq("Show capacity"),
            eq(List.of(TEMPLATE)), eq(Map.of("publicationScope", Map.of("completeSupply", false),
                "hasMoreTemplates", true)), eq(ClineTemplateParameterPort.Selection.MATCHING_CANDIDATES),
            eq(cancelled))).thenReturn(List.of(Map.of("template_id", "approved")));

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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void checksRequiredPublicationsBeforeOfferingOptionalData(boolean includesRequired) {
        var tool = mock(ToolMetadata.class);
        when(tool.getMetadata()).thenReturn(Map.of(McpTemplateSelectionScope.METADATA_KEY,
            McpTemplateSelectionScope.fixedBinding("sql_datasource").toMetadata()));
        when(registry.getToolMetadata("authorized_template_search")).thenReturn(tool);
        when(cline.proposeFromCatalog(eq(scope), eq("model"), eq(2), eq("Show capacity"),
            any(), any(), eq(ClineTemplateParameterPort.Selection.MATCHING_CANDIDATES),
            eq(cancelled))).thenReturn(includesRequired
                ? List.of(Map.of("template_id", "approved"), Map.of("template_id", "required"))
                : List.of(Map.of("template_id", "approved")));
        var candidates = List.of(TEMPLATE, Map.<String, Object>of("templateId", "extra", "supplyMode", "OPTIONAL"),
            Map.<String, Object>of("templateId", "required", "supplyMode", "REQUIRED"));

        var review = review(false, candidates, true);

        if (includesRequired) {
            assertThat(review.metadata()).containsEntry("publishedOptionalTemplateIds", List.of("extra"));
        } else {
            assertThat(review.metadata()).containsEntry("candidateSelectionErrorCode", "CLINE_REQUIRED_TEMPLATE_SELECTION_INCOMPLETE")
                .doesNotContainKey("publishedOptionalTemplateIds");
        }
        verifyNoInteractions(legacyModel);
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
