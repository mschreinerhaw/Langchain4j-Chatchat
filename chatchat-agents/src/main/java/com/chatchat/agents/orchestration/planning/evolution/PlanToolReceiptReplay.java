package com.chatchat.agents.orchestration.planning.evolution;

import com.chatchat.agents.runtime.plan.execution.DeferredPlanToolExecutionException;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionCommand;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionPort;
import com.chatchat.agents.runtime.plan.execution.PlanToolExecutionReceipt;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Replays the completed invocation prefix of a single Temporal plan node. */
final class PlanToolReceiptReplay implements PlanToolExecutionPort {
    private final List<PlanToolExecutionReceipt> receipts;
    private int cursor;

    PlanToolReceiptReplay(int stepId, List<PlanToolExecutionReceipt> receipts) {
        this.receipts = List.copyOf(receipts);
        var keys = new HashSet<String>();
        for (var receipt : this.receipts) {
            var command = receipt.command();
            if (!Objects.equals(command.stepId(), stepId) || !keys.add(command.idempotencyKey())) {
                throw new IllegalArgumentException("Tool receipt belongs to another node or repeats an invocation");
            }
        }
    }

    @Override
    public ToolRuntimeExecution execute(PlanToolExecutionCommand expected) {
        if (cursor == receipts.size()) {
            if (receipts.stream().anyMatch(r -> r.command().idempotencyKey().equals(expected.idempotencyKey()))) {
                throw new IllegalArgumentException("Plan node requested an already consumed tool invocation");
            }
            throw new DeferredPlanToolExecutionException(expected);
        }
        var receipt = receipts.get(cursor);
        if (!matches(expected, receipt.command())) {
            throw new IllegalArgumentException("Tool receipt does not match the next invocation");
        }
        cursor++;
        return receipt.execution();
    }

    void requireConsumed() {
        if (cursor != receipts.size()) {
            throw new IllegalArgumentException("Plan node did not consume its recorded tool invocation prefix");
        }
    }

    private static boolean matches(PlanToolExecutionCommand expected, PlanToolExecutionCommand recorded) {
        var request = expected.request();
        var recordedRequest = recorded.request();
        return expected.idempotencyKey().equals(recorded.idempotencyKey())
            && expected.schemaVersion().equals(recorded.schemaVersion())
            && expected.runId().equals(recorded.runId())
            && expected.planExecutionScope().equals(recorded.planExecutionScope())
            && expected.workflowExecutionAttempt().equals(recorded.workflowExecutionAttempt())
            && expected.stepId().equals(recorded.stepId())
            && expected.invocationRole().equals(recorded.invocationRole())
            && expected.invocationFingerprint().equals(recorded.invocationFingerprint())
            && request.getToolName().equals(recordedRequest.getToolName())
            && Objects.equals(request.getTenantId(), recordedRequest.getTenantId())
            && Objects.equals(request.getUserId(), recordedRequest.getUserId())
            && Objects.equals(request.getRequestId(), recordedRequest.getRequestId())
            && Objects.equals(request.getConversationId(), recordedRequest.getConversationId());
    }
}
