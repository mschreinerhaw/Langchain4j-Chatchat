package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingRuntimeContext;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NativeSealedArtifactDownloadTest {
    private final KernelDataScope scope = new KernelDataScope("tenant", "user", "request", "session", "run", null, Map.of());
    private final NativeS3CodingAdapter adapter = mock(NativeS3CodingAdapter.class);
    private final UserAssetService assets = mock(UserAssetService.class);
    private final CodingTaskOutcome outcome = mock(CodingTaskOutcome.class);
    private final NativeCodingTasks tasks = new NativeCodingTasks(null, adapter, null, null, assets, null, null);

    @ParameterizedTest
    @EnumSource(names = {"BUDGET_EXCEEDED", "CANCELLED", "FAILED"})
    void stoppedTaskCanDownloadAnAuthorizedSealedVersion(CodingTaskOutcome.Status status) {
        response(status, true, false);
        var file = file("task", "run");
        when(assets.get(UserAssetService.Owner.of(scope), "asset")).thenReturn(file);
        when(adapter.permitsBasicReport(scope, "task")).thenReturn(true);

        assertThat(tasks.deliveryAsset(scope, "task", "asset")).isEqualTo(file);
    }

    @Test
    void sealedVersionRemainsUnavailableUntilStopAndDisclosureAreConfirmed() {
        var file = file("task", "run");
        when(assets.get(UserAssetService.Owner.of(scope), "asset")).thenReturn(file);
        when(adapter.permitsBasicReport(scope, "task")).thenReturn(true);
        response(CodingTaskOutcome.Status.BUDGET_EXCEEDED, true, true);
        assertStatus(HttpStatus.CONFLICT);

        response(CodingTaskOutcome.Status.BUDGET_EXCEEDED, true, false);
        when(adapter.permitsBasicReport(scope, "task")).thenReturn(false);
        assertStatus(HttpStatus.CONFLICT);
    }

    @Test
    void sealedVersionOutsideTheRunStaysForbidden() {
        response(CodingTaskOutcome.Status.BUDGET_EXCEEDED, true, false);
        when(adapter.permitsBasicReport(scope, "task")).thenReturn(true);
        when(assets.get(UserAssetService.Owner.of(scope), "asset")).thenReturn(file("task", "other-run"));

        assertStatus(HttpStatus.FORBIDDEN);
    }

    @Test
    void nativeAttachmentReportUsesTheExistingSealedDeliveryPath() {
        var contract = mock(CodingTaskContract.class);
        when(contract.runtimeContext()).thenReturn(Map.of(CodingRuntimeContext.NATIVE_TASK_KIND, "GENERIC",
            CodingRuntimeContext.NATIVE_USER_ATTACHMENTS, true));
        var remote = JsonNodeFactory.instance.objectNode();
        assertThat(NativeS3CodingAdapter.prioritizeAnalysisDelivery(contract, remote, false)).isFalse();
        remote.putObject("native").put("status", "turn_completed");
        assertThat(NativeS3CodingAdapter.prioritizeAnalysisDelivery(contract, remote, false)).isTrue();
        remote.remove("native");
        remote.putObject("delivery");
        assertThat(NativeS3CodingAdapter.prioritizeAnalysisDelivery(contract, remote, false)).isTrue();
    }

    private void response(CodingTaskOutcome.Status status, boolean stopped, boolean reconciliationRequired) {
        when(adapter.get(scope, "task")).thenReturn(outcome);
        when(outcome.status()).thenReturn(status);
        when(outcome.executionControl()).thenReturn(new CodingTaskOutcome.ExecutionControl(null, null, stopped, reconciliationRequired));
    }

    private UserAssetService.File file(String task, String run) {
        return new UserAssetService.File("asset", "ARTIFACT", "REPORT.md", "text/markdown", "a".repeat(64),
            1L, "AVAILABLE", task, run, "coding-node:sealed", 0L);
    }

    private void assertStatus(HttpStatus expected) {
        assertThatThrownBy(() -> tasks.deliveryAsset(scope, "task", "asset"))
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode()).isEqualTo(expected));
    }
}
