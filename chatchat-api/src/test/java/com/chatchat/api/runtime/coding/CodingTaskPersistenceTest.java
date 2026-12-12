package com.chatchat.api.runtime.coding;

import com.chatchat.agents.runtime.coding.*;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.common.runtime.coding.CodingTaskOutcome.*;
import com.chatchat.common.runtime.evidence.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;

import static com.chatchat.common.runtime.coding.CodingErrorCode.*;
import static org.assertj.core.api.Assertions.*;

/** Real JDBC transactions and independent connections. No mocked store, CAS, lock or recovery. */
class CodingTaskPersistenceTest {
    @Test void verifiedNativeModelCompletionUnblocksStudioAfterInterleavedReceipts() {
        service=new DurableCodingTaskService(evidence,json,clock,
            new BoundCodingTaskAccess(()->scope,EnumSet.allOf(CodingTaskAccess.Action.class)),
            (owner,reference)->true,(s,t,o,h,p)->true,workers,new ConcurrentTaskScheduler(timer));
        String task="studio-receipt-order";
        var base=contract(task,10);
        var budget=new CodingTaskContract.Budget("workspace-budget:"+task,
            CodingTaskContract.Budget.USER_MANAGED_DEADLINE,-1,-1,-1,0,"unlimited","USD",0,0,1024*1024);
        var nativeContract=new CodingTaskContract(base.schemaVersion(), base.taskId(), base.scope(),
            base.objective(), base.inputSnapshotRef(), List.of("runtime-coding:native-python-silo:v1","runtime-coding:native-studio:v1"),
            base.workspaceRef(), base.authorization(), budget, base.environmentRef(),base.validationPlanRef(),base.outputContract());
        service.submit(nativeContract);
        var lease=claim(task,"worker");
        service.privateState(scope,task,lease,"native-s3:binding",null,json.valueToTree(Map.of("sessionId","session")));
        var actual=new Counters(1,0,0,0,0,0,0,"0");
        var started=new DurableCodingTaskService.NativeUsage("model",CodingJournal.OperationKind.MODEL,actual,false,false);
        service.recordNativeObservation(scope,task,lease,rev(task),new DurableCodingTaskService.NativeObservation(
            "provider",1,"1","a".repeat(64),"receipt:started","MODEL_REQUEST_STARTED","Model started",Map.of(),started,null,null,null));
        var tools=new Counters(0,0,1,0,0,0,0,"0");
        service.reserve(scope,task,lease,rev(task),"metadata",intent,CodingJournal.OperationKind.TOOL,tools);
        service.startIntent(scope,task,lease,rev(task),"metadata","runtime-workspace:metadata");
        service.reconcileStopped(scope,task,lease,rev(task),"metadata","receipt:metadata");
        assertThat(service.get(scope,task).executionControl().reconciliationRequired()).isTrue();

        var stopped=new DurableCodingTaskService.NativeUsage("model",CodingJournal.OperationKind.MODEL,actual,true,true);
        service.recordNativeObservation(scope,task,lease,rev(task),new DurableCodingTaskService.NativeObservation(
            "provider",2,"2","b".repeat(64),"receipt:stopped","MODEL_REQUEST_COMPLETED","Model stopped",Map.of(),stopped,null,null,null));

        assertThat(service.get(scope,task).executionControl().reconciliationRequired()).isFalse();
        assertThat(service.reserve(scope,task,lease,rev(task),"metadata-next",intent,CodingJournal.OperationKind.TOOL,tools).admitted()).isTrue();
    }
    @Test void largeModelIdentifiersRemainVisibleWithoutSixDigitOrIntegerProjectionLimits(){
        service=new DurableCodingTaskService(evidence,json,clock,
            new BoundCodingTaskAccess(()->scope,EnumSet.allOf(CodingTaskAccess.Action.class)),
            (owner,reference)->true,(s,t,o,h,p)->true,workers,new ConcurrentTaskScheduler(timer));
        var base=contract("large-model-identities",10);var old=base.budget();
        var unlimited=new CodingTaskContract.Budget(old.budgetId(),old.deadlineAt(),-1,-1,-1,-1,"unlimited",old.costCurrency(),-1,old.maxMemoryBytes(),old.maxOutputBytes());
        var contract=new CodingTaskContract(base.schemaVersion(),base.taskId(),base.scope(),base.objective(),base.inputSnapshotRef(),base.metadataRefs(),base.workspaceRef(),
            base.authorization(),unlimited,base.environmentRef(),base.validationPlanRef(),base.outputContract());
        service.submit(contract);var lease=claim(contract.taskId(),"worker");
        for(String id:List.of("model-3000000000","model-1000000")){
            service.reserve(scope,contract.taskId(),lease,rev(contract.taskId()),id,intent,CodingJournal.OperationKind.MODEL,new Counters(1,1,0,0,0,0,0,"0"));
            service.startIntent(scope,contract.taskId(),lease,rev(contract.taskId()),id,"runtime-model:"+id);
            service.reconcileStopped(scope,contract.taskId(),lease,rev(contract.taskId()),id,"proof:"+id);
            service.settle(scope,contract.taskId(),lease,rev(contract.taskId()),id,new Counters(1,1,0,0,0,0,0,"0"),true);
        }
        assertThat(service.startedModelOperations(scope,contract.taskId())).extracting(DurableCodingTaskService.StartedModelOperation::operationId)
            .containsExactly("model-1000000","model-3000000000");
        assertThat(service.get(scope,contract.taskId()).usage().consumed().modelCalls()).isEqualTo(2);
    }
    @Test void tenOwnersWithTheSameTaskIdsAllocateAndRecoverTwentyIndependentVersionRecords() throws Exception {
        var pool=Executors.newFixedThreadPool(10);var start=new CountDownLatch(1);
        var futures=new ArrayList<Future<List<String>>>();
        try {
            for(int user=0;user<10;user++) {
                final String owner="owner-"+user;
                futures.add(pool.submit(()->{
                    start.await();var scoped=scope("tenant",owner,"shared-run");var own=service(evidence,scoped);
                    var directories=new ArrayList<String>();
                    for(int task=0;task<2;task++) {
                        String taskId="sales-"+task;var base=contract(taskId,10);
                        var contract=new CodingTaskContract(base.schemaVersion(),taskId,scoped,base.objective(),base.inputSnapshotRef(),base.metadataRefs(),base.workspaceRef(),
                            base.authorization(),base.budget(),base.environmentRef(),base.validationPlanRef(),base.outputContract());
                        own.submit(contract);var lease=own.claim(scoped,taskId,"worker",Duration.ofSeconds(30),own.get(scoped,taskId).revision());
                        String operation="cline-"+"1".repeat(64);
                        var script=own.allocateScript(scoped,taskId,lease,operation);
                        own.bindScriptHash(scoped,taskId,lease,operation,"a".repeat(64));
                        assertThat(service(store(new JdbcTemplate(dataSource)),scoped).script(scoped,taskId,operation)).isEqualTo(script);
                        var intruder=scope("tenant","intruder","shared-run");
                        assertThatThrownBy(()->own.script(intruder,taskId,operation)).isInstanceOf(RuntimeException.class);
                        directories.add(script.workingDirectory());
                    }
                    return directories;
                }));
            }
            start.countDown();var directories=new HashSet<String>();for(var future:futures)for(String directory:future.get(30,TimeUnit.SECONDS))assertThat(directories.add(directory)).isTrue();
            assertThat(directories).hasSize(20);
        } finally {pool.shutdownNow();pool.awaitTermination(30,TimeUnit.SECONDS);}
    }
    @Test void scriptVersionsAreAtomicImmutableAndRecoverableAcrossIndependentConnections() throws Exception {
        service.submit(contract("script-task",16));var lease=claim("script-task","worker");
        String first="cline-"+"1".repeat(64),second="cline-"+"2".repeat(64);
        var v1=service.allocateScript(scope,"script-task",lease,first);
        var pool=Executors.newFixedThreadPool(10);
        try {
            var futures=new ArrayList<Future<CodingScript>>();
            for(int i=0;i<10;i++)futures.add(pool.submit(()->service(store(new JdbcTemplate(dataSource))).allocateScript(scope,"script-task",lease,second)));
            for(var future:futures)assertThat(future.get()).isEqualTo(service.script(scope,"script-task",second));
        } finally {pool.shutdownNow();}
        var v2=service.script(scope,"script-task",second);
        assertThat(v1.scriptVersion()).isEqualTo(1);assertThat(v2.scriptVersion()).isEqualTo(2);
        assertThat(v1.fileName()).isNotEqualTo(v2.fileName()).endsWith("_v1.py");
        service.bindScriptHash(scope,"script-task",lease,first,"a".repeat(64));
        code(()->service.bindScriptHash(scope,"script-task",lease,first,"b".repeat(64)),TASK_ID_CONFLICT);
        assertThat(service(store(new JdbcTemplate(dataSource))).script(scope,"script-task",first)).isEqualTo(v1);
        assertThat(service.privateState(scope,"script-task","script:"+first).path("codeHash").asText()).isEqualTo("a".repeat(64));
    }
    @Test void repairPolicyIsDurableAndConcurrentUnsettledAttemptsCannotAcquireAnotherReservation() {
        service.submit(contract("feedback-policy",10));var lease=claim("feedback-policy","worker");
        var policy=json.valueToTree(Map.of("maxAutoRepairs",0));
        service.privateState(scope,"feedback-policy",lease,"execution-repair-policy",null,policy);
        var restarted=service(store(new JdbcTemplate(dataSource)));
        assertThat(restarted.privateState(scope,"feedback-policy","execution-repair-policy")).isEqualTo(policy);
        var first=restarted.reserve(scope,"feedback-policy",lease,rev("feedback-policy"),"first",intent,counters(1,"0"));
        assertThat(first.admitted()).isTrue();
        assertThat(restarted.reserve(scope,"feedback-policy",lease,rev("feedback-policy"),"first",intent,counters(1,"0")).admitted()).isTrue();
        code(()->restarted.reserve(scope,"feedback-policy",lease,rev("feedback-policy"),"parallel",intent,counters(1,"0")),EXECUTION_OUTCOME_UNKNOWN);
    }
    @Test void codeSubmissionsAreImmutableHashCheckedAndScopedAcrossServiceRestarts() {
        register("input:fixture");
        String operation="cline-"+"a".repeat(64),source="print(42)";
        var code=new com.chatchat.api.runtime.coding.cline.CodingCodeArtifactStore(evidence);
        String hash=code.commit(contract("task",10),operation,source,null);
        assertThat(code.commit(contract("task",10),operation,source,hash)).isEqualTo(hash);
        var restarted=new com.chatchat.api.runtime.coding.cline.CodingCodeArtifactStore(store(new JdbcTemplate(dataSource)));
        assertThat(restarted.find(scope,"task",operation).orElseThrow()).containsEntry("content",source).containsEntry("sha256",hash);
        assertThat(restarted.find(scope("other","owner","run"),"task",operation)).isEmpty();
        assertThatThrownBy(()->code.commit(contract("task",10),operation,source,"0".repeat(64))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->code.commit(contract("task",10),operation,"different",null)).isInstanceOf(RuntimeException.class);
    }
    @Test void nativeDialogueCanAcceptOverSixtyFourTurnsAndReadTheOriginalHistory() {
        var dialogue = scope("tenant","owner","dialog-"+"b".repeat(64));
        var ledger = service(evidence,dialogue);
        var base = contract("dialogue",0);
        var trials = new ArrayList<CodingTaskContract>();
        for (int turn=0;turn<66;turn++) {
            String id = "native-dialogue-"+turn;
            var context=Map.<String,Object>of("schemaVersion","runtime_os.coding.context.v1","consistency","TASK_SNAPSHOT",
                "model",Map.of("codingEngine","OPENCODE"),CodingRuntimeContext.NATIVE_TASK_KIND,"GENERIC",
                CodingRuntimeContext.NATIVE_DIALOG_OUTPUT_LIMIT,768,CodingRuntimeContext.NATIVE_DIALOG_USER_SHA256,"a".repeat(64));
            var budget=new CodingTaskContract.Budget("native-budget:"+id,base.budget().deadlineAt(),
                1,1000,0,0,"unlimited","USD",-1,1024,1000);
            var next=new CodingTaskContract(base.schemaVersion(),id,dialogue,base.objective(),base.inputSnapshotRef(),
                base.metadataRefs(),base.workspaceRef(),base.authorization(),budget,base.environmentRef(),
                base.validationPlanRef(),base.outputContract(),context);
            trials.add(next);
            evidence.atomicExecutionCheckpoints(dialogue,()->{
                ledger.makeDialogueCapacity(next);
                return ledger.submit(next);
            });
            var cancelled=ledger.cancel(dialogue,id,"Synthetic user stop before dispatch");
            ledger.finishStoppedWithoutExecution(dialogue,id,cancelled.revision());
        }
        var restarted = service(store(new JdbcTemplate(dataSource)),dialogue);
        assertThat(restarted.taskIds(dialogue)).hasSize(66);
        assertThat(restarted.taskOutcomes(dialogue)).hasSizeLessThan(64);
        var first=trials.get(0);
        assertThat(restarted.contract(dialogue,first.taskId())).isEqualTo(first);
        assertThat(restarted.submit(first).status()).isEqualTo(Status.CANCELLED);
        assertThat(restarted.events(dialogue,first.taskId(),0,10)).hasSize(3);
        assertThat(restarted.cancel(dialogue,first.taskId(),"Idempotent historical stop").status()).isEqualTo(Status.CANCELLED);
        var intruder=scope("tenant","another-user",dialogue.runId());
        assertThatThrownBy(()->service(evidence,intruder).get(intruder,first.taskId()))
            .isInstanceOf(CodingContractException.class);
    }

    @TempDir Path disk;
    DriverManagerDataSource dataSource;
    JdbcTemplate postgresSetup;
    String postgresSchema;
    JdbcTemplate jdbc;
    JdbcRuntimeEvidenceStore evidence;
    DurableCodingTaskService service;
    ExecutorService workers;
    ScheduledExecutorService timer;
    final MutableClock clock=new MutableClock();
    final KernelDataScope scope=scope("tenant","owner","run");
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    final String intent="a".repeat(64);

    @BeforeEach void setup() {
        workers=Executors.newFixedThreadPool(8); timer=Executors.newSingleThreadScheduledExecutor();
        String postgres = System.getenv("RUNTIME_CODING_TEST_POSTGRES_URL");
        if (postgres == null || postgres.isBlank()) {
            connect("jdbc:h2:mem:coding-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=10000",true);
            return;
        }
        String user = System.getenv("RUNTIME_CODING_TEST_POSTGRES_USER");
        String password = System.getenv("RUNTIME_CODING_TEST_POSTGRES_PASSWORD");
        postgresSetup = new JdbcTemplate(new DriverManagerDataSource(postgres,user,password));
        postgresSchema = "coding_acceptance_"+UUID.randomUUID().toString().replace("-","");
        postgresSetup.execute("create schema "+postgresSchema);
        dataSource = new DriverManagerDataSource(postgres+(postgres.contains("?")?"&":"?")+"currentSchema="+postgresSchema,user,password);
        var migration = new org.springframework.core.io.FileSystemResource(
            "../database/migration/postgresql/V20261009_05__runtime_evidence_revision_gate.sql");
        new ResourceDatabasePopulator(migration).execute(dataSource);
        initializeStore();
    }
    @AfterEach void shutdown() {
        timer.shutdownNow();
        workers.shutdownNow();
        if (postgresSetup!=null && postgresSchema!=null)
            postgresSetup.execute("drop schema if exists "+postgresSchema+" cascade");
    }
    void connect(String url,boolean create) {
        dataSource=new DriverManagerDataSource(url,"sa","");
        if(create)new ResourceDatabasePopulator(new ClassPathResource("runtime-evidence-schema.sql")).execute(dataSource);
        initializeStore();
    }
    private void initializeStore() {
        jdbc=new JdbcTemplate(dataSource); evidence=store(jdbc); service=service(evidence);
    }
    JdbcRuntimeEvidenceStore store(JdbcTemplate template) {
        return new JdbcRuntimeEvidenceStore(template,json,new DataSourceTransactionManager(dataSource));
    }
    DurableCodingTaskService service(JdbcRuntimeEvidenceStore database) {
        return service(database,scope);
    }
    DurableCodingTaskService service(JdbcRuntimeEvidenceStore database,KernelDataScope ownerScope) {
        return new DurableCodingTaskService(database,json,clock,
            new BoundCodingTaskAccess(()->ownerScope,EnumSet.allOf(CodingTaskAccess.Action.class)),
            (owner,reference)->database.find(owner,reference).isPresent(),null,workers,new ConcurrentTaskScheduler(timer));
    }
    static KernelDataScope scope(String tenant,String user,String run) {
        return new KernelDataScope(tenant,user,"trace",null,run,null,Map.of());
    }
    CodingTaskContract contract(String id,long executions) {
        return new CodingTaskContract(CodingProtocol.VERSION,id,scope,
            new CodingTaskContract.Objective("Verify authorized financial fixture",List.of("result.jsonl"),List.of("criteria:fixed")),
            "input:fixture",List.of(),"workspace:"+id,
            new CodingTaskContract.Authorization("decision:fixture",List.of("python.run"),List.of("input:fixture"),List.of("input:fixture"),
                List.of("output:"+id),CodingTaskContract.NetworkPolicy.NONE,List.of(),List.of(CodingTaskContract.SideEffect.CODE_EXECUTION)),
            new CodingTaskContract.Budget("shared-budget",Instant.parse("2026-10-15T01:00:00Z"),10,1000,100,executions,"10","USD",1000,1024,1000),
            "environment:fixture","validation:fixture",
            new CodingTaskContract.OutputContract(CodingTaskContract.ResultFormat.JSON_LINES,"schema:result","schema:validation",List.of("result.jsonl"),
                List.of("application/x-ndjson"),100,1000,List.of(CodingTaskContract.RequiredEvidence.values())));
    }
    Counters counters(long executions,String cost) { return new Counters(0,0,0,executions,0,0,0,cost); }
    long rev(String id) { return service.get(scope,id).revision(); }
    CodingJournal.Lease claim(String id,String owner) { return service.claim(scope,id,owner,Duration.ofSeconds(10),rev(id)); }
    void register(String reference) {
        Map<String,Object> payload=Map.of("fixture",reference,"source","deterministic test data; no Sandbox execution");
        var record=new EvidenceRecord(null,reference,scope,"TEST_FIXTURE","a2-contract-test",evidence.contentHash(payload),payload,null,clock.millis(),Map.of());
        evidence.register(record,new EvidenceLineage(null,reference,scope,List.of(),"test","fixture",null,Map.of()));
    }
    CodingTaskOutcome proposal(String id) {
        for(String ref:List.of("input:fixture","code:fixture","receipt:fixture","result:fixture","checks:fixture","bundle:fixture"))register(ref);
        var old=service.get(scope,id); Instant at=clock.instant();
        return new CodingTaskOutcome(old.schemaVersion(),id,scope,old.contractSha256(),Status.COMPLETED,old.revision()+1,old.lastEventSequence()+1,
            old.createdAt(),at,old.startedAt(),at,false,null,"Fixture-only task complete",List.of(),old.inputSnapshotRef(),
            "code:fixture","receipt:fixture","result:fixture","checks:fixture","bundle:fixture",ValidationStatus.FAILED,
            old.reproducibility(),old.usage(),new ExecutionControl(null,null,true,false),null,null,Map.of());
    }

    @Test void acceptedSnapshotAndEventAreCommittedBeforeSubmitReturnsAndDuplicatesAreIdempotent() throws Exception {
        var contract=contract("task",10); var accepted=service.submit(contract);
        assertThat(accepted.status()).isEqualTo(Status.CREATED);
        var concurrent=parallel(12,()->service(evidence).submit(contract));
        assertThat(concurrent).allSatisfy(value->assertThat(value).isEqualTo(accepted));
        assertThat(service.events(scope,"task",0,20)).hasSize(1);
        assertThat(jdbc.queryForObject("select count(*) from runtime_evidence_entry where entry_kind='EXEC_CHECKPOINT'",Integer.class)).isEqualTo(1);
        assertThat(service(store(new JdbcTemplate(dataSource))).get(scope,"task")).isEqualTo(accepted);
    }

    com.fasterxml.jackson.databind.node.ObjectNode sdkBoundary(String id,long ordinal) {
        var c=service.contract(scope,id);
        var value=json.createObjectNode();value.put("sdkSessionId","private-sdk-session");
        value.put("checkpointOrdinal",ordinal);value.put("modelOrdinal",0);value.put("eventOrdinal",0);
        value.put("inputSnapshotRef",c.inputSnapshotRef());value.put("workspaceRef",c.workspaceRef());
        value.put("contractHash",CodingCanonicalHash.sha256(c));
        value.set("messages",json.valueToTree(List.of(Map.of("role","user","content",List.of(Map.of("type","text","text","Continue analysis"))))));
        return value;
    }

    @Test void sdkBoundarySurvivesJavaRecreationAndRejectsConflictingConcurrentOrStaleRecovery() throws Exception {
        service.submit(contract("sdk",10));var lease=claim("sdk","worker");var boundary=sdkBoundary("sdk",1);
        parallel(8,()->{service.saveSdkCheckpoint(scope,"sdk",lease,boundary);return true;});
        var restarted=service(store(new JdbcTemplate(dataSource)));
        assertThat(restarted.sdkCheckpoint(scope,"sdk").path("messages").size()).isEqualTo(1);
        assertThat(restarted.get(scope,"sdk").usage().consumed().modelCalls()).isZero();
        var changed=boundary.deepCopy();changed.put("eventOrdinal",1);
        code(()->restarted.saveSdkCheckpoint(scope,"sdk",lease,changed),TASK_ID_CONFLICT);
        clock.advance(Duration.ofSeconds(11));var successor=restarted.claim(scope,"sdk","new-worker",Duration.ofSeconds(10),rev("sdk"));
        code(()->restarted.saveSdkCheckpoint(scope,"sdk",lease,sdkBoundary("sdk",2)),INVALID_STATE_TRANSITION);
        restarted.cancel(scope,"sdk","User cancelled during restoration");
        assertThatThrownBy(()->restarted.saveSdkCheckpoint(scope,"sdk",successor,sdkBoundary("sdk",2))).isInstanceOf(CodingContractException.class);
    }

    @Test void versionedAnalysisRetainsTwoReviewedReportsWithoutLosingItsBoundariesOrLegacyLimits() {
        var base=contract("reviewed-files",10);var a=base.authorization();String file="c"+"a".repeat(63);
        var authorization=new CodingTaskContract.Authorization(a.decisionRef(),a.allowedTools(),List.of("input:fixture",file),
            a.readablePathRefs(),a.writablePathRefs(),a.networkPolicy(),a.networkAllowlist(),a.allowedSideEffects());
        var configured=new CodingTaskContract(CodingProtocol.ANALYSIS_VERSION,base.taskId(),base.scope(),base.objective(),
            base.inputSnapshotRef(),base.metadataRefs(),base.workspaceRef(),authorization,base.budget(),base.environmentRef(),
            base.validationPlanRef(),base.outputContract(),Map.of("schemaVersion","runtime_os.coding.context.v1","consistency","TASK_SNAPSHOT",
                "inputFiles",Map.of("schemaVersion",CodingInputManifest.VERSION,"format","PARQUET","delivery","SHARED_DIRECTORY",
                    "manifestFileId",file,"manifestSha256","b".repeat(64))));
        service.submit(configured);var lease=claim(base.taskId(),"worker");var first=sdkBoundary(base.taskId(),1);
        var messages=(com.fasterxml.jackson.databind.node.ArrayNode)first.path("messages");
        ((com.fasterxml.jackson.databind.node.ObjectNode)messages.get(0).path("content").get(0)).put("text","Field metadata ".repeat(8000));
        var report=Map.of("rows",List.of(Map.of("reportMarkdown","Computed report ".repeat(7000))));
        messages.add(json.valueToTree(Map.of("role","assistant","content",List.of(Map.of("type","tool-call","toolCallId","python-1","toolName","python_execute","input",Map.of("source","calculate()"))))));
        messages.add(json.valueToTree(Map.of("role","tool","content",List.of(Map.of("type","tool-result","toolCallId","python-1","output",report)))));
        assertThat(first.toString().length()).isLessThan(262144);service.saveSdkCheckpoint(scope,base.taskId(),lease,first);
        var reviewed=first.deepCopy();reviewed.put("checkpointOrdinal",2);var repairedMessages=(com.fasterxml.jackson.databind.node.ArrayNode)reviewed.path("messages");
        repairedMessages.add(json.valueToTree(Map.of("role","assistant","content",List.of(Map.of("type","tool-call","toolCallId","python-2","toolName","python_execute","input",Map.of("repair","exact edit"))))));
        repairedMessages.add(json.valueToTree(Map.of("role","tool","content",List.of(Map.of("type","tool-result","toolCallId","python-2","output",report)))));
        assertThat(reviewed.toString().length()).isGreaterThan(262144);service.saveSdkCheckpoint(scope,base.taskId(),lease,reviewed);
        var restarted=service(store(new JdbcTemplate(dataSource)));
        assertThat(restarted.sdkCheckpoint(scope,base.taskId()).path("messages")).isEqualTo(reviewed.path("messages"));
        var wrongScope=reviewed.deepCopy();wrongScope.put("workspaceRef","workspace:other");
        code(()->service.saveSdkCheckpoint(scope,base.taskId(),lease,wrongScope),CONTRACT_INVALID);
        var excessive=reviewed.deepCopy();((com.fasterxml.jackson.databind.node.ObjectNode)excessive.path("messages").get(0).path("content").get(0)).put("text","x".repeat(750001));
        code(()->service.saveSdkCheckpoint(scope,base.taskId(),lease,excessive),CONTRACT_INVALID);
        service.submit(contract("legacy",10));var legacyLease=claim("legacy","worker");var legacy=sdkBoundary("legacy",1);legacy.set("messages",reviewed.path("messages"));
        code(()->service.saveSdkCheckpoint(scope,"legacy",legacyLease,legacy),CONTRACT_INVALID);
        assertThat(service.sdkCheckpoint(scope,base.taskId()).path("checkpointOrdinal").asInt()).isEqualTo(2);
    }

    @Test void sdkBoundaryCannotReplayWorkBeyondCheckpointOrRestoreUnpairedCalls() {
        service.submit(contract("sdk",10));var lease=claim("sdk","worker");var boundary=sdkBoundary("sdk",1);
        var broken=boundary.deepCopy();((com.fasterxml.jackson.databind.node.ArrayNode)broken.path("messages").get(0).path("content"))
            .addObject().put("type","tool-call").put("toolCallId","pending");
        code(()->service.saveSdkCheckpoint(scope,"sdk",lease,broken),EXECUTION_OUTCOME_UNKNOWN);
        service.saveSdkCheckpoint(scope,"sdk",lease,boundary);
        var reserved=service.reserve(scope,"sdk",lease,rev("sdk"),"unknown",intent,counters(1,"0"));
        service.startIntent(scope,"sdk",lease,reserved.outcome().revision(),"unknown","sandbox:unknown");
        assertThat(service.sdkCheckpoint(scope,"sdk")).isNull();
        code(()->service.saveSdkCheckpoint(scope,"sdk",lease,sdkBoundary("sdk",2)),EXECUTION_OUTCOME_UNKNOWN);
    }

    @Test void onlyBoundStoppedModelReceiptCanBridgeTheExactPersistedSdkBoundary() {
        service=new DurableCodingTaskService(evidence,json,clock,
            new BoundCodingTaskAccess(()->scope,EnumSet.allOf(CodingTaskAccess.Action.class)),
            (owner,reference)->true,(s,t,o,h,p)->true,workers,new ConcurrentTaskScheduler(timer));
        service.submit(contract("sdk",10));var lease=claim("sdk","worker");
        service.saveSdkCheckpoint(scope,"sdk",lease,sdkBoundary("sdk",1));
        service.bindModelCheckpoint(scope,"sdk",lease,"model-1",1);
        var reserved=service.reserve(scope,"sdk",lease,rev("sdk"),"model-1",intent,CodingJournal.OperationKind.MODEL,
            new Counters(1,100,0,0,0,0,0,"1"));
        service.startIntent(scope,"sdk",lease,reserved.outcome().revision(),"model-1","runtime-model:model-1");
        assertThat(service.sdkCheckpointForModelReceipt(scope,"sdk",Set.of("model-1"))).isNull();
        service.reconcileStopped(scope,"sdk",lease,rev("sdk"),"model-1","proof:model-1");
        service.settle(scope,"sdk",lease,rev("sdk"),"model-1",new Counters(1,40,0,0,0,0,0,"0"),false);
        var original=service.get(scope,"sdk");
        var restarted=service(store(new JdbcTemplate(dataSource)));
        assertThat(restarted.sdkCheckpoint(scope,"sdk")).isNull();
        assertThat(restarted.sdkCheckpointForModelReceipt(scope,"sdk",Set.of())).isNull();
        var restored=restarted.sdkCheckpointForModelReceipt(scope,"sdk",Set.of("model-1"));
        assertThat(restored.path("sdkSessionId").asText()).isEqualTo("private-sdk-session");
        assertThat(restored.path("modelOrdinal").asInt()).isZero();
        assertThat(restored.path("receiptReplayOperationId").asText()).isEqualTo("model-1");
        assertThat(restarted.modelCheckpointMatches(scope,"sdk","model-1",1)).isTrue();
        assertThat(restarted.modelCheckpointMatches(scope,"sdk","model-1",2)).isFalse();
        assertThat(restarted.get(scope,"sdk")).isEqualTo(original);
        var next=restarted.recoveryFence(scope,"sdk",lease,original.revision());
        assertThat(next.fencingToken()).isGreaterThan(lease.fencingToken());
        code(()->restarted.bindModelCheckpoint(scope,"sdk",lease,"model-1",1),INVALID_STATE_TRANSITION);
        assertThat(restarted.get(scope,"sdk").usage()).isEqualTo(original.usage());
    }

    @Test void latestCodeExecutionAndEarlyHistorySurviveDetailedProgress() {
        service.submit(contract("task", 10));
        var lease = claim("task", "worker");
        for (String id : List.of("z-earlier", "a-later")) {
            service.reserve(scope, "task", lease, rev("task"), id, intent, counters(1, "1"));
            service.startIntent(scope, "task", lease, rev("task"), id, "execution:" + id);
        }
        for (int sequence = 1; sequence <= 130; sequence++)
            service.recordWorkerProgress(scope, "task", lease, rev("task"), sequence,
                "TOOL_STARTED", null, intent);
        var restarted = service(store(new JdbcTemplate(dataSource)));
        assertThat(restarted.startedCodeOperations(scope, "task")).containsExactly("z-earlier", "a-later");
        assertThat(restarted.events(scope,"task",0,10)).hasSize(10);
    }

    @Test void nativeObservationLedgerPagesBeyondTheFormerHotLimitAfterRestart() {
        String task = "native-operations";
        var base = contract(task,10);
        var old = base.budget();
        var budget = new CodingTaskContract.Budget(old.budgetId(),old.deadlineAt(),
            -1,-1,-1,-1,"unlimited",old.costCurrency(),-1,old.maxMemoryBytes(),old.maxOutputBytes());
        var nativeContract = new CodingTaskContract(base.schemaVersion(),task,scope,base.objective(),
            base.inputSnapshotRef(),List.of("runtime-coding:native-python-silo:v1"),base.workspaceRef(),
            base.authorization(),budget,base.environmentRef(),base.validationPlanRef(),base.outputContract());
        service.submit(nativeContract);
        var lease = claim(task,"native-worker");
        register("receipt:fixture");
        var current = service.get(scope,task);
        String telemetryText = "a".repeat(900_000);
        DurableCodingTaskService.NativeObservation last = null;
        for (int sequence=1;sequence<=8200;sequence++) {
            var telemetry = sequence<=75 ? json.createObjectNode()
                .put("number",sequence).put("text",telemetryText) : null;
            last = new DurableCodingTaskService.NativeObservation("core",sequence,Integer.toString(sequence),
                intent,"receipt:fixture","TOOL_FINISHED","Synthetic observation",Map.of(),null,
                telemetry==null?null:"execution",telemetry==null?null:Integer.toString(sequence),telemetry);
            if (sequence == 511) {
                var previous = current;
                var interrupted = last;
                assertThatThrownBy(()->evidence.atomicExecutionCheckpoints(scope,()->{
                    service.recordNativeObservation(scope,task,lease,previous.revision(),interrupted);
                    throw new IllegalStateException("Test interruption before checkpoint commit");
                })).hasMessage("Test interruption before checkpoint commit");
                assertThat(service.get(scope,task)).isEqualTo(previous);
            }
            current = service.recordNativeObservation(scope,task,lease,current.revision(),last);
        }
        var restarted = service(store(new JdbcTemplate(dataSource)));
        assertThat(restarted.recordNativeObservation(scope,task,lease,0,last)).isEqualTo(current);
        long cursor = 0;
        int received = 0;
        for (var page = restarted.events(scope,task,cursor,256); !page.isEmpty();
                page = restarted.events(scope,task,cursor,256)) {
            for (var event:page) assertThat(event.sequence()).isEqualTo(++cursor);
            received += page.size();
        }
        assertThat(received).isEqualTo(8202);
        assertThat(cursor).isEqualTo(current.lastEventSequence());
        var receipts = restarted.nativeTelemetry(scope,task,"execution");
        assertThat(receipts).hasSize(75);
        assertThat(receipts.stream().mapToLong(receipt->receipt.path("text").asText().length()).sum())
            .isGreaterThan(64L*1024*1024);
        assertThat(receipts).allSatisfy(receipt->assertThat(receipt.path("text").asText()).isEqualTo(telemetryText));
        for (var other : List.of(scope("tenant","other",scope.runId()),scope("other","owner",scope.runId()))) {
            var outsider=service(store(new JdbcTemplate(dataSource)),other);
            code(()->outsider.events(other,task,0,1), NOT_FOUND);
            code(()->outsider.nativeTelemetry(other,task,"execution"), NOT_FOUND);
        }
    }

    @Test void workerProgressSurvivesReconnectWithoutGrantingExecutionAuthority() throws Exception {
        service.submit(contract("task", 10));
        var lease = claim("task", "worker");
        long cursor = service.get(scope, "task").lastEventSequence();
        var observed = service.recordWorkerProgress(scope, "task", lease, rev("task"), 1,
            "TOOL_STARTED", null, intent);
        var restarted = service(store(new JdbcTemplate(dataSource)));
        assertThat(restarted.recordWorkerProgress(scope, "task", lease, 0, 1,
            "TOOL_STARTED", null, intent)).isEqualTo(observed);
        code(() -> restarted.recordWorkerProgress(scope, "task", lease, rev("task"), 1,
            "TOOL_STARTED", null, "b".repeat(64)), TASK_ID_CONFLICT);
        code(() -> restarted.recordWorkerProgress(scope, "task", lease, rev("task"), 2,
            "TOOL_FINISHED", "unregistered", intent), NOT_FOUND);
        var received = new CopyOnWriteArrayList<CodingExecutionEvent>();
        var latch = new CountDownLatch(1);
        try (var subscription = restarted.subscribe(scope, "task", cursor, new CodingAgentSPI.Observer() {
            public void onEvent(CodingExecutionEvent event) { received.add(event); latch.countDown(); }
            public void onError(CodingAgentSPI.Error error) { fail(error.message()); }
            public void onClosed() { }
        })) {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(received).hasSize(1);
        assertThat(received.get(0).summary()).isEqualTo("Worker observation: TOOL_STARTED");
        assertThat(restarted.hasStartedOperations(scope, "task")).isFalse();
        assertThat(restarted.get(scope, "task").usage().consumed().codeExecutions()).isZero();
        clock.advance(Duration.ofSeconds(11));
        var takeover = restarted.claim(scope, "task", "new-worker", Duration.ofSeconds(10), rev("task"));
        code(() -> restarted.recordWorkerProgress(scope, "task", lease, rev("task"), 2,
            "TOOL_STARTED", null, intent), INVALID_STATE_TRANSITION);
        assertThat(takeover.fencingToken()).isGreaterThan(lease.fencingToken());
    }

    @Test void skillAvailabilityAndContentReadsRemainDistinctNonAuthoritativeObservations() {
        service.submit(contract("task",10));var lease=claim("task","worker");
        service.recordWorkerProgress(scope,"task",lease,rev("task"),1,"SKILLS_AVAILABLE",null,intent,
            Map.of("type","SKILLS_AVAILABLE","stage","CONTEXT_READY"));
        var restarted=service(store(new JdbcTemplate(dataSource)));
        restarted.recordWorkerProgress(scope,"task",lease,rev("task"),2,"SKILLS_LOADED",null,"b".repeat(64),
            Map.of("type","SKILLS_LOADED","stage","CODING","skillId","method"));
        assertThat(restarted.events(scope,"task",0,16).toString()).contains("SKILLS_AVAILABLE","SKILLS_LOADED");
        assertThat(restarted.hasStartedOperations(scope,"task")).isFalse();
        assertThat(restarted.get(scope,"task").usage().consumed().modelCalls()).isZero();
    }

    @Test void structuredWorkerTelemetrySurvivesRestartAndDuplicateDelivery() {
        service.submit(contract("task",10));var lease=claim("task","worker");
        var payload=Map.<String,Object>of("type","CODE_READY","stage","CODE_READY","codeSha256",intent,
            "proposedOperationId","cline-"+"a".repeat(64));
        var saved=service.recordWorkerProgress(scope,"task",lease,rev("task"),1,"CODE_READY",null,intent,payload);
        var restarted=service(store(new JdbcTemplate(dataSource)));
        assertThat(restarted.events(scope,"task",0,256).get(2).payload()).containsAllEntriesOf(payload)
            .containsEntry("attemptId","task:fence-1").containsEntry("source","CODING_WORKER");
        assertThat(restarted.recordWorkerProgress(scope,"task",lease,0,1,"CODE_READY",null,intent,payload)).isEqualTo(saved);
        assertThat(restarted.get(scope,"task").status()).isEqualTo(Status.RUNNING);
        assertThat(restarted.startedCodeOperations(scope,"task")).isEmpty();
    }

    @Test void sameIdWithDifferentContractOrSharedBudgetLimitsIsRejected() {
        var first=contract("task",10); service.submit(first);
        var changed=new CodingTaskContract(first.schemaVersion(),first.taskId(),first.scope(),first.objective(),"input:other",first.metadataRefs(),
            first.workspaceRef(),first.authorization(),first.budget(),first.environmentRef(),first.validationPlanRef(),first.outputContract());
        code(()->service.submit(changed),TASK_ID_CONFLICT);
        code(()->service.submit(contract("another-task",11)),TASK_ID_CONFLICT);
    }

    @Test void independentDatabaseConnectionsCompeteForOneOwner() throws Exception {
        service.submit(contract("task",10));
        AtomicInteger owners=new AtomicInteger();
        parallel(12,()->{
            try { service(store(new JdbcTemplate(dataSource))).claim(scope,"task",UUID.randomUUID().toString(),Duration.ofSeconds(10),0); owners.incrementAndGet(); }
            catch(CodingContractException denied){assertThat(denied.error().code()).isEqualTo(INVALID_STATE_TRANSITION);}
            return true;
        });
        assertThat(owners).hasValue(1); assertThat(service.ownership(scope,"task").fencingToken()).isEqualTo(1);
        assertThat(service.events(scope,"task",0,20)).hasSize(2);
    }

    @Test void expiredLeaseAndOldFencingCannotReserveStartOrPublish() {
        service.submit(contract("task",10)); var old=claim("task","old");
        service.reserve(scope,"task",old,rev("task"),"op",intent,counters(1,"1"));
        clock.advance(Duration.ofSeconds(11));
        code(()->service.reserve(scope,"task",old,rev("task"),"other",intent,counters(1,"1")),INVALID_STATE_TRANSITION);
        var next=claim("task","next"); assertThat(next.fencingToken()).isEqualTo(2);
        code(()->service.startIntent(scope,"task",old,rev("task"),"op","execution:fixture"),INVALID_STATE_TRANSITION);
        var proposal=proposal("task");
        code(()->service.commitOutcome(scope,"task",old,rev("task"),proposal),INVALID_STATE_TRANSITION);
        assertThat(service.get(scope,"task").usage().reserved().costAmount()).isEqualTo("1");
    }

    @Test void takeoverPreservesUnknownExecutionAndDoesNotFabricateStopOrReplay() {
        service.submit(contract("task",10)); var old=claim("task","old");
        service.reserve(scope,"task",old,rev("task"),"op",intent,counters(1,"1"));
        service.startIntent(scope,"task",old,rev("task"),"op","execution:unknown");
        assertThat(service.hasStartedOperations(scope,"task")).isTrue();
        assertThat(service.contract(scope,"task")).isEqualTo(contract("task",10));
        clock.advance(Duration.ofSeconds(11)); var next=claim("task","next");
        var state=service.resume(scope,"task");
        assertThat(state.executionControl().reconciliationRequired()).isTrue();
        assertThat(state.executionControl().executorStopped()).isFalse();
        code(()->service.reserve(scope,"task",next,rev("task"),"new-op",intent,counters(1,"1")),EXECUTION_OUTCOME_UNKNOWN);
        code(()->service.startIntent(scope,"task",next,rev("task"),"op","execution:unknown"),EXECUTION_OUTCOME_UNKNOWN);
        code(()->service.reconcileStopped(scope,"task",next,rev("task"),"op","model-claims-stopped"),EXECUTION_OUTCOME_UNKNOWN);
        service.cancel(scope,"task","stop requested");
        code(()->service.finishStoppedWithoutExecution(scope,"task",rev("task")),EXECUTION_OUTCOME_UNKNOWN);
        code(()->service.finishStoppedAfterReconciliation(scope,"task",next,rev("task")),EXECUTION_OUTCOME_UNKNOWN);
        assertThat(service.get(scope,"task").status()).isEqualTo(Status.RUNNING);
    }

    @Test void cancelBeforeDispatchHasDurableNoStartProofAndCannotBeCompleted() {
        service.submit(contract("task",10)); var lease=claim("task","worker"); var proposal=proposal("task");
        service.cancel(scope,"task","requested by owner");
        assertThat(service.commitOutcome(scope,"task",lease,rev("task"),proposal).status()).isEqualTo(Status.RUNNING);
        assertThat(service.get(scope,"task").executionControl().executorStopped()).isFalse();
        var terminal=service.finishStoppedWithoutExecution(scope,"task",rev("task"));
        assertThat(terminal.status()).isEqualTo(Status.CANCELLED);
        assertThat(terminal.executionControl().executorStopped()).isTrue();
        assertThat(service.resume(scope,"task")).isEqualTo(terminal);
    }

    @Test void cancellationAndCompletionSerializeOnTheSameDatabaseTransaction() throws Exception {
        service.submit(contract("task",10)); var lease=claim("task","worker"); var proposed=proposal("task"); long revision=rev("task");
        CountDownLatch go=new CountDownLatch(1);
        Future<?> cancelling=workers.submit(()->{await(go);service.cancel(scope,"task","race");});
        Future<?> completing=workers.submit(()->{
            await(go);
            try { service.commitOutcome(scope,"task",lease,revision,proposed); }
            catch(CodingContractException conflict){assertThat(conflict.error().code()).isEqualTo(INVALID_STATE_TRANSITION);}
        });
        go.countDown(); cancelling.get(10,TimeUnit.SECONDS); completing.get(10,TimeUnit.SECONDS);
        var result=service.get(scope,"task");
        if(result.cancellationRequested())assertThat(result.status()).isNotEqualTo(Status.COMPLETED);
        else assertThat(result.status()).isEqualTo(Status.COMPLETED);
        assertEventsMatchSnapshot("task");
    }

    @Test void concurrentReservationsAcrossTasksCannotOverspendOneSharedBudget() throws Exception {
        for(int index=0;index<6;index++){String id="task-"+index;service.submit(contract(id,2));claim(id,"worker");}
        AtomicInteger ids=new AtomicInteger();
        var results=parallel(6,()->{
            String id="task-"+ids.getAndIncrement();
            return service(store(new JdbcTemplate(dataSource))).reserve(scope,id,service.ownership(scope,id),rev(id),"op",intent,counters(1,"0")).admitted();
        });
        assertThat(results.stream().filter(Boolean::booleanValue).count()).isEqualTo(2);
        assertThat(service.budgetUsage(scope,"shared-budget").codeExecutions()).isEqualTo(2);
        for(int index=0;index<6;index++)assertEventsMatchSnapshot("task-"+index);
    }

    @Test void unknownCostRetainsResidualReservationAndRepeatedSettlementIsIdempotent() {
        service.submit(contract("task",10)); var lease=claim("task","worker");
        service.reserve(scope,"task",lease,rev("task"),"op",intent,counters(1,"2"));
        service.startIntent(scope,"task",lease,rev("task"),"op","execution:unknown");
        var unknown=service.settle(scope,"task",lease,rev("task"),"op",counters(1,"0.5"),false);
        assertThat(unknown.usage().consumed().costAmount()).isEqualTo("0.5");
        assertThat(unknown.usage().reserved().costAmount()).isEqualTo("1.5");
        assertThat(unknown.usage().meteringComplete()).isFalse();
        assertThat(service.settle(scope,"task",lease,0,"op",counters(1,"0.5"),false)).isEqualTo(unknown);
        var known=service.settle(scope,"task",lease,rev("task"),"op",counters(1,"0.75"),true);
        assertThat(known.usage().reserved().costAmount()).isEqualTo("0");
        assertThat(known.usage().consumed().costAmount()).isEqualTo("0.75");
        code(()->service.settle(scope,"task",lease,rev("task"),"op",counters(1,"0"),true),CONTRACT_INVALID);
    }

    @Test void allCumulativeDimensionsAndDecimalCostParticipateInAdmission() {
        service.submit(contract("task",10)); var lease=claim("task","worker");
        Counters reservation=new Counters(10,1000,100,10,1000,0,1000,"10");
        assertThat(service.reserve(scope,"task",lease,rev("task"),"op",intent,reservation).admitted()).isTrue();
        assertThat(service.budgetUsage(scope,"shared-budget")).isEqualTo(reservation);
        assertThat(service.reserve(scope,"task",lease,rev("task"),"overflow",intent,counters(1,"0.01")).admitted()).isFalse();
        assertThat(service.get(scope,"task").reasonCode()).isEqualTo(BUDGET_EXCEEDED);
        assertThat(service.get(scope,"task").limitations()).contains(DurableCodingTaskService.ENFORCEMENT_LIMITATION);
    }

    @Test void actualOverrunIsPreservedAndStopsOtherTasksSharingTheBudget() {
        service.submit(contract("one",10));service.submit(contract("two",10)); var lease=claim("one","worker");claim("two","worker");
        service.reserve(scope,"one",lease,rev("one"),"op",intent,counters(1,"1"));
        service.startIntent(scope,"one",lease,rev("one"),"op","execution:unknown");
        var over=service.settle(scope,"one",lease,rev("one"),"op",counters(1,"11"),true);
        assertThat(over.usage().consumed().costAmount()).isEqualTo("11");
        assertThat(service.get(scope,"two").reasonCode()).isEqualTo(BUDGET_EXCEEDED);
        assertThat(over.status()).isEqualTo(Status.RUNNING);
    }

    @Test void terminalRevisionsMayRecordLateFeesButNeverRestartTheTask() {
        service.submit(contract("task",10)); var lease=claim("task","worker");
        service.reserve(scope,"task",lease,rev("task"),"reservation",intent,counters(0,"1"));
        service.cancel(scope,"task","stop before dispatch"); service.finishStoppedWithoutExecution(scope,"task",rev("task"));
        var before=service.get(scope,"task");
        var late=service.settle(scope,"task",lease,rev("task"),"reservation",counters(0,"0.1"),true);
        assertThat(late.status()).isEqualTo(Status.CANCELLED); assertThat(late.endedAt()).isEqualTo(before.endedAt());
        assertThat(late.revision()).isGreaterThan(before.revision());
        code(()->service.reserve(scope,"task",lease,rev("task"),"new",intent,counters(1,"0")),INVALID_STATE_TRANSITION);
        assertThat(service.events(scope,"task",0,100).stream().filter(event->event.type()==CodingExecutionEvent.Type.TASK_FINISHED).count()).isEqualTo(1);
    }

    @Test void reopenedFileDatabaseRecoversLeaseBudgetAndUnknownExecution() {
        String url="jdbc:h2:file:"+disk.resolve("coding").toString().replace('\\','/')+";DATABASE_TO_LOWER=TRUE";
        connect(url,true); service.submit(contract("task",10)); var old=claim("task","old-process");
        service.reserve(scope,"task",old,rev("task"),"op",intent,counters(1,"2"));
        service.startIntent(scope,"task",old,rev("task"),"op","external:unknown");
        clock.advance(Duration.ofSeconds(11)); connect(url,false);
        var fresh=claim("task","reconstructed-process");
        assertThat(fresh.fencingToken()).isEqualTo(2);
        assertThat(service.resume(scope,"task").executionControl().reconciliationRequired()).isTrue();
        assertThat(service.budgetUsage(scope,"shared-budget").costAmount()).isEqualTo("2");
        code(()->service.renew(scope,"task",old,Duration.ofSeconds(10),rev("task")),INVALID_STATE_TRANSITION);
    }

    @Test void snapshotEventsLeaseAndBudgetRollBackTogetherAfterRealJdbcWriteFailure() {
        service.submit(contract("task",10)); var lease=claim("task","worker");
        String before=evidence.readExecutionCheckpoint(scope,DurableCodingTaskService.CHECKPOINT_KEY).orElseThrow();
        long partitionRevision=jdbc.queryForObject("select revision from runtime_evidence_partition",Long.class);
        var failOnce=new AtomicBoolean(true);
        JdbcTemplate failingJdbc=new JdbcTemplate(dataSource) {
            @Override public int update(String sql,Object... arguments) {
                int changed=super.update(sql,arguments);
                if(sql.startsWith("update runtime_evidence_entry set revision=") && failOnce.compareAndSet(true,false))
                    throw new IllegalStateException("Injected failure after actual JDBC checkpoint UPDATE");
                return changed;
            }
        };
        var failingService=service(store(failingJdbc));
        assertThatThrownBy(()->failingService.reserve(scope,"task",lease,rev("task"),"op",intent,counters(1,"1")))
            .isInstanceOf(IllegalStateException.class);
        assertThat(evidence.readExecutionCheckpoint(scope,DurableCodingTaskService.CHECKPOINT_KEY)).contains(before);
        assertThat(jdbc.queryForObject("select revision from runtime_evidence_partition",Long.class)).isEqualTo(partitionRevision);
        assertThat(service.budgetUsage(scope,"shared-budget").costAmount()).isEqualTo("0");
        assertEventsMatchSnapshot("task");
    }

    @Test void ownerTenantAndRunAreAuthenticatedBeforeAnyDatabaseAccess() {
        service.submit(contract("task",10));
        for(var foreign:List.of(scope("other","owner","run"),scope("tenant","other","run"),scope("tenant","owner","other"))) {
            code(()->service.get(foreign,"task"),AUTHORIZATION_DENIED);
            code(()->service.cancel(foreign,"task","not authorized"),AUTHORIZATION_DENIED);
            code(()->service.resume(foreign,"task"),AUTHORIZATION_DENIED);
            code(()->service.events(foreign,"task",0,10),AUTHORIZATION_DENIED);
        }
        assertThat(jdbc.queryForObject("select count(*) from runtime_evidence_partition",Integer.class)).isEqualTo(1);
    }

    @Test void persistedEventsReplayAndTailAcrossIndependentServiceInstances() throws Exception {
        service.submit(contract("task",10)); CountDownLatch delivered=new CountDownLatch(2);
        List<CodingExecutionEvent> received=new CopyOnWriteArrayList<>(); List<CodingAgentSPI.Error> errors=new CopyOnWriteArrayList<>();
        try(var subscription=service.subscribe(scope,"task",0,new CodingAgentSPI.Observer(){
            @Override public void onEvent(CodingExecutionEvent event){received.add(event);delivered.countDown();}
            @Override public void onError(CodingAgentSPI.Error error){errors.add(error);}
            @Override public void onClosed(){}
        })) {
            service(store(new JdbcTemplate(dataSource))).cancel(scope,"task","other node");
            assertThat(delivered.await(5,TimeUnit.SECONDS)).isTrue();
        }
        assertThat(errors).isEmpty(); assertThat(received).extracting(CodingExecutionEvent::sequence).contains(1L,2L);
        assertEventsMatchSnapshot("task");
    }

    @Test void deadlineStopIsPersistedEvenWhenCompletionIsAttempted() {
        service.submit(contract("task",10)); var lease=claim("task","worker"); var proposal=proposal("task");
        clock.advance(Duration.ofHours(1));
        lease=service.claim(scope,"task","cleanup-worker",Duration.ofSeconds(10),rev("task"));
        var state=service.commitOutcome(scope,"task",lease,rev("task"),proposal);
        assertThat(state.reasonCode()).isEqualTo(DEADLINE_EXCEEDED);
        assertThat(state.status()).isEqualTo(Status.RUNNING);
        assertThat(state.executionControl().executorStopped()).isFalse();
    }

    @Test void workflowFailureStopUsesTheExpiredBudgetAndPreservesAnEarlierCancellation() {
        service.submit(contract("expired",10));
        service.submit(contract("cancelled",10));
        service.submit(contract("failed",10));
        var failure=service.requestFailureStop(scope,"failed",claim("failed","worker"),rev("failed"),"Workflow Activity failed");
        assertThat(failure.executionControl().stopReason()).isEqualTo(EXECUTION_FAILED);
        service.cancel(scope,"cancelled","Caller cancelled task");

        clock.advance(Duration.ofSeconds(3595));
        var expiredLease=claim("expired","cleanup");
        var cancelledLease=claim("cancelled","cleanup");
        clock.advance(Duration.ofSeconds(5));

        var expired=service.requestFailureStop(scope,"expired",expiredLease,rev("expired"),"Workflow Activity timed out");
        assertThat(expired.executionControl().stopReason()).isEqualTo(DEADLINE_EXCEEDED);
        assertThat(expired.status()).isEqualTo(Status.RUNNING);
        assertThat(expired.executionControl().executorStopped()).isFalse();
        var cancelled=service.requestFailureStop(scope,"cancelled",cancelledLease,rev("cancelled"),"Workflow Activity timed out");
        assertThat(cancelled.executionControl().stopReason()).isEqualTo(CANCEL_REQUESTED);
    }

    @Test void repeatedReservationAndStartIntentNeverGrantASecondDispatch() {
        service.submit(contract("task",10));var lease=claim("task","worker");
        var reserved=service.reserve(scope,"task",lease,rev("task"),"op",intent,counters(1,"1"));
        assertThat(service.reserve(scope,"task",lease,0,"op",intent,counters(1,"1")).outcome()).isEqualTo(reserved.outcome());
        assertThat(service.startIntent(scope,"task",lease,rev("task"),"op","execution:one").dispatchIntentCreated()).isTrue();
        var dispatchedEvents=service.events(scope,"task",0,256);
        assertThat(dispatchedEvents.get(dispatchedEvents.size()-1).payload()).containsEntry("stage","EXECUTING");
        assertThat(service.startIntent(scope,"task",lease,0,"op","execution:one").dispatchIntentCreated()).isFalse();
        code(()->service.startIntent(scope,"task",lease,rev("task"),"op","execution:two"),EXECUTION_OUTCOME_UNKNOWN);
        code(()->service.reserve(scope,"task",lease,rev("task"),"op","b".repeat(64),counters(1,"1")),TASK_ID_CONFLICT);
    }

    @Test void accountingReservationCannotBypassExecutionCallBudget() {
        service.submit(contract("task",10));var lease=claim("task","worker");
        service.reserve(scope,"task",lease,rev("task"),"accounting",intent,counters(0,"1"));
        code(()->service.startIntent(scope,"task",lease,rev("task"),"accounting","execution:illegal"),CONTRACT_INVALID);
        code(()->service.settle(scope,"task",lease,rev("task"),"accounting",counters(1,"1"),true),EXECUTION_OUTCOME_UNKNOWN);
        assertThat(service.get(scope,"task").executionControl().executorStopped()).isFalse();
    }

    @Test void releasingAnUnstartedReservationDoesNotPermitAnUnbudgetedDispatch() {
        service.submit(contract("task",10));var lease=claim("task","worker");
        service.reserve(scope,"task",lease,rev("task"),"released",intent,counters(1,"1"));
        service.settle(scope,"task",lease,rev("task"),"released",counters(0,"0"),true);
        code(()->service.startIntent(scope,"task",lease,rev("task"),"released","execution:unbudgeted"),INVALID_STATE_TRANSITION);
    }

    @Test void renewalAndNoStartTakeoverPreserveReservations() {
        service.submit(contract("task",10));var lease=claim("task","worker");
        service.reserve(scope,"task",lease,rev("task"),"op",intent,counters(1,"1"));
        clock.advance(Duration.ofSeconds(5));
        var renewed=service.renew(scope,"task",lease,Duration.ofSeconds(10),rev("task"));
        assertThat(renewed.fencingToken()).isEqualTo(lease.fencingToken());
        clock.advance(Duration.ofSeconds(11));var next=claim("task","replacement");
        assertThat(service.resume(scope,"task").executionControl().reconciliationRequired()).isFalse();
        assertThat(service.reserve(scope,"task",next,rev("task"),"another",intent,counters(1,"1")).admitted()).isTrue();
        assertThat(service.budgetUsage(scope,"shared-budget").codeExecutions()).isEqualTo(2);
    }

    @Test void terminalEvidenceReconciliationIsFencedAndDoesNotRewriteTheResult() {
        service.submit(contract("task",10));var lease=claim("task","worker");
        service.cancel(scope,"task","no dispatch");var before=service.finishStoppedWithoutExecution(scope,"task",rev("task"));
        register("evidence:late");
        var updated=service.reconcileTerminalEvidence(scope,"task",lease,rev("task"),List.of("evidence:late"));
        assertThat(updated.status()).isEqualTo(Status.CANCELLED);assertThat(updated.endedAt()).isEqualTo(before.endedAt());
        assertThat(updated.revision()).isEqualTo(before.revision()+1);
        clock.advance(Duration.ofSeconds(11));claim("task","new-owner");
        code(()->service.reconcileTerminalEvidence(scope,"task",lease,rev("task"),List.of("evidence:late")),INVALID_STATE_TRANSITION);
    }

    @Test void extendedHistoryRetainsEarlyEventsAndTheLatestEventStillMatchesTheSnapshot() {
        service.submit(contract("task",10));var lease=claim("task","worker");
        for(int index=0;index<130;index++)service.renew(scope,"task",lease,Duration.ofSeconds(10),rev("task"));
        assertThat(service.events(scope,"task",0,20)).hasSize(20);
        var snapshot=service.get(scope,"task");var events=service.events(scope,"task",snapshot.lastEventSequence()-128,256);
        assertThat(events).hasSize(128);assertThat(events.get(127).revision()).isEqualTo(snapshot.revision());
    }

    @Test void readOnlyGrantCannotAcquireExecutionOwnership() {
        service.submit(contract("task",10));
        var reader=new DurableCodingTaskService(evidence,json,clock,
            new BoundCodingTaskAccess(()->scope,Set.of(CodingTaskAccess.Action.READ)),
            (owner,reference)->false,null,workers,new ConcurrentTaskScheduler(timer));
        assertThat(reader.get(scope,"task").status()).isEqualTo(Status.CREATED);
        code(()->reader.claim(scope,"task","unprivileged",Duration.ofSeconds(10),0),AUTHORIZATION_DENIED);
    }

    @Test void missingOrUnknownJournalVersionCannotSilentlyEraseTasks() {
        service.submit(contract("task",10));
        String saved=evidence.readExecutionCheckpoint(scope,DurableCodingTaskService.CHECKPOINT_KEY).orElseThrow();
        assertThat(evidence.compareAndSetExecutionCheckpoint(scope,DurableCodingTaskService.CHECKPOINT_KEY,saved,"{}")).isTrue();
        code(()->service.get(scope,"task"),VERSION_UNSUPPORTED);
    }

    @Test void actualWallClockExpiryRejectsTheOldOwner() throws Exception {
        var prototype=contract("wall-clock-task",10); var old=prototype.budget();
        var futureBudget=new CodingTaskContract.Budget(old.budgetId(),Instant.ofEpochMilli(System.currentTimeMillis()+60000),
            old.maxModelCalls(),old.maxModelTokens(),old.maxToolCalls(),old.maxCodeExecutions(),old.maxCostAmount(),old.costCurrency(),
            old.maxCpuMillis(),old.maxMemoryBytes(),old.maxOutputBytes());
        var timed=new CodingTaskContract(prototype.schemaVersion(),prototype.taskId(),prototype.scope(),prototype.objective(),prototype.inputSnapshotRef(),
            prototype.metadataRefs(),prototype.workspaceRef(),prototype.authorization(),futureBudget,prototype.environmentRef(),prototype.validationPlanRef(),prototype.outputContract());
        var realClockService=new DurableCodingTaskService(evidence,json,Clock.systemUTC(),
            new BoundCodingTaskAccess(()->scope,EnumSet.allOf(CodingTaskAccess.Action.class)),
            (owner,ref)->false,null,workers,new ConcurrentTaskScheduler(timer));
        realClockService.submit(timed);
        var lease=realClockService.claim(scope,timed.taskId(),"old",Duration.ofMillis(30),0);
        Thread.sleep(80);
        code(()->realClockService.renew(scope,timed.taskId(),lease,Duration.ofSeconds(1),realClockService.get(scope,timed.taskId()).revision()),INVALID_STATE_TRANSITION);
        var next=realClockService.claim(scope,timed.taskId(),"new",Duration.ofSeconds(1),realClockService.get(scope,timed.taskId()).revision());
        assertThat(next.fencingToken()).isEqualTo(2);
    }

    @Test void twoIndependentJvmProcessesRecoverThePersistedUnknownStartIntent() throws Exception {
        String url="jdbc:h2:file:"+disk.resolve("process-recovery").toString().replace('\\','/')+";DATABASE_TO_LOWER=TRUE";
        assertThat(child("create",url)).contains("CREATED_IN_SEPARATE_JVM");
        assertThat(child("recover",url)).contains("RECOVERED|2|true|false|2");
    }

    String child(String mode,String url) throws Exception {
        String executable=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        Path output=disk.resolve(mode+"-jvm.log");
        Path arguments=disk.resolve(mode+"-jvm.args");
        Files.writeString(arguments,List.of("-cp",classpath,CodingRecoveryProcess.class.getName(),mode,url).stream()
            .map(value->"\""+value.replace("\\","\\\\").replace("\"","\\\"")+"\"")
            .collect(java.util.stream.Collectors.joining("\n")));
        var process=new ProcessBuilder(executable,"@"+arguments)
            .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if(!process.waitFor(30,TimeUnit.SECONDS)){process.destroyForcibly();fail("Recovery child JVM timed out");}
        String log=Files.readString(output);
        assertThat(process.exitValue()).as(log).isZero();return log;
    }

    void assertEventsMatchSnapshot(String id) {
        var state=service.get(scope,id); var events=service.events(scope,id,0,256);
        var latest=events.get(events.size()-1);
        assertThat(latest.revision()).isEqualTo(state.revision()); assertThat(latest.sequence()).isEqualTo(state.lastEventSequence());
        assertThat(latest.status()).isEqualTo(state.status()); assertThat(latest.usage()).isEqualTo(state.usage());
    }
    static void code(Runnable operation,CodingErrorCode expected) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(CodingContractException.class,
            exception->assertThat(exception.error().code()).isEqualTo(expected));
    }
    <T> List<T> parallel(int count,Callable<T> action) throws Exception {
        CountDownLatch start=new CountDownLatch(1); List<Future<T>> futures=new ArrayList<>();
        for(int index=0;index<count;index++)futures.add(workers.submit(()->{await(start);return action.call();}));
        start.countDown(); List<T> result=new ArrayList<>(); for(var future:futures)result.add(future.get(20,TimeUnit.SECONDS));return result;
    }
    static void await(CountDownLatch latch) {
        try {if(!latch.await(5,TimeUnit.SECONDS))throw new IllegalStateException("Barrier timed out");}
        catch(InterruptedException error){Thread.currentThread().interrupt();throw new RuntimeException(error);}
    }
    static final class MutableClock extends Clock {
        final AtomicLong time=new AtomicLong(Instant.parse("2026-10-15T00:00:00Z").toEpochMilli());
        void advance(Duration duration){time.addAndGet(duration.toMillis());}
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return Instant.ofEpochMilli(time.get());}
        @Override public long millis(){return time.get();}
    }
}
