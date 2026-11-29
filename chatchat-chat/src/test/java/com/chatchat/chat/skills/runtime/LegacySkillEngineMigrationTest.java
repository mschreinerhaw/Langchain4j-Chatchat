package com.chatchat.chat.skills.runtime;

import com.chatchat.agents.runtime.AgentRunRequest;
import com.chatchat.agents.runtime.AgentRunResult;
import com.chatchat.agents.runtime.AgentRuntime;
import com.chatchat.runtime.skill.api.agent.RuntimeAgentExecutionRequest;
import com.chatchat.runtime.skill.api.identity.SkillRoleContext;
import com.chatchat.runtime.skill.api.resolution.AuthorizedSkillScope;
import com.chatchat.runtime.skill.api.skill.ResolvedSkill;
import com.chatchat.runtime.skill.api.skill.SkillDescriptor;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class LegacySkillEngineMigrationTest {
    private final AgentRuntime runtime = mock(AgentRuntime.class);
    private final LangChain4jSkillRuntimeAdapter adapter = new LangChain4jSkillRuntimeAdapter(runtime);
    private final SkillDescriptor descriptor = new SkillDescriptor("skill-1", "v1", "Analysis", "Analyze", "finance", "DATABASE", "", "", "", 1, Map.of());
    private final ResolvedSkill skill = new ResolvedSkill(descriptor, "LATEST_BODY_FOR_ANALYSIS", List.of(), null, Map.of());

    private RuntimeAgentExecutionRequest request(boolean authorized) {
        return new RuntimeAgentExecutionRequest("GOOGLE_ADK_NATIVE", "Analyze",
            new SkillRoleContext("t", "u", List.of("r"), List.of(), Map.of("agentId", "a")),
            skill, new AuthorizedSkillScope(authorized, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()),
            null, Map.of("modelName", "test", "timeoutMs", 5000));
    }

    @Test void usesTheSameClineEntryForExistingEngineBindingsAndTheNewDefault() {
        assertThat(adapter.supports("GOOGLE_ADK_NATIVE")).isTrue();
        assertThat(adapter.supports("CLINE_NATIVE")).isTrue();
        when(runtime.run(any())).thenReturn(AgentRunResult.builder().runId("run").answer("Evidence-limited analysis").build());
        assertThat(adapter.execute(request(true)).output()).isEqualTo("Evidence-limited analysis");
        var capture = ArgumentCaptor.forClass(AgentRunRequest.class);
        verify(runtime).run(capture.capture());
        var scoped = capture.getValue();
        assertThat(scoped.getSystemPrompt()).isEqualTo("LATEST_BODY_FOR_ANALYSIS");
        assertThat(scoped.getTenantId()).isEqualTo("t");
        assertThat(scoped.getUserId()).isEqualTo("u");
        assertThat(scoped.getAvailableTools()).isEmpty();
        assertThat(scoped.getAttributes()).containsEntry("skillRuntimeEngine","CLINE_NATIVE");
    }

    @Test void unauthorizedSkillCannotStartTheRuntime() {
        assertThat(adapter.execute(request(false)).status()).isEqualTo("SKILL_NOT_AUTHORIZED");
        verifyNoInteractions(runtime);
    }

    @Test void routingDoesNotFabricateASkillLoadReceipt() {
        when(runtime.run(any())).thenReturn(AgentRunResult.builder().runId("run").answer("Generic answer").build());
        assertThat(adapter.execute(request(true)).metadata()).doesNotContainKeys("skillLoaded","appliedSkill");
    }
}
