package com.chatchat.api.runtime.coding.nativecline;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;

@WorkflowInterface
public interface NativeMcpWorkflow {
    @WorkflowMethod
    void execute(Invocation invocation);

    record Invocation(String tenantId, String userId, String runId, String taskId, String receiptId, String requestSha256) { }

    @ActivityInterface
    interface Dispatch {
        void execute(Invocation invocation);
    }

    final class Implementation implements NativeMcpWorkflow {
        @Override
        public void execute(Invocation invocation) {
            Workflow.newActivityStub(Dispatch.class, ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(5))
                .setScheduleToCloseTimeout(Duration.ofMinutes(15))
                .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
                .build()).execute(invocation);
        }
    }
}
