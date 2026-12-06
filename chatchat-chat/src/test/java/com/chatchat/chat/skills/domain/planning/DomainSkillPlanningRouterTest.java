package com.chatchat.chat.skills.domain.planning;

import com.chatchat.chat.skills.runtime.RuntimeOsDomainSkillAdapter;
import com.chatchat.runtime.skill.api.discovery.SkillRouteResult;
import com.chatchat.runtime.skill.api.resolution.AuthorizedSkillScope;
import com.chatchat.runtime.skill.api.resolution.SkillResolution;
import com.chatchat.runtime.skill.api.skill.ResolvedSkill;
import com.chatchat.runtime.skill.api.skill.SkillDescriptor;
import com.chatchat.runtime.skill.api.skill.SkillRequirements;
import com.chatchat.runtime.skill.port.inbound.SkillResolver;
import com.chatchat.runtime.skill.port.inbound.SkillRouter;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DomainSkillPlanningRouterTest {
    private final SkillRouter router = mock(SkillRouter.class);
    private final SkillResolver resolver = mock(SkillResolver.class);
    private final RuntimeOsDomainSkillAdapter adapter = new RuntimeOsDomainSkillAdapter(router, resolver);

    @Test
    void disabledJavaSkillsDefersToClineWithoutResolvingInstructions() {
        ReflectionTestUtils.setField(adapter, "javaSkillsEnabled", false);
        var result = adapter.activateForEvidenceForAgent("tenant", "user", List.of(), "review", List.of(), 2, "agent");
        assertThat(result.status()).isEqualTo("DEFERRED_TO_CLINE");
        assertThat(result.activatedSkillIds()).isEmpty();
        verifyNoInteractions(router, resolver);
    }

    @Test
    void resolvedAuthorizedSkillsAreBoundedAndAnUnresolvedCandidateCannotEnterPlanningContext() {
        var allowed = descriptor("allowed");
        var unresolved = descriptor("unresolved");
        var extra = descriptor("extra");
        when(router.route(any())).thenReturn(new SkillRouteResult(List.of(unresolved, allowed, extra), "ROUTED", Map.of()));
        when(resolver.resolve(any())).thenAnswer(call -> {
            com.chatchat.runtime.skill.api.resolution.SkillResolutionRequest request = call.getArgument(0);
            return switch (request.skillId()) {
                case "allowed" -> resolved(allowed, "AUTHORIZED_SUMMARY");
                case "extra" -> resolved(extra, "UNSELECTED_SUMMARY");
                default -> new SkillResolution(null, new AuthorizedSkillScope(false, List.of(), List.of(),
                    List.of(), List.of(), List.of(), List.of()), "database", "FORBIDDEN", Map.of());
            };
        });

        var result = adapter.activateForEvidenceForAgent("tenant", "user", List.of("reviewer"),
            "review", List.of(), 1, "agent");
        assertThat(result.activatedSkillIds()).containsExactly("allowed");
        assertThat(result.compiledContext()).contains("AUTHORIZED_SUMMARY").doesNotContain("UNSELECTED_SUMMARY", "unresolved");
    }

    @Test
    void noAuthorizedRoutingCandidatesDoNotInjectAnyInstructions() {
        when(router.route(any())).thenReturn(new SkillRouteResult(List.of(), "NO_MATCH", Map.of()));
        var result = adapter.activateForEvidence("tenant", "user", List.of(), "review", List.of(), 3);
        assertThat(result.status()).isEqualTo("NO_MATCH");
        assertThat(result.activatedSkillIds()).isEmpty();
        assertThat(result.compiledContext()).isEmpty();
        verifyNoInteractions(resolver);
    }

    private SkillDescriptor descriptor(String id) {
        return new SkillDescriptor(id, "v1", id, "Description", "ops", "DATABASE",
            "", "", "", 1.0, Map.of());
    }

    private SkillResolution resolved(SkillDescriptor descriptor, String instructions) {
        return new SkillResolution(new ResolvedSkill(descriptor, instructions, List.of(), SkillRequirements.empty(), Map.of()),
            new AuthorizedSkillScope(true, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()),
            "database", "RESOLVED", Map.of());
    }
}
