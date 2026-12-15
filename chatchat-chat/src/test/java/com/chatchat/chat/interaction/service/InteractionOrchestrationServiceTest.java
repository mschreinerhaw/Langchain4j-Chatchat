package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionMode;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InteractionOrchestrationServiceTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = InteractionMode.class, names = {"LLM_CHAT", "ROLE_CHAT", "AGENT_CHAT"})
    void recoversSettledWorkerFailureInConversation(InteractionMode mode) {
        var memory = mock(ConversationMemoryService.class);
        when(memory.ensureConversationId("default", "conversation-1", "user-1", null)).thenReturn("conversation-1");
        when(memory.summary("default", "conversation-1")).thenReturn(Optional.empty());
        var handler = mock(InteractionModeHandler.class);
        when(handler.mode()).thenReturn(mode);
        var reason = "NATIVE_ANALYSIS_DELIVERY_FAILED";
        when(handler.handle(any(), any())).thenReturn(InteractionResponse.builder()
            .metadata(Map.of("agent", Map.of("nativeAnalysisSettled", true),
                "workflowOutcome", new com.chatchat.common.runtime.capability.WorkflowOutcome(
                    com.chatchat.common.runtime.capability.WorkflowOutcome.Type.FAILED, reason, List.of(), List.of(), false)))
            .build());
        var request = InteractionRequest.builder().conversationId("conversation-1").userId("user-1")
            .mode(mode.code()).query("Analyze this workbook").build();
        var gateway = mock(DirectModelGateway.class);
        var models = mock(com.chatchat.common.config.ModelResourceRegistry.class);
        when(models.defaultChatModel()).thenReturn("platform-default");
        when(gateway.submitFallback(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
            new DirectModelGateway.Reply(null, InteractionResponse.builder().answer("Check the column totals.").build(), Map.of()));
        var response = new InteractionOrchestrationService(List.of(handler), memory, null,
            new ConversationContextProperties(), new AnalysisAnswerFallback(gateway, models)).chat(request);
        assertThat(response.getAnswer()).contains("Check the column totals.");
        assertThat(response.getMetadata().get("analysisFallback").toString()).contains("userAnswerStatus=DELIVERED");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"MODEL_GATEWAY_UNAVAILABLE", "NATIVE_UNAVAILABLE", "PLANNER_RESPONSE_INCOMPLETE"})
    void reportsPlanningFailureInTheOriginalConversation(String reason) {
        var memory = mock(ConversationMemoryService.class);
        when(memory.ensureConversationId("default", "conversation-1", "user-1", null)).thenReturn("conversation-1");
        when(memory.summary("default", "conversation-1")).thenReturn(Optional.empty());
        var handler = mock(InteractionModeHandler.class);
        when(handler.mode()).thenReturn(InteractionMode.AGENT_CHAT);
        if (!"MODEL_GATEWAY_UNAVAILABLE".equals(reason)) {
            when(handler.handle(any(), any())).thenReturn(InteractionResponse.builder().answer("No executable plan")
                .metadata(Map.of("agent", Map.of("planningAdmissionFailed", true, "stopReason", reason),
                    "workflowOutcome", new com.chatchat.common.runtime.capability.WorkflowOutcome(
                        com.chatchat.common.runtime.capability.WorkflowOutcome.Type.FAILED, reason, List.of(), List.of(), false)))
                .build());
        } else {
            when(handler.handle(any(), any())).thenThrow(new IllegalStateException("MODEL_GATEWAY_UNAVAILABLE"));
        }
        var request = InteractionRequest.builder().conversationId("conversation-1").userId("user-1")
            .mode("agent_chat").query("What input is needed to calculate portfolio return?").build();
        var gateway = mock(DirectModelGateway.class);
        var models = mock(com.chatchat.common.config.ModelResourceRegistry.class);
        when(models.defaultChatModel()).thenReturn("platform-default");
        when(gateway.submitFallback(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
            new DirectModelGateway.Reply(null, InteractionResponse.builder().answer("Supply the start and end values.").build(), Map.of()));
        var response = new InteractionOrchestrationService(List.of(handler), memory, null,
            new ConversationContextProperties(), new AnalysisAnswerFallback(gateway, models)).chat(request);
        assertThat(response.getAnswer()).contains("Supply the start and end values.");
        assertThat(response.getAnswer()).doesNotContain("No executable plan");
        assertThat(response.getMetadata().get("analysisFallback").toString()).contains("originalStatus=FAILED", "originalReason=" + reason);
        org.mockito.Mockito.verify(memory).append(org.mockito.ArgumentMatchers.eq("conversation-1"),
            org.mockito.ArgumentMatchers.eq("assistant"), org.mockito.ArgumentMatchers.eq(response.getAnswer()),
            any(), any(), any(), org.mockito.ArgumentMatchers.isNull());
        assertThat(response.getAnswer()).isNotBlank();
        assertThat(response.getConversationId()).isEqualTo("conversation-1");
    }

    @Test
    void persistsOnlyTheRecoveryAnswerFromATerminalProtocolFailure() {
        var memory = mock(ConversationMemoryService.class);
        when(memory.ensureConversationId("default", "conversation-1", "user-1", null)).thenReturn("conversation-1");
        when(memory.summary("default", "conversation-1")).thenReturn(Optional.empty());
        var handler = mock(InteractionModeHandler.class);
        when(handler.mode()).thenReturn(InteractionMode.AGENT_CHAT);
        when(handler.handle(any(), any())).thenAnswer(call -> {
            var store = new com.chatchat.agents.runtime.store.InMemoryAgentRunStore();
            var runtime = new com.chatchat.agents.orchestration.lifecycle.AgentRunLifecycleCoordinator(
                store, mock(com.chatchat.agents.orchestration.AgentRunResultAdapter.class));
            var failure = runtime.execute(com.chatchat.agents.runtime.AgentRunRequest.builder().runId("handoff-run").build(),
                ignored -> { throw new com.chatchat.common.runtime.analysis.execution.AnalysisProtocolException(
                    com.chatchat.common.runtime.analysis.execution.AnalysisProtocolException.Code.EVIDENCE_ANALYSIS_REQUIRED,
                    "handoff detail"); });
            var raw = InteractionResponse.builder().answer(failure.errorMessage()).metadata(Map.of("agent", failure.metadata())).build();
            CapabilityWorkflowRuntime.normalizeOutcome(raw);
            return raw;
        });
        var gateway = mock(DirectModelGateway.class);
        var models = mock(com.chatchat.common.config.ModelResourceRegistry.class);
        when(models.defaultChatModel()).thenReturn("platform-default");
        when(gateway.submitFallback(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
            new DirectModelGateway.Reply(null, InteractionResponse.builder().answer("Please supply the verified account statement.").build(), Map.of()));
        var request = InteractionRequest.builder().conversationId("conversation-1").userId("user-1")
            .mode("agent_chat").query("Analyze the holdings.").build();
        var response = new InteractionOrchestrationService(List.of(handler), memory, null,
            new ConversationContextProperties(), new AnalysisAnswerFallback(gateway, models)).chat(request);

        assertThat(response.getAnswer()).contains("Please supply the verified account statement.").doesNotContain("handoff detail");
        var original = (com.chatchat.common.runtime.capability.WorkflowOutcome) response.getMetadata().get("originalWorkflowOutcome");
        assertThat(original.publicStatus()).isEqualTo("FAILED");
        assertThat(original.reason()).isEqualTo("EVIDENCE_ANALYSIS_REQUIRED");
        org.mockito.Mockito.verify(memory).append(org.mockito.ArgumentMatchers.eq("conversation-1"),
            org.mockito.ArgumentMatchers.eq("assistant"), org.mockito.ArgumentMatchers.eq(response.getAnswer()),
            any(), any(), any(), org.mockito.ArgumentMatchers.isNull());
    }

    @Test void preservesModelNativeFinalCitationsAndPersistsTheSameTextWithoutRuntimeCleanup() {
        var memoryService = mock(ConversationMemoryService.class);
        when(memoryService.ensureConversationId("default",null,"user-1",null)).thenReturn("conversation-1");
        when(memoryService.summary("default","conversation-1")).thenReturn(Optional.empty());
        when(memoryService.conversationEvidenceProjection("default","conversation-1",100,32)).thenReturn("");
        when(memoryService.recent("default","conversation-1",8)).thenReturn(List.of());
        var handler=mock(InteractionModeHandler.class);when(handler.mode()).thenReturn(InteractionMode.LLM_CHAT);
        String answer="Model final: `mcp_server_tool` [SQL-1], #chunk-2.\nLimitations are model-authored.";
        when(handler.handle(any(),any())).thenReturn(InteractionResponse.builder().answer(answer).metadata(Map.of("agent",Map.of(
            "modelAnalysisProtocol","model_native_analysis.v2","modelDecision",Map.of("action","COMPLETE"),
            "modelOutput",Map.of("author","MODEL","type","FINAL"),"publicationState","DELIVERED"))).build());
        var response=new InteractionOrchestrationService(List.of(handler),memoryService).chat(InteractionRequest.builder()
            .userId("user-1").mode("llm_chat").query("Analyze").build());
        assertThat(response.getAnswer()).isEqualTo(answer);
        org.mockito.Mockito.verify(memoryService).append(org.mockito.ArgumentMatchers.eq("conversation-1"),org.mockito.ArgumentMatchers.eq("assistant"),
            org.mockito.ArgumentMatchers.eq(answer),any(),any(),any(),org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void recognizesUserQuestionAlreadyPersistedByConversationSnapshot() {
        List<ConversationMemoryService.MessageSnapshot> history = List.of(
            new ConversationMemoryService.MessageSnapshot("assistant", "上一轮回答", 1L, Map.of()),
            new ConversationMemoryService.MessageSnapshot("user", "分析客户年化收益率", 2L, Map.of())
        );

        assertThat(InteractionOrchestrationService.latestMessageIsSameUserQuestion(
            history,
            "  分析客户年化收益率  "
        )).isTrue();
    }

    @Test
    void allowsNewQuestionWhenLatestPersistedMessageIsAnAssistantAnswer() {
        List<ConversationMemoryService.MessageSnapshot> history = List.of(
            new ConversationMemoryService.MessageSnapshot("user", "分析客户年化收益率", 1L, Map.of()),
            new ConversationMemoryService.MessageSnapshot("assistant", "分析结果", 2L, Map.of())
        );

        assertThat(InteractionOrchestrationService.latestMessageIsSameUserQuestion(
            history,
            "分析客户年化收益率"
        )).isFalse();
    }

    @Test
    void allowsDifferentQuestion() {
        List<ConversationMemoryService.MessageSnapshot> history = List.of(
            new ConversationMemoryService.MessageSnapshot("user", "分析客户年化收益率", 1L, Map.of())
        );

        assertThat(InteractionOrchestrationService.latestMessageIsSameUserQuestion(
            history,
            "分析客户累计收益率"
        )).isFalse();
    }

    @Test
    void sanitizesReconciliationDetailsAtUnifiedResponseBoundary() {
        ConversationMemoryService memoryService = mock(ConversationMemoryService.class);
        when(memoryService.ensureConversationId("default", null, "user-1", null)).thenReturn("conversation-1");
        when(memoryService.summary("default", "conversation-1")).thenReturn(Optional.empty());
        when(memoryService.conversationEvidenceProjection("default", "conversation-1", 100, 32))
            .thenReturn("");
        when(memoryService.recent("default", "conversation-1", 8)).thenReturn(List.of());

        InteractionModeHandler handler = mock(InteractionModeHandler.class);
        when(handler.mode()).thenReturn(InteractionMode.LLM_CHAT);
        when(handler.handle(any(), any())).thenReturn(InteractionResponse.builder()
            .answer("结论已生成 [SQL-1]。\n\nSTEP-1 =`iteration:1:step:1:tool:mcp_server_tool`")
            .build());

        InteractionOrchestrationService service = new InteractionOrchestrationService(
            List.of(handler), memoryService);
        InteractionResponse response = service.chat(InteractionRequest.builder()
            .userId("user-1")
            .mode("llm_chat")
            .query("生成结论")
            .build());

        assertThat(response.getAnswer()).isEqualTo("结论已生成。");
    }
}
