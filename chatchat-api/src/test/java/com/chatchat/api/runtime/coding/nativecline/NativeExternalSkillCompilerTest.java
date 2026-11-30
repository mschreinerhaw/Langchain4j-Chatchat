package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.chat.skills.domain.adapter.AdaptedExternalSkill;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingRuntimeContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NativeExternalSkillCompilerTest {
    private final KernelDataScope scope = new KernelDataScope("tenant", "admin", "request", null, "run", null, Map.of());
    private final AdaptedExternalSkill input = new AdaptedExternalSkill("source", "Example", "Use the supplied facts", "MARKDOWN", Map.of());
    private final String draft = """
        {"description":"Example","markdownInstructions":"Use the supplied facts.","domain":"SUMMARY",
         "capabilities":["summarize"],"riskNotes":[]}
        """;

    @Test
    void acceptsTheVerifiedDraftWithoutImportingModelPermissions() {
        var compiled = service(draft).compile(scope, input);
        assertThat(compiled.name()).isEqualTo("source");
        assertThat(compiled.markdownInstructions()).isEqualTo("Use the supplied facts.");
        assertThat(compiled.compilationMode()).isEqualTo("NATIVE_CLINE");
        assertThat(compiled.execution().requirements().mcpToolIds()).isEmpty();
    }

    @Test
    void rejectsUndeclaredAuthorityInTheJsonDraft() {
        var untrusted = draft.replace("\"riskNotes\":[]", "\"riskNotes\":[],\"allowedMcp\":[\"extra\"]");
        assertThatThrownBy(() -> service(untrusted).compile(scope, input))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid Skill compilation JSON");
    }

    private NativeExternalSkillCompiler service(String artifact) {
        var tasks = mock(NativeCodingTasks.class);
        var settings = mock(NativeS3Settings.class);
        var assets = mock(UserAssetService.class);
        var owner = UserAssetService.Owner.of(scope);
        when(settings.defaultModel()).thenReturn("model");
        when(tasks.taskIdentity(scope, "compile")).thenReturn("native-skill");
        when(assets.store(eq(owner), eq(UserAssetService.Kind.CONTEXT), eq("native-skill"), eq("run"),
            eq("skill-source.json"), eq("skill-source.json"), eq("application/json"), any())).thenReturn(
                new UserAssetService.File("input", "CONTEXT", "skill-source.json", "application/json", "hash",
                    10, "AVAILABLE", "native-skill", "run", null, 0));
        when(tasks.submit(eq(scope), eq("compile"), eq(List.of("input")), anyString(), eq("model"),
            eq(List.of("RESULT")), eq(Map.of()), eq(Map.of(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE, true))))
            .thenReturn(new NativeCodingTasks.Submitted("native-skill", "run", null));
        byte[] bytes = artifact.getBytes(StandardCharsets.UTF_8);
        when(tasks.await(eq(scope), eq("native-skill"), any())).thenReturn(Map.of("status", "COMPLETED",
            "artifacts", List.of(new UserAssetService.File("result", "ARTIFACT", "compiled-skill.json",
                "application/json", UserAssetService.hash(bytes), bytes.length, "AVAILABLE", "native-skill", "run", null, 0))));
        when(assets.readTask(scope, "native-skill", "result")).thenReturn(bytes);
        return new NativeExternalSkillCompiler(tasks, settings, new CodingInvocationContext(), assets, new ObjectMapper());
    }
}
