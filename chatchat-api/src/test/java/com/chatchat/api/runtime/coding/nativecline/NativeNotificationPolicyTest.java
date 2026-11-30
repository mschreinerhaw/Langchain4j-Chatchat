package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.chat.task.notification.NotificationPolicyDecisionPort.Request;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NativeNotificationPolicyTest {
    private final NativeCodingTasks tasks = mock(NativeCodingTasks.class);
    private final UserAssetService assets = mock(UserAssetService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final NativeNotificationPolicy policy = new NativeNotificationPolicy(tasks, new CodingInvocationContext(), assets, json);
    private final Request request = new Request("tenant", "owner", "scheduled-run", "Send if the snapshot reports failed",
        List.of(Map.of("evidenceId", "snapshot", "observed", "failed")));

    @Test
    void aRunningNativeDecisionDefersWithoutRequestingAnotherTask() {
        when(tasks.snapshot(any(), anyString())).thenReturn(Optional.of(Map.of("status", "RUNNING", "terminal", false)));
        assertThat(policy.poll(request)).isEmpty();
        verifyNoInteractions(assets);
    }

    @Test
    void provesTheOriginalConditionAndVerbatimEvidenceBeforeRecommendingSend() throws Exception {
        result(request.condition(), "failed");
        assertThat(policy.poll(request).orElseThrow().send()).isTrue();
        result("a different condition", "failed");
        assertThat(policy.poll(request).orElseThrow().send()).isFalse();
        result(request.condition(), "invented fact");
        assertThat(policy.poll(request).orElseThrow().send()).isFalse();
    }

    private void result(String condition, String quote) throws Exception {
        byte[] content = json.writeValueAsBytes(Map.of("contractVersion", "notification_policy_decision_v1",
            "send", true, "reason", "Observed", "matched_conditions", List.of(condition),
            "evidence_matches", List.of(Map.of("evidence_id", "snapshot", "fact_quote", quote))));
        var file = new UserAssetService.File("result", "ARTIFACT", "notification-decision.json", "application/json",
            UserAssetService.hash(content), content.length, "AVAILABLE", "native-task", "scheduled-run", null, 0);
        when(tasks.snapshot(any(), anyString())).thenReturn(Optional.of(Map.of(
            "taskId", "native-task", "status", "COMPLETED", "terminal", true, "artifacts", List.of(file))));
        when(assets.readTask(any(), eq("native-task"), eq("result"))).thenReturn(content);
    }
}
