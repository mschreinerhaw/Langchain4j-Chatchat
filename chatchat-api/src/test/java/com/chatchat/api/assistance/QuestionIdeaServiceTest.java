package com.chatchat.api.assistance;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks;
import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QuestionIdeaServiceTest {
    private final NativeCodingTasks tasks = mock(NativeCodingTasks.class);
    private final UserAssetService assets = mock(UserAssetService.class);
    private final UserAssetService.Owner owner = new UserAssetService.Owner("tenant", "viewer");

    @Test
    void deniesAnUnownedFileBeforeCreatingANativeTask() {
        when(assets.get(owner, "private-file")).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> service().generate(owner, null, Map.of(), List.of("private-file")))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        verifyNoInteractions(tasks);
    }

    @Test
    void readsTheVerifiedSuggestionArtifactFromTheAuthenticatedRun() {
        byte[] result = "[{\"title\":\"Check totals\",\"prompt\":\"What is the total?\"}]".getBytes(StandardCharsets.UTF_8);
        when(tasks.taskIdentity(any(), eq("ideas"))).thenReturn("native-ideas");
        when(assets.store(eq(owner), eq(UserAssetService.Kind.CONTEXT), eq("native-ideas"), anyString(),
            eq("idea-context"), eq("idea-context.json"), eq("application/json"), any())).thenReturn(
                new UserAssetService.File("context", "CONTEXT", "idea-context.json", "application/json",
                    "hash", 15, "AVAILABLE", "native-ideas", "run", null, 0));
        when(tasks.submit(any(), eq("ideas"), eq(List.of("context")), anyString(), eq("model"),
            eq(List.of("RESULT")), eq(Map.of()))).thenAnswer(call -> {
                KernelDataScope scope = call.getArgument(0);
                assertThat(scope.userId()).isEqualTo("viewer");
                assertThat(scope.tenantId()).isEqualTo("tenant");
                return new NativeCodingTasks.Submitted("native-ideas", scope.runId(), null);
            });
        when(tasks.await(any(), eq("native-ideas"), any())).thenAnswer(call -> {
            KernelDataScope scope = call.getArgument(0);
            return Map.of("status", "COMPLETED", "artifacts", List.of(new UserAssetService.File("result", "ARTIFACT",
                "question-ideas.json", "application/json", UserAssetService.hash(result), result.length, "AVAILABLE",
                "native-ideas", scope.runId(), null, 0)));
        });
        when(assets.readTask(any(), eq("native-ideas"), eq("result"))).thenReturn(result);

        assertThat(service().generate(owner, "model", Map.of("draft", "Check sales"), List.of()))
            .containsExactly(new QuestionIdeaService.Idea("Check totals", "What is the total?"));
    }

    @SuppressWarnings("unchecked")
    private QuestionIdeaService service() {
        ObjectProvider<NativeCodingTasks> nativeProvider = mock(ObjectProvider.class);
        ObjectProvider<CodingInvocationContext> identity = mock(ObjectProvider.class);
        when(nativeProvider.getIfAvailable()).thenReturn(tasks);
        when(identity.getIfAvailable()).thenReturn(new CodingInvocationContext());
        return new QuestionIdeaService(nativeProvider, identity, assets, new ObjectMapper());
    }
}
