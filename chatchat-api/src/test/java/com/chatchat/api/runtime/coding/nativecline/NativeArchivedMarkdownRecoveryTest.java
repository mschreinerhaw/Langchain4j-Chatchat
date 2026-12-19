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
    void completedTextKeepsItsRegisteredAnswerWithOrWithoutSupplementalMarkdown() {
        var receipt = new java.util.LinkedHashMap<String,Object>(Map.of(
            "deliveryMode", "TEXT", "status", "COMPLETED", "nativeTurnCompleted", true,
            "nativeStopConfirmed", true, "cancellationRequested", false, "answer", "Total 26",
            "results", List.of(Map.of("text", "Total 26"))));
        assertThat(NativeCodingTasks.needsReportFallback(receipt)).isFalse();
        receipt.put("artifacts", List.of("output/report/analysis.md"));
        assertThat(NativeCodingTasks.needsReportFallback(receipt)).isFalse();
        Map.of("status", "FAILED", "answer", " ", "nativeTurnCompleted", false,
            "nativeStopConfirmed", false, "cancellationRequested", true, "deliveryMode", "REPORT")
            .forEach((key, value) -> {
                var incomplete = new java.util.LinkedHashMap<>(receipt);
                incomplete.put(key, value);
                assertThat(NativeCodingTasks.needsReportFallback(incomplete)).as(key).isTrue();
            });
    }

    @Test
    void previewsOnlyHashVerifiedDeliverablesAndChecksDisclosure() {
        var mapper = new ObjectMapper();
        byte[] bytes = "# Incremental result".getBytes(StandardCharsets.UTF_8);
        var file = mapper.createObjectNode().put("path", "output/report/report.md").put("type", "REPORT")
            .put("content", java.util.Base64.getEncoder().encodeToString(bytes))
            .put("size", bytes.length).put("sha256", UserAssetService.hash(bytes));
        assertThat(coding.previewFile(scope, file)).hasValueSatisfying(preview ->
            assertThat(preview).containsEntry("content", "# Incremental result"));
        org.mockito.Mockito.verify(assets).checkTaskPreviewDisclosure(scope, bytes);
        assertThat(coding.previewFile(scope, file.deepCopy().put("path", "output/report/../input.md"))).isEmpty();
        assertThat(coding.previewFile(scope, file.deepCopy().put("sha256", "bad"))).isEmpty();
        org.mockito.Mockito.doThrow(new SecurityException()).when(assets).checkTaskPreviewDisclosure(scope, bytes);
        assertThat(coding.previewFile(scope, file)).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"coding-node", "coding-node-partial"})
    void reusesIntegrityCheckedMarkdownFromTheStoppedTask(String archiveKind) {
        byte[] bytes = "# Prior analysis".getBytes(StandardCharsets.UTF_8);
        var entry = new UserAssetService.File("report-id", "ARTIFACT", "report.md", "application/octet-stream",
            UserAssetService.hash(bytes), bytes.length, "AVAILABLE", "task", "run",
            archiveKind + ":session:output/report/report.md", 0);
        var outcome = mock(CodingTaskOutcome.class);
        when(outcome.status()).thenReturn("coding-node".equals(archiveKind) ? CodingTaskOutcome.Status.COMPLETED
            : CodingTaskOutcome.Status.FAILED);
        when(outcome.executionControl()).thenReturn(new CodingTaskOutcome.ExecutionControl(null, null, true, false));
        when(adapter.get(scope, "task")).thenReturn(outcome);
        when(adapter.permitsBasicReport(scope, "task")).thenReturn(true);
        when(assets.get(UserAssetService.Owner.of(scope), entry.id())).thenReturn(entry);
        when(assets.readTask(scope, "task", entry.id())).thenReturn(bytes);
        assertThat(coding.recoverArchivedMarkdown(scope, "task", List.of(entry))).hasValueSatisfying(report ->
            assertThat(report).containsEntry("reportMarkdown", "# Prior analysis")
                .containsEntry("analysisStatus", "PARTIAL").containsEntry("originalReportAssetId", entry.id()));

        when(assets.readTask(scope, "task", entry.id())).thenReturn("# Different text".getBytes(StandardCharsets.UTF_8));
        assertThat(coding.recoverArchivedMarkdown(scope, "task", List.of(entry))).isEmpty();
    }

    @Test
    void refusesAnArchiveOutsideTheCurrentRunBeforeReadingBytes() {
        var foreign = asset("other-id", "other-run", "report.md", "digest", 10);
        assertThat(coding.recoverArchivedMarkdown(scope, "task", List.of(foreign))).isEmpty();
        verifyNoInteractions(adapter, tasks, assets);
    }

    @Test
    void recoversOnlySuccessfulTaskOwnedPythonStdoutAndRedactsIt() {
        byte[] bytes = "holding amount: 42\nAuthorization: Bearer example-secret".getBytes(StandardCharsets.UTF_8);
        var mapper = new ObjectMapper();
        var finished = mapper.createObjectNode().put("finishedAt", "2026-12-11T07:28:00Z")
            .put("recordId", "record").put("stdoutAssetId", "log").put("exitCode", 0).put("status", "SUCCEEDED");
        finished.putObject("stdout").put("size", bytes.length).put("sha256", UserAssetService.hash(bytes));
        finished.putObject("command").put("executable", "/usr/local/bin/python3")
            .putArray("args").add("-I").add("-B").add("work/holdings.py");
        var failed = finished.deepCopy().put("stdoutAssetId", "failed").put("exitCode", 1);
        when(tasks.nativeTelemetry(scope, "task", "execution")).thenReturn(List.of(finished, failed));
        var log = new UserAssetService.File("log", "LOG", "command-record-stdout.txt", "text/plain",
            UserAssetService.hash(bytes), bytes.length, "AVAILABLE", "task", "run", "native-log", 0);
        when(assets.get(UserAssetService.Owner.of(scope), "log")).thenReturn(log);
        when(assets.readTaskOutputForDelivery(scope, "task", "log")).thenReturn(bytes);
        assertThat(coding.archivedExecutionOutput(scope, "task"))
            .singleElement().asString().contains("holding amount: 42", "[REDACTED]").doesNotContain("example-secret");
        org.mockito.Mockito.verify(assets, org.mockito.Mockito.never())
            .get(UserAssetService.Owner.of(scope), "failed");

        when(assets.readTaskOutputForDelivery(scope, "task", "log")).thenReturn("corrupt".getBytes(StandardCharsets.UTF_8));
        assertThat(coding.archivedExecutionOutput(scope, "task")).isEmpty();
    }

    @Test
    void showsVerifiedStoppedPngWithoutAnyReportOrStdout() throws Exception {
        var output = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(20, 20,
            java.awt.image.BufferedImage.TYPE_INT_RGB), "png", output);
        byte[] bytes = output.toByteArray();
        var chart = new UserAssetService.File("chart", "ARTIFACT", "holdings.png", "image/png",
            UserAssetService.hash(bytes), bytes.length, "AVAILABLE", "task", "run",
            "coding-node-partial:session:output/report/charts/holdings.png", 0);
        var foreign = new UserAssetService.File("foreign", "ARTIFACT", "foreign.png", "image/png",
            chart.sha256(), chart.size(), "AVAILABLE", "task", "different-run", chart.sourceRef(), 0);
        var mapper = new ObjectMapper();
        org.springframework.test.util.ReflectionTestUtils.setField(coding, "visualReports", new NativeVisualReport(assets, mapper));
        when(assets.readTask(scope, "task", "chart")).thenReturn(bytes);

        var recovered = coding.stoppedCharts(scope, "task", Map.of(), List.of(chart, foreign)).orElseThrow();
        assertThat(recovered).containsEntry("status", "PARTIAL").containsEntry("markdown", "")
            .containsEntry("businessValidationPassed", false);
        assertThat((List<?>) recovered.get("charts")).hasSize(1);
        org.mockito.Mockito.verify(assets, org.mockito.Mockito.never()).readTask(scope, "task", "foreign");
        when(assets.readTask(scope, "task", "chart")).thenReturn(new byte[]{1, 2, 3});
        assertThat(coding.stoppedCharts(scope, "task", Map.of(), List.of(chart))).isEmpty();
    }

    @Test
    void stageDeliveryRequiresTaskScopedVerifiedReadableOutput() {
        byte[] bytes = "total,42".getBytes(StandardCharsets.UTF_8);
        var file = asset("file", "run", "snapshot.csv", UserAssetService.hash(bytes), bytes.length);
        assertThat(coding.hasVerifiedStageFile(scope, "other", List.of(file))).isFalse();
        verifyNoInteractions(assets);
        when(assets.get(UserAssetService.Owner.of(scope), "file")).thenReturn(file);
        when(assets.readTask(scope, "task", "file")).thenReturn(new byte[bytes.length], bytes);
        assertThat(coding.hasVerifiedStageFile(scope, "task", List.of(file))).isFalse();
        assertThat(coding.hasVerifiedStageFile(scope, "task", List.of(file))).isTrue();
        org.mockito.Mockito.doThrow(new SecurityException()).when(assets).checkTaskPreviewDisclosure(scope,bytes);
        assertThat(coding.hasVerifiedStageFile(scope, "task", List.of(file))).isFalse();
    }

    @Test
    void ordersReportsByFormatWithoutChangingOrderWithinAFormat() {
        var json = asset("data", "run", "values.json", "a", 10);
        var md = asset("notes", "run", "notes.md", "b", 10);
        var html = asset("page", "run", "page.HTML", "c", 10);
        var second = asset("chart", "run", "chart.json", "d", 10);
        assertThat(NativeCodingTasks.preferredArtifactVersions(List.of(json, md, html, second)))
            .containsExactly(html, md, json, second);
    }

    @Test
    void prefersSealedFileForTheSamePathAndBytesAndKeepsOtherVersions() {
        var original = asset("original", "run", "report.md", "same", 10);
        var changed = new UserAssetService.File("changed", "ARTIFACT", "report.md", "text/markdown", "changed", 11,
            "AVAILABLE", "task", "run", "coding-node-partial:session:output/report/report.md", 4);
        var sealed = new UserAssetService.File("sealed", "ARTIFACT", "report.md", "text/markdown", "same", 10,
            "AVAILABLE", "task", "run", "coding-node:v1:output/report/report.md", 2);
        var otherPath = new UserAssetService.File("other", "ARTIFACT", "report.md", "text/markdown", "same", 10,
            "AVAILABLE", "task", "run", "coding-node:v1:output/report/alternate/report.md", 3);
        assertThat(NativeCodingTasks.preferredArtifactVersions(List.of(original, changed, sealed, otherPath, original)))
            .containsExactly(sealed, otherPath);
        assertThat(NativeCodingTasks.preferredArtifactVersions(List.of(original, changed))).containsExactly(changed);
    }

    @Test
    void exposesTheCompletedTurnWithoutWorkbenchTruncationAndChecksDisclosure() {
        var outcome = mock(CodingTaskOutcome.class);
        when(outcome.status()).thenReturn(CodingTaskOutcome.Status.FAILED);
        when(outcome.executionControl()).thenReturn(new CodingTaskOutcome.ExecutionControl(null, null, true, false));
        when(outcome.lastEventSequence()).thenReturn(42L);
        when(adapter.permitsBasicReport(scope, "task")).thenReturn(true);
        var context = Map.<String, Object>of("model", Map.of("codingEngine", "OPENCODE"), "analysisMetadataPath", "analysis.json");
        var text = "# Analysis\n\n" + "result ".repeat(1500) + "Last finding";
        when(adapter.completedAnalysisAnswer(scope, "task", 42L)).thenReturn(java.util.Optional.of(text));

        assertThat(coding.nativeAnalysisAnswer(scope, "task", outcome, context)).contains(text);

        org.mockito.Mockito.doThrow(new SecurityException()).when(assets)
            .checkTaskPreviewDisclosure(scope, text.getBytes(StandardCharsets.UTF_8));
        assertThat(coding.nativeAnalysisAnswer(scope, "task", outcome, context)).isEmpty();
    }

    private static UserAssetService.File asset(String id, String run, String name, String hash, long size) {
        return new UserAssetService.File(id, "ARTIFACT", name, "text/markdown", hash, size, "AVAILABLE",
            "task", run, "coding-node-partial:session:output/report/" + name, 0);
    }
}
