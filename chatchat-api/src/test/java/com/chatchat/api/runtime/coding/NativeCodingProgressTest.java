package com.chatchat.api.runtime.coding;

import com.chatchat.api.runtime.coding.nativecline.NativeCodingProgress;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.common.kernel.KernelDataScope;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class NativeCodingProgressTest {
    @Test void shellReceiptsIncludeOnlyApprovedAndBoundedOutput() {
        var scope = new KernelDataScope("tenant", "user", null, null, "parent-attempt", null, Map.of());
        var zero = new CodingTaskOutcome.Counters(0, 0, 0, 0, 0, 0, 0, "0");
        var usage = new CodingTaskOutcome.Usage("test-budget", "USD", zero, zero, false);
        var source = new CodingExecutionEvent(CodingProtocol.VERSION, "shell-event", "task", scope, 1, 1,
            Instant.EPOCH, CodingExecutionEvent.Type.RECOVERY_RECONCILED, null, null, CodingTaskOutcome.Status.RUNNING,
            null, List.of(), usage, "summary", Map.of("normalizedType", "TOOL_COMPLETED",
                "nativeEventType", "tool.completed", "tool", "shell", "resultBytes", 1500,
                "workbench", Map.of("exitCode", 0, "command", "private arguments",
                    "result", "rows: 3\nAuthorization: Bearer actual-test-secret\n" + "x".repeat(1600)),
                "stdout", "private-stdout"));
        assertThat(NativeCodingProgress.trace(source, true).toString()).doesNotContain("rows: 3");
        assertThat(NativeCodingProgress.trace(source, true, ignored -> false).toString()).doesNotContain("rows: 3");
        assertThat(NativeCodingProgress.trace(source, false, ignored -> true).toString()).doesNotContain("rows: 3");
        assertThat(NativeCodingProgress.trace(source, true, output -> {
            assertThat(output).doesNotContain("actual-test-secret").contains("[REDACTED]");
            return true;
        }).get("payload")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
            .containsEntry("exitCode", 0).containsEntry("shellOutputTruncated", true)
            .extractingByKey("publicShellOutput").asString().hasSize(1200)
            .startsWith("rows: 3").doesNotContain("private arguments", "private-stdout");
        assertThat(NativeCodingProgress.trace(source.withPayload(Map.of("tool", "read",
            "nativeEventType", "tool.completed", "workbench", Map.of("result", "private file"))),
            true, ignored -> true).toString()).doesNotContain("private file");
    }

    @Test void forwardsOnlyPublicAssistantTextForOpenCode() {
        var scope = new KernelDataScope("tenant", "user", null, null, "parent-attempt", null, Map.of());
        var zero = new CodingTaskOutcome.Counters(0, 0, 0, 0, 0, 0, 0, "0");
        var usage = new CodingTaskOutcome.Usage("test-budget", "USD", zero, zero, false);
        var source = new CodingExecutionEvent(CodingProtocol.VERSION, "native-event", "task", scope, 1, 1,
            Instant.EPOCH, CodingExecutionEvent.Type.RECOVERY_RECONCILED, null, null, CodingTaskOutcome.Status.RUNNING,
            null, List.of(), usage, "private summary", Map.of("normalizedType", "AGENT_PUBLIC_TEXT_PREVIEW",
                "workbench", Map.of("text", "Public update", "textPart", "ses_root:msg_turn:2",
                    "result", "private-result"), "stdout", "private-stdout"));
        assertThat(NativeCodingProgress.trace(source).toString()).doesNotContain("Public update");
        var thought = source.withPayload(Map.of("normalizedType","AGENT_THOUGHT",
            "workbench", Map.of("thought","Checking totals; password=secret-value")));
        assertThat(NativeCodingProgress.trace(thought, true).toString()).doesNotContain("Checking totals");
        assertThat(NativeCodingProgress.trace(thought, true, ignored -> true).toString())
            .contains("publicActivity", "Checking totals").doesNotContain("secret-value", "publicText");
        var analysis = NativeCodingProgress.trace(source, true);
        assertThat(analysis).containsEntry("openCode", true);
        assertThat(analysis.get("payload").toString()).contains("Public update", "ses_root:msg_turn:2")
            .doesNotContain("private-result", "private-stdout", "private summary");
    }

    @Test void preservesTheCommittedIdentityAndTimestampWithoutPublishingPrivateControlOrToolContent(){
        var at=Instant.parse("2026-11-11T10:00:26Z");
        var zero=new CodingTaskOutcome.Counters(0,0,0,0,0,0,0,"0");
        var usage=new CodingTaskOutcome.Usage("test-budget","USD",zero,zero,false);
        var source=new CodingExecutionEvent(CodingProtocol.VERSION,"original-native-event","native-task",new KernelDataScope("tenant","user",null,null,"parent-attempt",null,Map.of()),42,9,at,CodingExecutionEvent.Type.RECOVERY_RECONCILED,null,null,CodingTaskOutcome.Status.RUNNING,null,List.of("original-evidence"),usage,"private shell arguments",Map.of("normalizedType","MODEL_REQUEST_STARTED","requestId","provider-request","operationId","model-provider-request","apiKey","never-publish-this","command","private command","source","private source"));
        var trace=NativeCodingProgress.trace(source);
        var view=NativeCodingProgress.eventView(source);
        assertThat(view).containsEntry("type","RUNTIME_OBSERVATION").containsEntry("createTime",at.toString())
            .containsEntry("sequence",42L).containsEntry("runId","parent-attempt");
        assertThat(view.get("payload")).isEqualTo(Map.of("metadata",trace));
        assertThat(trace).containsEntry("eventId",source.eventId()).containsEntry("sequence",42L).containsEntry("occurredAt",at.toString()).containsEntry("operationId","model-provider-request");
        assertThat(trace.get("payload").toString()).doesNotContain("never-publish-this","private command","private source");
        assertThat(trace.get("summary")).isEqualTo("MODEL_REQUEST_STARTED");assertThat(source.summary()).isEqualTo("private shell arguments");
    }
}
