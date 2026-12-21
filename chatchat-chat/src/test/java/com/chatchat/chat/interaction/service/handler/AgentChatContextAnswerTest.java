package com.chatchat.chat.interaction.service.handler;

import com.chatchat.agents.orchestration.AgentOrchestrator;
import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.chat.interaction.service.AgentToolPolicyResolver;
import com.chatchat.chat.interaction.service.DirectAnswerWorkflow;
import com.chatchat.chat.interaction.service.WorkflowEntryPlan;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.model.SkillDefinition;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentChatContextAnswerTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void contextAnswerHandoffUsesTheExistingQuestionAnswerWorkflow(boolean inputOnly) {
        var catalog = mock(SkillCatalogService.class);
        var orchestrator = mock(AgentOrchestrator.class);
        var policies = mock(AgentToolPolicyResolver.class);
        var direct = mock(DirectAnswerWorkflow.class);
        var agent = new SkillDefinition("ops", "Ops", "", List.of(), List.of(), "agent_chat", null,
            "system", "", List.of(), List.of(), List.of("optional_query"), List.of(), List.of(),
            List.of(), null, Map.of(), List.of(), "published", false);
        when(catalog.resolve("ops")).thenReturn(agent);
        var request = InteractionRequest.builder().skillId("ops").query("Explain a concept").build();
        var context = InteractionContext.builder().requestId("context-answer").build();
        when(policies.planningSnapshot(request, agent)).thenReturn(WorkflowEntryPlan.of(
            WorkflowEntryPlan.Owner.PROBLEM_ANALYSIS, "SEMANTIC_WORKFLOW_SELECTION"));
        when(policies.resolve(request, agent)).thenReturn(new AgentToolPolicyResolver.ToolPolicy(
            List.of("optional_query"), List.of(), List.of("optional_query"), true, false,
            List.of(), List.of("optional_query"), Map.of(), List.of(), Map.of()));
        when(orchestrator.executeAgent(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            anyInt(), any(), anyBoolean(), any())).thenReturn(new AgentOrchestrator.AgentExecutionResult(
                "", List.of(), Map.of("contextAnswerHandoff", true, "plannerEnhancementInputOnly", inputOnly,
                    "plannerEnhancementInterpretationFailure", "INVALID_INTERPRETATION")));
        var handler = new AgentChatModeHandler(orchestrator, catalog, policies);
        ReflectionTestUtils.setField(handler, "directAnswerWorkflow", direct);
        var before = request.getToolInput();
        when(direct.execute(request, context, agent)).thenAnswer(invocation -> {
            if (inputOnly) assertThat(request.getToolInput()).containsEntry("plannerEnhancementInputOnly", true);
            else assertThat(request.getToolInput()).isSameAs(before);
            return InteractionResponse.builder().answer("Knowledge answer").build();
        });

        var answer = handler.handle(request, context);
        assertThat(answer.getAnswer()).isEqualTo("Knowledge answer");
        assertThat(answer.getMetadata()).containsEntry("plannerEnhancementInterpretationFailure", "INVALID_INTERPRETATION");
        assertThat(request.getToolInput()).isSameAs(before);
        verify(direct).execute(request, context, agent);
    }
}
