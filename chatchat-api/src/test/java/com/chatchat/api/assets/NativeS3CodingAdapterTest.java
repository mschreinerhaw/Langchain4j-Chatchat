package com.chatchat.api.assets;

import com.chatchat.agents.runtime.coding.*;
import com.chatchat.api.runtime.coding.*;
import com.chatchat.api.runtime.coding.nativecline.*;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.common.mcp.license.McpLicenseEntitlementPort;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.*;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.*;

/** Real Runtime SQL/Silo registry transactions over an explicit fake Node and
 * versioned in-memory blob transport. This is not model/business acceptance. */
class NativeS3CodingAdapterTest {
    @TempDir Path directory;
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    final CodingInvocationContext identity=new CodingInvocationContext();
    SiloCodingWorkspaceServiceTest fixture;SiloCodingWorkspaceService workspace;
    DurableCodingTaskService tasks;NativeSiloTaskService capture;NativeS3CodingAdapter adapter;
    NativeS3Evidence nativeEvidence;
    JdbcRuntimeEvidenceStore store;
    NativeS3Settings settings;
    String outputPath="output/answer.json";
    String outputType="RESULT";
    ThreadPoolTaskScheduler scheduler;HttpServer http;
    JsonNode grant,manifest;boolean created,messaged,sealed;final AtomicInteger messageCalls=new AtomicInteger();
    volatile String dispatchedInstruction;
    String nativeCompletionText, commandStdout;
    boolean noDeliveryFiles, workerExitsAfterTurn, unboundCompletion;
    volatile boolean blockStatus;
    boolean cancellationBacklog;
    boolean validatedAnalysisDelivery;
    final AtomicInteger deliveryUploads=new AtomicInteger();
    final AtomicInteger coreBeforeUpload=new AtomicInteger(),coreAfterUpload=new AtomicInteger();
    String observedToolTerminal;
    boolean dropBeforeAccept,dropAfterAccept;
    boolean loseRepairResponse, failRepairReceiptProbe;
    final AtomicInteger failedRepairProbes = new AtomicInteger();
    int previewRejections;
    boolean repairSchema;
    final AtomicInteger recoveryStops=new AtomicInteger();
    final AtomicInteger partialContentReads=new AtomicInteger();
    final AtomicInteger allocations=new AtomicInteger();
    int startupFailures,startupHttp=503;
    boolean failAfterDispatch,unfencedStartup,transientStatusAfterDispatch;
    String dispatchedAnalysisFailure;
    boolean reportedInitialTransportFailure;
    final Map<String,JsonNode> continuationFences=new java.util.concurrent.ConcurrentHashMap<>();
    final Map<String,Map<String,Object>> messageReceipts=new java.util.concurrent.ConcurrentHashMap<>();
    volatile boolean wrongReceiptSession;
    final java.util.concurrent.CountDownLatch blockedStatus=new java.util.concurrent.CountDownLatch(1),releaseStatus=new java.util.concurrent.CountDownLatch(1);
    volatile boolean asynchronousStop,missingStoppedTelemetry,rejectAllocation,rejectInitialStatus;volatile long stopReadyAt;
    int allocationRejectionStatus = 429;
    final java.util.concurrent.CountDownLatch allocationRejected = new java.util.concurrent.CountDownLatch(1);
    volatile boolean loseLiveStopProof, liveStopLost;
    boolean failFirstRecovery;
    final com.chatchat.api.enterprise.service.TokenQuotaLedger quota=mock(com.chatchat.api.enterprise.service.TokenQuotaLedger.class);
    final com.chatchat.enterprise.service.EnterpriseAdminService enterprise=
        mock(com.chatchat.enterprise.service.EnterpriseAdminService.class);
    byte[] output="{\"value\":42}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    @BeforeEach void setup()throws Exception{
        fixture=new SiloCodingWorkspaceServiceTest();fixture.setup();
        when(enterprise.isActiveIdentity(fixture.scope.tenantId(),fixture.scope.userId())).thenReturn(true);
        var tx=new DataSourceTransactionManager(fixture.jdbc.getDataSource());store=new JdbcRuntimeEvidenceStore(fixture.jdbc,json,tx);
        var policy=new AssetStorageProperties();policy.setEndpoint("http://silo.invalid:9000");workspace=new SiloCodingWorkspaceService(fixture.assets,fixture.blobs,policy,store,json);
        scheduler=new ThreadPoolTaskScheduler();scheduler.initialize();
        tasks=new DurableCodingTaskService(store,json,Clock.systemUTC(),identity,(scope,ref)->store.find(scope,NativeS3Evidence.id(ref)).isPresent()||store.snapshot(scope,NativeS3Evidence.id(ref)).isPresent(),new NativeS3ExecutionProofVerifier(store),Runnable::run,scheduler);
        capture=new NativeSiloTaskService(identity,workspace,store,json);
        http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);http.createContext("/",this::node);http.start();
        Path config=directory.resolve("connection.json");Files.writeString(config,json.writeValueAsString(Map.of("endpoint","http://127.0.0.1:"+http.getAddress().getPort(),"issuerKey","k".repeat(64),"defaultModel","published-model","modelProfiles",Map.of("published-model","fixed"))));
        var connection=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(Files.readString(config));
        connection.putObject("recoveryNodes").put("default",connection.path("endpoint").asText());
        Files.writeString(config,json.writeValueAsString(connection));
        McpLicenseEntitlementPort license=new McpLicenseEntitlementPort(){public CodingDispatchEntitlement codingDispatchEntitlement(){return new CodingDispatchEntitlement(true,"VALID");}};
        nativeEvidence=spy(new NativeS3Evidence(fixture.assets,store,json));
        settings=new NativeS3Settings(config.toString(),json);
        adapter=new NativeS3CodingAdapter(tasks,capture,workspace,settings,nativeEvidence,identity,json,fixture.jdbc,license,tx,enterprise,quota);
    }
    @AfterEach void stop(){if(adapter!=null)adapter.close();if(http!=null)http.stop(0);if(scheduler!=null)scheduler.shutdown();}
    <T>T authorized(java.util.function.Supplier<T> action){return identity.as(fixture.scope,Set.of(READ,SUBMIT,WORKER,EVIDENCE,STOP,RECOVER),action);}
    private CodingTaskOutcome runManagedStartup(String task){
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        return authorized(()->{
            capture.capture(fixture.scope,task,List.of(file),"Analyze input","published-model",
                new CodingTaskContract.Budget("startup",Instant.now().plusSeconds(90)
                    .truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),
                Map.of("profile","artifact-integrity-v1"),List.of("RESULT"));
            return adapter.runManaged(fixture.scope,task,new NativeExecutionControl(){
                public String owner(){return "managed-startup-test";}
                public int attempt(){return 1;}
                public String workflowId(){return "startup-test-workflow";}
                public void heartbeat(String phase,String node,String session,String epoch){}
            });
        });
    }

    @Test void transientStartupFailureIsFencedAndRecoveredInTheSameActivity(){
        startupFailures=1;
        var result=runManagedStartup("native-startup-retry");
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(allocations).hasValue(2);
        assertThat(recoveryStops).hasValue(1);
        assertThat(messageCalls).hasValue(1);
    }

    @Test void concurrentFirstDialogueTurnsAcceptExactlyOneTask() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var ready = new java.util.concurrent.CyclicBarrier(2);
        java.util.function.Function<String,Boolean> submit = task -> authorized(() -> {
            var contract = capture.capture(fixture.scope,task,List.of(),"A question","published-model",
                new CodingTaskContract.Budget(task,Instant.now().plusSeconds(90)
                    .truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),
                Map.of("profile","artifact-integrity-v1"),List.of("TEXT"),Map.of(),
                Map.of("model",Map.of("codingEngine","OPENCODE"),CodingRuntimeContext.NATIVE_TASK_KIND,"GENERIC",
                    CodingRuntimeContext.NATIVE_DIALOG_OUTPUT_LIMIT,768,CodingRuntimeContext.NATIVE_DIALOG_USER_SHA256,"a".repeat(64)));
            try { ready.await(10,java.util.concurrent.TimeUnit.SECONDS); }
            catch (Exception failure) { throw new IllegalStateException(failure); }
            try {
                CodingTaskOutcome outcome = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter,"admitDialog",contract);
                assertThat(outcome.status()).isEqualTo(CodingTaskOutcome.Status.CREATED);
                return true;
            } catch (IllegalStateException rejected) {
                assertThat(rejected.getMessage()).contains("Another OpenCode turn");
                return false;
            }
        });
        try {
            var left = pool.submit(() -> submit.apply("native-dialog-left"));
            var right = pool.submit(() -> submit.apply("native-dialog-right"));
            assertThat(List.of(left.get(15,java.util.concurrent.TimeUnit.SECONDS),
                right.get(15,java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(true,false);
            assertThat(authorized(() -> tasks.taskOutcomes(fixture.scope))).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void authorizedOpenCodeAttachmentHasAnAnalysisDeadlineWithoutAnExplicitBudget() {
        var handoff = mock(NativeS3CodingAdapter.class);
        var facade = new NativeCodingTasks(capture, handoff, settings, identity, fixture.assets, null, tasks);
        String file = fixture.assets.upload(fixture.owner, "input.csv", "value\n42\n".getBytes()).id();
        var started = Instant.now();
        authorized(() -> facade.submit(fixture.scope, "native-attachment-budget", List.of(file),
            "Analyze this authorized file", "published-model", List.of("REPORT"), Map.of(),
            Map.of("model", Map.of("codingEngine", "OPENCODE"))));
        var signedInput = org.mockito.ArgumentCaptor.forClass(CodingTaskContract.class);
        verify(handoff).submit(signedInput.capture());
        var contract = signedInput.getValue();

        assertThat(contract.runtimeContext()).containsEntry(CodingRuntimeContext.NATIVE_USER_ATTACHMENTS, true);
        assertThat(contract.budget().hasDeadline()).isTrue();
        assertThat(Duration.between(started, contract.budget().deadlineAt()).toSeconds()).isBetween(3599L, 3600L);
    }

    @Test void acceptsBoundNativeTextWithoutRequestingAnArtifactDelivery(){
        nativeCompletionText="The native answer";
        String task="native-text-completion";
        String instruction="Provide a short answer.";
        String input=fixture.assets.upload(fixture.owner,"authorized-scope.json","{}".getBytes()).id();
        var result=authorized(()->{
            capture.capture(fixture.scope,task,List.of(input),instruction,"published-model",
                new CodingTaskContract.Budget("text",Instant.now().plusSeconds(30)
                    .truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),
                Map.of("profile","artifact-integrity-v1"),List.of("TEXT"),Map.of(),
                Map.of(CodingRuntimeContext.NATIVE_TASK_KIND,"GENERIC"));
            return adapter.runManaged(fixture.scope,task,new NativeExecutionControl(){
                public String owner(){return "text-test";}
                public int attempt(){return 1;}
                public String workflowId(){return "text-test-workflow";}
                public void heartbeat(String phase,String node,String session,String epoch){}
            });
        });
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(dispatchedInstruction).isEqualTo(instruction);
        assertThat(messageCalls).hasValue(1);
        assertThat(manifest).isNull();
        assertThat(grant.has("codingDeliveryTypes")).isFalse();
        assertThat(grant.has("openCodeReportRecovery")).isFalse();
        assertThat(workspace.get(fixture.scope,task).assetIds()).isEmpty();
        assertThat(result.resultDatasetRef()).isNotBlank();
    }

    @Test void readsTheFullNativeCompletionAlongsideAStructuredFileDelivery() {
        nativeCompletionText = "# Analysis\n\n" + "Measured result. ".repeat(600) + "Final finding.";
        String task = "native-file-turn-completion";
        var result = runManagedStartup(task);
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(manifest).isNotNull();

        Optional<String> answer = authorized(() -> org.springframework.test.util.ReflectionTestUtils
            .invokeMethod(adapter, "completedAnalysisAnswer", fixture.scope, task, result.lastEventSequence()));
        assertThat(answer).contains(nativeCompletionText);
        assertThat(messageCalls).hasValue(1);
    }

    @Test void managedExecutionStopsBeforeWorkerAllocationWhenIdentityIsExpired(){
        when(enterprise.isActiveIdentity(fixture.scope.tenantId(),fixture.scope.userId())).thenReturn(false);

        var result=runManagedStartup("native-expired-identity");

        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);
        assertThat(allocations).hasValue(0);
        assertThat(messageCalls).hasValue(0);
    }

    @Test void capacityRetryKeepsWorkspaceOpenAndDispatchesOnce() throws Exception {
        rejectAllocation = true;
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var run = executor.submit(() -> runManagedStartup("native-capacity-retry"));
            assertThat(allocationRejected.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(workspace.get(fixture.scope, "native-capacity-retry").status()).isEqualTo("RUNNING");
            assertThat(messageCalls).hasValue(0);
            rejectAllocation = false;
            assertThat(run.get(15, java.util.concurrent.TimeUnit.SECONDS).status())
                .isEqualTo(CodingTaskOutcome.Status.COMPLETED);
            assertThat(allocations).hasValue(1);
            assertThat(messageCalls).hasValue(1);
            assertThat(recoveryStops).hasValue(0);
        } finally {
            executor.shutdownNow();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"tool.completed","tool.failed"})
    void nativeTerminalToolReceiptSettlesItsInvocation(String terminal) {
        observedToolTerminal=terminal;
        var result=runManagedStartup("native-tool-metering");
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(result.usage().consumed().toolCalls()).isEqualTo(1);
        assertThat(result.usage().meteringComplete()).isTrue();
    }

    @Test void persistentStartupFailureFinishesAfterOneReplacementWithoutDispatch(){
        startupFailures=10;
        var result=runManagedStartup("native-startup-persistent");
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);
        assertThat(result.summary()).contains("执行容器分配失败","HTTP 503","任务未下发");
        assertThat(allocations).hasValue(2);
        assertThat(recoveryStops).hasValue(2);
        assertThat(messageCalls).hasValue(0);
    }

    @Test void modelAuthorityRejectionDoesNotCreateAReplacement(){
        startupFailures=10;
        startupHttp=403;
        var result=runManagedStartup("native-startup-binding");
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);
        assertThat(result.summary()).contains("模型绑定失败","HTTP 403");
        assertThat(allocations).hasValue(1);
        assertThat(messageCalls).hasValue(0);
    }

    @Test void directoryRejectionIdentifiesGatewayWithoutRetryingTheSameGrant(){
        startupFailures=10;
        startupHttp=401;
        var result=runManagedStartup("native-startup-discovery");
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);
        assertThat(result.summary()).contains("网关模型目录查询失败","HTTP 401");
        assertThat(allocations).hasValue(1);
        assertThat(messageCalls).hasValue(0);
    }

    @Test void uncertainStopNeverPermitsAnotherWorker(){
        startupFailures=1;
        unfencedStartup=true;
        assertThatThrownBy(()->runManagedStartup("native-startup-unfenced")).hasMessageContaining("NATIVE_RECOVERY_STOP_UNVERIFIED");
        assertThat(allocations).hasValue(1);
        assertThat(messageCalls).hasValue(0);
    }

    @Test void recoveryAfterAnAcceptedMessageDoesNotReplayTheTask(){
        failAfterDispatch=true;
        var result=runManagedStartup("native-startup-dispatched");
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);
        assertThat(allocations).hasValue(1);
        assertThat(messageCalls).hasValue(1);
    }

    @Test void transientWorkerStatusAfterDispatchDoesNotLoseTheRunningTask() throws Exception {
        transientStatusAfterDispatch=true;
        var result=runDelivery("native-transient-worker-status");
        assertThat(reportedInitialTransportFailure).isTrue();
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(allocations).hasValue(1);
        assertThat(messageCalls).hasValue(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void modelAccountFailureParksTheNodeAndResumesItsFrozenTask(boolean restartController) throws Exception {
        dispatchedAnalysisFailure="STOPPED_DIRECT";
        String task="temporal-native-model-wait";
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        adapter.setDispatch(mock(NativeTaskDispatch.class));
        var waiting=new java.util.concurrent.CountDownLatch(1);
        var resumedWait=new java.util.concurrent.CountDownLatch(1);
        var attempt=new AtomicInteger(1);
        var control=new NativeExecutionControl(){
            public String owner(){return "managed-model-wait";}
            public int attempt(){return attempt.get();}
            public String workflowId(){return "model-wait-workflow";}
            public void heartbeat(String phase,String node,String session,String epoch){
                if("WAITING_MODEL".equals(phase)){
                    if(attempt.get()==1)waiting.countDown();else resumedWait.countDown();
                }
            }
        };
        authorized(()->capture.capture(fixture.scope,task,List.of(file),"Select from the frozen Catalog","published-model",
            new CodingTaskContract.Budget("model-wait",CodingTaskContract.Budget.USER_MANAGED_DEADLINE,
                -1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),
            Map.of("profile","artifact-integrity-v1"),List.of("RESULT"),Map.of(),
            Map.of(CodingRuntimeContext.NATIVE_TASK_KIND,"GENERIC",CodingRuntimeContext.NATIVE_BUSINESS_NODE,"CATALOG_SELECTION")));
        var worker=java.util.concurrent.Executors.newSingleThreadExecutor();
        try{
            var future=worker.submit(()->authorized(()->adapter.runManaged(fixture.scope,task,control)));
            assertThat(waiting.await(15,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var wait=authorized(()->tasks.privateState(fixture.scope,task,DurableCodingTaskService.NATIVE_MODEL_WAIT));
            assertThat(wait.path("reason").asText()).isEqualTo("MODEL_ACCOUNT_UNAVAILABLE");
            assertThat(wait.path("stoppedWorkerReceipt").asText()).isNotBlank();
            assertThat(authorized(()->tasks.get(fixture.scope,task)).status()).isEqualTo(CodingTaskOutcome.Status.RUNNING);
            assertThat(allocations).hasValue(1);
            assertThat(messageCalls).hasValue(1);
            if(restartController){
                future.cancel(true);
                attempt.incrementAndGet();
                future=worker.submit(()->authorized(()->adapter.runManaged(fixture.scope,task,control)));
                assertThat(resumedWait.await(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(allocations).hasValue(1);
                assertThat(messageCalls).hasValue(1);
            }
            authorized(()->adapter.resume(fixture.scope,task));
            var result=future.get(15,java.util.concurrent.TimeUnit.SECONDS);
            assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
            assertThat(allocations).hasValue(2);
            assertThat(messageCalls).hasValue(2);
            assertThat(grant.path("sessionId").asText()).isNotEqualTo(wait.path("sessionId").asText());
            assertThat(result.usage().consumed().modelCalls()).isEqualTo(1);
            assertThat(authorized(()->tasks.privateState(fixture.scope,task,DurableCodingTaskService.NATIVE_MODEL_WAIT))).isNull();
        }finally{worker.shutdownNow();}
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"STOPPED_DIRECT","STOPPED","404","UNFENCED","MODEL_REJECTED","EMPTY_LIMIT"})
    void dispatchedTaskWithoutReplayClosesAfterVerifiedStop(String failure){
        dispatchedAnalysisFailure=failure;
        var attempt=new AtomicInteger(1);
        String task="native-stopped-without-replay";
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        authorized(()->{
            capture.capture(fixture.scope,task,List.of(file),"Analyze input","published-model",
                new CodingTaskContract.Budget("stopped",CodingTaskContract.Budget.USER_MANAGED_DEADLINE,
                    -1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),
                Map.of("profile","artifact-integrity-v1"),List.of("RESULT"));
            var control=new NativeExecutionControl(){
                public String owner(){return "managed-stop-test";}
                public int attempt(){return attempt.get();}
                public String workflowId(){return "stop-test-workflow";}
                public void heartbeat(String phase,String node,String session,String epoch){}
            };
            if(!"STOPPED_DIRECT".equals(failure)){
                assertThatThrownBy(()->adapter.runManaged(fixture.scope,task,control))
                    .isInstanceOf(NativeS3NodeClient.NodeException.class);
                attempt.incrementAndGet();
            }
            if("UNFENCED".equals(failure)){
                assertThatThrownBy(()->adapter.runManaged(fixture.scope,task,control))
                    .hasMessageContaining("NATIVE_RECOVERY_STOP_UNVERIFIED");
                assertThat(tasks.get(fixture.scope,task).status().terminal()).isFalse();
            }else{
                var result=adapter.runManaged(fixture.scope,task,control);
                assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);
                assertThat(result.summary()).contains("EMPTY_LIMIT".equals(failure) ? "连续多轮执行仅返回空数组" : "MODEL_REJECTED".equals(failure)
                    ?"模型请求超过网关大小限制":"模型上游连接或响应超时");
                assertThat(result.usage().consumed().modelCalls()).isEqualTo(2);
                assertThat(tasks.unresolvedOperations(fixture.scope,task)).isEmpty();
            }
            assertThat(allocations).hasValue(1);
            assertThat(messageCalls).hasValue(1);
            assertThat(recoveryStops).hasValue(1);
            return null;
        });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void independentStopArchivesOnlyArtifactsFromTheFencedContainer(boolean matchingContainer){
        dispatchedAnalysisFailure=matchingContainer?"RECOVERY_ARTIFACT":"WRONG_ARTIFACT_CONTAINER";
        String task="native-recovery-artifact";
        var result=runManagedStartup(task);

        assertThat(result.status()).isEqualTo(matchingContainer?CodingTaskOutcome.Status.PARTIAL:CodingTaskOutcome.Status.FAILED);
        if(matchingContainer)
            assertThat(result.summary()).contains("Worker process exited","Worker exit code 137","Container reported OOMKilled");
        else
            assertThat(result.summary()).contains("Native session became unavailable","OpenCode interrupted (inactivity)",
                "Native Session interrupted","Worker exit code 143");
        assertThat(result.resultDatasetRef()).isNull();
        assertThat(recoveryStops).hasValue(1);
        assertThat(allocations).hasValue(1);
        assertThat(messageCalls).hasValue(1);
        var receipt=authorized(()->tasks.privateState(fixture.scope,task,DurableCodingTaskService.NATIVE_PARTIAL_DELIVERY));
        assertThat(receipt.path("status").asText()).isEqualTo(matchingContainer?"PARTIALLY_ARCHIVED":"PARTIAL_ARCHIVE_FAILED");
        assertThat(partialContentReads).hasValue(matchingContainer?1:0);
        var files=fixture.assets.list(fixture.owner,UserAssetService.Kind.ARTIFACT,task,10);
        assertThat(files).hasSize(matchingContainer?1:0);
        if(matchingContainer){
            assertThat(receipt.path("assetIds").path(0).asText()).isEqualTo(files.get(0).id());
            assertThat(files.get(0).sha256()).isEqualTo(UserAssetService.hash(output));
            assertThat(fixture.assets.read(fixture.owner,files.get(0).id())).isEqualTo(output);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"STOPPED","404","RECOVERABLE","UNFENCED","PERSISTENT","INVALID_DIRECT","INVALID_RETRY"})
    void interruptedAnalysisRecoversOnlyAfterVerifiedStop(String failure){
        dispatchedAnalysisFailure=failure;
        String task="native-analysis-replay";
        String file=fixture.assets.upload(fixture.owner,"data-supply-manifest.json","{}".getBytes()).id();
        var attempt=new AtomicInteger(1);
        authorized(()->{
            capture.capture(fixture.scope,task,List.of(file),"Analyze the frozen input","published-model",
                new CodingTaskContract.Budget("analysis-replay",Instant.now().plusSeconds(90)
                    .truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),
                Map.of("profile","artifact-integrity-v1"),List.of("RESULT"),Map.of(),
                Map.of("analysisMetadataPath","input/data/0/data-supply-manifest.json"));
            var control=new NativeExecutionControl(){
                public String owner(){return "managed-analysis-replay-test";}
                public int attempt(){return attempt.get();}
                public String workflowId(){return "analysis-replay-test-workflow";}
                public void heartbeat(String phase,String node,String session,String epoch){}
            };
            if(!Set.of("RECOVERABLE","PERSISTENT","INVALID_DIRECT").contains(failure)){
                assertThatThrownBy(()->adapter.runManaged(fixture.scope,task,control))
                    .isInstanceOf(NativeS3NodeClient.NodeException.class);
                attempt.incrementAndGet();
            }
            if(failure.startsWith("INVALID_")){
                var result=adapter.runManaged(fixture.scope,task,control);
                assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);
                assertThat(allocations).hasValue(1);
                assertThat(messageCalls).hasValue(1);
                return null;
            }
            if("UNFENCED".equals(failure)){
                assertThatThrownBy(()->adapter.runManaged(fixture.scope,task,control))
                    .hasMessageContaining("NATIVE_RECOVERY_STOP_UNVERIFIED");
                assertThat(allocations).hasValue(1);
                assertThat(messageCalls).hasValue(1);
            }else{
                var result=adapter.runManaged(fixture.scope,task,control);
                assertThat(result.status()).as(result.summary()).isEqualTo("PERSISTENT".equals(failure)
                    ?CodingTaskOutcome.Status.FAILED:CodingTaskOutcome.Status.COMPLETED);
                assertThat(allocations).hasValue(2);
                assertThat(messageCalls).hasValue(2);
                assertThat(tasks.privateState(fixture.scope,task,"native-s3:analysis-replay").asText())
                    .isNotEqualTo(grant.path("sessionId").asText());
            }
            assertThat(recoveryStops).hasValue("PERSISTENT".equals(failure)?2:1);
            return null;
        });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"postgresql","python"})
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="coding.sqlglotPython",matches=".+")
    void studioUsesTheSameNativeBrokerAndReturnsReviewedSourceViaItsOriginalId(String dialect) throws Exception {
        boolean python="python".equals(dialect);
        outputPath="output/studio-proposal.json";
        String filename=python?"total.py":"total.sql";
        output=json.writeValueAsBytes(Map.of("schemaVersion",(python?"python":"sql")+"-studio.output.v1",
            "files",List.of(Map.of("path",filename,"content",python?"def total():\n    return 44\n":"SELECT 44 AS total;")),"notes","For review"));
        var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var workspace=new com.chatchat.api.runtime.coding.workspace.CodingWorkspaceService(tasks,identity,store,
            beans.getBeanProvider(com.chatchat.common.runtime.coding.CodingAgentSPI.class),
            new com.chatchat.api.datascience.sql.SqlGlotToolchain(System.getProperty("coding.sqlglotPython"),json),json,120);
        beans.registerSingleton("adapter",new NativeAwareCodingAdapter(mock(CodingAgentSPI.class),adapter,tasks));
        beans.registerSingleton("studio",workspace);
        org.springframework.test.util.ReflectionTestUtils.setField(workspace,"nativeTasks",
            new NativeCodingTasks(capture,adapter,settings,identity,fixture.assets,null,tasks));
        org.springframework.test.util.ReflectionTestUtils.setField(workspace,"nativeInputs",capture);
        org.springframework.test.util.ReflectionTestUtils.setField(adapter,"studioWorkspace",
            beans.getBeanProvider(com.chatchat.api.runtime.coding.workspace.CodingWorkspaceService.class));
        workspace.setSqlCumulativeLimitsEnabled(true);
        workspace.setPythonCumulativeLimitsEnabled(true);
        String logical="studio-test-"+dialect;
        var accepted=workspace.submit(fixture.scope,logical,"Propose "+filename,dialect,"published-model");
        assertThat(accepted.taskId()).startsWith("native-");
        CodingTaskOutcome result=accepted;
        for(int i=0;i<100&&!result.status().terminal();i++){Thread.sleep(100);result=workspace.get(fixture.scope,logical);}
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(workspace.output(fixture.scope,logical,result).get("files").toString()).contains(filename,"44");
        var stored=authorized(()->tasks.contract(fixture.scope,accepted.taskId()));
        assertThat(stored.authorization().allowedTools()).doesNotContain("run_commands");
        assertThat(stored.budget().maxCodeExecutions()).isZero();
        assertThat(grant.path("studioBudget").path("modelCalls").asLong()).isEqualTo(stored.budget().maxModelCalls());
        assertThat(result.usage().consumed().modelCalls()).isEqualTo(1);
        var receipts=authorized(()->tasks.nativeTelemetry(fixture.scope,accepted.taskId(),"model"));
        assertThat(receipts).hasSize(1);
        assertThat(receipts.get(0).path("reasoningEffort").asText()).isEqualTo("medium");
        assertThat(workspace.submit(fixture.scope,logical,"Propose "+filename,dialect,"published-model").taskId()).isEqualTo(accepted.taskId());
        assertThat(messageCalls).hasValue(1);
    }

    @Test void actualProtocolDeliveryRegistersAllSixReferencesAndCannotSilentlyBecomeBusinessValidation()throws Exception{
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        var contract=authorized(()->capture.capture(fixture.scope,"native-test",List.of(file),"Analyze the supplied input","published-model",new CodingTaskContract.Budget("b",Instant.now().plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),Map.of("profile","artifact-integrity-v1"),List.of("RESULT")));
        authorized(()->adapter.submit(contract));CodingTaskOutcome result=null;
        for(int i=0;i<100;i++){result=authorized(()->tasks.get(fixture.scope,"native-test"));if(result.status().terminal())break;Thread.sleep(100);}
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(result.validationStatus()).isEqualTo(CodingTaskOutcome.ValidationStatus.INCONCLUSIVE);
        assertThat(result.codeArtifactRef()).isNotBlank();assertThat(result.executionReceiptRef()).isNotBlank();assertThat(result.resultDatasetRef()).isNotBlank();assertThat(result.validationRecordRef()).isNotBlank();assertThat(result.evidenceBundleRef()).isNotBlank();
        assertThat(workspace.get(fixture.scope,"native-test").status()).isEqualTo("COMPLETED");
        assertThat(messageCalls).hasValue(1);authorized(()->adapter.submit(contract));assertThat(messageCalls).hasValue(1);
    }
    @Test void genericCodingCanDeliverHtmlUsingNativeCompletion(){
        outputPath="output/report.html";
        outputType="REPORT";
        output="<html><body><h1>Example</h1></body></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String task="native-report-coding";
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        String instruction="Build and run a program that generates an HTML report.";
        var contract=authorized(()->capture.capture(fixture.scope,task,List.of(file),instruction,"published-model",
            new CodingTaskContract.Budget("b",Instant.now().plusSeconds(90)
                .truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),
            Map.of("profile","artifact-integrity-v1"),List.of("REPORT"),Map.of(),Map.of("nativeTaskKind","GENERIC")));
        var result=authorized(()->adapter.runManaged(fixture.scope,task,new NativeExecutionControl(){
            public String owner(){return "native-report-coding-owner";}
            public int attempt(){return 1;}
            public String workflowId(){return "native-report-coding-workflow";}
            public void heartbeat(String phase,String node,String session,String epoch){}
        }));
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(dispatchedInstruction).startsWith(instruction)
            .contains("Runtime creates the delivery manifest","native completion action","Read-only input files","output/report")
            .doesNotContain("delivery_manifest.json","output/result","Do not generate HTML","submit_and_exit","visualReport","full authorized files");
        assertThat(grant.path("nativeTaskKind").asText()).isEqualTo("GENERIC");
        assertThat(grant.path("codingDeliveryTypes").get(0).asText()).isEqualTo("REPORT");
        assertThat(grant.has("nodeArtifactContract")).isFalse();
    }

    @Test void repairEvidenceFindsLatestEditAcrossSparseEventSequences(){
        String task="native-sparse-edit";
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        authorized(()->{
            var budget=new CodingTaskContract.Budget("sparse",Instant.now().plusSeconds(90).truncatedTo(
                java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024);
            var contract=capture.capture(fixture.scope,task,List.of(file),"Analyze the supplied input",
                "published-model",budget,Map.of("profile","artifact-integrity-v1"),List.of("RESULT"));
            var submitted=tasks.submit(contract);
            var lease=tasks.claim(fixture.scope,task,"sparse-test",Duration.ofMinutes(3),submitted.revision());
            for(long sequence:List.of(7L,1_000_000L,2_000_000L)){
                tasks.privateState(fixture.scope,task,lease,"native-s3:edit:"+sequence,null,
                    json.valueToTree(Map.of("nativeEventId",Long.toString(sequence),"detailAssetId","asset")));
            }
            tasks.privateState(fixture.scope,task,lease,"native-s3:binding",null,
                json.valueToTree(Map.of("nativeEventId",1_400_000)));
            assertThat(tasks.latestNativeEditBefore(fixture.scope,task,1_500_000)).isEqualTo(1_000_000);
            assertThat(tasks.latestNativeEditBefore(fixture.scope,task,1_000_000)).isEqualTo(7);
            assertThat(tasks.latestNativeEditBefore(fixture.scope,task,7)).isZero();
            return null;
        });
    }

    @Test void missingDispatchAndLostAcceptanceResponseConvergeThroughTheSameKey()throws Exception{
        dropBeforeAccept=true;
        dropAfterAccept=true;
        var result=runDelivery("native-receipt");
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(messageCalls).hasValue(2);
        assertThat(messageReceipts).hasSize(1);
    }
    @Test void deliveryRepairAdvancesOnlyAfterAcknowledgement()throws Exception{
        previewRejections=1;
        dropAfterAccept=true;
        var result=runDelivery("native-repair");
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(messageReceipts).containsKey("delivery-rejection-v1").hasSize(2);
        assertThat(manifest.path("deliveryVersion").asText()).isEqualTo("v2");
        assertThat(continuationFences.get("delivery-rejection-v1")).isEqualTo(
            json.valueToTree(Map.of("taskId","turn-1","epoch","native-epoch")));
        assertThat(continuationFences).hasSize(1);
    }
    @Test void lostRepairResponseAndUnavailableReceiptProbeDoNotDispatchAgain() throws Exception {
        previewRejections=1;
        loseRepairResponse=true;
        var result=runDelivery("native-repair-receipt-recovery");
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(failedRepairProbes).hasValue(1);
        assertThat(messageCalls).hasValue(2);
        assertThat(continuationFences).containsOnlyKeys("delivery-rejection-v1");
        assertThat(manifest.path("deliveryVersion").asText()).isEqualTo("v2");
    }
    @Test void schemaMismatchRepairsTheArtifactBeforeFinalization()throws Exception{
        repairSchema=true;
        output="{\"value\":\"not an integer\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var schema=Map.<String,Object>of("type","object","required",List.of("value"),
            "properties",Map.of("value",Map.of("type","integer")));
        var result=runDelivery("native-schema-repair",schema);
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(manifest.path("deliveryVersion").asText()).isEqualTo("v2");
        assertThat(messageReceipts).containsKey("delivery-rejection-v1").hasSize(2);
    }
    @Test void unchangedDeliveryRejectionStopsAfterTwoRepairTurns()throws Exception{
        previewRejections=10;
        var result=runDelivery("native-no-progress");
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.FAILED);
        assertThat(result.reasonCode()).isEqualTo(CodingErrorCode.OUTPUT_CONTRACT_VIOLATION);
        assertThat(result.executionControl().executorStopped()).isTrue();
        assertThat(messageCalls).hasValue(3);
    }
    @Test void nativeAnalysisArchivesTheReportAfterOneNativeCompletion()throws Exception{
        outputPath="output/report/check.md";
        outputType="REPORT";
        output=("# Snapshot report\n\nNo active transaction was observed in this sample. "
            + "dataset://" + UserAssetService.hash("value\n42\n".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + "#snapshot\n")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var result=runDelivery("native-analysis-report",Map.of(),List.of("REPORT"),analysisReportRules());
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(result.resultDatasetRef()).isNotBlank();
        assertThat(messageCalls).hasValue(1);
        assertThat(manifest.path("artifacts")).hasSize(1);
        assertThat(manifest.path("artifacts").get(0).path("sha256").asText()).isEqualTo(UserAssetService.hash(output));
        var artifacts=fixture.assets.list(fixture.owner,UserAssetService.Kind.ARTIFACT,result.taskId(),10);
        assertThat(artifacts).hasSize(1);
        assertThat(fixture.assets.read(fixture.owner,artifacts.get(0).id())).isEqualTo(output);
        var coding=new NativeCodingTasks(capture,adapter,settings,identity,fixture.assets,null,tasks);
        var resumed=authorized(()->coding.reattachAnalysis(fixture.scope,result.taskId())).orElseThrow();
        assertThat(resumed.outcome().resultDatasetRef()).isEqualTo(result.resultDatasetRef());
        assertThat(authorized(()->tasks.privateState(fixture.scope,result.taskId(),"native-s3:analysis-completion"))
            .path("turnId").asText()).isEqualTo("turn-1");
        assertThat(messageCalls).hasValue(1);
    }
    @Test void openCodeReportDeliversTheFinalAnswerWithoutFiles() throws Exception {
        assertOpenCodeConsoleDelivery(false, "The verified result is 42.");
    }

    @Test void openCodeReportDeliversTheFinalAnswerAfterWorkerExit() throws Exception {
        assertOpenCodeConsoleDelivery(true, "The verified result is 42.");
    }

    @Test void completedAnalysisWithNoFilesOrTextKeepsOnlyExecutionSuccess() throws Exception {
        enableOpenCode();
        nativeCompletionText="";
        noDeliveryFiles=true;
        var context=new LinkedHashMap<>(analysisReportRules());
        context.put("model",Map.of("codingEngine","OPENCODE"));
        context.put(CodingRuntimeContext.DELIVERY_RULES,List.of(Map.of("directory","output","type","REPORT",
            "formats",List.of("md","html","pdf","docx"),"minCount",1,"maxCount",1000,"htmlCompanions",Map.of(
                "CHART",List.of("png","svg","jpg","jpeg","webp","gif"),
                "AUXILIARY",List.of("json","jsonl","csv","tsv","txt","xlsx","parquet","css","js","woff","woff2")))));
        var result=runDelivery("receipt-only",Map.of(),List.of("REPORT"),context);
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(result.summary()).contains("without deliverable");
        assertThat(grant.at("/budgetPolicy/analysis/cpuMillis").asInt()).isEqualTo(2000);
        assertThat(grant.at("/budgetPolicy/analysis/memoryBytes").asLong()).isEqualTo(1024*1024);
        assertThat(messageCalls).hasValue(1);
        assertThat(manifest).isNull();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"html","md","json"})
    void openCodeFileFormatDoesNotDefineExecutionStatus(String extension) throws Exception {
        enableOpenCode();
        var context=new LinkedHashMap<>(analysisReportRules());
        context.put("model",Map.of("codingEngine","OPENCODE"));
        context.put(CodingRuntimeContext.DELIVERY_RULES,List.of(Map.of("directory","output","type","REPORT",
            "formats",List.of("md","html"),"minCount",1,"maxCount",1000,"htmlCompanions",Map.of(
                "CHART",List.of("png"),"AUXILIARY",List.of("json")))));
        outputPath="output/report/answer."+extension;
        outputType="json".equals(extension)?"AUXILIARY":"REPORT";
        output=(switch(extension){
            case "html" -> "<h1>Answer</h1>";
            case "md" -> "# Answer";
            default -> "{\"total\":42}";
        }).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var result=runDelivery("answer-"+extension,Map.of(),List.of("REPORT"),context);
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(messageCalls).hasValue(1);
        assertThat(manifest.at("/artifacts/0/path").asText()).isEqualTo(outputPath);
    }

    @Test void reportSelectionErrorUsesBoundOpenCodeAnswerWithoutRetry() throws Exception {
        enableOpenCode();
        previewRejections=1;
        nativeCompletionText="Verified answer from this turn";
        var result=runDelivery("selection-console",Map.of(),List.of("REPORT"),Map.of("model",Map.of("codingEngine","OPENCODE")));
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(consoleResultRow(result).path("reportMarkdown").asText()).isEqualTo(nativeCompletionText);
        assertThat(messageCalls).hasValue(1);
    }

    @Test void emptyReportTurnCannotPublishASuccessPlaceholder() throws Exception {
        enableOpenCode();
        nativeCompletionText="";
        noDeliveryFiles=true;
        var result=runDelivery("empty-console",Map.of(),List.of("REPORT"),Map.of("model",Map.of("codingEngine","OPENCODE")));
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.PARTIAL);
        assertThat(result.reasonCode()).isEqualTo(CodingErrorCode.OUTPUT_CONTRACT_VIOLATION);
        assertThat(result.resultDatasetRef()).isNull();
        assertThat(messageCalls).hasValue(1);
    }

    boolean closeoutFixture;
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"text","empty","stopped","lost","staged","calls","tokens","wrongTurn"})
    void emptyAnalysisCanOnlyCloseOutOnTheOriginalLiveTurn(String mode) throws Exception {
        enableOpenCode();
        closeoutFixture=true;
        nativeCompletionText="";
        noDeliveryFiles=true;
        workerExitsAfterTurn="stopped".equals(mode);
        loseRepairResponse="lost".equals(mode);
        String task="closeout-"+mode;
        var context=new LinkedHashMap<>(analysisReportRules());
        context.put("model",Map.of("codingEngine","OPENCODE"));
        var result=runDelivery(task,Map.of(),List.of("REPORT"),context);
        boolean sent=Set.of("text","empty","lost").contains(mode);
        assertThat(messageCalls).as(result.summary()).hasValue(sent?2:1);
        assertThat(allocations).hasValue(1);
        if(sent)assertThat(continuationFences.get("delivery-rejection-v1")).isEqualTo(
            json.valueToTree(Map.of("taskId","turn-1","epoch","native-epoch")));
        if(sent&&!"empty".equals(mode)){
            assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
            assertThat(consoleResultRow(result).path("reportMarkdown").asText()).isEqualTo("Recovered answer");
        }else{
            assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.PARTIAL);
            assertThat(result.resultDatasetRef()).isNull();
        }
    }

    @Test void openCodeTextAnalysisDeliversVerifiedPythonStdoutWithoutAssistantText() throws Exception {
        enableOpenCode();
        nativeCompletionText="";
        commandStdout="Computed total: 42";
        var result=runDelivery("open-code-text-analysis",Map.of(),List.of("TEXT"),
            Map.of("model",Map.of("codingEngine","OPENCODE"),CodingRuntimeContext.NATIVE_TASK_KIND,CodingRuntimeContext.DATA_ANALYSIS,
                CodingRuntimeContext.NATIVE_ANALYSIS_TEXT,true,
                "analysisMetadataPath","input/data/0/data-supply-manifest.json"));
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(consoleResultRow(result).path("text").asText()).contains("    "+commandStdout);
        assertThat(messageCalls).hasValue(1);
        assertThat(manifest).isNull();
    }

    @Test void openCodeReportCannotUseAnotherTurnsCompletionAfterWorkerExit() throws Exception {
        enableOpenCode();
        unboundCompletion=true;
        noDeliveryFiles=true;
        workerExitsAfterTurn=true;
        nativeCompletionText="Unrelated answer";
        var result=runDelivery("open-code-unbound",Map.of(),List.of("REPORT"),
            Map.of("model",Map.of("codingEngine","OPENCODE")));
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.FAILED);
        assertThat(result.resultDatasetRef()).isNull();
    }

    private void assertOpenCodeConsoleDelivery(boolean workerExited,String answer) throws Exception {
        enableOpenCode();
        noDeliveryFiles=true;
        workerExitsAfterTurn=workerExited;
        nativeCompletionText=answer;
        String task="open-code-console";
        var result=runDelivery(task,Map.of(),List.of("REPORT"),Map.of("model",Map.of("codingEngine","OPENCODE")));
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(result.executionControl().executorStopped()).isTrue();
        assertThat(workspace.get(fixture.scope,task).status()).isEqualTo("COMPLETED");
        String markdown=consoleResultRow(result).path("reportMarkdown").asText();
        if(commandStdout!=null)assertThat(markdown).contains("    "+commandStdout);
        else if(answer.isEmpty())assertThat(markdown).contains("Agent");
        else assertThat(markdown).isEqualTo(answer);
        assertThat(messageCalls).hasValue(1);
        assertThat(manifest).isNull();
    }

    private JsonNode consoleResultRow(CodingTaskOutcome result) throws Exception {
        var data=store.find(fixture.scope,NativeS3Evidence.id(result.resultDatasetRef())).orElseThrow();
        var fileId=data.payload().get("assetId").toString();
        return json.readTree(fixture.assets.read(fixture.owner,fileId)).path(0);
    }

    private void enableOpenCode() throws Exception {
        var config=directory.resolve("connection.json");
        var connection=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(Files.readString(config));
        Files.writeString(config,connection.put("dynamicModels",true).toString());
        settings=new NativeS3Settings(config.toString(),json);
        var catalog=mock(com.chatchat.api.model.PlatformModelCatalogService.class);
        settings.setCatalog(catalog);
        var model=new com.chatchat.common.config.ModelsConfig.ModelConnectionConfig();
        model.setModelName("test-provider");
        when(catalog.chatModelNames()).thenReturn(List.of("published-model"));
        when(catalog.resolveChatModel("published-model")).thenReturn(
            new com.chatchat.common.config.ModelsConfig.ResolvedModelConnection("published-model","published-model",
                model,com.chatchat.common.config.ModelsConfig.ModelMatchType.CONFIG_KEY));
        adapter.close();
        var license=mock(McpLicenseEntitlementPort.class);
        when(license.codingDispatchEntitlement()).thenReturn(new McpLicenseEntitlementPort.CodingDispatchEntitlement(true,"VALID"));
        adapter=new NativeS3CodingAdapter(tasks,capture,workspace,settings,nativeEvidence,identity,json,fixture.jdbc,
            license,new DataSourceTransactionManager(fixture.jdbc.getDataSource()),enterprise,quota);
        org.springframework.test.util.ReflectionTestUtils.setField(adapter,"openCodeEnabled",true);
    }

    @Test void nativeAnalysisRecordsDeliveryRejectionWithoutSendingAnotherMessage()throws Exception{
        previewRejections=1;
        outputPath="output/report/check.md";
        outputType="REPORT";
        var result=runDelivery("native-analysis-delivery-rejected",Map.of(),List.of("REPORT"),analysisReportRules());
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);
        assertThat(result.reasonCode()).isEqualTo(CodingErrorCode.OUTPUT_CONTRACT_VIOLATION);
        assertThat(messageCalls).hasValue(1);
        assertThat(continuationFences).isEmpty();
        assertThat(manifest).isNull();
        assertThat(result.executionControl().executorStopped()).isTrue();
    }
    @Test void nativeAnalysisArchivesAlternateReportBytesWithoutJudgingCitations()throws Exception{
        String task="native-analysis-unknown-reference";
        outputPath="output/report/check.html";
        outputType="REPORT";
        output=("<p>See dataset://"+"f".repeat(64)+"#snapshot</p>").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var context=new LinkedHashMap<>(analysisReportRules());
        context.put("reportMode","visual");
        context.put("reportPresentation",Map.of("chartOutputMode","MARKDOWN_PNG"));
        context.put(CodingRuntimeContext.DELIVERY_RULES,List.of(Map.of("directory","output/report","type","REPORT",
            "formats",List.of("md","html"),"minCount",1,"maxCount",1,"htmlCompanions",Map.of("CHART",List.of("png")))));
        var result=runDelivery(task,Map.of(),List.of("REPORT"),context);
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(result.resultDatasetRef()).isNotBlank();
        assertThat(manifest.path("artifacts").get(0).path("sha256").asText()).isEqualTo(UserAssetService.hash(output));
        assertThat(authorized(()->tasks.privateState(fixture.scope,task,"native-s3:report-evidence-review"))).isNull();
        assertThat(messageCalls).hasValue(1);
    }

    private Map<String,Object> analysisReportRules(){
        return Map.of(CodingRuntimeContext.NATIVE_TASK_KIND,CodingRuntimeContext.DATA_ANALYSIS,
            CodingRuntimeContext.DELIVERY_RULES,List.of(Map.of("directory","output/report","type","REPORT",
                "formats",List.of("md"),"minCount",1,"maxCount",1,"htmlCompanions",Map.of())));
    }
    private CodingTaskOutcome runDelivery(String task)throws Exception{return runDelivery(task,Map.of());}
    private CodingTaskOutcome runDelivery(String task,Map<String,Object> schema)throws Exception{
        return runDelivery(task,schema,List.of("RESULT"),Map.of());
    }
    private CodingTaskOutcome runDelivery(String task,Map<String,Object> schema,List<String> deliverables,
            Map<String,Object> context)throws Exception{
        var input=context.containsKey("analysisMetadataPath")
            ?fixture.assets.upload(fixture.owner,"data-supply-manifest.json","{}".getBytes())
            :fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes());
        var capabilities=new LinkedHashMap<>(context);
        if (CodingRuntimeContext.isNativeAnalysis(context)) {
            byte[] index=json.writeValueAsBytes(List.of(Map.of("datasetReference","sample","sha256",input.sha256(),
                "citation","dataset://"+input.sha256()+"#snapshot","path","input/data/0/input.csv")));
            var file=fixture.assets.store(fixture.owner,UserAssetService.Kind.CONTEXT,task,fixture.scope.runId(),
                "test-evidence-index","report-evidence-index.json","application/json",index);
            capabilities.put(CodingRuntimeContext.REPORT_EVIDENCE_INDEX,
                Map.of("assetId",file.id(),"sha256",file.sha256(),"size",file.size()));
        }
        boolean limited=closeoutFixture&&Set.of("closeout-calls","closeout-tokens").contains(task);
        var budget=new CodingTaskContract.Budget("b",Instant.now().plusSeconds(90).truncatedTo(
            java.time.temporal.ChronoUnit.MILLIS),limited?(task.endsWith("calls")?1:2):-1,
            limited?(task.endsWith("tokens")?64:128):-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024);
        var contract=authorized(()->capture.capture(fixture.scope,task,List.of(input.id()),"Analyze the supplied input",
            "published-model",budget,Map.of("profile","artifact-integrity-v1"),deliverables,schema,capabilities));
        authorized(()->adapter.submit(contract));
        for(int i=0;i<100;i++){
            var result=authorized(()->tasks.get(fixture.scope,task));
            if(result.status().terminal())return result;
            Thread.sleep(100);
        }
        return authorized(()->tasks.get(fixture.scope,task));
    }
    @Test void unknownFrozenModelAndUnauthenticatedCaptureFailBeforeAllocatingAnyNode(){
        assertThatThrownBy(()->capture.capture(fixture.scope,"native-test",List.of(),"Analyze","published-model",null)).isInstanceOf(CodingContractException.class);
        assertThat(created).isFalse();
    }
    @Test void cancelledHistoricalTemporalTaskReconcilesThroughItsRetiredExecutorWithoutDispatch()throws Exception{
        String task="temporal-native-retired-node";
        var config=directory.resolve("connection.json");
        var connection=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(Files.readString(config));
        connection.putObject("recoveryNodes").put("retired",connection.path("endpoint").asText());
        Files.writeString(config,connection.toString());
        adapter.close();
        var license=new McpLicenseEntitlementPort(){public CodingDispatchEntitlement codingDispatchEntitlement(){return new CodingDispatchEntitlement(true,"VALID");}};
        adapter=new NativeS3CodingAdapter(tasks,capture,workspace,new NativeS3Settings(config.toString(),json),nativeEvidence,
            identity,json,fixture.jdbc,license,new DataSourceTransactionManager(fixture.jdbc.getDataSource()),enterprise,quota);
        var projection=new com.chatchat.api.runtime.coding.monitor.CodingMonitorProjection(fixture.jdbc,json,tasks,
            new JdbcRuntimeEvidenceStore(fixture.jdbc,json,new DataSourceTransactionManager(fixture.jdbc.getDataSource())));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(projection,"schema");
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        var budget=new CodingTaskContract.Budget("retired",Instant.now().plusSeconds(90).truncatedTo(
            java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024);
        authorized(()->{
            var contract=capture.capture(fixture.scope,task,List.of(file),"Analyze","published-model",budget,
                Map.of("profile","artifact-integrity-v1"),List.of("RESULT"));
            tasks.submit(contract);
            var lease=tasks.claim(fixture.scope,task,"old-temporal-owner",Duration.ofMinutes(2),tasks.get(fixture.scope,task).revision());
            var grant=new NativeS3NodeClient(URI.create(connection.path("endpoint").asText()),json)
                .signGrant(Map.of("sessionId","session"),"k".repeat(64));
            tasks.privateState(fixture.scope,task,lease,"native-s3:binding",null,
                json.valueToTree(Map.of("nodeId","retired","sessionId","session","grant",grant)));
            tasks.privateState(fixture.scope,task,lease,"native-s3:message-intent",null,json.valueToTree(Map.of("messageId","objective-session")));
            nativeEvidence.register(contract,NativeS3ExecutionProofVerifier.STOP_TYPE,"stop-session",
                Map.of("taskId",task,"sessionId","session","workerStopped",true,"containerId","a".repeat(64),
                    "stopProof",Map.of("containerId","a".repeat(64),"running",false)),List.of(contract.inputSnapshotRef()));
            tasks.cancel(fixture.scope,task,"original cancellation");
            return null;
        });
        projection.flush();
        adapter.recover();
        for(int i=0;i<100&&!authorized(()->adapter.get(fixture.scope,task)).status().terminal();i++)Thread.sleep(50);
        var result=authorized(()->adapter.get(fixture.scope,task));
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.CANCELLED);
        assertThat(result.executionControl().executorStopped()).isTrue();
        verify(nativeEvidence).register(any(),eq(NativeS3ExecutionProofVerifier.STOP_TYPE),
            eq("recovery-stop-session"),any(),any());
        assertThat(recoveryStops).hasValue(1);
        assertThat(created).isFalse();
        assertThat(messageCalls).hasValue(0);
    }
    @Test void schedulerChangesCannotCreateAnotherTaskForTheSameRequest(){
        assertThat(authorized(()->capture.taskIdentity(fixture.scope,"native-request","temporal-native-request"))).isEqualTo("temporal-native-request");
        assertThat(authorized(()->capture.taskIdentity(fixture.scope,"native-request","native-request"))).isEqualTo("temporal-native-request");
        assertThat(created).isFalse();
    }
    @Test void lateManifestFromAnotherReceiptSessionCannotBecomeFinal()throws Exception{
        wrongReceiptSession=true;
        byte[] inventory=json.writeValueAsBytes(Map.of("schemaVersion","native-data-supply-inventory.v1"));
        var file=fixture.assets.store(fixture.owner,UserAssetService.Kind.DATASET,"native-stale",fixture.scope.runId(),
            "native-supply-inventory:"+UserAssetService.hash(inventory),"data-supply-manifest.json","application/json",inventory);
        var contract=authorized(()->capture.capture(fixture.scope,"native-stale",List.of(file.id()),"Analyze authorized input","published-model",new CodingTaskContract.Budget("stale-budget",Instant.now().plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),Map.of("profile","artifact-integrity-v1"),List.of("RESULT"),Map.of(),Map.of(
                "analysisMetadataPath","input/data/0/data-supply-manifest.json","analysisSchemaInInventory",true)));
        authorized(()->adapter.submit(contract));CodingTaskOutcome result=null;
        for(int i=0;i<100;i++){result=authorized(()->tasks.get(fixture.scope,"native-stale"));if(result.status().terminal())break;Thread.sleep(100);}
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);assertThat(result.resultDatasetRef()).isNull();
        var facade=new NativeCodingTasks(capture,adapter,settings,identity,fixture.assets,null,tasks);
        var receipt=authorized(()->facade.delivery(fixture.scope,"native-stale"));
        assertThat(receipt).containsEntry("status","FAILED").containsEntry("resultAvailable",false);
        assertThat(receipt.get("dataSupplyEvidence")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
            .containsEntry("assetId",file.id()).containsEntry("sha256",file.sha256()).containsEntry("level","INPUT_SNAPSHOT_EVIDENCE");
    }
    @Test void cancellationWaitsForExecutorProofAndCanSettleWhenHistoricalTelemetryIsMissing()throws Exception{
        asynchronousStop=true;missingStoppedTelemetry=true;
        var facade=new NativeCodingTasks(capture,adapter,new NativeS3Settings(directory.resolve("connection.json").toString(),json),identity,fixture.assets,null,tasks);
        String target=authorized(()->facade.taskIdentity(fixture.scope,"native-cancel"));
        byte[] inventory=json.writeValueAsBytes(Map.of("schemaVersion","native-data-supply-inventory.v1"));
        var file=fixture.assets.store(fixture.owner,UserAssetService.Kind.DATASET,target,fixture.scope.runId(),
            "native-supply-inventory:"+UserAssetService.hash(inventory),"data-supply-manifest.json","application/json",inventory);
        var submitted=authorized(()->facade.submit(fixture.scope,"native-cancel",List.of(file.id()),"Long running task","published-model",List.of("RESULT"),Map.of(),Map.of(
            "analysisMetadataPath","input/data/0/data-supply-manifest.json","analysisSchemaInInventory",true)));
        String task=submitted.taskId();
        var frozen=authorized(()->tasks.contract(fixture.scope,task));
        assertThat(frozen.budget().hasDeadline()).isFalse();
        for(int i=0;i<100&&messageCalls.get()==0;i++)Thread.sleep(50);
        assertThat(messageCalls).hasValue(1);
        assertThat(grant.path("userManagedDeadline").asBoolean()).isTrue();
        assertThat(grant.path("expiresAt").asLong()).isEqualTo(frozen.budget().deadlineAt().toEpochMilli());
        assertThatThrownBy(()->authorized(()->facade.await(fixture.scope,task,()->{
            throw new java.util.concurrent.CancellationException("Parent guard");
        }))).isInstanceOf(java.util.concurrent.CancellationException.class).hasMessage("Parent guard");
        CodingTaskOutcome result=null;for(int i=0;i<100;i++){result=authorized(()->tasks.get(fixture.scope,task));if(result.status().terminal())break;Thread.sleep(100);}
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.CANCELLED);assertThat(result.executionControl().executorStopped()).isTrue();
        assertThat(result.resultDatasetRef()).isNull();assertThat(System.nanoTime()).isGreaterThanOrEqualTo(stopReadyAt);
        var traces=new ArrayList<Map<String,Object>>();var receipt=authorized(()->facade.await(fixture.scope,task,()->false,traces::add));
        var committed=authorized(()->tasks.events(fixture.scope,task,0,128));
        assertThat(traces).hasSize(committed.size());assertThat(traces.stream().map(t->t.get("eventId"))).containsExactlyElementsOf(committed.stream().map(CodingExecutionEvent::eventId).toList());
        assertThat(receipt.get("analysisEvents")).asList().isNotEmpty();assertThat(receipt.get("status")).isEqualTo("CANCELLED");
        assertThat(receipt).doesNotContainKey("dataSupplyEvidence");
    }
    @Test void cancellationYieldsBetweenEventsInAnActiveObservationPage()throws Exception{
        cancellationBacklog=true;
        var firstObservation=new java.util.concurrent.CountDownLatch(1);
        var releaseObservation=new java.util.concurrent.CountDownLatch(1);
        doAnswer(call->{
            firstObservation.countDown();
            assertThat(releaseObservation.await(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(nativeEvidence).archive(any(),eq("core-event-1"),anyString(),any(byte[].class));
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        var facade=new NativeCodingTasks(capture,adapter,settings,identity,fixture.assets,null,tasks);
        var submitted=authorized(()->facade.submit(fixture.scope,"cancel-backlog",List.of(file),"Analyze input","published-model",List.of("RESULT"),Map.of()));
        try{
            assertThat(firstObservation.await(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            authorized(()->facade.cancel(fixture.scope,submitted.taskId()));
        }finally{releaseObservation.countDown();}
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        var result=authorized(()->facade.await(fixture.scope,submitted.taskId(),()->System.nanoTime()>deadline));
        assertThat(result.get("status")).isEqualTo("CANCELLED");
        assertThat(authorized(()->tasks.get(fixture.scope,submitted.taskId())).executionControl().executorStopped()).isTrue();
        verify(nativeEvidence,never()).archive(any(),eq("core-event-2"),anyString(),any(byte[].class));
        assertThat(authorized(()->tasks.get(fixture.scope,submitted.taskId())).usage().consumed().modelCalls()).isEqualTo(1);
    }

    @Test void expiredBudgetYieldsBeforeTheNextObservationInTheSamePage()throws Exception{
        cancellationBacklog=true;
        String task="native-deadline-backlog";
        var deadline=Instant.now().plusSeconds(8).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        doAnswer(call->{
            long remaining=Duration.between(Instant.now(),deadline).toMillis();
            assertThat(remaining).isPositive();
            Thread.sleep(remaining+30);
            return call.callRealMethod();
        }).when(nativeEvidence).archive(any(),eq("core-event-1"),anyString(),any(byte[].class));
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        var contract=authorized(()->capture.capture(fixture.scope,task,List.of(file),"Analyze input","published-model",
            new CodingTaskContract.Budget("deadline-backlog",deadline,-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),
            Map.of("profile","artifact-integrity-v1"),List.of("RESULT")));
        authorized(()->adapter.submit(contract));

        long waitUntil=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        var result=authorized(()->tasks.get(fixture.scope,task));
        while(!result.status().terminal()&&System.nanoTime()<waitUntil){
            Thread.sleep(50);
            result=authorized(()->tasks.get(fixture.scope,task));
        }
        assertThat(result.status()).as(result.summary()).isEqualTo(CodingTaskOutcome.Status.BUDGET_EXCEEDED);
        assertThat(result.reasonCode()).isEqualTo(CodingErrorCode.DEADLINE_EXCEEDED);
        assertThat(result.executionControl().executorStopped()).isTrue();
        verify(nativeEvidence).archive(any(),eq("core-event-1"),anyString(),any(byte[].class));
        verify(nativeEvidence,never()).archive(any(),eq("core-event-2"),anyString(),any(byte[].class));
    }

    @Test void validatedAnalysisRetriesUploadBeforeReplayingCoreWithoutResubmission()throws Exception{
        validatedAnalysisDelivery=true;
        outputPath="output/result/result.json";
        var facade=new NativeCodingTasks(capture,adapter,settings,identity,fixture.assets,null,tasks);
        String requestId="validated-delivery";
        String target=authorized(()->facade.taskIdentity(fixture.scope,requestId));
        byte[] inventory=json.writeValueAsBytes(Map.of("schemaVersion","native-data-supply-inventory.v1"));
        var file=fixture.assets.store(fixture.owner,UserAssetService.Kind.DATASET,target,fixture.scope.runId(),
            "native-supply-inventory:"+UserAssetService.hash(inventory),"data-supply-manifest.json","application/json",inventory);
        var submitted=authorized(()->facade.submit(fixture.scope,requestId,List.of(file.id()),"Analyze input","published-model",List.of("RESULT"),Map.of(),
            Map.of("nativeTaskKind","DATA_ANALYSIS","analysisMetadataPath","input/data/0/data-supply-manifest.json","analysisSchemaInInventory",true)));
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        var outcome=authorized(()->tasks.get(fixture.scope,submitted.taskId()));
        while(!outcome.status().terminal()&&System.nanoTime()<deadline){
            Thread.sleep(25);
            outcome=authorized(()->tasks.get(fixture.scope,submitted.taskId()));
        }
        assertThat(outcome.status()).as(outcome.summary()).isEqualTo(CodingTaskOutcome.Status.COMPLETED);
        assertThat(outcome.resultDatasetRef()).isNotBlank();
        assertThat(outcome.usage().consumed().toolCalls()).isEqualTo(1);
        assertThat(deliveryUploads).hasValue(2);
        assertThat(coreBeforeUpload).hasValue(0);
        assertThat(coreAfterUpload.get()).isPositive();
        assertThat(messageCalls).hasValue(1);
        verify(nativeEvidence,never()).archive(any(),eq("core-event-1"),anyString(),any(byte[].class));
        verify(nativeEvidence,never()).archive(any(),eq("core-event-2"),anyString(),any(byte[].class));
        verify(nativeEvidence).archive(any(),eq("core-event-4"),anyString(),any(byte[].class));
    }
    @Test void liveNodeWithoutStopProofFallsBackToIndependentExecutor()throws Exception{
        asynchronousStop=true;
        loseLiveStopProof=true;
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        var facade=new NativeCodingTasks(capture,adapter,settings,identity,fixture.assets,null,tasks);
        var submitted=authorized(()->facade.submit(fixture.scope,"native-lost-stop",List.of(file),"Long running task","published-model",List.of("RESULT"),Map.of()));
        String task=submitted.taskId();
        for(int i=0;i<100&&messageCalls.get()==0;i++)Thread.sleep(50);
        assertThat(messageCalls).hasValue(1);
        authorized(()->facade.cancel(fixture.scope,task));
        CodingTaskOutcome result;
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        do{
            result=authorized(()->tasks.get(fixture.scope,task));
            if(result.status().terminal())break;
            Thread.sleep(100);
        }while(System.nanoTime()<deadline);
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.CANCELLED);
        assertThat(result.executionControl().executorStopped()).isTrue();
        assertThat(recoveryStops).hasValue(1);
        assertThat(messageCalls).hasValue(1);
    }
    @Test void shutdownDuringARealHttpWaitDoesNotInvalidateTheRecoverableWorkspace()throws Exception{
        asynchronousStop=true;
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        var contract=authorized(()->capture.capture(fixture.scope,"native-restart",List.of(file),"Restart-safe local analysis","published-model",new CodingTaskContract.Budget("restart-budget",Instant.now().plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),Map.of("profile","artifact-integrity-v1"),List.of("RESULT")));
        authorized(()->adapter.submit(contract));
        for(int i=0;i<100&&messageCalls.get()==0;i++)Thread.sleep(50);
        assertThat(messageCalls).hasValue(1);blockStatus=true;
        try{
            assertThat(blockedStatus.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            adapter.close();Thread.sleep(300);
            assertThat(authorized(()->tasks.get(fixture.scope,"native-restart")).status().terminal()).isFalse();
            assertThat(workspace.get(fixture.scope,"native-restart").status()).isEqualTo("RUNNING");
            assertThat(authorized(()->tasks.privateState(fixture.scope,"native-restart","native-s3:binding"))).isNotNull();
        }finally{releaseStatus.countDown();}
    }
    @Test void unboundTaskCancelsSynchronouslyWithoutContactingExecutor()throws Exception{
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        var contract=authorized(()->capture.capture(fixture.scope,"native-undispatched",List.of(file),"Queued task","published-model",new CodingTaskContract.Budget("undispatched-budget",Instant.now().plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),Map.of("profile","artifact-integrity-v1"),List.of("RESULT")));
        authorized(()->tasks.submit(contract));
        var result=authorized(()->adapter.cancel(fixture.scope,contract.taskId(),"Owner stopped queued task"));
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.CANCELLED);
        assertThat(result.executionControl().executorStopped()).isTrue();
        assertThat(result.executionReceiptRef()).isNull();
        assertThat(messageCalls).hasValue(0);
        assertThat(created).isFalse();
    }
    @Test void capacityRejectedTaskCancelsWithoutInventingAWorkerStopReceipt()throws Exception{
        rejectAllocation=true;
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        var contract=authorized(()->capture.capture(fixture.scope,"native-capacity",List.of(file),"Queued task","published-model",new CodingTaskContract.Budget("capacity-budget",Instant.now().plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),Map.of("profile","artifact-integrity-v1"),List.of("RESULT")));
        authorized(()->adapter.submit(contract));
        for(int i=0;i<100&&authorized(()->tasks.privateState(fixture.scope,"native-capacity","native-s3:binding"))==null;i++)Thread.sleep(30);
        authorized(()->adapter.cancel(fixture.scope,"native-capacity","Owner stopped queued task"));
        CodingTaskOutcome result=null;for(int i=0;i<100;i++){result=authorized(()->tasks.get(fixture.scope,"native-capacity"));if(result.status().terminal())break;Thread.sleep(50);}
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.CANCELLED);
        assertThat(result.summary()).contains("before any external dispatch");assertThat(result.executionReceiptRef()).isNull();assertThat(messageCalls).hasValue(0);assertThat(created).isFalse();
    }
    @Test void deniedAdmissionBecomesFailedAfterFencingUnallocatedWorker()throws Exception{
        rejectInitialStatus=true;
        rejectAllocation=true;
        String file=fixture.assets.upload(fixture.owner,"input.csv","value\n42\n".getBytes()).id();
        var budget=new CodingTaskContract.Budget("denied-budget",Instant.now().plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024);
        var contract=authorized(()->capture.capture(fixture.scope,"native-denied-admission",List.of(file),"Analyze input","published-model",budget,Map.of("profile","artifact-integrity-v1"),List.of("RESULT")));
        authorized(()->adapter.submit(contract));
        CodingTaskOutcome result=null;
        for(int i=0;i<100;i++){
            result=authorized(()->tasks.get(fixture.scope,contract.taskId()));
            if(result.status().terminal())break;
            Thread.sleep(50);
        }
        assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.FAILED);
        assertThat(result.summary()).contains("HTTP 403");
        assertThat(result.executionControl().executorStopped()).isTrue();
        assertThat(recoveryStops).hasValue(1);
        assertThat(allocations).hasValue(0);
        assertThat(messageCalls).hasValue(0);
    }
    @Test void cancellationDuringControllerExitRetainsItsWakeup()throws Exception{
        rejectAllocation=true;
        allocationRejectionStatus=503;
        failFirstRecovery=true;
        var atExit=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        doAnswer(call->{atExit.countDown();if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("Controller exit not released");return call.callRealMethod();})
            .when(nativeEvidence).archive(any(),eq("control-error"),anyString(),any());
        String file=fixture.assets.upload(fixture.owner,"race.csv","value\n42\n".getBytes()).id();
        var contract=authorized(()->capture.capture(fixture.scope,"native-exit-cancel",List.of(file),"Queued task","published-model",new CodingTaskContract.Budget("race-budget",Instant.now().plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.MILLIS),-1,-1,-1,-1,"unlimited","USD",-1,1024*1024,1024*1024),Map.of("profile","artifact-integrity-v1"),List.of("RESULT")));
        try{
            authorized(()->adapter.submit(contract));assertThat(atExit.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            authorized(()->adapter.cancel(fixture.scope,contract.taskId(),"Stop during exit"));release.countDown();
            CodingTaskOutcome result=null;for(int i=0;i<100;i++){result=authorized(()->tasks.get(fixture.scope,contract.taskId()));if(result.status().terminal())break;Thread.sleep(50);}
            assertThat(result.status()).isEqualTo(CodingTaskOutcome.Status.CANCELLED);assertThat(result.executionReceiptRef()).isNull();assertThat(messageCalls).hasValue(0);assertThat(created).isFalse();
        }finally{release.countDown();}
    }
    private void node(HttpExchange exchange)throws java.io.IOException{
        try{
            String path=exchange.getRequestURI().getPath();byte[] body=exchange.getRequestBody().readAllBytes();JsonNode request=body.length==0?json.createObjectNode():json.readTree(body);
            if(path.equals("/health/live")){reply(exchange,200,Map.of("engine","cline-standalone","version","4.1.28","legacySdkWorker",false));return;}
            String token=exchange.getRequestHeaders().getFirst("Authorization").substring(7);var identity=json.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[0]));
            if(path.endsWith("/recovery-stop")){
                if(recoveryStops.incrementAndGet()==1&&failFirstRecovery){reply(exchange,503,Map.of("code","RECOVERY_UNAVAILABLE"));return;}
                if(identity.path("taskId").asText().equals("native-recovery-artifact")){
                    reply(exchange,200,Map.of("sessionId",identity.path("sessionId").asText(),"stopProof",
                        Map.of("containerId","a".repeat(64),"running",false,"allocationFenced",true,
                            "exitCode","RECOVERY_ARTIFACT".equals(dispatchedAnalysisFailure)?137:143,
                            "oomKilled","RECOVERY_ARTIFACT".equals(dispatchedAnalysisFailure))));
                    return;
                }
                reply(exchange,200,Map.of("sessionId",identity.path("sessionId").asText(),"stopProof",
                    rejectAllocation||startupFailures>0&&allocations.get()<=startupFailures?Map.of("neverAllocated",true,"running",false,"allocationFenced",!unfencedStartup):
                        Map.of("containerId","a".repeat(64),"running",false,"allocationFenced",!"UNFENCED".equals(dispatchedAnalysisFailure))));
                return;
            }
            if(path.equals("/v1/sessions")){
                if(rejectAllocation){
                    reply(exchange,allocationRejectionStatus,Map.of("code","ALLOCATION_REJECTED"));
                    allocationRejected.countDown();
                    return;
                }
                if(allocations.incrementAndGet()>1&&dispatchedAnalysisFailure!=null)messaged=false;
                created=true;grant=identity;reply(exchange,201,state());return;
            }
            if(!created){
                reply(exchange,rejectInitialStatus&&path.endsWith("/status")?403:404,Map.of("code","REQUEST_REJECTED"));
                return;
            }
            if(path.endsWith("/status")){
                if(transientStatusAfterDispatch&&messaged&&!reportedInitialTransportFailure){
                    reportedInitialTransportFailure=true;
                    reply(exchange,503,Map.of("code","TEMPORARY_FAILURE"));return;
                }
                if(dispatchedAnalysisFailure!=null&&!identity.path("sessionId").equals(grant.path("sessionId"))){
                    reply(exchange,404,Map.of("code","NOT_FOUND"));return;
                }
                if(messaged&&("PERSISTENT".equals(dispatchedAnalysisFailure)
                        ||dispatchedAnalysisFailure!=null&&allocations.get()==1)){
                    if(Set.of("RECOVERABLE","PERSISTENT").contains(dispatchedAnalysisFailure)){
                        reply(exchange,200,Map.of("workerState","RECOVERABLE"));return;
                    }
                    if(identity.path("taskId").asText().equals("native-recovery-artifact")){
                        var stopped=new LinkedHashMap<String,Object>();
                        stopped.put("workerState","STOPPED");
                        if("WRONG_ARTIFACT_CONTAINER".equals(dispatchedAnalysisFailure)){
                            stopped.put("workerTerminationReason","native-core-unavailable");
                            stopped.put("workerStopDiagnostic",Map.of("nativeStatus","failed","nativeFailure",Map.of(
                                "engine","OPENCODE","outcome","interrupted","reason","inactivity",
                                "message","Native Session interrupted")));
                        }else stopped.put("workerTerminationReason","worker-lost");
                        reply(exchange,200,stopped);return;
                    }
                    if("INVALID_DIRECT".equals(dispatchedAnalysisFailure)
                            ||"INVALID_RETRY".equals(dispatchedAnalysisFailure)&&reportedInitialTransportFailure){
                        reply(exchange,200,Map.of("workerState","STOPPED","workerStopDiagnostic",
                            Map.of("nativeFailure",Map.of("engine","OPENCODE","type","provider.invalid-request","httpStatus",400))));
                        return;
                    }
                    if(!reportedInitialTransportFailure&&!"STOPPED_DIRECT".equals(dispatchedAnalysisFailure)){
                        reportedInitialTransportFailure=true;
                        reply(exchange,503,Map.of("code","TEMPORARY_FAILURE"));return;
                    }
                    if("404".equals(dispatchedAnalysisFailure)){
                        reply(exchange,404,Map.of("code","NOT_FOUND"));return;
                    }
                    reply(exchange,200,Map.of("workerState","STOPPED"));return;
                }
                if(startupFailures>0&&!identity.path("sessionId").equals(grant.path("sessionId"))){reply(exchange,404,Map.of("code","NOT_FOUND"));return;}
                if(startupFailures>0&&allocations.get()<=startupFailures){
                    reply(exchange,200,Map.of("workerState","START_FAILED","startFailure",
                        Map.of("stage",startupHttp==401?"model_discovery":startupHttp==403?"model_binding":"worker_allocation","httpStatus",startupHttp)));return;
                }
                if(blockStatus&&messaged){blockedStatus.countDown();releaseStatus.await(5,java.util.concurrent.TimeUnit.SECONDS);}
                reply(exchange,200,liveStopLost||failAfterDispatch&&messaged?Map.of("workerState","RECOVERABLE"):state());return;
            }
            if(closeoutFixture&&path.endsWith("/live-deliverables")){
                reply(exchange,200,Map.of("sessionId",grant.path("sessionId").asText(),"artifacts",
                    grant.path("taskId").asText().endsWith("staged")?List.of(Map.of("path","output/chart.png")):List.of()));
                return;
            }
            if(closeoutFixture&&messageReceipts.size()==2&&path.endsWith("/observations")
                    &&exchange.getRequestURI().getRawQuery().contains("afterEventId=1")){
                reply(exchange,200,Map.of("events",List.of(Map.of("eventId",2,"eventType","turn.completed","taskId","turn-2",
                    "sessionId","native-session","epoch","native-epoch","payload",Map.of("reason","completed",
                    "text",grant.path("taskId").asText().endsWith("empty")?"":"Recovered answer"))),"nextEventId",2,"hasMore",false));return;
            }
            if(path.endsWith("/observations")||path.endsWith("/receipts")){
                if(validatedAnalysisDelivery&&messaged&&path.endsWith("/observations"))
                    (deliveryUploads.get()==2?coreAfterUpload:coreBeforeUpload).incrementAndGet();
                if(validatedAnalysisDelivery&&messaged&&path.endsWith("/observations")
                        &&exchange.getRequestURI().getRawQuery().contains("afterEventId=0")){
                    var tool=Map.of("toolName","read_files","toolCallId","fixture-read");
                    var command=Map.of("command",Map.of("executable","rg","args",List.of("metrics")));
                    var events=List.of(Map.of("eventId",1,"eventType","permission.requested"),
                        Map.of("eventId",2,"eventType","command.completed","payload",command),
                        Map.of("eventId",3,"eventType","tool.started","payload",tool),
                        Map.of("eventId",4,"eventType","tool.completed","payload",tool));
                    reply(exchange,200,Map.of("events",events,"nextEventId",4,"hasMore",false));return;
                }
                if(nativeCompletionText!=null&&messaged&&path.endsWith("/observations")
                        &&exchange.getRequestURI().getRawQuery().contains("afterEventId=0")){
                    var events=new ArrayList<Map<String,Object>>();
                    if(commandStdout!=null){
                        byte[] bytes=commandStdout.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        var command=Map.of("executable","python3","args",List.of("analysis.py"));
                        var started=Instant.now().minusSeconds(1).toString();
                        events.add(Map.of("eventId",1,"eventType","command.started","payload",
                            Map.of("recordId","analysis-stdout","command",command,"startedAt",started,"status","RUNNING")));
                        events.add(Map.of("eventId",2,"eventType","command.completed","payload",
                            Map.of("recordId","analysis-stdout","command",command,"startedAt",started,
                                "finishedAt",Instant.now().toString(),"status","SUCCEEDED","exitCode",0,
                                "stdout",Map.of("size",bytes.length,"sha256",UserAssetService.hash(bytes)))));
                    }
                    int eventId=events.size()+1;
                    events.add(Map.of("eventId",eventId,"eventType","turn.completed","taskId",unboundCompletion?"another-turn":closeoutFixture?"turn-1":"native-task",
                        "sessionId","native-session","epoch","native-epoch",
                        "payload",Map.of("reason","completed","text",nativeCompletionText)));
                    reply(exchange,200,Map.of("events",events,"nextEventId",eventId,"hasMore",false));return;
                }
                if(observedToolTerminal!=null&&messaged&&path.endsWith("/observations")
                        &&exchange.getRequestURI().getRawQuery().contains("afterEventId=0")){
                    var tool=Map.of("toolName","read_files","toolCallId","fixture-read");
                    var events=List.of(Map.of("eventId",1,"eventType","tool.started","payload",tool),
                        Map.of("eventId",2,"eventType",observedToolTerminal,"payload",tool));
                    reply(exchange,200,Map.of("events",events,"nextEventId",2,"hasMore",false));return;
                }
                if(cancellationBacklog&&messaged&&!sealed&&path.endsWith("/observations")){
                    var events=List.of(Map.of("eventId",1,"eventType","permission.requested"),
                        Map.of("eventId",2,"eventType","permission.resolved"));
                    reply(exchange,200,Map.of("events",events,"nextEventId",2,"hasMore",false));return;
                }
                if(cancellationBacklog&&sealed&&path.endsWith("/receipts")
                        &&exchange.getRequestURI().getRawQuery().contains("afterEventId=0")){
                    var usage=Map.of("totalTokens",50,"inputTokens",42,"outputTokens",8);
                    var row=Map.of("eventId",1,"eventType","model.request.completed","requestId","late-receipt",
                        "model","published-model","status","SUCCEEDED","usage",usage,"durationMs",40);
                    reply(exchange,200,Map.of("events",List.of(row),"nextEventId",1,"hasMore",false));return;
                }
                if(sealed&&missingStoppedTelemetry){reply(exchange,410,Map.of("code","HISTORICAL_TELEMETRY_UNAVAILABLE"));return;}
                if(path.endsWith("/receipts")&&"temporal-native-model-wait".equals(grant.path("taskId").asText())
                        &&messaged&&allocations.get()==1&&exchange.getRequestURI().getRawQuery().contains("afterEventId=0")){
                    String at="2026-11-25T09:12:15Z";
                    var row=Map.of("eventId",1,"eventType","model.request.completed","requestId","quota-request",
                        "model","published-model","status","FAILED","finishedAt",at,"httpStatus",429,"providerErrorCode","insufficient_quota");
                    reply(exchange,200,Map.of("events",List.of(row),"nextEventId",1,"hasMore",false));return;
                }
                if(path.endsWith("/receipts")&&grant.path("taskId").asText().equals("native-stopped-without-replay")&&recoveryStops.get()>0
                        &&exchange.getRequestURI().getRawQuery().contains("afterEventId=0")){
                    String at="2026-11-25T09:12:15Z";
                    var row=Map.of("eventId",1,"eventType","model.request.completed","requestId","timeout-request",
                        "model","published-model","status","FAILED","startedAt",at,"finishedAt",at,"errorCode","UPSTREAM_TIMEOUT");
                    var lateStart=Map.of("eventId",2,"eventType","model.request.started","requestId","late-start",
                        "model","published-model","startedAt",at);
                    if("MODEL_REJECTED".equals(dispatchedAnalysisFailure)||"EMPTY_LIMIT".equals(dispatchedAnalysisFailure)){
                        var rejection=Map.of("eventId",3,"eventType","model.request.rejected","code","EMPTY_LIMIT".equals(dispatchedAnalysisFailure)?"OPENCODE_EMPTY_EXECUTION_LIMIT":"BROKER_MODEL_PAYLOAD_TOO_LARGE",
                            "timestamp","2026-11-25T09:12:16Z","receivedBytes",1000,"limitBytes",999,"providerDispatched",false);
                        reply(exchange,200,Map.of("events",List.of(row,lateStart,rejection),"nextEventId",3,"hasMore",false));return;
                    }
                    reply(exchange,200,Map.of("events",List.of(row,lateStart),"nextEventId",2,"hasMore",false));return;
                }
                if(path.endsWith("/receipts")&&(grant.has("studioBudget")||closeoutFixture)&&messaged
                        &&exchange.getRequestURI().getRawQuery().contains("afterEventId=0")){
                    var metering=Map.of("totalTokens",64);
                    var row=Map.of("eventId",1,"eventType","model.request.completed","requestId","studio-request",
                        "providerModel","published-model","reasoningEffort","medium","usage",metering,"durationMs",120);
                    reply(exchange,200,Map.of("events",List.of(row),"nextEventId",1,"hasMore",false));return;
                }
                reply(exchange,200,Map.of("events",List.of(),"nextEventId",0,"hasMore",false));return;
            }
            if(path.endsWith("/message-receipt")){
                String key=exchange.getRequestHeaders().getFirst("Idempotency-Key");
                if(failRepairReceiptProbe&&"delivery-rejection-v1".equals(key)){
                    failRepairReceiptProbe=false;
                    failedRepairProbes.incrementAndGet();
                    reply(exchange,503,Map.of("code","RECEIPT_TEMPORARILY_UNAVAILABLE"));return;
                }
                var payload=new LinkedHashMap<String,Object>();
                payload.put("messageId",key);payload.put("receipt",messageReceipts.get(key));
                reply(exchange,200,payload);return;
            }
            if(path.endsWith("/messages")){
                messageCalls.incrementAndGet();
                if(dispatchedInstruction==null)dispatchedInstruction=request.path("text").asText();
                if(dropBeforeAccept){dropBeforeAccept=false;exchange.close();return;}
                String key=exchange.getRequestHeaders().getFirst("Idempotency-Key");
                if(request.hasNonNull("continuation"))continuationFences.put(key,request.get("continuation"));
                var accepted=Map.<String,Object>of("taskId",closeoutFixture?"turn-"+(messageReceipts.size()+1):"native-task","status","accepted");
                messageReceipts.putIfAbsent(key,accepted);
                if(repairSchema&&key.equals("delivery-rejection-v1"))
                    output="{\"value\":42}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                messaged=true;
                if(workerExitsAfterTurn)sealed=true;
                if(loseRepairResponse&&"delivery-rejection-v1".equals(key)){
                    loseRepairResponse=false;
                    failRepairReceiptProbe=true;
                    exchange.close();return;
                }
                if(dropAfterAccept){dropAfterAccept=false;exchange.close();return;}
                reply(exchange,202,accepted);return;
            }
            if(path.endsWith("/partial-artifacts")&&identity.path("taskId").asText().equals("native-recovery-artifact")){
                if(recoveryStops.get()==0){reply(exchange,409,Map.of("code","STOP_REQUIRED"));return;}
                reply(exchange,200,Map.of("sessionId",identity.path("sessionId").asText(),"workerId","original-worker",
                    "containerId",("WRONG_ARTIFACT_CONTAINER".equals(dispatchedAnalysisFailure)?"b":"a").repeat(64),
                    "artifacts",List.of(new SiloCodingWorkspaceService.Artifact(outputPath,outputType,output.length,UserAssetService.hash(output)))));
                return;
            }
            if(path.endsWith("/partial-content")&&identity.path("taskId").asText().equals("native-recovery-artifact")){
                partialContentReads.incrementAndGet();
                reply(exchange,200,Map.of("path",outputPath,"data",Base64.getEncoder().encodeToString(output)));return;
            }
            if(commandStdout!=null&&path.endsWith("/execution-content")){
                byte[] bytes=commandStdout.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                reply(exchange,200,Map.of("data",Base64.getEncoder().encodeToString(bytes),
                    "size",bytes.length,"totalSize",bytes.length,"sha256",UserAssetService.hash(bytes),"offset",0));return;
            }
            if(path.endsWith("/delivery-content")){
                reply(exchange,200,Map.of("path",outputPath,"data",Base64.getEncoder().encodeToString(output)));return;
            }
            if(path.endsWith("/delivery-preview")||path.endsWith("/delivery")){
                if(noDeliveryFiles){
                    reply(exchange,422,Map.of("code","ARTIFACT_REQUIRED","message","No new supported delivery files"));return;
                }
                if(path.endsWith("/delivery-preview")&&previewRejections-->0){
                    reply(exchange,422,Map.of("code","DELIVERY_SELECTION_INVALID","message","Schema mismatch","selectionSha256","a".repeat(64)));return;
                }
                manifest=json.valueToTree(new SiloCodingWorkspaceService.Delivery("coding_node_delivery.v1",grant.path("taskId").asText(),grant.path("deliveryBinding").path("runId").asText(),grant.path("tenantId").asText(),grant.path("deliveryBinding").path("inputSnapshotVersion").asText(),request.path("deliveryVersion").asText(),wrongReceiptSession?"old-session":"native-session","native-epoch","NATIVE_TURN_COMPLETED","PENDING_RUNTIME_VALIDATION",List.of(new SiloCodingWorkspaceService.Artifact(outputPath,outputType,output.length,UserAssetService.hash(output))),List.of(new SiloCodingWorkspaceService.Receipt("1","turn.completed","native-session","native-epoch"))));
                if(path.endsWith("/delivery"))sealed=true;reply(exchange,200,manifest);return;
            }
            if(path.endsWith("/executions")){reply(exchange,200,Map.of("executions",List.of()));return;}
            if(path.endsWith("/upload")){
                if(validatedAnalysisDelivery&&deliveryUploads.incrementAndGet()==1){
                    reply(exchange,503,Map.of("code","UPLOAD_TEMPORARILY_UNAVAILABLE"));return;
                }
                byte[] journal=json.writeValueAsBytes(Map.of("events",List.of(Map.of("eventId","1","eventType","turn.completed","sessionId","native-session","epoch","native-epoch"),Map.of("eventId","2","eventType","delivery.sealed","sessionId","native-session","epoch","native-epoch","payload",Map.of("localStopConfirmed",true)))));
                var artifact=request.path("artifacts").path(0);var part=put(artifact.path("parts").path(0).path("url").asText(),output);
                reply(exchange,200,Map.of("artifacts",List.of(Map.of("path",outputPath,"parts",List.of(Map.of("index",0,"size",output.length,"sha256",UserAssetService.hash(output),"objectVersion",part.get("objectVersion"))),"size",output.length,"sha256",UserAssetService.hash(output))),"manifest",put(request.path("manifestUrl").asText(),json.writeValueAsBytes(manifest)),"evidence",put(request.path("evidenceUrl").asText(),journal)));return;
            }
            if(path.endsWith("/acceptance")){reply(exchange,200,Map.of("accepted",true));return;}
            if(path.endsWith("/cancel")){if(loseLiveStopProof){liveStopLost=true;reply(exchange,202,Map.of("workerState","STOPPING"));}else if(asynchronousStop){if(stopReadyAt==0)stopReadyAt=System.nanoTime()+500_000_000;reply(exchange,202,Map.of("workerState","STOPPING"));}else{sealed=true;reply(exchange,200,state());}return;}
            reply(exchange,404,Map.of("path",path));
        }catch(Exception failed){reply(exchange,500,Map.of("error",failed.toString()));}
    }
    private Map<String,Object> state(){if(stopReadyAt>0&&System.nanoTime()>=stopReadyAt)sealed=true;var state=new LinkedHashMap<String,Object>();state.put("workerState",sealed?"STOPPED":messaged?asynchronousStop?"RUNNING":"COMPLETED":"READY");state.put("native",Map.of("sessionId","native-session","epoch","native-epoch","messageReceipts",true,"turnFencing",true,"codingDelivery",true,"taskId",closeoutFixture&&grant.path("taskId").asText().endsWith("wrongTurn")?"wrong":"turn-"+messageReceipts.size(),"status",messaged?asynchronousStop?"running":"turn_completed":"idle"));if(sealed){if(manifest!=null)state.put("delivery",manifest);state.put("stopProof",Map.of("containerId","a".repeat(64),"running",false));}else if(stopReadyAt>0){state.put("stopProof",Map.of("containerId","a".repeat(64),"running",true));}
        if(validatedAnalysisDelivery&&messaged)state.put("nodeValidation",Map.of("schemaVersion","native_node_validation.v1","valid",true,
            "taskId",grant.path("taskId").asText(),"sessionId",grant.path("sessionId").asText(),"contractVersion","data-analysis.v1",
            "nativeSessionId","native-session","epoch","native-epoch","inputSnapshotVersion",grant.path("deliveryBinding").path("inputSnapshotVersion").asText(),
            "artifacts",List.of(new SiloCodingWorkspaceService.Artifact(outputPath,outputType,output.length,UserAssetService.hash(output)))));
        return state;}
    private Map<String,Object> put(String url,byte[] bytes){String key=url.substring("put:".length());var stored=fixture.blobs.put(key,bytes,"application/octet-stream",UserAssetService.hash(bytes));return Map.of("size",bytes.length,"sha256",UserAssetService.hash(bytes),"objectVersion",stored.versionId());}
    private void reply(HttpExchange e,int code,Object value)throws java.io.IOException{byte[] bytes=json.writeValueAsBytes(value);e.getResponseHeaders().set("Content-Type","application/json");e.sendResponseHeaders(code,bytes.length);try(var out=e.getResponseBody()){out.write(bytes);}}
}
