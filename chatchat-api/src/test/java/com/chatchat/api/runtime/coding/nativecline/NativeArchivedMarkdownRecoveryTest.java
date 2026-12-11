package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NativeArchivedMarkdownRecoveryTest {
    private final KernelDataScope scope = new KernelDataScope("tenant-a", "user-a", "request", "conversation",
        "run", null, Map.of());
    private final NativeS3CodingAdapter adapter = mock(NativeS3CodingAdapter.class);
    private final DurableCodingTaskService tasks = mock(DurableCodingTaskService.class);
    private final UserAssetService assets = mock(UserAssetService.class);
    private final NativeCodingTasks coding = new NativeCodingTasks(null, adapter, null, null, assets, null, tasks);

    @Test
    void reusesIntegrityCheckedMarkdownFromTheStoppedTask() {
        byte[] bytes = "# Prior analysis".getBytes(StandardCharsets.UTF_8);
        var entry = asset("report-id", "run", "report.md", UserAssetService.hash(bytes), bytes.length);
        var partial = new ObjectMapper().valueToTree(Map.of("assetIds", List.of(entry.id())));
        var outcome = mock(CodingTaskOutcome.class);
        when(outcome.status()).thenReturn(CodingTaskOutcome.Status.FAILED);
        when(adapter.get(scope, "task")).thenReturn(outcome);
        when(tasks.privateState(scope, "task", NativeS3CodingAdapter.PARTIAL_DELIVERY)).thenReturn(partial);
        when(assets.get(UserAssetService.Owner.of(scope), entry.id())).thenReturn(entry);
        when(assets.readTask(scope, "task", entry.id())).thenReturn(bytes);
        assertThat(coding.recoverArchivedMarkdown(scope, "task", partial, List.of(entry))).hasValueSatisfying(report ->
            assertThat(report).containsEntry("reportMarkdown", "# Prior analysis")
                .containsEntry("analysisStatus", "PARTIAL").containsEntry("originalReportAssetId", entry.id()));

        when(assets.readTask(scope, "task", entry.id())).thenReturn("# Different text".getBytes(StandardCharsets.UTF_8));
        assertThat(coding.recoverArchivedMarkdown(scope, "task", partial, List.of(entry))).isEmpty();
    }

    @Test
    void refusesAnArchiveOutsideTheCurrentRunBeforeReadingBytes() {
        var foreign = asset("other-id", "other-run", "report.md", "digest", 10);
        var partial = new ObjectMapper().valueToTree(Map.of("assetIds", List.of(foreign.id())));
        assertThat(coding.recoverArchivedMarkdown(scope, "task", partial, List.of(foreign))).isEmpty();
        verifyNoInteractions(adapter, tasks, assets);
    }

    private static UserAssetService.File asset(String id, String run, String name, String hash, long size) {
        return new UserAssetService.File(id, "ARTIFACT", name, "text/markdown", hash, size, "AVAILABLE",
            "task", run, "coding-node-partial:session:output/report/" + name, 0);
    }
}
