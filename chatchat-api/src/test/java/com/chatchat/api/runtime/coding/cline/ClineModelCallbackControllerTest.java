package com.chatchat.api.runtime.coding.cline;

import com.chatchat.agents.runtime.coding.CodingTaskAccess;
import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.data.CodingInputSnapshotService;
import com.chatchat.api.runtime.coding.evidence.CodingEvidenceCollector;
import com.chatchat.api.runtime.coding.evidence.CodingValidationPlanService;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.agents.orchestration.analysis.dataset.DatasetHandle;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.common.runtime.evidence.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ClineModelCallbackControllerTest {
    @Test void authenticatedNativeCallbacksRenewTheSameFenceBeyondInitialLease() {
        var source=new DriverManagerDataSource("jdbc:h2:mem:native-lease-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("runtime-evidence-schema.sql")).execute(source);
        var json=new ObjectMapper().findAndRegisterModules();
        var store=new JdbcRuntimeEvidenceStore(new JdbcTemplate(source),json,new DataSourceTransactionManager(source));
        var scope=new KernelDataScope("tenant","owner",null,null,"run",null,Map.of());
        var input=Map.<String,Object>of("fixture","authorized");
        store.register(new EvidenceRecord(null,"input",scope,"CODING_INPUT_SNAPSHOT","test",store.contentHash(input),input,null,System.currentTimeMillis(),Map.of()),
            new EvidenceLineage(null,"input",scope,List.of(),"task","test",null,Map.of()));
        var access=new CodingInvocationContext();var timer=Executors.newSingleThreadScheduledExecutor();
        var now=new AtomicReference<>(Instant.now());var clock=mock(Clock.class);
        when(clock.instant()).thenAnswer(call->now.get());when(clock.millis()).thenAnswer(call->now.get().toEpochMilli());
        try {
            var receipts=new ClineModelReceiptStore(store);
            var tasks=new DurableCodingTaskService(store,json,clock,access,(owner,ref)->true,receipts,Runnable::run,new ConcurrentTaskScheduler(timer));
            var contract=contract(scope);var grants=EnumSet.allOf(CodingTaskAccess.Action.class);
            var lease=access.as(scope,grants,()->{var accepted=tasks.submit(contract);return tasks.claim(scope,"task","cline-adapter:test",Duration.ofSeconds(45),accepted.revision());});
            var controller=new ClineModelCallbackController(access,tasks,receipts,mock(CodingInputSnapshotService.class),mock(CodingValidationPlanService.class),mock(CodingEvidenceCollector.class),json);
            var body=json.createObjectNode().put("taskId","task").put("contractHash",CodingCanonicalHash.sha256(contract)).put("fencingToken",lease.fencingToken()).put("contextTokensEstimate",1);
            body.set("scope",json.valueToTree(scope));body.set("contract",json.valueToTree(contract));
            controller.budget(body);
            var renewed=access.as(scope,grants,()->tasks.ownership(scope,"task"));
            assertThat(renewed.leaseUntil()).isAfter(lease.leaseUntil());assertThat(renewed.fencingToken()).isEqualTo(lease.fencingToken());
            now.set(now.get().plusSeconds(100));controller.budget(body);
        } finally {timer.shutdownNow();}
    }

    @Test void restoredSdkConsumesOnlyItsBoundReceiptWithoutProviderDispatchOrSecondCharge() {
        var source=new DriverManagerDataSource("jdbc:h2:mem:receipt-restore-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("runtime-evidence-schema.sql")).execute(source);
        var json=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var store=new JdbcRuntimeEvidenceStore(new JdbcTemplate(source),json,new DataSourceTransactionManager(source));
        var scope=new KernelDataScope("tenant","owner",null,null,"run",null,Map.of());
        var input=Map.<String,Object>of("fixture","authorized");
        store.register(new EvidenceRecord(null,"input",scope,"CODING_INPUT_SNAPSHOT","test",store.contentHash(input),input,null,
            System.currentTimeMillis(),Map.of()),new EvidenceLineage(null,"input",scope,List.of(),"task","test",null,Map.of()));
        var access=new CodingInvocationContext();var receipts=new ClineModelReceiptStore(store);var timer=Executors.newSingleThreadScheduledExecutor();
        try {
            var tasks=new DurableCodingTaskService(store,json,Clock.systemUTC(),access,(owner,ref)->true,receipts,Runnable::run,new ConcurrentTaskScheduler(timer));
            var c=contract(scope);var grants=EnumSet.allOf(CodingTaskAccess.Action.class);
            var lease=access.as(scope,grants,()->{var accepted=tasks.submit(c);return tasks.claim(scope,"task","cline-adapter:test",Duration.ofMinutes(5),accepted.revision());});
            var boundary=json.createObjectNode().put("sdkSessionId","same-sdk-session").put("checkpointOrdinal",1).put("modelOrdinal",0).put("eventOrdinal",0)
                .put("inputSnapshotRef",c.inputSnapshotRef()).put("workspaceRef",c.workspaceRef()).put("contractHash",CodingCanonicalHash.sha256(c));
            boundary.set("messages",json.valueToTree(List.of(Map.of("role","user","content",List.of(Map.of("type","text","text","Original context"))))));
            access.as(scope,grants,()->{tasks.saveSdkCheckpoint(scope,"task",lease,boundary);return null;});
            var controller=new ClineModelCallbackController(access,tasks,receipts,mock(CodingInputSnapshotService.class),mock(CodingValidationPlanService.class),mock(CodingEvidenceCollector.class),json);
            var body=json.createObjectNode().put("taskId","task").put("contractHash",CodingCanonicalHash.sha256(c)).put("fencingToken",lease.fencingToken());
            body.set("scope",json.valueToTree(scope));body.set("contract",json.valueToTree(c));
            var request=json.createObjectNode().put("operationId","model-1").put("managedAttempt",true).put("sdkCheckpointOrdinal",1);
            request.set("messages",json.createArrayNode());request.set("tools",json.createArrayNode());body.set("request",request);
            access.as(scope,grants,()->{
                tasks.bindModelCheckpoint(scope,"task",lease,"model-1",1);
                var admitted=tasks.reserve(scope,"task",lease,tasks.get(scope,"task").revision(),"model-1",
                    store.contentHash(Map.of("operation","model-1")),
                    com.chatchat.agents.runtime.coding.CodingJournal.OperationKind.MODEL,
                    new CodingTaskOutcome.Counters(1,20,0,0,0,0,0,"0"));
                assertThat(admitted.admitted()).isTrue();
                tasks.startIntent(scope,"task",lease,tasks.get(scope,"task").revision(),"model-1","runtime-model:model-1");
                receipts.commit(c,"model-1","runtime-model:model-1",Map.of("text","reviewed",
                    "toolCalls",List.of(),"finishReason","STOP","usage",Map.of("inputTokens",4,"outputTokens",2)));
                controller.model(body);
                return null;
            });
            var charged=access.as(scope,grants,()->tasks.get(scope,"task").usage());
            var fresh=access.as(scope,grants,()->tasks.recoveryFence(scope,"task",lease,tasks.get(scope,"task").revision()));
            body.put("fencingToken",fresh.fencingToken());request.put("receiptReplayExpected",true);
            assertThat(controller.model(body)).containsEntry("runtimeReceiptReplayed",true);
            assertThat(access.as(scope,grants,()->tasks.get(scope,"task").usage())).isEqualTo(charged);
            request.put("sdkCheckpointOrdinal",2);
            assertThatThrownBy(()->controller.model(body)).hasMessageContaining("differs from the restored SDK boundary");
            request.put("sdkCheckpointOrdinal",1).put("operationId","model-2");
            assertThatThrownBy(()->controller.model(body)).hasMessageContaining("dispatch forbidden");
            request.put("receiptReplayExpected", false);
            assertThatThrownBy(()->controller.model(body)).hasMessageContaining("Native Cline model transport is required");
            assertThatThrownBy(()->controller.reserve(body)).hasMessageContaining("Native Cline model transport is required");
            assertThat(access.as(scope,grants,()->tasks.get(scope,"task").usage())).isEqualTo(charged);
            request.put("operationId","model-1");body.put("fencingToken",lease.fencingToken());
            assertThatThrownBy(()->controller.model(body)).hasMessageContaining("lease, or stop state is no longer current");
        }finally{timer.shutdownNow();}
    }
    @Test void retainsToolPairingIdentityWithoutPrivateWorkerPayloads() {
        var controller = new ClineModelCallbackController(null,null,null,null,null,null,new ObjectMapper());
        var event = new ObjectMapper().createObjectNode().put("type","TOOL_STARTED")
            .put("operationId","data-operation").put("toolCallId","call-1")
            .put("prompt","private prompt").put("sql","private query").put("code","private source");
        Map<String,Object> payload = org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller,"workerPayload",event);
        assertThat(payload).containsEntry("operationId","data-operation").containsEntry("toolCallId","call-1")
            .doesNotContainKeys("prompt","sql","code");
    }

    @Test void toolDisclosureRetainsOnlyBoundedNamesAndSchemaFingerprint() {
        var controller = new ClineModelCallbackController(null,null,null,null,null,null,new ObjectMapper());
        var event = new ObjectMapper().createObjectNode().put("type","MODEL_TOOL_DISCLOSURE")
            .put("toolSchemaSha256","a".repeat(64)).put("prompt","private prompt");
        event.putArray("authorizedTools").add("python_execute").add("market_search");
        event.putArray("disclosedTools").add("python_execute");
        event.putObject("tools").put("schema","private description");
        Map<String,Object> payload=org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller,"workerPayload",event);
        assertThat(payload).containsEntry("authorizedTools",List.of("market_search","python_execute"))
            .containsEntry("disclosedTools",List.of("python_execute")).containsEntry("toolSchemaSha256","a".repeat(64))
            .doesNotContainKeys("prompt","tools");
        event.putArray("disclosedTools").add("private injected text");event.put("toolSchemaSha256","not a digest");
        payload=org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller,"workerPayload",event);
        assertThat(payload).doesNotContainKeys("disclosedTools","toolSchemaSha256");
    }

    @Test void retainsOnlyBoundedContextMeasurementsWithoutPromptOrComponentContents() {
        var controller = new ClineModelCallbackController(null,null,null,null,null,null,new ObjectMapper());
        var event = new ObjectMapper().createObjectNode().put("type","MODEL_TIMING")
            .put("contextCodeBytes",400).put("contextReportBytes",200).put("estimatedInputTokens",300)
            .put("softInputTokenBudget",256).put("exceedsSoftBudget",true)
            .put("estimator","UTF8_BYTES_DIV_4_NOT_PROVIDER_USAGE").put("prompt","private prompt")
            .put("contextTaskBytes",-1).put("repeatedContextBytes",321).put("contextSizeBefore",1000)
            .put("contextSizeAfter",500).put("compactionCount",1).put("callbackHeadersMs",245)
            .put("callbackConnectMs",-1).put("contextChangeReason","HISTORY_REPLAY_WITH_NEW_PARTS");
        event.putObject("usage").put("inputTokens",100).put("cacheReadTokens",40).put("cacheWriteTokens",-1);
        event.putObject("components").put("code","private source");
        Map<String,Object> payload = org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller,"workerPayload",event);
        assertThat(payload).containsEntry("contextCodeBytes",400L).containsEntry("contextReportBytes",200L)
            .containsEntry("estimatedInputTokens",300L).containsEntry("exceedsSoftBudget",true)
            .containsEntry("repeatedContextBytes",321L).containsEntry("compactionCount",1L).containsEntry("callbackHeadersMs",245L)
            .doesNotContainKeys("components","prompt","contextTaskBytes","callbackConnectMs");
        assertThat((Map<String,Object>)payload.get("usage")).containsEntry("cacheReadTokens",40L).doesNotContainKey("cacheWriteTokens");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,false,PARTIAL", "true,true,COMPLETED", "false,false,COMPLETED"})
    void nativeCompletionRequiresIndependentBusinessValidation(boolean nativeProfile, boolean businessPassed, String expected) {
        var source=new DriverManagerDataSource("jdbc:h2:mem:native-delivery-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("runtime-evidence-schema.sql")).execute(source);
        var json=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var store=new JdbcRuntimeEvidenceStore(new JdbcTemplate(source),json,new DataSourceTransactionManager(source));
        var scope=new KernelDataScope("tenant","owner",null,null,"run",null,Map.of());
        var access=new CodingInvocationContext();var timer=Executors.newSingleThreadScheduledExecutor();
        try {
            var receipts=new ClineModelReceiptStore(store);
            var tasks=new DurableCodingTaskService(store,json,Clock.systemUTC(),access,(owner,ref)->true,receipts,Runnable::run,new ConcurrentTaskScheduler(timer));
            var contract=contract(scope);
            var lease=access.as(scope,EnumSet.allOf(CodingTaskAccess.Action.class),()->{
                var submitted=tasks.submit(contract);return tasks.claim(scope,"task","cline-adapter:test",Duration.ofSeconds(90),submitted.revision());
            });
            var inputs=mock(CodingInputSnapshotService.class);
            when(inputs.requireAuthorized(any())).thenReturn(new CodingInputSnapshotService.Snapshot("input","file","input.jsonl","a".repeat(64),1,10,"source"));
            var collector=mock(CodingEvidenceCollector.class);
            when(collector.collect(any(),any(),anyString(),nullable(String.class),anyString(),anyList(),any()))
                .thenReturn(new CodingEvidenceCollector.Collected(contract.inputSnapshotRef(),"code","receipt","result","validation","bundle",businessPassed,
                    businessPassed?CodingTaskOutcome.ValidationStatus.PASSED:CodingTaskOutcome.ValidationStatus.INCONCLUSIVE));
            var controller=new ClineModelCallbackController(access,tasks,receipts,inputs,mock(CodingValidationPlanService.class),collector,json);
            controller.setNativeBusinessCompletion(nativeProfile);
            var body=json.createObjectNode();body.set("scope",json.valueToTree(scope));body.put("taskId","task");
            body.put("contractHash",CodingCanonicalHash.sha256(contract));body.put("fencingToken",lease.fencingToken());body.set("contract",json.valueToTree(contract));
            body.set("outcome",json.valueToTree(Map.of("status","completed","operationId","cline-"+"a".repeat(64))));
            assertThat(controller.finish(body).get("status")).isEqualTo(expected);
            assertThat(controller.finish(body).get("status")).isEqualTo(expected);
        }finally{timer.shutdownNow();}
    }

    @Test void sdkCompletionCannotBypassFailedVisualArtifactAdmission() {
        var source=new DriverManagerDataSource("jdbc:h2:mem:visual-finish-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("runtime-evidence-schema.sql")).execute(source);
        var json=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var store=new JdbcRuntimeEvidenceStore(new JdbcTemplate(source),json,new DataSourceTransactionManager(source));
        var scope=new KernelDataScope("tenant","owner",null,null,"run",null,Map.of());
        var access=new CodingInvocationContext();var timer=Executors.newSingleThreadScheduledExecutor();
        try {
            var receipts=new ClineModelReceiptStore(store);
            var tasks=new DurableCodingTaskService(store,json,Clock.systemUTC(),access,(owner,ref)->true,receipts,Runnable::run,new ConcurrentTaskScheduler(timer));
            var value=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(contract(scope));
            value.set("runtimeContext",json.valueToTree(Map.of("schemaVersion","runtime_os.coding.context.v1","consistency","TASK_SNAPSHOT","reportMode","visual")));
            var contract=json.convertValue(value,CodingTaskContract.class);
            var lease=access.as(scope,EnumSet.allOf(CodingTaskAccess.Action.class),()->{
                var submitted=tasks.submit(contract);return tasks.claim(scope,"task","cline-adapter:test",Duration.ofSeconds(90),submitted.revision());
            });
            var inputs=mock(CodingInputSnapshotService.class);
            when(inputs.requireAuthorized(any())).thenReturn(new CodingInputSnapshotService.Snapshot("input","file","input.jsonl","a".repeat(64),1,10,"source"));
            var collector=mock(CodingEvidenceCollector.class);
            when(collector.collect(any(),any(),anyString(),nullable(String.class),anyString(),anyList(),any()))
                .thenReturn(new CodingEvidenceCollector.Collected("input","code","receipt","result","validation","bundle",false,CodingTaskOutcome.ValidationStatus.INCONCLUSIVE));
            when(collector.visualReport(scope,"task","result")).thenReturn(java.util.Optional.of(Map.of("status","FAILED","artifactValidationStatus","FAILED")));
            var controller=new ClineModelCallbackController(access,tasks,receipts,inputs,mock(CodingValidationPlanService.class),collector,json);
            var body=json.createObjectNode();body.set("scope",json.valueToTree(scope));body.put("taskId","task");
            body.put("contractHash",CodingCanonicalHash.sha256(contract));body.put("fencingToken",lease.fencingToken());body.set("contract",json.valueToTree(contract));
            body.set("outcome",json.valueToTree(Map.of("status","completed","operationId","cline-"+"a".repeat(64))));
            assertThatThrownBy(()->controller.finish(body)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class).hasMessageContaining("technical repair before completion");
            assertThat(access.as(scope,EnumSet.of(CodingTaskAccess.Action.READ),()->tasks.get(scope,"task").status())).isEqualTo(CodingTaskOutcome.Status.RUNNING);
        }finally{timer.shutdownNow();}
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false","true,false","false,true"})
    void inputMetadataRequiresFrozenContractAndCurrentLeaseAndExcludesRawFields(boolean previewDeclared,boolean knowledgeProfile) {
        var source = new DriverManagerDataSource("jdbc:h2:mem:input-context-" + UUID.randomUUID()
            + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("runtime-evidence-schema.sql")).execute(source);
        var json = new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var evidence = new JdbcRuntimeEvidenceStore(new JdbcTemplate(source), json, new DataSourceTransactionManager(source));
        var scope = new KernelDataScope("tenant", "owner", null, null, "run", null, Map.of());
        var access = new CodingInvocationContext();
        var timer = Executors.newSingleThreadScheduledExecutor();
        try {
            var receipts = new ClineModelReceiptStore(evidence);
            var tasks = new DurableCodingTaskService(evidence, json, Clock.systemUTC(), access,
                (owner, ref) -> true, receipts, Runnable::run, new ConcurrentTaskScheduler(timer));
            var base = contract(scope);
            String fileId = "c" + "a".repeat(63);
            var tools=new java.util.ArrayList<String>(List.of("artifact_read"));
            if(knowledgeProfile)tools.addAll(com.chatchat.api.runtime.coding.knowledge.CodingKnowledgeService.TOOLS);
            var runtime=new java.util.LinkedHashMap<String,Object>(Map.of("schemaVersion", "runtime_os.coding.context.v1", "consistency", "TASK_SNAPSHOT", "reportMode", "visual", "inputFiles",
                Map.of("schemaVersion", "runtime_os.coding.input.v1", "format", "PARQUET", "delivery", "SHARED_DIRECTORY",
                    "manifestFileId", fileId, "manifestSha256", "a".repeat(64))));
            if(knowledgeProfile)runtime.put("knowledgeExploration",Map.of("schemaVersion","runtime_os.knowledge.v1","agentId","agent"));
            var contract = new CodingTaskContract(CodingProtocol.ANALYSIS_VERSION, base.taskId(), scope,
                base.objective(), base.inputSnapshotRef(), previewDeclared ? List.of(com.chatchat.api.runtime.coding.data.CodingInputObservation.POLICY_REF) : base.metadataRefs(), base.workspaceRef(),
                new CodingTaskContract.Authorization("decision:1", tools, List.of(fileId), List.of(), List.of(),
                    CodingTaskContract.NetworkPolicy.NONE, List.of(), List.of()),
                base.budget(), base.environmentRef(), base.validationPlanRef(), base.outputContract(),
                runtime);
            var lease = access.as(scope, EnumSet.allOf(CodingTaskAccess.Action.class), () -> {
                var accepted = tasks.submit(contract);
                return tasks.claim(scope, "task", "cline-adapter:test", Duration.ofSeconds(90), accepted.revision());
            });
            var inputs = mock(CodingInputSnapshotService.class);
            var snapshot = new CodingInputSnapshotService.Snapshot("runtime-evidence:input", fileId,
                "manifest.json", "a".repeat(64), 2, 10, "source");
            when(inputs.requireAuthorized(any())).thenReturn(snapshot);
            when(inputs.describe(scope, "task", snapshot)).thenReturn(Map.of("fileId", fileId, "format", "PARQUET",
                "inputManifest", Map.of("schemaVersion", "runtime_os.coding.input.v1"), "rows", List.of("private"),
                "hostPath", "/private/data", "schemaJson", "duplicate"));
            var collector=mock(CodingEvidenceCollector.class);
            var controller = new ClineModelCallbackController(access, tasks,
                receipts, inputs, mock(CodingValidationPlanService.class), collector, json);
            var knowledge=mock(com.chatchat.api.runtime.coding.knowledge.CodingKnowledgeService.class);
            String knowledgeRef="runtime-evidence:knowledge:"+"d".repeat(64);
            when(knowledge.authorizedReferences(any())).thenReturn(java.util.Set.of(knowledgeRef));
            controller.setKnowledge(knowledge);
            var body = json.createObjectNode();
            body.set("scope", json.valueToTree(scope)); body.put("taskId", "task");
            body.put("contractHash", CodingCanonicalHash.sha256(contract)); body.put("fencingToken", lease.fencingToken());
            body.set("contract", json.valueToTree(contract));
            when(inputs.observeForCoding(any())).thenReturn(Map.of("complete",false,"samples",List.of("declared-preview")));
            var response=controller.inputContext(body);
            if(previewDeclared) {
                assertThat(response).containsKey("analysisPreview");verify(inputs).observeForCoding(any());
            } else {
                assertThat(response).doesNotContainKey("analysisPreview");verify(inputs,never()).observeForCoding(any());
            }
            assertThat(response).containsEntry("format", "PARQUET")
                .doesNotContainKeys("rows", "hostPath", "schemaJson");
            assertThat(json.valueToTree(response).path("files").get(0).path("virtualPath").asText())
                .isEqualTo("/data/input/"+fileId+"/manifest.json");
            assertThat(json.valueToTree(response).path("fileLayout").path("expectedManifestSha256").asText())
                .isEqualTo("a".repeat(64));
            assertThat(json.valueToTree(response).path("fileLayout").path("manifestRootFields").toString())
                .contains("columns", "parts").doesNotContain("inputManifest", "sha256");
            String resultRef="runtime-evidence:"+"b".repeat(64);
            when(collector.readResultPage(scope,"task",resultRef,0,2)).thenReturn(
                new DatasetHandle.Page(0,List.of(Map.of("report","reviewed")),false));
            when(collector.visualReport(scope,"task",resultRef)).thenReturn(java.util.Optional.of(Map.of(
                "status","PARTIAL","artifactValidationStatus","PASSED","layoutValidationStatus","FAILED",
                "charts",List.of(Map.of("id","rejected","kind","unavailable")))));
            body.put("reference",resultRef);
            var reviewed=controller.readArtifact(body);
            assertThat(reviewed).containsEntry("complete",true)
                .containsEntry("reference",resultRef);
            assertThat(json.valueToTree(reviewed).path("visualReportValidation"))
                .isEqualTo(json.valueToTree(Map.of("status","PARTIAL","validation",Map.of(),
                    "artifactValidationStatus","PASSED","layoutValidationStatus","FAILED","availableChartCount",0,
                    "chartValidationStatus","PARTIAL","presentationDiagnostics",List.of())));
            verify(collector).readResultPage(scope,"task",resultRef,0,2);
            when(collector.readResultPage(scope,"task",resultRef,0,2)).thenReturn(
                new DatasetHandle.Page(0,List.of(Map.of("reportMarkdown","report","evidenceReferences",List.of("shortened-source"))),false));
            var rejectedReview=json.valueToTree(controller.readArtifact(body)).path("reportReferenceValidation");
            assertThat(rejectedReview.path("valid").asBoolean()).isFalse();
            assertThat(rejectedReview.path("authorizedDatasetReferences").get(0).asText()).isEqualTo("source");
            when(collector.readResultPage(scope,"task",resultRef,0,2)).thenReturn(
                new DatasetHandle.Page(0,List.of(Map.of("reportMarkdown","report","evidenceReferences",List.of("source"))),false));
            assertThat(json.valueToTree(controller.readArtifact(body)).path("reportReferenceValidation").path("valid").asBoolean()).isTrue();
            if(knowledgeProfile) {
                when(collector.readResultPage(scope,"task",resultRef,0,2)).thenReturn(new DatasetHandle.Page(0,
                    List.of(Map.of("reportMarkdown","[source]("+knowledgeRef+")","evidenceReferences",List.of(knowledgeRef))),false));
                assertThat(json.valueToTree(controller.readArtifact(body)).path("reportReferenceValidation").path("valid").asBoolean()).isTrue();
                doThrow(new com.chatchat.api.runtime.coding.knowledge.CodingKnowledgeService.ReportReferenceException("Missing inline citation"))
                    .when(knowledge).validateReport(any(),any());
                when(knowledge.citations(any(),any())).thenReturn(List.of(Map.of("evidence_id",knowledgeRef,
                    "title","Official page","source_url","https://example.test/official","retrieved_at","2026-11-07T00:00:00Z",
                    "text","PRIVATE_BODY","source_metadata",Map.of("credential","PRIVATE_SECRET"))));
                var repair=json.valueToTree(controller.readArtifact(body));
                assertThat(repair.path("reportReferenceValidation").path("valid").asBoolean()).isFalse();
                assertThat(repair.path("reportReferenceValidation").path("repairGuidance").asText()).isEqualTo("Missing inline citation");
                assertThat(repair.path("visualReportValidation").path("layoutValidationStatus").asText()).isEqualTo("FAILED");
                var hint=repair.path("reportReferenceValidation").path("citationRepairSources").get(0);
                assertThat(hint.path("evidence_id").asText()).isEqualTo(knowledgeRef);
                assertThat(hint.path("source_url").asText()).isEqualTo("https://example.test/official");
                assertThat(hint.toString()).doesNotContain("PRIVATE_BODY","PRIVATE_SECRET","credential");
                doThrow(new SecurityException("revoked")).when(knowledge).authorizedReferences(any());
                assertThatThrownBy(()->controller.readArtifact(body)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            }
            body.put("fencingToken", lease.fencingToken() + 1);
            assertThatThrownBy(() -> controller.inputContext(body))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            verify(inputs, times(knowledgeProfile?6:3)).requireAuthorized(any());
        } finally { timer.shutdownNow(); }
    }

    @Test void acknowledgedSdkAbortClosesAcceptedCancellationWithoutInventingSandboxProof() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:model-abort-" + UUID.randomUUID()
            + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("runtime-evidence-schema.sql")).execute(source);
        var json = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var evidence = new JdbcRuntimeEvidenceStore(new JdbcTemplate(source), json,
            new DataSourceTransactionManager(source));
        var scope = new KernelDataScope("tenant", "owner", null, null, "run", null, Map.of());
        var access = new CodingInvocationContext();
        var timer = Executors.newSingleThreadScheduledExecutor();
        try {
            var receipts = new ClineModelReceiptStore(evidence);
            var tasks = new DurableCodingTaskService(evidence, json, Clock.systemUTC(), access,
                (owner, ref) -> evidence.find(owner, ref.replace("runtime-evidence:", "")).isPresent(),
                receipts, Runnable::run, new ConcurrentTaskScheduler(timer));
            var contract = contract(scope);
            var lease = access.as(scope, EnumSet.allOf(CodingTaskAccess.Action.class), () -> {
                var accepted = tasks.submit(contract);
                return tasks.claim(scope, "task", "cline-adapter:test", Duration.ofSeconds(90), accepted.revision());
            });
            var received = new CountDownLatch(1);
            var failure = new AtomicReference<CodingAgentSPI.Error>();
            try (var subscription = access.as(scope, EnumSet.of(CodingTaskAccess.Action.READ), () ->
                tasks.subscribe(scope, "task", 0, new CodingAgentSPI.Observer() {
                    public void onEvent(CodingExecutionEvent event) { received.countDown(); }
                    public void onError(CodingAgentSPI.Error error) { failure.set(error); received.countDown(); }
                    public void onClosed() { }
                }))) {
                try { assertThat(received.await(5, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
                assertThat(failure.get()).isNull();
            }
            var reader = access.as(scope, EnumSet.of(CodingTaskAccess.Action.READ), () -> access.subscriptionAccess(scope));
            reader.require(scope, CodingTaskAccess.Action.READ);
            assertThatThrownBy(() -> reader.require(scope, CodingTaskAccess.Action.WORKER))
                .isInstanceOf(CodingContractException.class);
            var other = new KernelDataScope("another-tenant", "owner", null, null, "run", null, Map.of());
            assertThatThrownBy(() -> reader.require(other, CodingTaskAccess.Action.READ))
                .isInstanceOf(CodingContractException.class);
            var controller = new ClineModelCallbackController(access, tasks,
                 receipts, mock(CodingInputSnapshotService.class),
                mock(CodingValidationPlanService.class), mock(CodingEvidenceCollector.class), json);
            var body = json.createObjectNode();
            body.set("scope", json.valueToTree(scope)); body.put("taskId", "task");
            body.put("contractHash", CodingCanonicalHash.sha256(contract));
            body.put("fencingToken", lease.fencingToken()); body.set("contract", json.valueToTree(contract));
            body.set("outcome", json.valueToTree(Map.of("status", "aborted")));
            access.as(scope, EnumSet.allOf(CodingTaskAccess.Action.class), () ->
                tasks.cancel(scope, "task", "user request"));
            assertThat(controller.finish(body).get("status")).isEqualTo("CANCELLED");
            assertThat(controller.finish(body).get("status")).isEqualTo("CANCELLED");
            var stopped = access.as(scope, EnumSet.of(CodingTaskAccess.Action.READ), () -> tasks.get(scope, "task"));
            assertThat(stopped.executionControl().executorStopped()).isTrue();
            assertThat(stopped.executionControl().reconciliationRequired()).isFalse();
        } finally { timer.shutdownNow(); }
    }

    @Test void sdkFailureWithoutStartedOperationBecomesDurableFailedOutcome() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:model-failed-" + UUID.randomUUID()
            + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("runtime-evidence-schema.sql")).execute(source);
        var json = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var evidence = new JdbcRuntimeEvidenceStore(new JdbcTemplate(source), json,
            new DataSourceTransactionManager(source));
        var scope = new KernelDataScope("tenant", "owner", null, null, "run", null, Map.of());
        var input = Map.<String, Object>of("fixture", "authorized");
        evidence.register(new EvidenceRecord(null, "input", scope, "CODING_INPUT_SNAPSHOT", "test",
            evidence.contentHash(input), input, null, System.currentTimeMillis(), Map.of()),
            new EvidenceLineage(null, "input", scope, List.of(), "task", "test", null, Map.of()));
        var access = new CodingInvocationContext();
        var timer = Executors.newSingleThreadScheduledExecutor();
        try {
            var receipts = new ClineModelReceiptStore(evidence);
            var tasks = new DurableCodingTaskService(evidence, json, Clock.systemUTC(), access,
                (owner, ref) -> evidence.find(owner, ref.replace("runtime-evidence:", "")).isPresent(),
                receipts, Runnable::run, new ConcurrentTaskScheduler(timer));
            var contract = contract(scope);
            var lease = access.as(scope, EnumSet.allOf(CodingTaskAccess.Action.class), () -> {
                var accepted = tasks.submit(contract);
                return tasks.claim(scope, "task", "cline-adapter:test", Duration.ofSeconds(90), accepted.revision());
            });
            var controller = new ClineModelCallbackController(access, tasks,
                 receipts, mock(CodingInputSnapshotService.class),
                mock(CodingValidationPlanService.class), mock(CodingEvidenceCollector.class), json);
            var body = json.createObjectNode();
            body.set("scope", json.valueToTree(scope)); body.put("taskId", "task");
            body.put("contractHash", CodingCanonicalHash.sha256(contract));
            body.put("fencingToken", lease.fencingToken()); body.set("contract", json.valueToTree(contract));
            body.set("outcome", json.valueToTree(Map.of("status", "failed")));
            assertThat(controller.finish(body).get("status")).isEqualTo("FAILED");
            assertThat(controller.finish(body).get("status")).isEqualTo("FAILED");
            assertThat(access.as(scope, EnumSet.of(CodingTaskAccess.Action.READ), () ->
                tasks.get(scope, "task").reasonCode())).isEqualTo(CodingErrorCode.EXECUTION_FAILED);
        } finally { timer.shutdownNow(); }
    }

    static CodingTaskContract contract(KernelDataScope scope) {
        return new CodingTaskContract(CodingProtocol.VERSION, "task", scope,
            new CodingTaskContract.Objective("calculate", List.of("report"), List.of("validation:1")),
            "runtime-evidence:input", List.of(), "workspace:1",
            new CodingTaskContract.Authorization("decision:1", List.of(), List.of(), List.of(), List.of(),
                CodingTaskContract.NetworkPolicy.NONE, List.of(), List.of()),
            new CodingTaskContract.Budget("budget:1", Instant.now().plusSeconds(180).truncatedTo(ChronoUnit.MILLIS),
                1, 2048, 0, 0, "1", "USD", 0, 0, 4096), "env:1", "validation:1",
            new CodingTaskContract.OutputContract(CodingTaskContract.ResultFormat.JSON_LINES,
                "schema:1", "schema:2", List.of("rows.jsonl"), List.of("application/x-ndjson"),
                1, 4096, List.of(CodingTaskContract.RequiredEvidence.values())));
    }
}
