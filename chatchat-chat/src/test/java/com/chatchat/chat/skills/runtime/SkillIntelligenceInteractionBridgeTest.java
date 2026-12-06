package com.chatchat.chat.skills.runtime;

import com.chatchat.agents.runtime.event.*;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.runtime.skill.api.discovery.SkillRouteResult;
import com.chatchat.runtime.skill.api.skill.SkillDescriptor;
import com.chatchat.runtime.skill.port.inbound.SkillRouter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SkillIntelligenceInteractionBridgeTest {
    private final SkillRouter router = mock(SkillRouter.class);
    private final AgentRunEventPublisher publisher = mock(AgentRunEventPublisher.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<AgentRunEventPublisher> publishers = mock(ObjectProvider.class);
    private final SkillAnalysisContextService context = new SkillAnalysisContextService(router, null, null, null, publishers);
    private final SkillDefinition agent = mock(SkillDefinition.class);
    private final InteractionRequest request = InteractionRequest.builder().query("Analyze").tenantId("tenant").userId("user")
        .toolInput(Map.of("__agentRunId", "run")).build();

    @Test
    void discoversOnlyBoundAuthorizedSkillMetadataForTheAgentAndTenant() {
        initialize();
        when(router.route(any())).thenReturn(new SkillRouteResult(
            List.of(descriptor("allowed"), descriptor("outside-scope")), "ROUTED", Map.of()));
        var result = context.prepare(request, agent, List.of("reviewer"));
        assertThat(result.toString()).contains("allowed", "ON_DEMAND").doesNotContain("outside-scope", "hidden-body");
        verify(router).route(argThat(value -> value.requestedSkillIds().equals(List.of("allowed"))));
        verify(publisher).publish(argThat(event -> "run".equals(event.runId())
            && event.type() == AgentRunEventType.OBSERVATION_RECORDED
            && "COMPLETED".equals(event.payload().get("status")) && Integer.valueOf(0).equals(event.payload().get("modelCalls"))));
    }

    @Test
    void noAuthorizedMetadataCannotBecomeAnActivatedSkill() {
        initialize();
        when(router.route(any())).thenReturn(new SkillRouteResult(List.of(descriptor("outside-scope")), "ROUTED", Map.of()));
        var result = context.prepare(request, agent, List.of("reviewer"));
        assertThat(result).containsEntry("status", "NO_CANDIDATES").containsEntry("skills", List.of());
    }

    private void initialize() {
        when(agent.id()).thenReturn("agent");
        when(agent.workflowConfig()).thenReturn(Map.of("boundDomainSkillIds", List.of("allowed")));
        when(publishers.orderedStream()).thenAnswer(call -> Stream.of(publisher));
    }

    private SkillDescriptor descriptor(String id) {
        return new SkillDescriptor(id, "v1", id, "metadata", "operations", "DATABASE", "", "", "", 1,
            Map.of("instructions", "hidden-body"));
    }
}
