package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.planning.model.AgentDecision;
import com.chatchat.agents.orchestration.planning.model.RuntimeDesignatedFunctionCall;
import com.chatchat.agents.runtime.config.AgentRuntimeProperties;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolParameter;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentPlannerNativeToolCallingTest {

    @Test
    void usesNativeCallingForFirstSingleMandatoryDirectToolDecision() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.hasTool("document_search")).thenReturn(true);
        when(registry.getWorkflowRole("document_search")).thenReturn(ToolWorkflowRole.DIRECT);
        when(registry.getToolMetadata("document_search")).thenReturn(ToolMetadata.builder()
            .id("document_search")
            .description("Search trusted documents")
            .agentCompatible(true)
            .parameters(List.of(ToolParameter.builder()
                .name("query").type("string").required(true).build()))
            .build());
        AgentRuntimeProperties properties = new AgentRuntimeProperties();
        properties.setNativeToolCallingEnabled(true);
        LegacyPlannerFixture planner = new LegacyPlannerFixture(registry, new ObjectMapper(), properties);
        AtomicInteger nativeRequests = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                nativeRequests.incrementAndGet();
                ToolExecutionRequest call = ToolExecutionRequest.builder()
                    .id("native-call-1")
                    .name("document_search")
                    .arguments("{\"query\":\"MCP communication\"}")
                    .build();
                return ChatResponse.builder().aiMessage(AiMessage.from(call)).build();
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model,
            "How does MCP communicate?",
            "Use trusted tools",
            List.of("document_search"),
            List.of(),
            List.of(),
            List.of(),
            List.of("document_search"),
            true,
            false,
            null,
            null,
            Map.of(
                RuntimeDesignatedFunctionCall.CONTEXT_KEY,
                new RuntimeDesignatedFunctionCall(
                    "document_search", "test_runtime_scheduler").toMap()
            )
        );

        AgentDecision decision = result.decision();
        assertThat(nativeRequests).hasValue(1);
        assertThat(decision.action()).isEqualTo("tool");
        assertThat(decision.toolName()).isEqualTo("document_search");
        assertThat(decision.arguments()).containsEntry("query", "MCP communication");
        assertThat(decision.executionPlan())
            .containsEntry("decisionProtocol", "native_function_calling")
            .containsEntry("nativeToolCallGoverned", true)
            .containsEntry("interpretationPlanValid", true);
        assertThat(decision.interpretationPlan()).isNotNull();
        assertThat(decision.interpretationPlan().steps()).hasSize(2);
        assertThat(decision.interpretationPlan().steps().get(1).dependsOn()).containsExactly(1);
    }

    @Test
    void mandatoryToolAloneDoesNotAuthorizeNativeFunctionCalling() {
        ToolRegistry registry = directRegistry();
        AgentRuntimeProperties properties = new AgentRuntimeProperties();
        properties.setNativeToolCallingEnabled(true);
        LegacyPlannerFixture planner = new LegacyPlannerFixture(registry, new ObjectMapper(), properties);
        AtomicInteger nativeRequests = new AtomicInteger();
        ChatModel model = jsonFallbackModel(nativeRequests);

        PlannerExecutionResult result = planner.decideNextAction(
            model, "Search", null, List.of("document_search"), List.of(),
            List.of(), List.of(), List.of("document_search"), true,
            false, null, null, Map.of());

        assertThat(nativeRequests).hasValue(0);
        assertThat(result.decision().executionPlan())
            .doesNotContainEntry("decisionProtocol", "native_function_calling");
    }

    @Test
    void authoritativeDagCannotBeCollapsedIntoNativeFunctionCalling() {
        ToolRegistry registry = directRegistry();
        AgentRuntimeProperties properties = new AgentRuntimeProperties();
        properties.setNativeToolCallingEnabled(true);
        LegacyPlannerFixture planner = new LegacyPlannerFixture(registry, new ObjectMapper(), properties);
        AtomicInteger nativeRequests = new AtomicInteger();
        Map<String, Object> runtime = Map.of(
            RuntimeDesignatedFunctionCall.CONTEXT_KEY,
            new RuntimeDesignatedFunctionCall("document_search", "test_runtime_scheduler").toMap(),
            "authoritativeWorkflowDag", List.of(Map.of("id", "search", "tool", "document_search"))
        );

        planner.decideNextAction(
            jsonFallbackModel(nativeRequests), "Search", null, List.of("document_search"), List.of(),
            List.of(), List.of(), List.of("document_search"), true,
            false, null, null, runtime);

        assertThat(nativeRequests).hasValue(0);
    }

    @Test
    void publisherWorkflowRoleCannotBeTurnedIntoDirectFunctionCalling() {
        ToolRegistry registry = directRegistry();
        when(registry.getWorkflowRole("document_search"))
            .thenReturn(ToolWorkflowRole.TEMPLATE_EXECUTION);
        AgentRuntimeProperties properties = new AgentRuntimeProperties();
        properties.setNativeToolCallingEnabled(true);
        LegacyPlannerFixture planner = new LegacyPlannerFixture(registry, new ObjectMapper(), properties);
        AtomicInteger nativeRequests = new AtomicInteger();

        planner.decideNextAction(
            jsonFallbackModel(nativeRequests), "Execute template", null,
            List.of("document_search"), List.of(), List.of(), List.of(),
            List.of("document_search"), true, false, null, null,
            Map.of(
                RuntimeDesignatedFunctionCall.CONTEXT_KEY,
                new RuntimeDesignatedFunctionCall(
                    "document_search", "test_runtime_scheduler").toMap()
            ));

        assertThat(nativeRequests).hasValue(0);
    }

    private ToolRegistry directRegistry() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.hasTool("document_search")).thenReturn(true);
        when(registry.getWorkflowRole("document_search")).thenReturn(ToolWorkflowRole.DIRECT);
        when(registry.getToolMetadata("document_search")).thenReturn(ToolMetadata.builder()
            .id("document_search")
            .description("Search trusted documents")
            .agentCompatible(true)
            .parameters(List.of())
            .build());
        return registry;
    }

    private ChatModel jsonFallbackModel(AtomicInteger nativeRequests) {
        return new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                if (request.toolSpecifications() != null && !request.toolSpecifications().isEmpty()) {
                    nativeRequests.incrementAndGet();
                }
                return ChatResponse.builder().aiMessage(AiMessage.from(
                    "{\"action\":\"final\",\"answer\":\"fallback\",\"reason\":\"json planner\"}"
                )).build();
            }
        };
    }
}
