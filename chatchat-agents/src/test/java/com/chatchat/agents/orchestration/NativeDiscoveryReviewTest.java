package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.tool.ToolRuntimeProperties;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.config.ModelsConfig;
import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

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
    private final KernelDataScope scope = new KernelDataScope("tenant", "user", "request", "conversation",
        "run", null, Map.of());
    private final BooleanSupplier cancelled = () -> false;

    @Test
    void asksClineToSelectAndBindTheAuthorizedCandidates() {
        when(cline.propose(eq(scope), eq("model"), eq(2), eq("Show capacity"),
            eq(List.of(TEMPLATE)), eq(ClineTemplateParameterPort.Selection.MATCHING_CANDIDATES),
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
        when(cline.propose(eq(scope), eq("model"), eq(2), eq("Show capacity"),
            any(), eq(ClineTemplateParameterPort.Selection.MATCHING_CANDIDATES),
            eq(cancelled))).thenReturn(List.of(Map.of("template_id", "unknown")));

        assertThat(review(false).metadata())
            .containsEntry("candidateSelectionErrorCode", "CLINE_TEMPLATE_PARAMETERS_UNAVAILABLE")
            .containsEntry("selectedTemplateIds", List.of());
        verifyNoInteractions(legacyModel);
    }

    @Test
    void doesNotSendAnIncompleteCatalogToCline() {
        assertThat(review(true).satisfied()).isFalse();
        verifyNoInteractions(cline, legacyModel);
    }

    private InterpretationPlanRuntime.StepReview review(boolean hasMore) {
        var registry = mock(ToolRegistry.class);
        var json = new ObjectMapper();
        var runtime = new ToolRuntimeService(registry, json, new ToolRuntimeProperties(), List.of(), List.of());
        var engine = new AgentOrchestrationEngine(legacyModel, registry, runtime, json, new ModelsConfig());
        engine.setClineTemplateParameterPort(cline);
        var result = Map.of("schemaVersion", "template_query_result.v1", "success", true,
            "returnedCount", 1, "templates", List.of(TEMPLATE), "hasMore", hasMore);
        var execution = new InterpretationPlanRuntime.StepExecution(2, "tool", "authorized_template_search", true,
            result, null, null, null, 0L, Map.of("localFactCheckEvidenceType", "template_discovery"));
        var request = new InterpretationPlanRuntime.StepReviewRequest(null, null, execution, Map.of(), 1, 1, "run");
        return engine.reviewNativeDiscovery("Show capacity", Map.of(), scope, "model", cancelled, request);
    }
}
