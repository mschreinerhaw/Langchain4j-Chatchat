package com.chatchat.chat.skills.domain.adapter;

import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelDrivenExternalSkillCompilerTest {
    private final KernelDataScope scope = new KernelDataScope("tenant", "owner", "request", null, "run", null, Map.of());
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExternalSkillSource source = new ExternalSkillSource("SKILL.md", "MARKDOWN", "test",
        """
        ---
        name: sample-review
        allowed-tools: [shell]
        runtime:
          schemaVersion: skill_protocol.v1
          capabilities: [sample.review]
        ---
        Verify the authorized observations.
        """, new byte[0]);

    @Test
    void forwardsTheAuthorizedScopeAndConvertsTheNativeSuggestionWithoutAddingToolPermissions() {
        var compiler = mock(ExternalSkillCompiler.class);
        when(compiler.compile(eq(scope), any())).thenAnswer(call -> {
            AdaptedExternalSkill input = call.getArgument(1);
            assertThat(input.name()).isEqualTo("sample-review");
            return new RuntimeSkillIr(RuntimeSkillIr.SCHEMA_VERSION, input.name(), "Sample review",
                "Verify the authorized observations.", List.of("suggested"), List.of(), "NATIVE_CLINE");
        });

        var compilation = gateway(compiler).adaptAndCompile(scope, source);
        assertThat(compilation.skillIr().name()).isEqualTo("sample-review");
        assertThat(compilation.skillIr().capabilities()).containsExactly("sample.review");
        assertThat(compilation.skillIr().execution().requirements().mcpToolIds()).isEmpty();
        verify(compiler).compile(eq(scope), any());
    }

    @Test
    void absenceOfTheNativeCompilerFailsClosedInsteadOfPublishingAFallback() {
        assertThatThrownBy(() -> gateway(null).adaptAndCompile(scope, source))
            .isInstanceOf(IllegalStateException.class).hasMessage("CLINE_EXTERNAL_SKILL_COMPILATION_REQUIRED");
    }

    @Test
    void aNativeCompilationFailureDoesNotBecomeAnAuthorizedArtifact() {
        var compiler = mock(ExternalSkillCompiler.class);
        when(compiler.compile(eq(scope), any())).thenThrow(new IllegalStateException("native compiler unavailable"));
        assertThatThrownBy(() -> gateway(compiler).adaptAndCompile(scope, source))
            .isInstanceOf(IllegalStateException.class).hasMessage("native compiler unavailable");
        verify(compiler).compile(eq(scope), any());
    }

    private ExternalSkillAdapterGateway gateway(ExternalSkillCompiler compiler) {
        return new ExternalSkillAdapterGateway(List.of(new SkillMdExternalSkillAdapter(new SkillFormatDetector())),
            compiler, mapper);
    }
}
