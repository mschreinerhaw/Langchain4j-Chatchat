package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.CodingJournal;
import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.temporal.client.WorkflowFailedException;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.WorkflowReplayer;
import io.temporal.client.WorkflowClientOptions;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeMcpTemporalDispatchTest {
    private static final String RECEIPT = "a".repeat(64);
    private static final String TASK = "native-task";
    private static final String KEY = "native-s3:mcp:" + RECEIPT;

    @Test
    void repeatedWorkflowSubmissionReturnsTheSameReceiptWithoutAnotherToolExecution() throws Exception {
        try (var fixture = new Fixture()) {
            var request = fixture.request();
            when(fixture.catalog.executeFromActivity(eq(fixture.task), any())).thenReturn(Map.of("result", "fixture"));
            assertThat(fixture.dispatch.readCompleted(fixture.task, request)).isEmpty();
            verifyNoInteractions(fixture.catalog);
            assertThat(fixture.dispatch.submit(fixture.task, request)).containsEntry("result", "fixture");
            assertThat(fixture.dispatch.readCompleted(fixture.task, request)).contains(Map.of("result", "fixture"));
            assertThat(fixture.dispatch.submit(fixture.task, request)).containsEntry("result", "fixture");
            fixture.replay();
            verify(fixture.catalog, times(1)).executeFromActivity(eq(fixture.task), any());
            assertThat(fixture.state.get().path("activityId").asText()).isNotBlank();
            var changed = request.deepCopy();
            changed.put("phaseGrant", "changed");
            assertThatThrownBy(() -> fixture.dispatch.readCompleted(fixture.task, changed))
                .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> fixture.dispatch.submit(fixture.task, changed))
                .hasMessageContaining("binding changed");
        }
    }

    @Test
    void pollsJavaDispatchWithoutNativeRoundAndReusesItsPersistedReceipt() throws Exception {
        try (var fixture = new Fixture()) {
            var request = fixture.request();
            request.remove("phaseGrant");
            ((com.fasterxml.jackson.databind.node.ObjectNode) request.path("identity")).remove("fenceToken");
            request.put("source", "JAVA_CHECKPOINT");
            when(fixture.catalog.executeFromActivity(eq(fixture.task), eq(request))).thenReturn(Map.of("result", "java"));
            java.util.Optional<Map<String, Object>> result = java.util.Optional.empty();
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
            while (result.isEmpty() && System.nanoTime() < deadline)
                result = fixture.dispatch.pollDirect(fixture.task, request);
            assertThat(result).contains(Map.of("result", "java"));
            assertThat(fixture.dispatch.pollDirect(fixture.task, request)).isEqualTo(result);
            verify(fixture.catalog).executeFromActivity(fixture.task, request);
            fixture.replay();
        }
    }

    @Test
    void retryAfterUncertainDispatchDoesNotExecuteTheToolAgain() throws Exception {
        try (var fixture = new Fixture()) {
            when(fixture.catalog.executeFromActivity(eq(fixture.task), any()))
                .thenThrow(new IllegalStateException("Interrupted after sending the request"));
            assertThatThrownBy(() -> fixture.dispatch.submit(fixture.task, fixture.request()))
                .isInstanceOf(WorkflowFailedException.class).hasStackTraceContaining("NATIVE_MCP_OUTCOME_UNKNOWN");
            fixture.replay();
            assertThat(fixture.dispatch.readCompleted(fixture.task, fixture.request())).isEmpty();
            verify(fixture.catalog, times(1)).executeFromActivity(eq(fixture.task), any());
            assertThat(fixture.state.get().path("status").asText()).isEqualTo("DISPATCHING");
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final TestWorkflowEnvironment env = environment();
        private final ObjectMapper json = new ObjectMapper();
        private final String runId = "fixture-" + UUID.randomUUID();
        private final KernelDataScope scope = new KernelDataScope("tenant", "user", null, null, runId, null, Map.of());
        private final CodingTaskContract task = mock(CodingTaskContract.class);
        private final NativeExecutionCatalog catalog = mock(NativeExecutionCatalog.class);
        private final AtomicReference<JsonNode> state = new AtomicReference<>();
        private final NativeMcpTemporalDispatch dispatch;

        Fixture() {
            var properties = new NativeTemporalProperties();
            properties.setTaskQueue(runId);
            var tasks = mock(DurableCodingTaskService.class);
            var assets = mock(UserAssetService.class);
            var file = mock(UserAssetService.File.class);
            var enterprise = mock(EnterpriseAdminService.class);
            var result = new AtomicReference<byte[]>();
            var lease = new CodingJournal.Lease("controller", Instant.now().plusSeconds(60), 42);
            when(task.scope()).thenReturn(scope);
            when(task.taskId()).thenReturn(TASK);
            when(enterprise.isActiveIdentity("tenant", "user")).thenReturn(true);
            when(tasks.contract(scope, TASK)).thenReturn(task);
            when(tasks.ownership(scope, TASK)).thenReturn(lease);
            when(tasks.privateState(scope, TASK, KEY)).thenAnswer(invocation -> state.get());
            doAnswer(invocation -> {
                assertThat(state.compareAndSet(invocation.getArgument(4), invocation.getArgument(5))).isTrue();
                return null;
            }).when(tasks).privateState(eq(scope), eq(TASK), eq(lease), eq(KEY), nullable(JsonNode.class), any(JsonNode.class));
            when(file.id()).thenReturn("fixture-response");
            when(assets.store(any(), eq(UserAssetService.Kind.LOG), eq(TASK), eq(runId), anyString(),
                eq("native-mcp-response.json"), anyString(), any(byte[].class))).thenAnswer(invocation -> {
                    result.set(invocation.getArgument(7));
                    return file;
                });
            when(assets.readTask(scope, TASK, "fixture-response")).thenAnswer(invocation -> result.get());
            dispatch = new NativeMcpTemporalDispatch(env.getWorkflowClient(), properties, tasks, new NativeS3Evidence(assets, null, json),
                new CodingInvocationContext(), enterprise, json);
            var worker = env.newWorker(NativeMcpTemporalDispatch.queue(properties));
            worker.registerWorkflowImplementationTypes(NativeMcpWorkflow.Implementation.class);
            worker.registerActivitiesImplementations(dispatch.activity(catalog));
            env.start();
        }

        private static TestWorkflowEnvironment environment() {
            String target = System.getProperty("native.mcp.test.temporal.target");
            if (target == null) return TestWorkflowEnvironment.newInstance();
            String namespace = System.getProperty("native.mcp.test.temporal.namespace");
            if (namespace == null || !namespace.startsWith("native-mcp-fixture-"))
                throw new IllegalArgumentException("External Native MCP tests require a dedicated fixture namespace");
            return TestWorkflowEnvironment.newInstance(TestEnvironmentOptions.newBuilder()
                .setUseExternalService(true).setTarget(target).setUseTimeskipping(false)
                .setWorkflowClientOptions(WorkflowClientOptions.newBuilder().setNamespace(namespace).build()).build());
        }

        com.fasterxml.jackson.databind.node.ObjectNode request() {
            var request = json.createObjectNode().put("phaseGrant", "exclusive-grant");
            request.putObject("identity").put("receiptId", RECEIPT).put("fenceToken", "42");
            return request;
        }

        void replay() throws Exception {
            String workflowId = state.get().path("workflowId").asText();
            var history = env.getWorkflowClient().fetchHistory(workflowId);
            WorkflowReplayer.replayWorkflowExecution(history, NativeMcpWorkflow.Implementation.class);
        }

        @Override public void close() { env.close(); }
    }
}
