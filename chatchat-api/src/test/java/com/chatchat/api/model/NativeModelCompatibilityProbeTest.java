package com.chatchat.api.model;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.common.config.ModelsConfig;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NativeModelCompatibilityProbeTest {
    private final PlatformModelCatalogService catalog = mock(PlatformModelCatalogService.class);
    private final NativeCodingTasks coding = mock(NativeCodingTasks.class);
    private final DurableCodingTaskService journal = mock(DurableCodingTaskService.class);
    private final UserAssetService assets = mock(UserAssetService.class);
    private final ObjectAccessService access = mock(ObjectAccessService.class);
    private final EnterpriseAdminService enterprise = mock(EnterpriseAdminService.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final ObjectMapper json = new ObjectMapper();
    private final NativeModelCompatibilityProbe probe = new NativeModelCompatibilityProbe(
        catalog, coding, journal, new CodingInvocationContext(), assets, access, enterprise, json);

    @Test
    void rejectsCallerWithoutModelManagementPermissionBeforeResolvingModel() {
        when(access.tenant(request)).thenReturn("tenant");
        when(access.user(request)).thenReturn("actor");

        assertThatThrownBy(() -> probe.run(request, "model"))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
        verifyNoInteractions(catalog, coding, journal, assets);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true,false})
    void publishesOnlyMeasuredCapabilitiesWithSettledNativeUsage(boolean openCode) throws Exception {
        when(coding.usesOpenCode("model")).thenReturn(openCode);
        when(access.tenant(request)).thenReturn("tenant");
        when(access.user(request)).thenReturn("actor");
        when(enterprise.hasPermission("actor", "platform:models:manage")).thenReturn(true);
        var config = new ModelsConfig.ModelConnectionConfig();
        config.setModelName("provider-model");
        when(catalog.resolveChatModel("model")).thenReturn(new ModelsConfig.ResolvedModelConnection(
            "model", "model", config, ModelsConfig.ModelMatchType.CONFIG_KEY));
        when(catalog.capabilityPublicationVersion("model")).thenReturn(12L);
        var outcome = mock(CodingTaskOutcome.class);
        when(outcome.status()).thenReturn(CodingTaskOutcome.Status.COMPLETED);
        when(outcome.evidenceBundleRef()).thenReturn("bundle");
        when(outcome.executionControl()).thenReturn(new CodingTaskOutcome.ExecutionControl(null, null, true, false));
        var used = new CodingTaskOutcome.Counters(3, 445, 2, 0, 0, 0, 100, "0");
        var reserved = new CodingTaskOutcome.Counters(0, 0, 0, 0, 0, 0, 0, "0");
        when(outcome.usage()).thenReturn(new CodingTaskOutcome.Usage("budget", "USD", used, reserved, false));
        when(journal.nativeTelemetry(any(), eq("native-task"), eq("model"))).thenReturn(List.of(
            json.readTree("""
                {"eventType":"model.request.completed","providerDispatched":true,"httpStatus":200,
                 "usageStatus":"COMPLETE","usage":{"totalTokens":445}}
                """)));
        when(coding.submit(any(), eq("compatibility"), eq(List.of()), anyString(), eq("model"),
            eq(List.of("RESULT")), eq(Map.of()))).thenAnswer(call -> {
                KernelDataScope scope = call.getArgument(0);
                assertThat(scope.userId()).isEqualTo("actor");
                String objective=call.getArgument(3);
                if(openCode) assertThat(objective).contains("output/result/compatibility.json").doesNotContain("submit_and_exit");
                else assertThat(objective).contains("output/compatibility.json","submit_and_exit");
                return new NativeCodingTasks.Submitted("native-task", scope.runId(), outcome);
            });
        when(coding.get(any(), eq("native-task"))).thenReturn(outcome);
        when(coding.await(any(), eq("native-task"), any())).thenAnswer(call -> {
            KernelDataScope scope = call.getArgument(0);
            var challenge = scope.runId().substring("model-compatibility-".length());
            byte[] bytes = json.writeValueAsBytes(Map.of("challenge", challenge));
            var file = new UserAssetService.File("artifact", "ARTIFACT", "compatibility.json",
                "application/json", UserAssetService.hash(bytes), bytes.length, "AVAILABLE",
                "native-task", scope.runId(), "receipt", 0L);
            when(assets.readTask(scope, "native-task", "artifact")).thenReturn(bytes);
            return Map.of("artifacts", List.of(file));
        });

        var result = probe.run(request, "model");

        assertThat(result.path("source").asText()).isEqualTo(openCode?"OPENCODE_NATIVE":"CLINE_NATIVE");
        assertThat(result.path("publicationVersion").asLong()).isEqualTo(12);
        assertThat(result.at("/capabilities/chat/status").asText()).isEqualTo("PASS");
        assertThat(result.at("/capabilities/chat/providerTokens").asLong()).isEqualTo(445);
        assertThat(result.at("/capabilities/json/status").asText()).isEqualTo("PASS");
        assertThat(result.at("/capabilities/nativeTools/status").asText()).isEqualTo("UNVERIFIED");
        assertThat(result.at("/usage/meteringComplete").asBoolean()).isFalse();
        assertThat(result.at("/usage/providerMeteringComplete").asBoolean()).isTrue();
        verify(catalog).saveCapabilityProfile("model", 12L, result.toString());
    }
}
