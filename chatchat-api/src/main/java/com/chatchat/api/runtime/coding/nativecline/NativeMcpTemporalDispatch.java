package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingContractException;
import com.chatchat.common.runtime.coding.CodingErrorCode;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.temporal.activity.Activity;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import io.temporal.failure.ApplicationFailure;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import static com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.*;

/** Hands Temporal only references. Grants, tool inputs, and result bytes stay in Runtime storage. */
final class NativeMcpTemporalDispatch {
    private static final String QUEUE_SUFFIX = ".mcp";
    private final WorkflowClient client;
    private final String queue;
    private final DurableCodingTaskService tasks;
    private final NativeS3Evidence evidence;
    private final CodingInvocationContext identity;
    private final EnterpriseAdminService enterprise;
    private final ObjectMapper json;

    NativeMcpTemporalDispatch(WorkflowClient client, NativeTemporalProperties properties,
            DurableCodingTaskService tasks, NativeS3Evidence evidence, CodingInvocationContext identity,
            EnterpriseAdminService enterprise, ObjectMapper json) {
        this.client = client;
        this.queue = queue(properties);
        this.tasks = tasks;
        this.evidence = evidence;
        this.identity = identity;
        this.enterprise = enterprise;
        this.json = json;
    }

    static String queue(NativeTemporalProperties properties) {
        return properties.getTaskQueue() + QUEUE_SUFFIX;
    }

    Map<String, Object> submit(CodingTaskContract task, JsonNode request) {
        var workflowId = start(task, request);
        client.newUntypedWorkflowStub(workflowId).getResult(Void.class);
        return readCompleted(task, request).orElseThrow(
            () -> new IllegalStateException("Native tool workflow finished without a persisted receipt"));
    }

    Optional<Map<String, Object>> pollDirect(CodingTaskContract task, JsonNode request) {
        var completed = readCompleted(task, request);
        if (completed.isPresent()) return completed;
        var workflowId = start(task, request);
        try {
            client.newUntypedWorkflowStub(workflowId).getResult(50, java.util.concurrent.TimeUnit.MILLISECONDS, Void.class);
        } catch (java.util.concurrent.TimeoutException running) {
            return Optional.empty();
        }
        return Optional.of(readCompleted(task, request).orElseThrow(
            () -> new IllegalStateException("Java template workflow finished without a persisted receipt")));
    }

    private String start(CodingTaskContract task, JsonNode request) {
        var scope = task.scope();
        var invocation = invocation(task, request);
        String key = stateKey(invocation);
        var lease = tasks.ownership(scope, task.taskId());
        if (lease == null || !lease.leaseUntil().isAfter(java.time.Instant.now())
                || !NativeExecutionCatalog.directRequest(request)
                    && !Long.toString(lease.fencingToken()).equals(request.at("/identity/fenceToken").asText()))
            throw new SecurityException("Native tool execution lease changed");
        var state = tasks.privateState(scope, task.taskId(), key);
        if (state == null) {
            var registered = json.createObjectNode().put("status", "REGISTERED").put("requestSha256", invocation.requestSha256());
            registered.set("request", request);
            try {
                tasks.privateState(scope, task.taskId(), lease, key, null, registered);
            } catch (CodingContractException conflict) {
                if (conflict.error().code() != CodingErrorCode.TASK_ID_CONFLICT) throw conflict;
            }
            state = tasks.privateState(scope, task.taskId(), key);
        }
        requireSameRequest(invocation, state);
        String workflowId = workflowId(invocation);
        if ("DISPATCHING".equals(state.path("status").asText())
                || "COMPLETED".equals(state.path("status").asText())) {
            if (!workflowId.equals(state.path("workflowId").asText()))
                throw new SecurityException("Native tool receipt workflow binding changed");
            return workflowId;
        }
        if (!"REGISTERED".equals(state.path("status").asText()))
            throw new IllegalStateException("Native tool invocation state is invalid");
        var workflow = client.newWorkflowStub(NativeMcpWorkflow.class, WorkflowOptions.newBuilder().setWorkflowId(workflowId)
            .setTaskQueue(queue).setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
            .build());
        try {
            WorkflowClient.start(workflow::execute, invocation);
        } catch (WorkflowExecutionAlreadyStarted alreadyStarted) {
            // The Runtime journal pins this workflow identity to its original request.
        }
        return workflowId;
    }

    Optional<Map<String, Object>> readCompleted(CodingTaskContract task, JsonNode request) {
        var scope = task.scope();
        var invocation = invocation(task, request);
        var state = tasks.privateState(scope, task.taskId(), stateKey(invocation));
        if (state == null || !"COMPLETED".equals(state.path("status").asText())) return Optional.empty();
        if (!invocation.requestSha256().equals(state.path("requestSha256").asText()))
            throw new SecurityException("Native tool receipt request differs");
        byte[] bytes = evidence.assets.readTask(scope, task.taskId(), state.path("responseAssetId").asText());
        if (!UserAssetService.hash(bytes).equals(state.path("responseSha256").asText()))
            throw new SecurityException("Native tool receipt integrity check failed");
        try {
            return Optional.of(json.readValue(bytes, new TypeReference<Map<String, Object>>() { }));
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("Unreadable Native tool receipt", invalid);
        }
    }

    private NativeMcpWorkflow.Invocation invocation(CodingTaskContract task, JsonNode request) {
        var scope = task.scope();
        return new NativeMcpWorkflow.Invocation(scope.tenantId(), scope.userId(), scope.runId(), task.taskId(),
            request.at("/identity/receiptId").asText(), evidence.hash(request));
    }

    NativeMcpWorkflow.Dispatch activity(NativeExecutionCatalog catalog) {
        return invocation -> {
            var context = Activity.getExecutionContext().getInfo();
            if (!workflowId(invocation).equals(context.getWorkflowId()))
                throw reject("Native tool workflow binding changed");
            var scope = new KernelDataScope(invocation.tenantId(), invocation.userId(), null, null, invocation.runId(), null, Map.of());
            identity.as(scope, Set.of(READ, WORKER, EVIDENCE), () -> {
                var task = tasks.contract(scope, invocation.taskId());
                if (!(runtimeIdentity == null ? enterprise.isActiveIdentity(scope.tenantId(), scope.userId())
                    : runtimeIdentity.active(scope, java.util.Objects.toString(task.runtimeContext().get("authorizationAgentId"), null))))
                    throw reject("Runtime identity is unavailable or expired");
                String key = stateKey(invocation);
                var state = tasks.privateState(scope, task.taskId(), key);
                requireSameRequest(invocation, state);
                if ("COMPLETED".equals(state.path("status").asText())) return null;
                if (!"REGISTERED".equals(state.path("status").asText()))
                    throw ApplicationFailure.newNonRetryableFailure(
                        "Previous MCP dispatch requires reconciliation", "NATIVE_MCP_OUTCOME_UNKNOWN");
                var request = state.path("request");
                var lease = tasks.ownership(scope, task.taskId());
                if (lease == null || !lease.leaseUntil().isAfter(java.time.Instant.now())
                || !NativeExecutionCatalog.directRequest(request)
                    && !Long.toString(lease.fencingToken()).equals(request.at("/identity/fenceToken").asText())
                        || !invocation.requestSha256().equals(evidence.hash(request)))
                    throw reject("Native tool request or lease changed");
                var dispatching = ((ObjectNode)state).deepCopy().put("status", "DISPATCHING")
                    .put("workflowId", context.getWorkflowId()).put("activityId", context.getActivityId());
                tasks.privateState(scope, task.taskId(), lease, key, state, dispatching);

                var response = catalog.executeFromActivity(task, request);
                byte[] bytes = evidence.bytes(response);
                var asset = evidence.archive(task, "execution-response-" + invocation.receiptId(), "native-mcp-response.json", bytes);
                var completed = dispatching.deepCopy().put("status", "COMPLETED")
                    .put("responseAssetId", asset.id()).put("responseSha256", UserAssetService.hash(bytes));
                tasks.privateState(scope, task.taskId(), lease, key, dispatching, completed);
                return null;
            });
        };
    }

    @org.springframework.beans.factory.annotation.Autowired
    private NativeRuntimeIdentity runtimeIdentity;

    private static String stateKey(NativeMcpWorkflow.Invocation invocation) {
        if (invocation.receiptId() == null || !invocation.receiptId().matches("[a-f0-9]{64}"))
            throw new SecurityException("Invalid Native tool receipt identity");
        return "native-s3:mcp:" + invocation.receiptId();
    }

    String workflowId(NativeMcpWorkflow.Invocation invocation) {
        return "native-mcp-v1-" + evidence.hash(List.of(invocation.tenantId(), invocation.userId(),
            invocation.runId(), invocation.taskId(), invocation.receiptId()));
    }

    private static void requireSameRequest(NativeMcpWorkflow.Invocation invocation, JsonNode state) {
        if (state == null || !invocation.requestSha256().equals(state.path("requestSha256").asText()))
            throw reject("Native tool request binding changed");
    }

    private static ApplicationFailure reject(String message) {
        return ApplicationFailure.newNonRetryableFailure(message, "NATIVE_MCP_ADMISSION_REJECTED");
    }
}
