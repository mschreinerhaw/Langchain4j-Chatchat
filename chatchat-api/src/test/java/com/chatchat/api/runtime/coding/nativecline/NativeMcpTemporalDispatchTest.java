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
import java.time.Instant;
import java.util.Map;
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
            assertThat(fixture.dispatch.submit(fixture.task, request)).containsEntry("result", "fixture");
            assertThat(fixture.dispatch.submit(fixture.task, request)).containsEntry("result", "fixture");
            verify(fixture.catalog, times(1)).executeFromActivity(eq(fixture.task), any());
            assertThat(fixture.state.get().path("activityId").asText()).isNotBlank();
            var changed = request.deepCopy();
            changed.put("phaseGrant", "changed");
            assertThatThrownBy(() -> fixture.dispatch.submit(fixture.task, changed))
                .hasMessageContaining("binding changed");
        }
    }

    @Test
    void retryAfterUncertainDispatchDoesNotExecuteTheToolAgain() throws Exception {
        try (var fixture = new Fixture()) {
            when(fixture.catalog.executeFromActivity(eq(fixture.task), any()))
                .thenThrow(new IllegalStateException("Interrupted after sending the request"));
            assertThatThrownBy(() -> fixture.dispatch.submit(fixture.task, fixture.request()))
                .isInstanceOf(WorkflowFailedException.class).hasStackTraceContaining("NATIVE_MCP_OUTCOME_UNKNOWN");
            verify(fixture.catalog, times(1)).executeFromActivity(eq(fixture.task), any());
            assertThat(fixture.state.get().path("status").asText()).isEqualTo("DISPATCHING");
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance();
        private final ObjectMapper json = new ObjectMapper();
        private final KernelDataScope scope = new KernelDataScope("tenant", "user", null, null, "run", null, Map.of());
        private final CodingTaskContract task = mock(CodingTaskContract.class);
        private final NativeExecutionCatalog catalog = mock(NativeExecutionCatalog.class);
        private final AtomicReference<JsonNode> state = new AtomicReference<>();
        private final NativeMcpTemporalDispatch dispatch;

        Fixture() {
            var properties = new NativeTemporalProperties();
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
            when(assets.store(any(), eq(UserAssetService.Kind.LOG), eq(TASK), eq("run"), anyString(),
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

        com.fasterxml.jackson.databind.node.ObjectNode request() {
            var request = json.createObjectNode().put("phaseGrant", "exclusive-grant");
            request.putObject("identity").put("receiptId", RECEIPT).put("fenceToken", "42");
            return request;
        }

        @Override public void close() { env.close(); }
    }
}
