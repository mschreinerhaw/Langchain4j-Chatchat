package com.chatchat.chat.task.schedule;

import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.task.core.AgentTaskLatestEntity;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.chat.task.core.AgentTaskProperties;
import com.chatchat.chat.task.core.AgentTaskService;
import com.chatchat.chat.task.notification.NotificationContentFormatter;
import com.chatchat.chat.task.notification.NotificationPolicyDecisionPort;
import com.chatchat.chat.task.notification.NotificationPolicyEvaluator;
import com.chatchat.chat.task.notification.TenantNotificationRecipientService;
import com.chatchat.common.mcp.calendar.McpTradingCalendarPort;
import com.chatchat.common.mcp.notification.McpNotificationPort;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeNotificationSchedulingTest {
    @Test
    void conditionalDispatchWaitsForTheVerifiedNativeDecisionAndClaimsDeliveryOnce() {
        var schedules = mock(ScheduledTaskRepository.class);
        var runs = mock(ScheduledTaskRunRepository.class);
        var latest = mock(AgentTaskLatestRepository.class);
        var tasks = mock(AgentTaskService.class);
        var channels = mock(McpNotificationPort.class);
        var recipients = mock(TenantNotificationRecipientService.class);
        var policy = mock(NotificationPolicyDecisionPort.class);
        var service = new AgentScheduledTaskService(schedules, runs, latest, tasks, new ObjectMapper(),
            new AgentTaskProperties(), mock(McpTradingCalendarPort.class), channels, recipients,
            mock(EnterpriseAdminService.class), mock(SkillCatalogService.class), new NotificationContentFormatter(),
            mock(AgentScheduleWindowPolicy.class));
        service.setNotificationPolicy(policy);
        var run = new ScheduledTaskRunEntity();
        run.setRunId("run");
        run.setScheduledTaskId("schedule");
        run.setTaskId("task");
        run.setStatus("RUNNING");
        run.setManualRun(true);
        run.setFireTime(Instant.now());
        var schedule = new ScheduledTaskEntity();
        schedule.setTaskId("schedule");
        schedule.setUserId("owner");
        schedule.setTenantId("tenant");
        schedule.setNotifyEnabled(true);
        schedule.setNotificationConditionEnabled(true);
        schedule.setNotificationCondition("Send when observed status is complete");
        schedule.setNotificationChannelId("channel");
        schedule.setNotificationChannelType("TEST");
        var task = new AgentTaskLatestEntity();
        task.setTaskId("task");
        task.setUserId("owner");
        task.setTenantId("tenant");
        task.setStatus("SUCCESS");
        var references = List.of(Map.<String, Object>of("evidenceId", "source", "status", "complete"));
        var request = new NotificationPolicyDecisionPort.Request("tenant", "owner", "run",
            schedule.getNotificationCondition(), references);
        when(schedules.findById("schedule")).thenReturn(Optional.of(schedule));
        when(runs.findFirstByTaskIdOrderByFireTimeDesc("task")).thenReturn(Optional.of(run));
        when(runs.claimCompletion("run")).thenReturn(1);
        when(runs.deferNotification(eq("run"), any())).thenAnswer(call -> {
            run.setNotificationStatus("PENDING_CONDITION");
            return 1;
        });
        when(runs.findByNotificationStatusOrderByUpdatedAtAsc(eq("PENDING_CONDITION"), any())).thenReturn(List.of(run));
        when(runs.claimNotification(eq("run"), any())).thenReturn(1);
        when(latest.findById("task")).thenReturn(Optional.of(task));
        when(recipients.recipients("tenant", "TEST")).thenReturn(List.of("owned-recipient"));
        when(tasks.finalNotificationContent("tenant", "task"))
            .thenReturn(Optional.of(new AgentTaskService.AgentNotificationContent("Result", references)));
        when(policy.poll(request)).thenReturn(Optional.empty(), Optional.of(
            new NotificationPolicyEvaluator.Decision(true, "Matched", List.of(request.condition()),
                List.of(new NotificationPolicyEvaluator.EvidenceMatch("source", "complete")), true)));

        service.reconcileTerminalTask("task");
        assertThat(run.getNotificationStatus()).isEqualTo("PENDING_CONDITION");
        verifyNoInteractions(channels);
        verify(runs, never()).claimNotification(anyString(), any());

        service.scanDueTasks();
        assertThat(run.getNotificationStatus()).isEqualTo("SUCCESS");
        verify(channels).dispatch(eq("channel"), argThat(payload -> "owned-recipient".equals(payload.get("receiver"))));
        verify(runs).claimNotification(eq("run"), any());
    }
}
