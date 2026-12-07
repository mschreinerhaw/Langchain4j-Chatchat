package com.chatchat.chat.skills.runtime;

import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.runtime.skill.api.discovery.SkillRouteResult;
import com.chatchat.runtime.skill.api.skill.SkillDescriptor;
import com.chatchat.runtime.skill.port.inbound.SkillRouter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ModelSkillIntentPlannerTest {
    @Test
    void userSelectedSkillsMustIntersectTheBoundCatalogBeforeNativePlanning() {
        var router = mock(SkillRouter.class);
        var service = new SkillAnalysisContextService(router, null, null, null, null);
        var agent = mock(SkillDefinition.class);
        when(agent.id()).thenReturn("agent");
        when(agent.workflowConfig()).thenReturn(Map.of("boundDomainSkillIds", List.of("summary", "other")));
        var chosen = new SkillDescriptor("summary", "v1", "Summary", "Description", "analysis",
            "DATABASE", "", "", "", 1, Map.of("capabilities", List.of("data.summary")));
        when(router.route(any())).thenReturn(new SkillRouteResult(List.of(chosen), "ROUTED", Map.of()));
        var request = InteractionRequest.builder().query("Analyze").tenantId("tenant").userId("user")
            .toolInput(Map.of("businessReferences", Map.of("skills", List.of("summary", "not-bound")))).build();

        var result = service.prepare(request, agent, List.of("role"));
        verify(router).route(argThat(r -> r.requestedSkillIds().equals(List.of("summary"))));
        assertThat(result.toString()).contains("summary", "CLINE", "ON_DEMAND").doesNotContain("not-bound");
    }
}
