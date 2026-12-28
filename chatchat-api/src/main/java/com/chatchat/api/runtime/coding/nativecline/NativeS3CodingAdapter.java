package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.*;
import com.chatchat.api.runtime.coding.monitor.AnalysisUsage;
import com.chatchat.api.assets.*;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.evidence.CodingSchemaResultVerifier;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.mcp.license.McpLicenseEntitlementPort;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.common.runtime.coding.CodingTaskOutcome.*;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.chatchat.api.enterprise.service.TokenQuotaLedger;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.*;
import static com.chatchat.agents.runtime.coding.DurableCodingTaskService.NATIVE_MODEL_WAIT;

/** Native execution adapter over the existing Runtime journal, lease and Silo.
 * Cline alone owns planning, edits and error repair. Java checks only the frozen
 * output contract, actual receipts, object integrity and cancellation fences.
 */
@Service
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public final class NativeS3CodingAdapter implements CodingAgentSPI {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(NativeS3CodingAdapter.class);
    private NativeTaskDispatch dispatch;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.chatchat.api.runtime.coding.workspace.CodingWorkspaceService> studioWorkspace;
    public boolean temporalScheduling(){return dispatch!=null;}
    @org.springframework.beans.factory.annotation.Autowired(required=false) public void setDispatch(NativeTaskDispatch value){dispatch=value;}
    private static final String BINDING="native-s3:binding";
    private static final String ANALYSIS_REPLAY="native-s3:analysis-replay";
    private static final String CODING_RECOVERY="native-s3:coding-recovery";
    private static final Set<String> LOCAL_CODING_TOOLS=Set.of("read_files","search_codebase","editor","apply_patch","skills","run_commands");
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.open-code-enabled:false}")
    private boolean openCodeEnabled;

    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.analysis-cpu-millis:2000}")
    private int analysisCpuMillis=2000;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.analysis-duckdb-threads:1}")
    private int analysisDuckThreads=1;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.analysis-polars-threads:1}")
    private int analysisPolarsThreads=1;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.analysis-duckdb-memory-mib:128}")
    private int analysisDuckMemory=128;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.analysis-tmp-mib:160}")
    private int analysisTmp=160;

    // CPU rate in millicores, independent of the cumulative CPU time budget.
    private Map<String,Object> engineBudget(long memoryBytes) {
        if (analysisCpuMillis<100 || analysisCpuMillis>64000 || analysisDuckThreads<1 || analysisDuckThreads>64
                || analysisPolarsThreads<1 || analysisPolarsThreads>64 || analysisDuckMemory<16
                || analysisDuckMemory>65536 || analysisTmp<48 || analysisTmp>160)
            throw new IllegalArgumentException("Invalid analysis resource limits");
        long memory=memoryBytes<0?3L<<30:memoryBytes;
        return Map.of("cpuMillis",analysisCpuMillis,"memoryBytes",memory,"tmpMiB",analysisTmp,
            "duckThreads",analysisDuckThreads,"polarsThreads",analysisPolarsThreads,"duckMemoryMiB",analysisDuckMemory);
    }
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.max-coding-replacements:2}")
    private int maxCodingReplacements=2;
    private static final String STAGE_BUDGET="RUNTIME_CODING_STAGE_BUDGET_EXHAUSTED";
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.generic-model-stage-calls:-1}")
    private long codingModelStageCalls=-1;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.generic-model-resume-calls:-1}")
    private long codingModelResumeCalls=-1;
    private static final String CLOSEOUT="native-s3:report-closeout";
    private static final String CLOSEOUT_SEND="native-s3:report-closeout-send";
    private static final String ANALYSIS_COMPLETION="native-s3:analysis-completion";
    public static final String TEXT_COMPLETION="native-s3:text-completion";
    public static final String PARTIAL_DELIVERY=DurableCodingTaskService.NATIVE_PARTIAL_DELIVERY;
    public static final String NATIVE_TURN_COMPLETION="native-s3:turn-completion";
    static final String CONSOLE_DELIVERY="native-s3:console-delivery";
    private static final String SEAL_INTENT="native-s3:seal-intent";
    static final String PLAN_CHECKPOINT="native-s3:plan-checkpoint";
    static final String NORMALIZED_INTERPRETATION="native-s3:normalized-interpretation";
    @org.springframework.beans.factory.annotation.Autowired
    private NativeExecutionCatalog executionCatalog;
    private static final String STARTUP_RETRY="native-s3:startup-retry";
    private static final String STARTUP_FAILURE="native-s3:startup-failure";
    private final DurableCodingTaskService tasks;
    private final NativeSiloTaskService inputs;
    private final SiloCodingWorkspaceService workspace;
    private final NativeS3Settings settings;
    private final NativeS3Evidence evidence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private NativeOpenCodeCheckpointStore recoveryCheckpoints;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.open-code-oci-shell:false}")
    private boolean openCodeOciShell;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.open-code-oci-shell-switch-file:}")
    private String openCodeOciShellSwitchFile = "";

    static boolean openCodeShellAvailable(boolean enabled, String switchFile) {
        if (!enabled || switchFile.isBlank()) return enabled;
        try {
            Path path = Path.of(switchFile);
            if (!path.isAbsolute() || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false;
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] setting = input.readNBytes(17);
                return setting.length <= 16 && "on".equals(new String(setting, StandardCharsets.US_ASCII).strip());
            }
        } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
            return false;
        }
    }

    private final CodingInvocationContext identity;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final McpLicenseEntitlementPort license;
    private final EnterpriseAdminService enterprise;
    @org.springframework.beans.factory.annotation.Autowired
    private NativeRuntimeIdentity runtimeIdentity;
    private final TokenQuotaLedger quota;
    private final String owner="native-s3-java-"+UUID.randomUUID();
    // HttpClient wraps interrupted IO; Java shutdown must not cancel a live Native session.
    private volatile boolean shuttingDown;
    private String recoveryCursor="";
    private final ConcurrentMap<String,Boolean> active=new ConcurrentHashMap<>();
    private final Set<String> stopWakeups=ConcurrentHashMap.newKeySet();
    private final Set<String> stopsActive=ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor stopWorkers=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(64),r->{var t=new Thread(r,"native-stop-reconciliation");t.setDaemon(true);return t;});
    private final ThreadPoolExecutor workers=new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(128),r->{var t=new Thread(r,"native-s3-control");t.setDaemon(true);return t;});
    @jakarta.annotation.PreDestroy public void close(){shuttingDown=true;workers.shutdownNow();stopWorkers.shutdownNow();}
    public NativeS3CodingAdapter(DurableCodingTaskService tasks,NativeSiloTaskService inputs,SiloCodingWorkspaceService workspace,
            NativeS3Settings settings,NativeS3Evidence evidence,CodingInvocationContext identity,ObjectMapper json,JdbcTemplate jdbc,
            McpLicenseEntitlementPort license,PlatformTransactionManager manager,EnterpriseAdminService enterprise,TokenQuotaLedger quota){
        this.tasks=tasks;this.inputs=inputs;this.workspace=workspace;this.settings=settings;this.evidence=evidence;this.identity=identity;this.json=json;this.jdbc=jdbc;this.license=license;
        this.enterprise=enterprise;
        this.quota=quota;
    }
    private static long remaining(long limit,long used){return limit<0?-1:Math.max(0,limit-used);}
    private static String key(KernelDataScope s,String task){return s.tenantId()+"\0"+s.userId()+"\0"+s.runId()+"\0"+task;}
    private <T>T worker(KernelDataScope s,Supplier<T> action){return identity.as(s,Set.of(READ,WORKER,EVIDENCE,STOP,SUBMIT,RECOVER),action);}
    @Override public CodingTaskOutcome submit(CodingTaskContract c){
        if(!activeIdentity(c))throw new SecurityException("Runtime identity is unavailable or expired");
        inputs.requireAuthorized(c);settings.profile((String)inputs.requireAuthorized(c).get("selectedModel"));
        if(!license.codingDispatchEntitlement().licenseValid())throw new SecurityException("Coding dispatch entitlement required");
        try{var existing=tasks.get(c.scope(),c.taskId());if(existing.status().terminal())return existing;}
        catch(CodingContractException absent){if(absent.error().code()!=CodingErrorCode.NOT_FOUND)throw absent;}
        if((dispatch!=null)!=c.taskId().startsWith("temporal-native-"))throw new IllegalStateException("Task belongs to its original scheduler; drain or explicitly migrate it, never fall back to another execution loop");
        if (CodingEngineType.fromContext(c.runtimeContext()) == CodingEngineType.OPENCODE
                && (!openCodeEnabled || !settings.dynamicModels))
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                "ADAPTER_UNAVAILABLE: The selected Coding Agent engine is unavailable on the isolated Native Worker",
                new CodingContractException(CodingErrorCode.ADAPTER_UNAVAILABLE,
                    "The selected Coding Agent engine is unavailable on the isolated Native Worker"));
        quota.bind(c.scope());
        if (c.runtimeContext().containsKey(CodingRuntimeContext.NATIVE_DIALOG_USER_SHA256)) {
            if (dispatch == null) settings.client.requireNativeIdentity();
            var accepted = admitDialog(c);
            if (!accepted.status().terminal()) schedule(c);
            return accepted;
        }
        if(dispatch!=null){dispatch.start(c);return tasks.submit(c);}
        settings.client.requireNativeIdentity();
        var accepted=tasks.submit(c);if(!accepted.status().terminal())schedule(c);return accepted;
    }
    private void schedule(CodingTaskContract c){if((dispatch!=null)!=c.taskId().startsWith("temporal-native-"))throw new IllegalStateException("Original task scheduler must reconcile this request");if(dispatch!=null){dispatch.start(c);return;}String key=key(c.scope(),c.taskId());if(active.putIfAbsent(key,true)!=null)return;
        try{workers.execute(()->{stopWakeups.remove(key);try{worker(c.scope(),()->{execute(c);return null;});}finally{
            active.remove(key);
            // A cancellation arriving while the controller exits must not lose
            // its wakeup. The next pass reads the durable stop fence before any
            // dispatch; it never starts another Agent loop.
            if(stopWakeups.remove(key)&&!shuttingDown)schedule(c);
        }});}catch(RejectedExecutionException busy){active.remove(key);}
    }
    /** Projection is a discovery index only. Every candidate is re-authorized
     * against the authoritative contract and journal before ownership is taken. */
    @Scheduled(initialDelay=15000,fixedDelay=15000) public void recover(){
        recoverStops();
        if(dispatch!=null)return;
        try{var page=jdbc.queryForList("select id,tenant_id,user_id,run_id,task_id from runtime_coding_task_view where id>? and status in ('CREATED','RUNNING') and task_id like 'native-%' order by id limit 64",recoveryCursor);
            for(var row:page){
            recoveryCursor=row.get("id").toString();
            var scope=new KernelDataScope(row.get("tenant_id").toString(),row.get("user_id").toString(),null,null,row.get("run_id").toString(),null,Map.of());
            try{worker(scope,()->{
                var c=tasks.contract(scope,row.get("task_id").toString());var current=tasks.get(scope,c.taskId());
                var wait=tasks.privateState(scope,c.taskId(),NATIVE_MODEL_WAIT);
                boolean parked=wait!=null&&wait.isObject()&&!wait.hasNonNull("resumeRequestedAt")&&!modelResumeDue(wait)
                    &&current.executionControl().stopReason()==null
                    &&(!c.budget().hasDeadline()||c.budget().deadlineAt().isAfter(Instant.now()));
                if(NativeSiloTaskService.supports(c)&&!current.status().terminal()&&!parked){inputs.requireAuthorized(c);schedule(c);}
                return null;
            });}catch(RuntimeException unavailable){log.debug("Native recovery candidate unavailable: {}",row.get("task_id"));}
        }
            if(page.size()<64)recoveryCursor="";
        }catch(RuntimeException unavailable){/* Existing SQL/source recovery will retry; no execution is invented. */}
    }
    private void recoverStops(){
        try{for(var row:jdbc.queryForList("select tenant_id,user_id,run_id,task_id from runtime_coding_task_view "
                +"where status in ('CREATED','RUNNING') and task_id like 'temporal-native-%' "
                +"and summary_json like '%\"stopPending\":true%' order by updated_at limit 64")){
            var scope=new KernelDataScope(row.get("tenant_id").toString(),row.get("user_id").toString(),null,null,row.get("run_id").toString(),null,Map.of());
            String task=row.get("task_id").toString();
            try{worker(scope,()->{var result=tasks.get(scope,task);
                if(!result.status().terminal()&&result.executionControl().stopReason()!=null)queueStop(scope,task);
                return null;});}
            catch(RuntimeException unavailable){log.debug("Native stop candidate unavailable: {}",task);}
        }}catch(RuntimeException unavailable){log.debug("Native stop discovery unavailable",unavailable);}
    }
    private void queueStop(KernelDataScope scope,String task){
        String id=key(scope,task);
        if(!stopsActive.add(id))return;
        try{stopWorkers.execute(()->{
            try{stopManaged(scope,task,"Durable Native stop reconciliation");}
            catch(RuntimeException failure){log.warn("Native stop still unresolved runId={} taskId={} errorType={}",
                scope.runId(),task,failure.getClass().getSimpleName());}
            finally{stopsActive.remove(id);}
        });}catch(RejectedExecutionException busy){stopsActive.remove(id);}
    }
    @Override public CodingTaskOutcome get(KernelDataScope scope,String task){return tasks.get(scope,task);}
    @Override public CodingTaskOutcome resume(KernelDataScope scope,String task){
        identity.require(scope,RECOVER);var c=tasks.contract(scope,task);inputs.requireAuthorized(c);
        var current=tasks.get(scope,task);
        if(current.status().terminal())throw new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.CONFLICT,"The task has already ended. Submit a new request to run it again.");
        if(current.executionControl().stopReason()!=null&&task.startsWith("temporal-native-"))queueStop(scope,task);
        else {
            if(current.executionControl().stopReason()==null&&!activeIdentity(scope))
                throw new SecurityException("Runtime identity is unavailable or expired");
            tasks.requestNativeModelResume(scope,task);
            schedule(c);
        }
        return tasks.get(scope,task);
    }
    @Override public Subscription subscribe(KernelDataScope s,String t,long after,Observer observer){return tasks.subscribe(s,t,after,observer);}
    @Override public CodingTaskOutcome cancel(KernelDataScope s,String task,String reason){
        identity.require(s,STOP);var c=tasks.contract(s,task);var prior=tasks.get(s,task);if(prior.status().terminal())return prior;
        var state=workspace.get(s,task);
        CodingTaskOutcome requested;
        try{requested=evidence.atomic(c,()->{
            workspace.cancel(s,task,state.epoch());
            var stopping=tasks.cancel(s,task,reason);
            // A stopped task cannot persist a new binding or record a new start intent.
            if(!stopping.status().terminal()&&tasks.privateState(s,task,BINDING)==null&&!tasks.hasStartedOperations(s,task))
                return tasks.finishStoppedWithoutExecution(s,task,stopping.revision());
            return stopping;
        });}
        catch(IllegalStateException sealed){if(tasks.get(s,task).status().terminal())return tasks.get(s,task);throw sealed;}
        if(dispatch!=null)try{dispatch.cancel(s,task);}catch(RuntimeException unavailable){log.warn("Temporal cancellation delivery pending for {}",task);}
        if(requested.status().terminal())return requested;
        if(c.taskId().startsWith("temporal-native-")){queueStop(s,task);return requested;}
        stopWakeups.add(key(s,task));schedule(c);return requested;
    }
    private static final Duration LEASE_DURATION=Duration.ofMinutes(3);
    private static final Duration LEASE_RENEW_INTERVAL=Duration.ofSeconds(30);
    private static final String WORKER_STOPPED_WITHOUT_DELIVERY="Native Worker stopped without a committed delivery";
    static Map<String,Integer> inputMetrics(com.fasterxml.jackson.databind.JsonNode inputs) {
        var counts = new java.util.LinkedHashMap<String,Integer>();
        if (!inputs.isArray() || inputs.size() > 64) return counts;
        for (var item : inputs) {
            String metric = switch (item.path("reader").asText()) {
                case "arrow" -> "arrowInputs";
                case "arrow_compat" -> "compatInputs";
                case "excel_stream" -> "excelStreams";
                case "batched_parquet" -> "textStreams";
                case "parquet_scan" -> "parquetScans";
                default -> "";
            };
            if (metric.isEmpty()) continue;
            counts.merge(metric,1,Integer::sum);
            if (item.path("cacheHit").isBoolean() && item.path("cacheHit").asBoolean())
                counts.merge("cachedInputs",1,Integer::sum);
        }
        return counts;
    }

    private static final class Run {
        final CodingTaskContract c;
        final CodingJournal.Lease lease;
        final NativeExecutionControl control;
        Instant renewAt;
        Instant nextArtifactSample=Instant.EPOCH;
        Map<String,String> sampledArtifacts=Map.of();
        final Set<String> archivedSamples=new HashSet<>();

        Run(CodingTaskContract c,CodingJournal.Lease lease,NativeExecutionControl control){
            this.c=c;
            this.lease=lease;
            this.control=control;
            this.renewAt=lease.leaseUntil().minus(LEASE_DURATION).plus(LEASE_RENEW_INTERVAL);
        }
    }

    private void maintainLease(Run r){
        if(Instant.now().isBefore(r.renewAt))return;
        // Renewals preserve owner and fencing token. The journal checks the
        // current expiry on every write, including after a takeover.
        var renewed=guarded(r,()->tasks.renew(r.c.scope(),r.c.taskId(),r.lease,LEASE_DURATION,outcome(r).revision()));
        r.renewAt=renewed.leaseUntil().minus(LEASE_DURATION).plus(LEASE_RENEW_INTERVAL);
        if(r.control!=null){
            var binding=state(r,BINDING);
            if(binding!=null)r.control.heartbeat(state(r,NATIVE_MODEL_WAIT)==null?"RUNNING":"WAITING_MODEL",binding.path("nodeId").asText("default"),
                binding.path("sessionId").asText(),binding.path("executionEpoch").asText());
        }
    }
    private CodingTaskOutcome outcome(Run r){return tasks.get(r.c.scope(),r.c.taskId());}
    private void enforceDeadline(Run r){
        if(r.c.budget().hasDeadline())
            guarded(r,()->tasks.enforceDeadline(r.c.scope(),r.c.taskId(),r.lease,outcome(r).revision()));
    }
    private JsonNode state(Run r,String key){assertCurrent(r);var value=tasks.privateState(r.c.scope(),r.c.taskId(),key);return value==null||value.isNull()?null:value;}
    private void assertCurrent(Run r){var lease=tasks.ownership(r.c.scope(),r.c.taskId());if(lease.fencingToken()!=r.lease.fencingToken()||!Objects.equals(lease.owner(),r.lease.owner())||!lease.leaseUntil().isAfter(Instant.now()))throw new IllegalStateException("Stale Native execution fence");}
    private <T>T guarded(Run r,Supplier<T> work){return evidence.atomic(r.c,()->{assertCurrent(r);return work.get();});}
    private String nodeFor(CodingTaskContract contract){
        if(contract.runtimeContext().get("continuationParentTask") instanceof String parent){
            var binding=tasks.privateState(contract.scope(),parent,BINDING);
            if(binding==null||!binding.path("sessionId").asText().equals(contract.runtimeContext().get("continuationSourceSession")))
                throw new IllegalStateException("Continuation Native node binding unavailable");
            if(continuationCheckpoint(contract).filter(NativeOpenCodeCheckpointStore.RestorePlan::portable).isPresent())
                return settings.nodeId(CodingEngineType.OPENCODE);
            return binding.path("nodeId").asText("default");
        }
        return settings.nodeId(CodingEngineType.fromContext(contract.runtimeContext()));
    }
    private String nodeFor(Run r){
        var binding=state(r,BINDING);
        return binding==null?nodeFor(r.c):binding.path("nodeId").asText("default");
    }
    private NativeS3NodeClient client(Run r){return settings.client(nodeFor(r));}
    public String liveProcessOutput(KernelDataScope scope,String task,String recordId,String stream){
        var result=tasks.get(scope,task);
        if(result.status().terminal())return "";
        var binding=tasks.privateState(scope,task,BINDING);
        if(binding==null)return "";
        var node=settings.client(binding.path("nodeId").asText("default"));
        String output=node.liveProcessOutput(binding.path("grant").asText(),binding.path("sessionId").asText(),recordId,stream);
        return com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.visibleText(output);
    }
    public CodingTaskOutcome runManaged(KernelDataScope scope,String task,NativeExecutionControl control){
        return worker(scope,()->{
            var contract=inputs.prepared(scope,task);
            tasks.submit(contract);
            var prior=tasks.privateState(scope,task,BINDING);
            settings.client(prior==null?nodeFor(contract):prior.path("nodeId").asText("default")).requireNativeIdentity();
            execute(contract,control);
            var result=tasks.get(scope,task);
            if(!result.status().terminal())throw new IllegalStateException("Native execution remains unresolved");
            return result;
        });
    }
    public CodingTaskOutcome stopManaged(KernelDataScope scope,String task,String reason){return worker(scope,()->{
        var current=tasks.get(scope,task);if(current.status().terminal())return current;
        boolean workflowFailure=reason.startsWith("Temporal execution failed");
        if(!workflowFailure&&current.executionControl().stopReason()==null){
            cancel(scope,task,reason);current=tasks.get(scope,task);if(current.status().terminal())return current;
        }
        var c=tasks.contract(scope,task);var lease=tasks.ownership(scope,task);
        // Once the business stop fence is durable, cleanup may share the
        // current lease to stop processes; it can never dispatch another task.
        var now=Instant.now();
        if(!lease.leaseUntil().isAfter(now))lease=tasks.claim(scope,task,owner,Duration.ofMinutes(3),current.revision());
        else if(lease.leaseUntil().isBefore(now.plusSeconds(60)))
            lease=tasks.renew(scope,task,lease,Duration.ofMinutes(3),current.revision());
        if(workflowFailure&&current.executionControl().stopReason()==null){var held=lease;guarded(new Run(c,held,null),()->{tasks.requestFailureStop(scope,task,held,tasks.get(scope,task).revision(),reason);var ws=workspace.get(scope,task);workspace.failActive(scope,task,ws.epoch(),reason);return null;});}
        stop(new Run(c,lease,new NativeExecutionControl(){public String owner(){return NativeS3CodingAdapter.this.owner;}public int attempt(){return 1;}public String workflowId(){return "stop";}public void heartbeat(String p,String n,String s,String e){}}),false,reason);
        var result=tasks.get(scope,task);if(!result.status().terminal())throw new IllegalStateException("Native stop is not reconciled");return result;
    });}

    private void save(Run r,String key,Object value){var old=tasks.privateState(r.c.scope(),r.c.taskId(),key);tasks.privateState(r.c.scope(),r.c.taskId(),r.lease,key,old,json.valueToTree(value));}
    private void execute(CodingTaskContract c){execute(c,null);}
    String completedDialogTask(KernelDataScope scope) {
        if (!activeIdentity(scope)) throw new SecurityException("Native dialogue identity is unavailable");
        return completedDialogTask(tasks.taskOutcomes(scope));
    }

    private static String completedDialogTask(List<CodingTaskOutcome> history) {
        return history.stream().filter(turn -> turn.status() == Status.COMPLETED)
            .max(Comparator.comparing(CodingTaskOutcome::endedAt)
                .thenComparing(CodingTaskOutcome::createdAt).thenComparing(CodingTaskOutcome::taskId))
            .map(CodingTaskOutcome::taskId).orElse(null);
    }

    private CodingTaskOutcome admitDialog(CodingTaskContract contract) {
        return evidence.atomic(contract,() -> {
            var history = tasks.taskOutcomes(contract.scope());
            if (history.stream().anyMatch(turn -> turn.taskId().equals(contract.taskId()))) return tasks.submit(contract);
            if (history.stream().anyMatch(turn -> !turn.status().terminal()))
                throw new IllegalStateException("Another OpenCode turn is active in this conversation");
            if (!Objects.equals(completedDialogTask(history),contract.runtimeContext().get("continuationParentTask")))
                throw new IllegalStateException("OpenCode conversation advanced before this turn was accepted");
            if (contract.scope().runId().startsWith("dialog-")) tasks.makeDialogueCapacity(contract);
            return tasks.submit(contract);
        });
    }

    private Optional<String> stoppedDialogContinuation(CodingTaskContract current,String parentSession) {
        var scope = current.scope();
        return tasks.taskOutcomes(scope).stream()
            .filter(turn -> turn.status().terminal() && turn.status() != Status.COMPLETED
                && turn.executionControl().executorStopped() && !turn.taskId().equals(current.taskId()))
            .sorted(Comparator.comparing(CodingTaskOutcome::endedAt).reversed())
            .filter(turn -> {
                var previous = tasks.contract(scope,turn.taskId());
                return previous.runtimeContext().containsKey(CodingRuntimeContext.NATIVE_DIALOG_USER_SHA256)
                    && parentSession.equals(previous.runtimeContext().get("continuationSourceSession"))
                    && tasks.privateState(scope,turn.taskId(),TEXT_COMPLETION)==null
                    && tasks.privateState(scope,turn.taskId(),BINDING)!=null;
            }).map(CodingTaskOutcome::taskId).findFirst();
    }

    boolean activeIdentity(KernelDataScope scope){
        return runtimeIdentity == null ? enterprise.isActiveIdentity(scope.tenantId(),scope.userId())
            : runtimeIdentity.active(scope, null);
    }
    boolean activeIdentity(CodingTaskContract task) {
        return runtimeIdentity == null ? activeIdentity(task.scope()) : runtimeIdentity.active(task.scope(),
            Objects.toString(task.runtimeContext().get("authorizationAgentId"), null));
    }
    boolean permitsBasicReport(KernelDataScope scope,String task){
        if(!activeIdentity(scope)||!license.codingDispatchEntitlement().licenseValid())return false;
        Object agent=tasks.contract(scope,task).runtimeContext().get("authorizationAgentId");
        if(agent instanceof String id&&!id.isBlank()
            && !(com.chatchat.api.enterprise.OpenPageService.isRuntimeSession(scope.userId())
                ? runtimeIdentity != null && runtimeIdentity.active(scope, id)
                : enterprise.canAccessAgent(scope.userId(),id)))return false;
        var denied=tasks.privateState(scope,task,"native-s3:disclosure-denied");
        return (denied==null||denied.isNull())&&tasks.nativeTelemetry(scope,task,"model-admission").stream()
            .noneMatch(entry->"RUNTIME_MODEL_AUTHORIZATION_REJECTED".equals(entry.path("code").asText()));
    }

    Optional<String> completedAnalysisAnswer(KernelDataScope scope, String task, long lastSequence) {
        return completedTurnReceipt(scope, task, lastSequence)
            .map(receipt -> receipt.path("payload").path("text").asText()).filter(text -> !text.isBlank());
    }

    private Optional<JsonNode> completedTurnReceipt(KernelDataScope scope, String task, long lastSequence) {
        var completion = tasks.privateState(scope, task, NATIVE_TURN_COMPLETION);
        if (completion == null || !"COMPLETED".equals(completion.path("status").asText())) return Optional.empty();
        String eventId = completion.path("eventId").asText();
        if (!eventId.matches("[0-9]{1,19}")) return Optional.empty();
        try {
            String assetId = completion.path("assetId").asText();
            if (assetId.isEmpty()) {
                // Older tasks persisted the bound completion ID and archived its raw event separately.
                assetId = tasks.events(scope, task, Math.max(0, lastSequence - 256), 256).stream()
                    .filter(event -> "turn.completed".equals(event.payload().get("nativeEventType"))
                        && eventId.equals(Objects.toString(event.payload().get("nativeEventId"), "")))
                    .map(event -> Objects.toString(event.payload().get("detailAssetId"), ""))
                    .filter(id -> !id.isEmpty()).reduce((first, last) -> last).orElse("");
            }
            if (assetId.isEmpty()) return Optional.empty();
            var file = evidence.assets.get(com.chatchat.api.assets.UserAssetService.Owner.of(scope), assetId);
            if (!"LOG".equals(file.kind()) || !("native-s3:core-event-" + eventId + ":" + file.sha256()).equals(file.sourceRef()))
                return Optional.empty();
            // readTask checks task/run ownership and the immutable object's digest.
            var event = json.readTree(evidence.assets.readTask(scope, task, assetId));
            var payload = event.path("payload");
            if (!eventId.equals(event.path("eventId").asText())
                    || !"turn.completed".equals(event.path("eventType").asText())
                    || !"completed".equals(payload.path("reason").asText())) return Optional.empty();
            return Optional.of(event);
        } catch (java.io.IOException | IllegalStateException | SecurityException
                 | org.springframework.web.server.ResponseStatusException | CodingContractException unavailable) {
            return Optional.empty();
        }
    }

    JsonNode liveDeliverables(KernelDataScope scope,String task) {
        return liveDeliverables(scope,task,false);
    }

    private JsonNode liveDeliverables(KernelDataScope scope,String task,boolean stage){
        var binding=tasks.privateState(scope,task,BINDING);
        if(binding==null||!binding.path("sessionId").isTextual())return null;
        String session=binding.path("sessionId").asText();
        var node=settings.client(binding.path("nodeId").asText("default"));
        var response=stage?node.stageDeliverables(binding.path("grant").asText(),session)
            :node.liveDeliverables(binding.path("grant").asText(),session);
        if(!session.equals(response.path("sessionId").asText())
                ||!binding.equals(tasks.privateState(scope,task,BINDING)))return null;
        return response.path("artifacts");
    }

    private void archiveStableArtifacts(Run r,JsonNode binding){
        if(Instant.now().isBefore(r.nextArtifactSample))return;
        r.nextArtifactSample=Instant.now().plusSeconds(3);
        var scope=r.c.scope();
        var task=r.c.taskId();
        try {
            if(stopRequested(r)||!permitsBasicReport(scope,task))return;
            var candidates=liveDeliverables(scope,task,true);
            var previous=r.sampledArtifacts;
            var current=new HashMap<String,String>();
            r.sampledArtifacts=current;
            if(candidates==null||!candidates.isArray()||candidates.size()>12)return;
            String session=binding.path("sessionId").asText();
            for(var candidate:candidates){
                var artifact=new SiloCodingWorkspaceService.Artifact(candidate.path("path").asText(),
                    candidate.path("type").asText(),candidate.path("size").asLong(),candidate.path("sha256").asText());
                String sampleKey=session+"\0"+artifact.path();
                current.put(sampleKey,artifact.sha256());
                String version=sampleKey+"\0"+artifact.sha256();
                if(!artifact.sha256().equals(previous.get(sampleKey))||r.archivedSamples.contains(version))continue;
                String encoded=candidate.path("content").asText();
                if(artifact.size()<1||artifact.size()>256*1024||encoded.length()>((artifact.size()+2)/3)*4)continue;
                byte[] content=Base64.getDecoder().decode(encoded);
                try{
                    guarded(r,()->{
                        if(!binding.equals(state(r,BINDING))||stopRequested(r))
                            throw new IllegalStateException("Artifact allocation changed");
                        return workspace.archiveRunningArtifact(scope,task,binding.path("transportEpoch").asText(),
                            session,artifact,content);
                    });
                    r.archivedSamples.add(version);
                }catch(RuntimeException rejected){
                    log.debug("Native stage artifact unavailable for task {} ({})",task,rejected.getClass().getSimpleName());
                }
            }
        }catch(RuntimeException rejected){
            r.sampledArtifacts=Map.of();
            log.debug("Native stage inventory unavailable for task {} ({})",task,rejected.getClass().getSimpleName());
        }
    }

    JsonNode questions(KernelDataScope scope,String task,Map<String,Object> response) {
        var contract = tasks.contract(scope,task);
        if (!Boolean.TRUE.equals(contract.runtimeContext().get(CodingRuntimeContext.OPENCODE_QUESTIONS)))
            return json.createArrayNode();
        if (!permitsBasicReport(scope,task)) throw new SecurityException("OpenCode question access denied");
        var outcome = tasks.get(scope,task);
        var binding = tasks.privateState(scope,task,BINDING);
        if (binding == null || outcome.status().terminal() || outcome.cancellationRequested()
                || outcome.executionControl().stopReason() != null) {
            if (response != null) throw new IllegalStateException("OpenCode question is no longer active");
            return json.createArrayNode();
        }
        var reply = settings.client(binding.path("nodeId").asText("default")).questions(
            binding.path("grant").asText(), binding.path("sessionId").asText(),response).path("data");
        if (!binding.equals(tasks.privateState(scope,task,BINDING)) || !permitsBasicReport(scope,task))
            throw new SecurityException("OpenCode question task binding changed");
        return reply;
    }

    private boolean stopForInactiveIdentity(Run run){
        if(activeIdentity(run.c))return false;
        String reason="Runtime identity is unavailable or expired";
        guarded(run,()->{
            save(run,"native-s3:disclosure-denied",true);
            var scope=run.c.scope();
            var task=run.c.taskId();
            tasks.requestFailureStop(scope,task,run.lease,outcome(run).revision(),reason);
            var ws=workspace.get(scope,task);
            if("RUNNING".equals(ws.status()))workspace.failActive(scope,task,ws.epoch(),reason);
            return null;
        });
        stop(run,false,reason);
        return true;
    }

    private void execute(CodingTaskContract c,NativeExecutionControl control){
        Run run=null;
        try{
            var existing=tasks.get(c.scope(),c.taskId());if(existing.status().terminal())return;
            var held=tasks.ownership(c.scope(),c.taskId());
            String controller=control==null?owner:control.owner();
            while(control!=null&&!controller.equals(held.owner())&&held.leaseUntil().isAfter(Instant.now())){control.heartbeat("RECOVERING",null,null,null);Thread.sleep(500);held=tasks.ownership(c.scope(),c.taskId());}
            existing=tasks.get(c.scope(),c.taskId());if(existing.status().terminal())return;
            var lease=controller.equals(held.owner())&&held.leaseUntil().isAfter(Instant.now())?held:tasks.claim(c.scope(),c.taskId(),controller,LEASE_DURATION,existing.revision());
            run=new Run(c,lease,control);
            enforceDeadline(run);
            if(outcome(run).executionControl().stopReason()!=null){stop(run,false,"Cancellation requested or deadline reached");return;}
            if(state(run,BINDING)!=null&&Set.of("CANCELLED","FAILED").contains(workspace.get(c.scope(),c.taskId()).status())){
                stop(run,false,"Reconcile the fenced Native workspace");return;
            }
            if(stopForInactiveIdentity(run))return;
            if(!license.codingDispatchEntitlement().licenseValid())throw new SecurityException("Coding dispatch entitlement required");
            if(NativeSiloTaskService.textDelivery(c)&&state(run,TEXT_COMPLETION)!=null){awaitTextCompletion(run);return;}
            var binding=state(run,BINDING);
            if(binding==null){binding=binding(run);save(run,BINDING,binding);}
            else if(state(run,NATIVE_MODEL_WAIT)!=null){if(!awaitModelResume(run))return;}
            else if(control!=null&&control.attempt()>1&&!recoverBinding(run))return;
            if (state(run,SEAL_INTENT)==null&&!ensureSession(run)) return;
            int consecutiveStatusFailures=0;
            for(;;){
                var activeBinding=state(run,BINDING);
                String grant=activeBinding.path("grant").asText(),session=activeBinding.path("sessionId").asText();
                if(control!=null)control.heartbeat("RUNNING",activeBinding.path("nodeId").asText("default"),session,activeBinding.path("executionEpoch").asText());
                var current=outcome(run);if(current.status().terminal())return;
                enforceDeadline(run);
                if(outcome(run).executionControl().stopReason()!=null){stop(run,false,"Task stopped by Runtime");return;}
                if(!Instant.now().isBefore(run.renewAt)&&stopForInactiveIdentity(run))return;
                maintainLease(run);
                JsonNode remote;
                try{remote=client(run).status(grant,session);}
                catch(RuntimeException unavailable){
                    boolean sealingPending=state(run,SEAL_INTENT)!=null;
                    if(!retryableDeliveryFailure(unavailable)
                            ||!sealingPending&&(control!=null||++consecutiveStatusFailures>5))throw unavailable;
                    // The Worker socket can close before the Executor observes a confirmed exit.
                    // Wait for the authoritative state before deciding whether to replace the Worker.
                    Thread.sleep(1000);continue;
                }
                consecutiveStatusFailures=0;
                if(remote.hasNonNull("nodeValidationTerminal"))throw new DeliveryRejected(remote.path("nodeValidationTerminal").asText());
                boolean sealing=remote.path("deliveryInProgress").asBoolean()||state(run,SEAL_INTENT)!=null;
                if(!sealing&&tryStoppedConsoleCompletion(run,remote))return;
                if(!sealing&&!remote.hasNonNull("delivery")&&!invalidProviderRequest(remote)&&modelWaitEligible(run)
                        &&("STOPPED".equals(remote.path("workerState").asText())
                            ||"RECOVERABLE".equals(remote.path("workerState").asText())&&!remote.hasNonNull("startFailure"))
                        && parkForModelFailure(run,activeBinding)){
                    if(!awaitModelResume(run)||!ensureSession(run))return;
                    continue;
                }
                boolean recoverCoding=canResumeCoding(run,activeBinding,remote);
                if(!sealing&&!remote.hasNonNull("delivery")&&(workerNeedsRecovery(remote)||"STOPPED".equals(remote.path("workerState").asText()))
                        &&!invalidProviderRequest(remote)&&!outputLimitReached(remote)&&(recoverCoding||canReplayAnalysis(run))){
                    if(stopForInactiveIdentity(run))return;
                    replaceStoppedBinding(run,activeBinding,false,recoverCoding,remote);
                    if (!ensureSession(run)) return;
                    continue;
                }
                String workerState=remote.path("workerState").asText();
                if(!sealing&&!remote.hasNonNull("delivery")&&("STOPPED".equals(workerState)
                        ||"RECOVERABLE".equals(workerState)&&!remote.hasNonNull("startFailure"))){
                    if(state(run,"native-s3:message-intent")!=null){
                        stop(run,WORKER_STOPPED_WITHOUT_DELIVERY,remote);
                        return;
                    }
                    if("STOPPED".equals(workerState))throw new IllegalStateException(WORKER_STOPPED_WITHOUT_DELIVERY);
                }
                String nativeStatus=remote.path("native").path("status").asText();
                if(!sealing&&Set.of("RUNNING","WAITING_APPROVAL").contains(workerState)
                        &&CodingEngineType.fromContext(c.runtimeContext())==CodingEngineType.OPENCODE
                        &&!NativeSiloTaskService.textDelivery(c)
                        &&!c.runtimeContext().containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT))
                    archiveStableArtifacts(run,activeBinding);
                if (CodingRuntimeContext.isNativeAnalysis(run.c.runtimeContext())
                        && "turn_completed".equals(nativeStatus) && !stopRequested(run)
                        && state(run,ANALYSIS_COMPLETION)==null) {
                    save(run,ANALYSIS_COMPLETION,Map.of("sessionId",session,
                        "turnId",remote.path("native").path("taskId").asText(),"observedAt",Instant.now().toString()));
                }
                if(!sealing&&workerNeedsRecovery(remote)&&!remote.hasNonNull("delivery")){
                    if(stopForInactiveIdentity(run))return;
                    if(recoverStartup(run,activeBinding,remote))continue;
                    return;
                }
                if(!stopRequested(run)) {
                    var currentBinding=state(run,BINDING);
                    var observed=observedSessionBinding(currentBinding,remote,run.c.scope().runId(),run.c.taskId());
                    if(!observed.equals(currentBinding)) save(run,BINDING,observed);
                }
                if(!sealing && !remote.hasNonNull("delivery") && CodingRuntimeContext.isNativeAnalysis(c.runtimeContext())){
                    var pending=state(run,CLOSEOUT);
                    if(pending!=null&&!pending.hasNonNull("ack")){
                        dispatchCloseout(run,remote,activeBinding,pending);
                        Thread.sleep(500);
                        continue;
                    }
                }
                boolean deliveryReady=sealing||"turn_completed".equals(nativeStatus)||remote.hasNonNull("delivery");
                if (deliveryReady && prioritizeAnalysisDelivery(run.c, remote, sealing)) {
                    if (deliverRecoverably(run,remote)) return;
                } else {
                    if (NativeSiloTaskService.textDelivery(c) && state(run,"native-s3:message-ack")==null
                            && !dispatchObjective(run,remote,grant,session)) {
                        Thread.sleep(500);
                        continue;
                    }
                    if(!pollWhileActive(run)){
                        if(!outcome(run).status().terminal())stop(run,false,"Task stopped by Runtime");
                        return;
                    }
                    if(NativeSiloTaskService.textDelivery(c)&&state(run,TEXT_COMPLETION)!=null){
                        awaitTextCompletion(run);
                        return;
                    }
                    if(!sealing&&(!dispatchObjective(run,remote,grant,session)
                            || !dispatchRepair(run,remote,grant,session))){
                        Thread.sleep(500);
                        continue;
                    }
                    if(deliveryReady&&!NativeSiloTaskService.textDelivery(c)&&deliverRecoverably(run,remote))return;
                    if("turn_completed".equals(nativeStatus)&&NativeSiloTaskService.textDelivery(c)
                            &&state(run,TEXT_COMPLETION)==null&&poll(run,"core",true)
                            &&state(run,TEXT_COMPLETION)==null){
                        if(consoleDeliveryAllowed(run)&&boundCompletedTurn(run).isPresent()){
                            stop(run,WORKER_STOPPED_WITHOUT_DELIVERY,null);
                            return;
                        }
                        throw new DeliveryRejected("Native turn completed without a bound text receipt");
                    }
                }
                Thread.sleep(500);
            }
        }catch(CodingContractException lost){if(control!=null)throw lost;if(shuttingDown||Thread.currentThread().isInterrupted())return;log.warn("Native task {} control rejected: {}",c.taskId(),lost.getMessage());if(run!=null)try{if(!outcome(run).status().terminal())stop(run,true,"Native control fence or contract rejected");}catch(RuntimeException unknown){recordControlFailure(run,unknown);}}
        catch(InterruptedException closing){Thread.currentThread().interrupt();if(control!=null)throw new IllegalStateException("Temporal controller interrupted",closing);/* Java restart leaves a durable binding, never a second Agent. */}
        catch(Exception failed){if(control!=null&&!(failed instanceof DeliveryRejected))throw failed instanceof RuntimeException re?re:new IllegalStateException(failed);if(shuttingDown||Thread.currentThread().isInterrupted())return;log.warn("Native task {} failed",c.taskId(),failed);if(run!=null)try{
            if(failed instanceof org.springframework.web.server.ResponseStatusException storage && storage.getStatusCode().value()==507)
                stop(run,true,"EVIDENCE_COMMIT_FAILED: Artifact storage cannot accept the publication");
            else
                stop(run,true,failed.getMessage()==null?failed.getClass().getSimpleName():failed.getMessage());
        }catch(RuntimeException unknown){recordControlFailure(run,unknown);}}
    }

    private boolean modelWaitEligible(Run r){
        var context=r.c.runtimeContext();
        return (stagedCodingBudget(r)||CodingRuntimeContext.isInterpretationPlanning(context)&&!NativeExecutionCatalog.isDirect(r.c)
                ||CodingRuntimeContext.isNativeAnalysis(context)||context.containsKey(CodingRuntimeContext.NATIVE_BUSINESS_NODE))
            &&!context.containsKey("publishedTemplate")&&!context.containsKey("internetSearch")&&!context.containsKey("documentSearch")&&!context.containsKey("businessResources")
            &&r.c.authorization().networkPolicy()==CodingTaskContract.NetworkPolicy.NONE
            &&state(r,ANALYSIS_COMPLETION)==null&&state(r,NATIVE_TURN_COMPLETION)==null&&state(r,PLAN_CHECKPOINT)==null
            &&state(r,"native-s3:message-intent")!=null
            &&"RUNNING".equals(workspace.get(r.c.scope(),r.c.taskId()).status());
    }
    private boolean stagedCodingBudget(Run r){
        var binding=state(r,BINDING);
        return binding!=null&&binding.hasNonNull("codingModelStageCalls");
    }
    private boolean approvedCodingStage(Run r){
        var waiting=state(r,NATIVE_MODEL_WAIT);
        return waiting!=null&&waiting.hasNonNull("resumeRequestedAt")&&STAGE_BUDGET.equals(waiting.path("reason").asText());
    }

    private boolean parkForModelFailure(Run r,JsonNode binding){
        try{if(!pollWhileActive(r))return false;}
        catch(NativeS3NodeClient.NodeException absent){if(absent.status()!=404)throw absent;}
        var scope=r.c.scope();String task=r.c.taskId(),session=binding.path("sessionId").asText();
        var last=tasks.nativeTelemetry(scope,task,"model").stream().filter(row->session.equals(row.path("nativeSessionId").asText()))
            .filter(row->row.hasNonNull("finishedAt")).max(Comparator.comparing(row->row.path("finishedAt").asText()));
        var rejection=tasks.nativeTelemetry(scope,task,"model-admission").stream()
            .filter(row->session.equals(row.path("nativeSessionId").asText())&&row.path("timestamp").asText()
                .compareTo(last.map(value->value.path("finishedAt").asText()).orElse(""))>=0)
            .max(Comparator.comparing(row->row.path("timestamp").asText()));
        String reason=rejection.map(NativeS3CodingAdapter::modelWaitReason)
            .orElseGet(()->last.filter(row->"FAILED".equals(row.path("status").asText()))
                .map(NativeS3CodingAdapter::modelWaitReason).orElse(null));
        if(reason==null||stopRequested(r)||stagedCodingBudget(r)&&!STAGE_BUDGET.equals(reason))return false;
        var stopped=recoveryStop(r,binding,binding.path("nodeId").asText("default"));
        var proof=stopReference(r,stopped);reconcile(r,proof);
        tasks.waitForNativeModel(scope,task,r.lease,session,reason,proof);
        return true;
    }

    static String modelWaitReason(JsonNode receipt){
        String code=receipt.path("code").asText(receipt.path("errorCode").asText());
        if(STAGE_BUDGET.equals(code)&&!receipt.path("providerDispatched").asBoolean(true))return code;
        if(Set.of("MODEL_ACCOUNT_UNAVAILABLE","MODEL_CREDENTIAL_OR_PERMISSION").contains(code))return code;
        // A local admission or budget rejection is distinct from an unavailable provider.
        if(receipt.hasNonNull("code"))return null;
        var category=receipt.path("modelFailureCategory").asText();
        var accountErrors=Set.of("insufficient_quota","insufficient_user_quota","arrearage","account_arrearage",
            "account_deactivated","billing_hard_limit_reached","balance_insufficient");
        int status=receipt.path("httpStatus").asInt();
        if(status==402||"account_unavailable".equals(category)
                ||accountErrors.contains(receipt.path("providerErrorCode").asText().toLowerCase(Locale.ROOT))
                ||accountErrors.contains(receipt.path("providerErrorType").asText().toLowerCase(Locale.ROOT)))return "MODEL_ACCOUNT_UNAVAILABLE";
        if(status==401||status==403||"credential_or_permission".equals(category))return "MODEL_CREDENTIAL_OR_PERMISSION";
        if(status==429)return "MODEL_RATE_LIMITED";
        if(status==503||status==504||Set.of("UPSTREAM_TIMEOUT","GATEWAY_UPSTREAM_TIMEOUT","GATEWAY_FIRST_PACKET_TIMEOUT",
                "UPSTREAM_CONNECTION_FAILURE","UPSTREAM_DNS_FAILURE").contains(code))return "MODEL_TEMPORARILY_UNAVAILABLE";
        return null;
    }

    private boolean awaitModelResume(Run r)throws InterruptedException{
        for(;;){
            enforceDeadline(r);
            if(stopRequested(r)){stop(r,false,"Task stopped while waiting for model recovery");return false;}
            var wait=state(r,NATIVE_MODEL_WAIT);if(wait==null)return true;
            if(!wait.hasNonNull("resumeRequestedAt")&&modelResumeDue(wait)){
                tasks.requestAutomaticNativeModelResume(r.c.scope(),r.c.taskId());
                wait=state(r,NATIVE_MODEL_WAIT);
            }
            var binding=state(r,BINDING);
            if(wait.hasNonNull("resumeRequestedAt")){
                if(stopForInactiveIdentity(r))return false;
                replaceStoppedBinding(r,binding,false,approvedCodingStage(r));
                return true;
            }
            if(r.control==null)return false;
            if(!Instant.now().isBefore(r.renewAt)&&stopForInactiveIdentity(r))return false;
            maintainLease(r);
            r.control.heartbeat("WAITING_MODEL",binding.path("nodeId").asText("default"),
                binding.path("sessionId").asText(),binding.path("executionEpoch").asText());
            Thread.sleep(1000);
        }
    }
    private static boolean modelResumeDue(JsonNode wait){
        return wait.hasNonNull("automaticResumeAt")&&!Instant.now().isBefore(Instant.parse(wait.path("automaticResumeAt").asText()));
    }
    private boolean ensureSession(Run r) throws InterruptedException {
        var binding=state(r,BINDING);
        String grant=binding.path("grant").asText(),session=binding.path("sessionId").asText();
        if (!awaitElasticNode(r,binding)) return false;
        try {
            client(r).status(grant,session);
            return true;
        } catch (NativeS3NodeClient.NodeException absent) {
            if(finishRejectedAdmission(r,binding,absent))return false;
            if(absent.status()!=404||state(r,"native-s3:message-intent")!=null)throw absent;
        }
        while (true) {
            enforceDeadline(r);
            var current = outcome(r);
            if (current.status().terminal()) return false;
            if (current.executionControl().stopReason() != null) {
                stop(r, false, "Task stopped while waiting for Native Worker");
                return false;
            }
            if (!Instant.now().isBefore(r.renewAt) && stopForInactiveIdentity(r)) return false;
            maintainLease(r);
            assertCurrent(r);
            try {
                // Each retry signs fresh URLs for the same frozen object versions.
                if(binding.hasNonNull("siloRecoverySha256")){
                    var snapshot=continuationCheckpoint(r.c).orElseThrow(()->
                        new IllegalStateException("Authorized continuation checkpoint is unavailable"));
                    if(!binding.path("siloRecoverySha256").asText().equals(snapshot.sha256()))
                        throw new SecurityException("Continuation checkpoint generation changed");
                    client(r).create(grant,inputCapabilities(r.c),"create-"+session,
                        recoveryCheckpoints.restoreCapabilities(snapshot));
                }else client(r).create(grant,inputCapabilities(r.c),"create-"+session);
                return true;
            } catch (NativeS3NodeClient.NodeException rejected) {
                if(finishRejectedAdmission(r,binding,rejected))return false;
                if (rejected.status() != 429) throw rejected;
                String node=binding.path("nodeId").asText("default");
                if (r.control != null) r.control.heartbeat("WAITING_NATIVE_CAPACITY",
                    node, session, binding.path("executionEpoch").asText());
                if ("NATIVE_CAPACITY_FULL".equals(rejected.protocolCode()) && r.control != null
                        && CodingEngineType.fromContext(r.c.runtimeContext())==CodingEngineType.OPENCODE
                        && !r.c.runtimeContext().containsKey("continuationParentTask")
                        && state(r,"native-s3:message-intent")==null) {
                    // The broker returns this admission 429 before persisting the session.
                    // Routing and planning also need a slot before analysis can begin.
                    // Never move a session after an ambiguous response or a submitted turn.
                    String next=settings.overflowNode(node);
                    if (!node.equals(next)) {
                        binding=((ObjectNode)binding.deepCopy()).put("nodeId",next);
                        save(r,BINDING,binding);
                        if (!awaitElasticNode(r,binding)) return false;
                        continue;
                    }
                }
                Thread.sleep(3000);
            }
        }
    }
    private boolean awaitElasticNode(Run r,JsonNode binding) throws InterruptedException {
        String node=binding.path("nodeId").asText("default");
        if (!settings.elasticNode(node)) return true;
        while (true) {
            enforceDeadline(r);
            if (stopRequested(r)) { stop(r,false,"Task stopped while waiting for its OpenCode node"); return false; }
            maintainLease(r);
            assertCurrent(r);
            settings.requestElasticNode(node);
            try { settings.client(node).requireNativeIdentity(); return true; }
            catch (RuntimeException offline) {
                if (r.control != null) r.control.heartbeat("WAITING_NATIVE_CAPACITY",node,
                    binding.path("sessionId").asText(),binding.path("executionEpoch").asText());
                Thread.sleep(3000);
            }
        }
    }
    private boolean finishRejectedAdmission(Run r,JsonNode binding,NativeS3NodeClient.NodeException rejected){
        boolean missingCheckpoint="NATIVE_CHECKPOINT_UNAVAILABLE".equals(rejected.protocolCode());
        if((rejected.status()!=403&&!missingCheckpoint)||state(r,"native-s3:message-intent")!=null
                ||tasks.hasStartedOperations(r.c.scope(),r.c.taskId()))return false;
        String reason="执行节点拒绝任务授权（HTTP 403）。请检查所选执行引擎的工具权限配置。";
        if (missingCheckpoint) reason = OpenCodeModelTurn.CHECKPOINT_UNAVAILABLE;
        requestStartupFailureStop(r,reason);
        var stopped=recoveryStop(r,binding,binding.path("nodeId").asText("default"));
        stop(r,reason,stopped);
        return true;
    }
    private static boolean workerNeedsRecovery(JsonNode remote){
        return Set.of("START_FAILED","RECOVERABLE").contains(remote.path("workerState").asText());
    }
    private boolean recoverStartup(Run r,JsonNode binding,JsonNode remote) throws InterruptedException {
        boolean beforeDispatch=state(r,"native-s3:message-intent")==null&&!tasks.hasStartedOperations(r.c.scope(),r.c.taskId());
        var failure=remote.path("startFailure");
        int status=failure.path("httpStatus").asInt();
        boolean rejected=status>=400&&status<500&&status!=408&&status!=429;
        if(beforeDispatch&&!binding.hasNonNull("codingRecoveryFrom")&&!rejected&&state(r,STARTUP_RETRY)==null){
            replaceStoppedBinding(r,binding,true);
            return ensureSession(r);
        }
        String reason=workerFailureSummary(failure,beforeDispatch);
        requestStartupFailureStop(r,reason);
        stop(r,false,reason);
        return false;
    }
    private void requestStartupFailureStop(Run r,String reason){
        guarded(r,()->{
            if(outcome(r).executionControl().stopReason()==null){
                save(r,STARTUP_FAILURE,reason);
                tasks.requestFailureStop(r.c.scope(),r.c.taskId(),r.lease,outcome(r).revision(),reason);
                var ws=workspace.get(r.c.scope(),r.c.taskId());
                if("RUNNING".equals(ws.status()))workspace.failActive(r.c.scope(),r.c.taskId(),ws.epoch(),reason);
            }
            return null;
        });
    }
    private static String workerFailureSummary(JsonNode failure,boolean beforeDispatch){
        if ("NATIVE_CHECKPOINT_UNAVAILABLE".equals(failure.path("code").asText()))
            return OpenCodeModelTurn.CHECKPOINT_UNAVAILABLE;
        String stage=switch(failure.path("stage").asText()){
            case "model_binding" -> "模型绑定";
            case "model_discovery" -> "网关模型目录查询";
            case "worker_allocation" -> "执行容器分配";
            case "workspace_inputs" -> "工作区准备";
            case "skills_and_assets" -> "技能与资源准备";
            case "worker_launch","worker_api_ready" -> "执行容器启动";
            case "native_session" -> "会话初始化";
            default -> "执行会话";
        };
        int status=failure.path("httpStatus").asInt();
        return stage+"失败"+(status>=400&&status<=599?"（HTTP "+status+"）":"")
            +(beforeDispatch?"，任务未下发给 Native Worker":"，执行已停止并保留记录");
    }
    private boolean dispatchObjective(Run r,JsonNode remote,String grant,String session){
        if(state(r,"native-s3:message-ack")!=null||remote.hasNonNull("delivery"))return true;
        if(recoveredCompletedTurn(r,remote))
            return "turn_completed".equals(remote.path("native").path("status").asText());
        var intent=state(r,"native-s3:message-intent");
        boolean ready="READY".equals(remote.path("workerState").asText());
        if(intent==null){
            if(!ready)return false;
            if(deterministicCodingDelivery(r)&&!remote.path("native").path("codingDelivery").asBoolean())
                throw new IllegalStateException("Native Worker did not verify the Coding delivery baseline");
            intent=json.valueToTree(Map.of("messageId","objective-"+session,
                "text",objectiveForBinding(r),"persistedAt",Instant.now().toString()));
            save(r,"native-s3:message-intent",intent);
        }else if(!remote.path("native").path("messageReceipts").asBoolean()){
            // Previous releases omit the capability. Continue observing actual work,
            // but never replay an uncertain legacy dispatch on an idle worker.
            if(ready)throw new IllegalStateException("NATIVE_MESSAGE_RECEIPT_UNAVAILABLE");
            return true;
        }
        var receipt=sendWithReceipt(r,remote,grant,session,intent.path("messageId").asText(),
            intent.hasNonNull("text")?intent.path("text").asText():objectiveForBinding(r),ready,"native-s3:objective-send-attempts",null);
        if(receipt==null)return false;
        save(r,"native-s3:message-ack",receipt);
        log.info("Native objective acknowledged runId={} taskId={} sessionId={} messageId={}",
            r.c.scope().runId(),r.c.taskId(),session,intent.path("messageId").asText());
        return true;
    }
    private boolean recoveredCompletedTurn(Run r,JsonNode remote){
        return state(r,BINDING).hasNonNull("codingRecoveryFrom")
            &&"COMPLETED_TURN".equals(remote.path("codingRecovery").path("mode").asText());
    }
    private JsonNode sendWithReceipt(Run r,JsonNode remote,String grant,String session,String key,String text,
                                     boolean ready,String attemptsKey,JsonNode continuation){
        var node=client(r);
        if(remote.path("native").path("messageReceipts").asBoolean()){
            JsonNode observed;
            try {
                observed=node.messageReceipt(grant,session,key);
            } catch (NativeS3NodeClient.TransportException unavailable) {
                if (Thread.currentThread().isInterrupted()) throw unavailable;
                return null;
            } catch (NativeS3NodeClient.NodeException rejected) {
                if (rejected.status()<500) throw rejected;
                return null;
            }
            if(!key.equals(observed.path("messageId").asText()))throw new IllegalStateException("Native message receipt binding differs");
            if(observed.hasNonNull("receipt"))return observed.get("receipt");
        }
        if(!ready)return null;
        var attempts=state(r,attemptsKey);
        int count=attempts==null?0:attempts.path("count").asInt();
        if(count>=3)throw new IllegalStateException("NATIVE_MESSAGE_DISPATCH_EXHAUSTED");
        save(r,attemptsKey,Map.of("count",count+1));
        assertCurrent(r);
        try{return continuation==null ? node.message(grant,session,text,key)
            : node.continueTurn(grant,session,text,key,continuation);}
        catch(NativeS3NodeClient.TransportException unknown){return null;}
        catch(NativeS3NodeClient.NodeException rejected){if(rejected.status()>=500)return null;throw rejected;}
    }
    private boolean dispatchRepair(Run r,JsonNode remote,String grant,String session){
        if(CodingRuntimeContext.isNativeAnalysis(r.c.runtimeContext()))return true;
        var pending=state(r,"native-s3:repair-intent");
        if(pending==null)return true;
        String version=pending.path("version").asText();
        var current=state(r,"native-s3:delivery-version");
        if(current!=null&&!version.equals(current.path("version").asText())){
            save(r,"native-s3:repair-intent",null);
            return true;
        }
        String attemptsKey="native-s3:repair-send:"+version;
        if(state(r,ANALYSIS_REPLAY)!=null)attemptsKey+=":"+session;
        var attempts=state(r,attemptsKey);
        if(attempts!=null&&!remote.path("native").path("messageReceipts").asBoolean())
            throw new IllegalStateException("NATIVE_REPAIR_RECEIPT_UNAVAILABLE");
        var receipt=sendWithReceipt(r,remote,grant,session,"delivery-rejection-"+version,pending.path("text").asText(),
            "turn_completed".equals(remote.path("native").path("status").asText()),attemptsKey,pending.get("continuation"));
        if(receipt==null)return false;
        int next=Integer.parseInt(version.substring(1))+1;
        var acknowledged=(ObjectNode)pending.deepCopy();
        acknowledged.put("version","v"+next);
        acknowledged.set("ack",receipt);
        acknowledged.remove("text");
        save(r,"native-s3:delivery-version",acknowledged);
        save(r,"native-s3:repair-intent",null);
        return false; // The remote status predates repair dispatch; refresh it.
    }
    private JsonNode binding(Run r){return binding(r,null,false);}
    private JsonNode binding(Run r,String previousSession,boolean recoverCoding){
        var c=r.c;var frozen=inputs.requireAuthorized(c);var ws=workspace.get(c.scope(),c.taskId());var policy=workspace.transferPolicy(c.scope(),c.taskId(),ws.epoch());
        if(c.runtimeContext().containsKey("continuationSourceSession")){
            inputs.continuationInputs(c);
            if(c.runtimeContext().get(CodingRuntimeContext.ANALYSIS_CONTINUATION_ORIGIN) instanceof String origin)
                executionCatalog.requireContinuationSources(c.scope(),origin);
        }
        var files=inputCapabilities(c);
        String session="native-"+UUID.randomUUID();var grant=new LinkedHashMap<String,Object>();
        grant.put("version",2);grant.put("tenantId",c.scope().tenantId());grant.put("userId",c.scope().userId());grant.put("taskId",c.taskId());grant.put("sessionId",session);grant.put("workspaceRef","project");
        boolean openCode=CodingEngineType.fromContext(c.runtimeContext())==CodingEngineType.OPENCODE;
        if(openCode)
            grant.put("engineType", CodingEngineType.OPENCODE.name());
        grant.put("modelAttemptId",c.taskId()+"-fence-"+r.lease.fencingToken());
        grant.put("modelProfile",settings.profile(frozen.get("selectedModel").toString()));if(settings.dynamicModels)grant.put("runtimeModel",settings.descriptor(frozen.get("selectedModel").toString()));grant.put("budgetPolicy",Map.of("status","DEFERRED_STAGE_2_REVIEW"));
        if(NativeSiloTaskService.studio(c)){
            var used=outcome(r).usage().consumed();
            if (openCode) grant.put("openCodeStudio", "python".equals(((Map<?,?>)frozen.get("studio")).get("dialect"))
                ? "PYTHON" : "SQL");
            grant.put("studioBudget",Map.of("modelCalls",remaining(c.budget().maxModelCalls(),used.modelCalls()),
                "modelTokens",remaining(c.budget().maxModelTokens(),used.modelTokens())));
        }
        grant.put("toolPermissions",openCode ? c.authorization().allowedTools().stream()
            .filter(tool -> !NativeSiloTaskService.openCodeRuntimeTool(tool) && !NativeSiloTaskService.STUDIO_TOOLS.contains(tool)).toList() : c.authorization().allowedTools());grant.put("dataPermissions",List.of());grant.put("networkPolicy","broker-only");grant.put("expiresAt",c.budget().deadlineAt().toEpochMilli());grant.put("runtimeProfile","native-python-silo-v1");
        if(!c.budget().hasDeadline())grant.put("userManagedDeadline",true);
        grant.put("deliveryBinding",Map.of("tenantId",c.scope().tenantId(),"taskId",c.taskId(),"runId",c.scope().runId(),"inputSnapshotVersion",ws.snapshotVersion()));
        String analysisDelivery="";
        boolean planning=CodingRuntimeContext.isInterpretationPlanning(c.runtimeContext());
        boolean analysis=CodingRuntimeContext.isNativeAnalysis(c.runtimeContext());
        if(openCode && analysis)
            grant.put("budgetPolicy", Map.of("status","DEFERRED_STAGE_2_REVIEW","analysis",engineBudget(c.budget().maxMemoryBytes())));
        boolean analysisModelBudget=planning||analysis;
        boolean codingModelBudget=!analysisModelBudget&&CodingRuntimeContext.enforcesNativeModelBudget(c.runtimeContext(),c.budget());
        if(analysisModelBudget)
            grant.put("analysisModelBudget",true);
        if(codingModelBudget)grant.put("codingModelBudget",true);
        if(c.runtimeContext().get("analysisMetadataPath") instanceof String path){
            if(files.stream().noneMatch(file->file.path().equals(path)))
                throw new IllegalStateException("Analysis metadata is absent from the frozen input inventory");
            grant.put("analysisMetadataPath",path);
        }
        if(c.runtimeContext().get(CodingRuntimeContext.PUBLISHED_ANALYSIS_PROGRAM) instanceof Map<?,?> program){
            if(files.stream().noneMatch(file -> file.path().equals(program.get("path"))
                    && file.sha256().equals(program.get("sha256")) && file.size()==((Number)program.get("size")).longValue()))
                throw new SecurityException("Published analysis program differs from frozen input");
            grant.put(CodingRuntimeContext.PUBLISHED_ANALYSIS_PROGRAM,program);
        }
        var kind=c.runtimeContext().get(CodingRuntimeContext.NATIVE_TASK_KIND);
        if(NativeCodingTasks.supportsContinuation(c))
            grant.put("continuationInputSha256",client(r).continuationInputHash(files));
        if(!recoverCoding&&c.runtimeContext().get("continuationSourceSession") instanceof String parentSession){
            grant.put("continueCodingSession",parentSession);
            continuationCheckpoint(c).ifPresent(snapshot->grant.put("siloRecoverySha256",snapshot.sha256()));
            if (c.runtimeContext().containsKey(CodingRuntimeContext.NATIVE_DIALOG_USER_SHA256))
                stoppedDialogContinuation(c,parentSession).ifPresent(previous ->
                    grant.put("openCodeDialogReplacesTask",previous));
        }
        if(c.runtimeContext().containsKey(NativeSiloTaskService.FROZEN_REPLAY))grant.put("frozenReplay",true);
        var nodeArtifactContract=c.runtimeContext().get(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT);
        boolean codingDelivery=!NativeSiloTaskService.textDelivery(c)&&"GENERIC".equals(kind)&&nodeArtifactContract==null
            &&!c.runtimeContext().containsKey(CodingRuntimeContext.NATIVE_BUSINESS_NODE)
            &&!Boolean.TRUE.equals(c.runtimeContext().get(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE))
            &&!com.chatchat.common.runtime.coding.VisualReportMode.active(c.runtimeContext())
            &&!com.chatchat.common.runtime.coding.ReportPresentation.composable(c.runtimeContext());
        if(recoverCoding)codingDelivery=deterministicCodingDelivery(r);
        if(codingDelivery)grant.put("codingDeliveryTypes",c.objective().deliverables().stream().distinct().toList());
        var priorStage=state(r,BINDING);
        long hardCalls=c.budget().maxModelCalls();
        long resumeCalls=codingModelResumeCalls>0?codingModelResumeCalls:codingModelStageCalls;
        long stageSize=priorStage==null?resumeCalls:priorStage.path("codingModelStageSize").asLong(-1);
        long stageLimit=priorStage==null?codingModelStageCalls:priorStage.path("codingModelStageCalls").asLong(-1);
        boolean budgetResume=recoverCoding&&approvedCodingStage(r);
        if(budgetResume)stageLimit+=Math.min(stageSize,hardCalls-stageLimit);
        if(codingDelivery&&codingModelBudget&&LOCAL_CODING_TOOLS.containsAll(c.authorization().allowedTools())
                &&c.authorization().networkPolicy()==CodingTaskContract.NetworkPolicy.NONE&&stageLimit>0&&stageLimit<hardCalls)
            grant.put("codingModelStageCalls",stageLimit);
        if(budgetResume)grant.put("resumeCodingBudget",true);
        if(nodeArtifactContract!=null){
            grant.put("nodeArtifactContract",nodeArtifactContract);
            if(previousSession!=null)grant.put("resumeArtifactSession",previousSession);
        }
        if(recoverCoding)grant.put("resumeCodingSession",previousSession);
        if(kind!=null)grant.put("nativeTaskKind",kind);
        if(CodingEngineType.fromContext(c.runtimeContext())==CodingEngineType.OPENCODE&&"GENERIC".equals(kind)
                &&nodeArtifactContract==null&&Boolean.TRUE.equals(c.runtimeContext().get(CodingRuntimeContext.NATIVE_USER_ATTACHMENTS)))
            grant.put("openCodeAttachments",true);
        if(com.chatchat.common.runtime.coding.ReportPresentation.composable(c.runtimeContext()))
            grant.put("composableReport",true);
        if(com.chatchat.common.runtime.coding.VisualReportMode.active(c.runtimeContext()))
            grant.put("chartOutputMode",com.chatchat.common.runtime.coding.ReportPresentation.outputMode(c.runtimeContext()).name());
        if(openCode&&"GENERIC".equals(kind)&&nodeArtifactContract==null&&!codingDelivery
                &&grant.containsKey("chartOutputMode")&&c.objective().deliverables().contains("REPORT")){
            grant.put("openCodeReportRecovery",true);
            if(c.objective().deliverables().contains("RESULT"))grant.put("openCodeReportResultRecovery",true);
        }
        if(Boolean.TRUE.equals(c.runtimeContext().get(CodingRuntimeContext.OPENCODE_QUESTIONS)))
            grant.put("openCodeQuestions",true);
        if(Boolean.TRUE.equals(c.runtimeContext().get(CodingRuntimeContext.NATIVE_ANALYSIS_TEXT)))
            grant.put("nativeAnalysisText",true);
        if(analysis){
            if(c.runtimeContext().get(CodingRuntimeContext.DELIVERY_RULES) instanceof List<?> rules){
                grant.put("deliveryRules",rules);
                analysisDelivery="contract";
            }else if(Set.copyOf((List<?>)frozen.get("artifactTypes")).equals(Set.of("REPORT","RESULT"))){
                analysisDelivery=com.chatchat.common.runtime.coding.VisualReportMode.active(c.runtimeContext())?"visual":"plain";
                grant.put("analysisDelivery",analysisDelivery);
            }
        }
        if(openCode&&nodeArtifactContract==null&&!planning&&!NativeSiloTaskService.studio(c)
                &&!c.runtimeContext().containsKey(CodingRuntimeContext.PUBLISHED_ANALYSIS_PROGRAM)
                &&c.authorization().allowedTools().contains("python_execute")
                &&openCodeShellAvailable(openCodeOciShell,openCodeOciShellSwitchFile))
            grant.put("openCodeOciShell",true);
        grant.put("runtimeTools",c.authorization().allowedTools().stream().filter(t->openCode ? NativeSiloTaskService.openCodeRuntimeTool(t) || NativeSiloTaskService.studio(c) && NativeSiloTaskService.STUDIO_TOOLS.contains(t)
            : Set.of("agent_skill_read","workspace_metadata","workspace_validate","execute_published_template").contains(t)||com.chatchat.api.runtime.coding.knowledge.CodingInternetAccess.NATIVE_TOOLS.contains(t)||com.chatchat.api.runtime.coding.knowledge.CodingDocumentSearchAccess.NATIVE_TOOLS.contains(t)).toList());
        grant.put("s3",Map.of("origin",policy.get("origin"),"inputPrefix",policy.get("inputPrefix"),"outputPrefix",policy.get("outputPrefix"),"inputManifestSha256",client(r).inputManifestHash(files)));
        boolean hostReportDelivery=Boolean.TRUE.equals(grant.get("openCodeOciShell"))
            &&Boolean.TRUE.equals(grant.get("openCodeReportRecovery"));
        boolean flexibleReport=(hostReportDelivery || openCode&&codingDelivery)
            && c.objective().deliverables().equals(List.of("REPORT")) && frozen.getOrDefault("resultSchema",Map.of()) instanceof Map<?,?> schema
            && schema.isEmpty();
        if(flexibleReport) grant.put("deliveryRules",NativeDeliveryPolicy.freeze(List.of("REPORT"),c.runtimeContext(),true));
        String node=openCode&&priorStage!=null?priorStage.path("nodeId").asText("default"):nodeFor(c);
        ObjectNode binding=json.valueToTree(Map.of("sessionId",session,"grant",client(r).signGrant(grant,settings.issuerKey),"transportEpoch",ws.epoch(),"nodeId",node,"executionEpoch",UUID.randomUUID().toString(),"workflowId",r.control==null?"":r.control.workflowId(),"fencingToken",r.lease.fencingToken(),"analysisDelivery",analysisDelivery,"analysisModelBudget",analysisModelBudget));
        if(codingModelBudget)binding.put("codingModelBudget",true);
        if(codingDelivery)binding.put("codingDelivery",true);
        if(hostReportDelivery)binding.put("hostReportDelivery",true);
        if(flexibleReport)binding.set(CodingRuntimeContext.DELIVERY_RULES,json.valueToTree(grant.get("deliveryRules")));
        if(grant.containsKey("codingModelStageCalls")){
            binding.put("codingModelStageCalls",stageLimit);
            binding.put("codingModelStageSize",stageSize);
        }
        if(budgetResume)binding.put("resumedCodingBudget",true);
        if(recoverCoding)binding.put("codingRecoveryFrom",previousSession);
        if(grant.containsKey("siloRecoverySha256"))binding.put("siloRecoverySha256",grant.get("siloRecoverySha256").toString());
        if(grant.containsKey("continuationInputSha256"))binding.put("continuationInputSha256",grant.get("continuationInputSha256").toString());
        return binding;
    }
    private Optional<NativeOpenCodeCheckpointStore.RestorePlan> continuationCheckpoint(CodingTaskContract c){
        if(recoveryCheckpoints==null||CodingEngineType.fromContext(c.runtimeContext())!=CodingEngineType.OPENCODE
                ||!(c.runtimeContext().get("continuationParentTask") instanceof String parent)
                ||!(c.runtimeContext().get("continuationSourceSession") instanceof String session))return Optional.empty();
        var outcome=tasks.get(c.scope(),parent);
        if(outcome.status()!=Status.COMPLETED||!outcome.executionControl().executorStopped()
                ||outcome.executionControl().reconciliationRequired())return Optional.empty();
        return recoveryCheckpoints.restorePlan(tasks.contract(c.scope(),parent),session);
    }

    private List<NativeS3NodeClient.Input> inputCapabilities(CodingTaskContract task) {
        return inputs.inputCapabilities(task).stream().map(capability -> {
            var input = capability.input();
            return new NativeS3NodeClient.Input(input.path(), input.size(), input.sha256(),
                input.objectVersion(), capability.url());
        }).toList();
    }
    private boolean recoverBinding(Run r)throws InterruptedException{
        if(state(r,SEAL_INTENT)!=null)return true;
        var prior=state(r,BINDING);boolean restart;boolean recoverCoding=false;
        JsonNode remote=null;
        try{remote=client(r).status(prior.path("grant").asText(),prior.path("sessionId").asText());restart="STOPPED".equals(remote.path("workerState").asText())&&!remote.hasNonNull("delivery");recoverCoding=restart&&canResumeCoding(r,prior,remote);}
        catch(NativeS3NodeClient.NodeException error){if(error.status()!=404&&error.status()<500)throw error;restart=true;}
        catch(IllegalStateException unavailable){if(unavailable.getCause()==null)throw unavailable;restart=true;}
        if(!restart)return true; // Observe the original live Session.
        if(remote!=null&&tryStoppedConsoleCompletion(r,remote))return false;
        if(!invalidProviderRequest(remote)&&modelWaitEligible(r)&&parkForModelFailure(r,prior))return awaitModelResume(r);
        if(state(r,STARTUP_RETRY)!=null&&state(r,"native-s3:message-intent")==null)return true;
        if(state(r,"native-s3:message-intent")!=null&&(invalidProviderRequest(remote)||!recoverCoding&&(outputLimitReached(remote)||!canReplayAnalysis(r)))){
            var stopped=recoveryStop(r,prior,prior.path("nodeId").asText("default"));
            if(remote!=null)for(String field:List.of("workerTerminationReason","workerStopDiagnostic"))
                if(remote.hasNonNull(field))((ObjectNode)stopped).set(field,remote.path(field));
            stop(r,WORKER_STOPPED_WITHOUT_DELIVERY,stopped);
            return false;
        }
        replaceStoppedBinding(r,prior,false,recoverCoding);
        return true;
    }
    private boolean canResumeCoding(Run r,JsonNode binding,JsonNode remote){
        var context=r.c.runtimeContext();
        boolean openCode=CodingEngineType.fromContext(context)==CodingEngineType.OPENCODE;
        var tools=r.c.authorization().allowedTools();
        boolean localTools=tools.stream().allMatch(tool->openCode?
            ("python_execute".equals(tool)||!"run_commands".equals(tool)&&LOCAL_CODING_TOOLS.contains(tool)):
            LOCAL_CODING_TOOLS.contains(tool));
        return remote.path("codingHistoryRecovery").asBoolean()
            &&(openCode?"worker-lost".equals(remote.path("workerTerminationReason").asText())
                &&binding.path("coreSessionId").asText("").matches("ses_[A-Za-z0-9_-]{1,128}"):
                Set.of("worker-lost","broker-lost-after-completion").contains(remote.path("workerTerminationReason").asText()))
            && "GENERIC".equals(context.get(CodingRuntimeContext.NATIVE_TASK_KIND))
            && !context.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
            && !com.chatchat.common.runtime.coding.ReportPresentation.composable(context)
            && !context.containsKey("publishedTemplate")&&!NativeSiloTaskService.studio(r.c)
            && localTools
            && r.c.authorization().networkPolicy()==CodingTaskContract.NetworkPolicy.NONE
            && (openCode?settings.hasLiveNode(binding.path("nodeId").asText())
                :settings.nodeId().equals(binding.path("nodeId").asText()))
            && state(r,"native-s3:message-intent")!=null&&codingReplacements(r)<Math.max(0,Math.min(5,maxCodingReplacements))
            && !stopRequested(r)&&"RUNNING".equals(workspace.get(r.c.scope(),r.c.taskId()).status());
    }
    private int codingReplacements(Run r){
        var recovery=state(r,CODING_RECOVERY);
        return recovery==null?0:recovery.path("count").asInt(1);
    }
    private boolean canReplayAnalysis(Run r){
        // Native analysis reuses immutable inputs. Tasks with an external business
        // callback must reconcile that callback through its own execution contract.
        return state(r,"native-s3:message-intent")!=null
            && state(r,ANALYSIS_REPLAY)==null
            && state(r,ANALYSIS_COMPLETION)==null&&state(r,NATIVE_TURN_COMPLETION)==null
            && CodingRuntimeContext.isNativeAnalysis(r.c.runtimeContext())
            && !r.c.runtimeContext().containsKey(CodingRuntimeContext.PUBLISHED_ANALYSIS_PROGRAM)
            && !r.c.runtimeContext().containsKey("publishedTemplate")
            && !NativeSiloTaskService.studio(r.c)
            && r.c.authorization().networkPolicy()==CodingTaskContract.NetworkPolicy.NONE
            && "RUNNING".equals(workspace.get(r.c.scope(),r.c.taskId()).status());
    }
    private void replaceStoppedBinding(Run r,JsonNode prior,boolean startupRetry){replaceStoppedBinding(r,prior,startupRetry,false);}
    private void replaceStoppedBinding(Run r,JsonNode prior,boolean startupRetry,boolean recoverCoding){
        replaceStoppedBinding(r,prior,startupRetry,recoverCoding,null);
    }
    private void replaceStoppedBinding(Run r,JsonNode prior,boolean startupRetry,boolean recoverCoding,JsonNode observed){
        boolean dispatched=state(r,"native-s3:message-intent")!=null;
        var awaitingModel=state(r,NATIVE_MODEL_WAIT);
        boolean resumedModel=awaitingModel!=null&&awaitingModel.hasNonNull("resumeRequestedAt")
            &&prior.path("sessionId").asText().equals(awaitingModel.path("sessionId").asText());
        if(dispatched&&!resumedModel&&!recoverCoding&&!canReplayAnalysis(r))
            throw new IllegalStateException("NATIVE_DISPATCH_REQUIRES_STOP_RECONCILIATION");
        String node=prior.path("nodeId").asText("default");
        if(r.control!=null)r.control.heartbeat("RECOVERING",node,prior.path("sessionId").asText(),prior.path("executionEpoch").asText());
        boolean primaryProof=recoverCoding&&CodingEngineType.fromContext(r.c.runtimeContext())==CodingEngineType.OPENCODE
            &&observed!=null&&settings.hasLiveNode(node)
            &&prior.path("sessionId").equals(observed.path("sessionId"))
            &&prior.path("workerId").isTextual()&&prior.path("workerId").equals(observed.path("workerId"))
            &&observed.path("revoked").asBoolean()&&workerStopped(observed)
            &&observed.path("stopProof").path("allocationFenced").asBoolean();
        var stopped=primaryProof?observed:recoveryStop(r,prior,node);
        var proof=stopped.path("stopProof");
        if(recoverCoding&&(!poll(r,"provider",true)||!poll(r,"core",true)))
            throw new IllegalStateException("Native task stopped during recovery reconciliation");
        if(proof.hasNonNull("containerId"))reconcile(r,stopReference(r,stopped));
        else if(dispatched||!proof.path("neverAllocated").asBoolean()||tasks.hasStartedOperations(r.c.scope(),r.c.taskId()))throw new IllegalStateException("Unallocated stop cannot reconcile actual starts");
        enforceDeadline(r);
        guarded(r,()->{
            if(outcome(r).status().terminal()||outcome(r).executionControl().stopReason()!=null)
                throw new IllegalStateException("Native task stopped during execution recovery");
            save(r,"native-s3:retired:"+prior.path("sessionId").asText(),prior);
            workspace.restartStoppedExecution(r.c.scope(),r.c.taskId(),prior.path("transportEpoch").asText());
            for(String channel:List.of("core","provider")){
                save(r,"native-s3:read:"+channel,Map.of("sequence",0));
                save(r,"native-s3:cursor:"+channel,Map.of("sequence",0,"sha256",""));
            }
            for(String key:List.of("native-s3:message-intent","native-s3:message-ack","native-s3:objective-send-attempts",
                    "native-s3:delivery-version","native-s3:repair-intent"))save(r,key,null);
            if(recoverCoding)save(r,CODING_RECOVERY,Map.of("count",codingReplacements(r)+(approvedCodingStage(r)?0:1),"priorSessionId",prior.path("sessionId").asText()));
            else if(dispatched)save(r,ANALYSIS_REPLAY,prior.path("sessionId").asText());
            if(startupRetry)save(r,STARTUP_RETRY,true);
            save(r,BINDING,binding(r,dispatched?prior.path("sessionId").asText():null,recoverCoding));
            if(resumedModel)tasks.completeNativeModelResume(r.c.scope(),r.c.taskId(),r.lease,prior.path("sessionId").asText());
            return null;
        });
        if(dispatched)log.info("Native replacement scheduled taskId={} retiredSessionId={} nativeHistory={}",
            r.c.taskId(),prior.path("sessionId").asText(),recoverCoding);
    }
    private boolean hostSelectsAnalysisFiles(Run r){
        return !state(r,BINDING).path("analysisDelivery").asText().isEmpty();
    }
    private boolean deterministicCodingDelivery(Run r){
        var binding=state(r,BINDING);
        return binding!=null&&binding.path("codingDelivery").asBoolean();
    }
    private String objectiveForBinding(Run r){
        var binding=state(r,BINDING);
        if(!binding.hasNonNull("codingRecoveryFrom"))return instruction(r);
        if(binding.path("resumedCodingBudget").asBoolean())
            return "Continue the same task from its saved workspace and Cline history after an authorized budget pause. "
                +"Use prior successful tool results and keep completed files. Run only outstanding checks, then use native completion.";
        return "Continue the existing task from its recovered history and workspace. Check the current files and tool results before proceeding. "
            +"Commands interrupted by the Worker failure have an unknown outcome. Do not repeat operations with external side effects. "
            +"Run remaining local checks and use native completion when the requirements are satisfied. The original objective and its delivery requirements follow.\n\n"
            +instruction(r);
    }
    private String instruction(Run r){
        if(NativeSiloTaskService.textDelivery(r.c)||r.c.runtimeContext().containsKey(NativeSiloTaskService.FROZEN_REPLAY))
            return r.c.objective().instruction();
        if(CodingRuntimeContext.isInterpretationPlanning(r.c.runtimeContext()))
            return r.c.objective().instruction()+draftRecoveryInstruction(r);
        if(r.c.runtimeContext().containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
                &&!CodingRuntimeContext.isNativeAnalysis(r.c.runtimeContext())){
            String submission = CodingEngineType.fromContext(r.c.runtimeContext()) == CodingEngineType.OPENCODE
                ? "\nAfter saving the required JSON, stop using tools and return a brief final message. "
                    + "Runtime validates the file automatically after the turn ends. Leave the host delivery manifest intact."
                : "\nCall submit_and_exit to run the trusted Python structure check. "
                    + "On NODE_STRUCTURE_INVALID, repair only the reported fields and submit again. Keep the host delivery manifest intact.";
            return r.c.objective().instruction()+submission+draftRecoveryInstruction(r);
        }
        if (NativeSiloTaskService.studio(r.c)
                && CodingEngineType.fromContext(r.c.runtimeContext()) == CodingEngineType.OPENCODE)
            return r.c.objective().instruction()+"\nKeep input/ read-only. End the native turn when the draft is ready.";
        if(NativeSiloTaskService.studio(r.c))return r.c.objective().instruction()
            +"\nKeep input/ read-only. Create delivery_manifest.json with schemaVersion coding_node_delivery_selection.v1 "
            +"and artifacts [{path:\"output/studio-proposal.json\",type:\"RESULT\"}]. Runtime validates proposed files before review. "
            +"Finish using the native completion action.";
        if(Boolean.TRUE.equals(r.c.runtimeContext().get(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE)))
            return r.c.objective().instruction()+"\nInput is read-only. Use the Native editor, without running commands. "
                +"Write delivery_manifest.json with schemaVersion coding_node_delivery_selection.v1 and one entry "
                +"in artifacts with its relative path and type RESULT. Finish using the native completion action.";
        var frozen=inputs.requireAuthorized(r.c);var ws=workspace.get(r.c.scope(),r.c.taskId());
        boolean hostSelection=hostSelectsAnalysisFiles(r);
        if(hostSelection)return analysisInstruction(r.c,frozen)+draftRecoveryInstruction(r);
        var boundRules=state(r,BINDING).path(CodingRuntimeContext.DELIVERY_RULES);
        if(boundRules.isArray())
            return r.c.objective().instruction()
                +"\nKeep input/ read-only. Put final deliverables under output/ with meaningful filenames. "
                +"Runtime discovers files by these supported extensions: "+boundRules
                +". Finish once the requested files have been written.";
        if("GENERIC".equals(r.c.runtimeContext().get(CodingRuntimeContext.NATIVE_TASK_KIND))
                &&!com.chatchat.common.runtime.coding.VisualReportMode.active(r.c.runtimeContext())){
            String inputPaths=ws.inputs().isEmpty()?"":" Read-only input files: "
                +ws.inputs().stream().map(SiloCodingWorkspaceService.Input::path).toList()+".";
            return r.c.objective().instruction()+"\n\nRuntime workspace: /workspace."+inputPaths
                +" "+(deterministicCodingDelivery(r)?codingDeliverablesInstruction(frozen):deliveryInstruction(frozen))
                +" Finish using the native completion action.";
        }
        return r.c.objective().instruction()+"\n\nRuntime delivery contract (not analysis instructions): Read the authorized original files at these real workspace paths: "+ws.inputs().stream().map(SiloCodingWorkspaceService.Input::path).toList()
            +". Runtime Internet admission: "+r.c.runtimeContext().getOrDefault("internetAvailability",Map.of("status","NOT_ADMITTED"))+"; authorized optional Runtime MCP tools: "+r.c.authorization().allowedTools().stream().filter(t->t.equals("agent_skill_read")||com.chatchat.api.runtime.coding.knowledge.CodingInternetAccess.NATIVE_TOOLS.contains(t)||com.chatchat.api.runtime.coding.knowledge.CodingDocumentSearchAccess.NATIVE_TOOLS.contains(t)).map(t->"runtime__"+t).toList()+". An unavailable capability is an evidence gap, not an empty public dataset; direct worker networking is not granted. input/ is read-only. Choose meaningful source names and any project structure. Use native tools and local Python when computation is needed; no remote Sandbox. Process the full authorized files locally. Keep large input and intermediate tables on disk and use bounded excerpts and computed summaries when inspecting them. Inspect real execution errors and repair your own code. Do not invent data or evidence. "
            +NativeVisualReport.instruction(r.c.runtimeContext(), r.c.runtimeContext().containsKey(CodingRuntimeContext.DELIVERY_RULES))
            +(!com.chatchat.common.runtime.coding.VisualReportMode.active(r.c.runtimeContext())
                &&frozen.get("artifactTypes") instanceof List<?> requested&&requested.contains("REPORT")
                ?"\nVisual report mode is off. Deliver plain Markdown text and tables supported by the data. Do not generate HTML, figures, or links to local artifacts.\n":"")
            +deliveryInstruction(frozen,state(r,BINDING).path("hostReportDelivery").asBoolean())
            +" Run and inspect your project and actual deliverables before ending the turn. Runtime, not the Agent, verifies hashes, object versions and acceptance.";
    }
    private String deliveryInstruction(Map<String,Object> frozen){
        return deliveryInstruction(frozen,false);
    }
    private String deliveryInstruction(Map<String,Object> frozen,boolean hostReportDelivery){
        String instructions=hostReportDelivery
            ?" Write the report and its relative chart files under output/report. If a RESULT is requested, write its JSON under output/result. Runtime discovers the files and creates the delivery manifest."
            :" Create delivery_manifest.json with schemaVersion coding_node_delivery_selection.v1 and artifacts [{path,type}]. Each path is relative to /workspace and identifies an existing file you choose. Use uppercase type names: SOURCE, REPORT, CHART, RESULT, TEST, AUXILIARY. Do not include input/, logs/, evidence/, .git/ or the selection manifest itself.";
        return "Deliver the requested artifact types: "+frozen.get("artifactTypes")+"."+instructions
            +(frozen.get("resultSchema") instanceof Map<?,?> schema&&!schema.isEmpty()
                ?" The declared RESULT JSON must match this structural schema (an object or an array of matching objects): "+new String(evidence.bytes(schema),StandardCharsets.UTF_8)+".":"");
    }
    private String codingDeliverablesInstruction(Map<String,Object> frozen){
        var directories=new ArrayList<String>();
        if(frozen.get("artifactTypes") instanceof List<?> types){
            for(String type:List.of("RESULT","REPORT","CHART","AUXILIARY"))
                if(types.contains(type))directories.add("output/"+type.toLowerCase(Locale.ROOT));
        }
        return "Deliver "+frozen.get("artifactTypes")+". Runtime selects new or changed project files that match the requested artifact types. "
            +(directories.isEmpty()?"":"Use the applicable output directories for generated deliverables: "+String.join(", ",directories)+". ")
            +"Runtime creates the delivery manifest."
            +(frozen.get("resultSchema") instanceof Map<?,?> schema&&!schema.isEmpty()
                ?" The RESULT JSON must match this structural schema (an object or an array of matching objects): "+new String(evidence.bytes(schema),StandardCharsets.UTF_8)+".":"");
    }
    private String draftRecoveryInstruction(Run r){
        return r.c.runtimeContext().containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)&&state(r,ANALYSIS_REPLAY)!=null
            ?"\nCheck the output directory for the recovered candidate before doing any new work. If present, repair or revalidate those files using the same frozen input."
            :"";
    }
    private String analysisInstruction(CodingTaskContract task,Map<String,Object> frozen){
        var context=task.runtimeContext();
        String schema="";
        if(frozen.get("resultSchema") instanceof Map<?,?> resultSchema&&!resultSchema.isEmpty()){
            var schemaJson = new String(evidence.bytes(resultSchema), StandardCharsets.UTF_8);
            schema = schemaJson.length() <= 8000 || !Boolean.TRUE.equals(context.get("analysisSchemaInInventory"))
                ? "The RESULT must match this frozen schema: " + schemaJson + ". "
                : "Read resultSchema in the authorized input inventory before writing the RESULT. ";
            schema += "If the schema disallows extra properties, keep chart descriptions and extra metrics in the report body, "
                + "not as additional RESULT fields. Check the keys against the frozen schema before finalizing. ";
        } else if (Boolean.TRUE.equals(context.get("analysisSchemaInInventory"))) {
            schema = "Read resultSchema in the authorized input inventory before writing the RESULT. ";
        }
        String language=Objects.toString(context.get("analysisReportLanguage"),"AUTO");
        Object rules=context.getOrDefault(CodingRuntimeContext.DELIVERY_RULES,
            NativeDeliveryPolicy.freeze(List.of("REPORT","RESULT"),context));
        String inventory=context.get("analysisMetadataPath") instanceof String path
            ?"Authorized data inventory: "+path+". ":"";
        boolean report=task.objective().deliverables().contains("REPORT");
        String presentation=report?NativeVisualReport.instruction(context,true):"";
        return task.objective().instruction()+"\n\n"+inventory
            +"Authorized attachments are listed in input/manifest.json. Input is read-only. Run analysis locally in the sandbox. "
            +(NativeDeliveryPolicy.outputByExtension(context)
                ? "Save final files under output/ with your chosen names. Runtime finds supported file extensions automatically. Supported formats: "
                : "Save requested files using these locations and formats: ")+rules+". "+schema
            +(report?"Report language: "+NativeReportLanguage.instruction(language)+". ":"")+presentation;
    }
    private long cursor(Run r,String channel){var n=state(r,"native-s3:read:"+channel);return n==null?0:n.path("sequence").asLong();}
    private boolean pollWhileActive(Run r){
        if (CodingRuntimeContext.isNativeAnalysis(r.c.runtimeContext()))
            return poll(r,"provider",true)&&poll(r,"core",true,1)&&!stopRequested(r);
        return poll(r,"core",true)&&poll(r,"provider",true)&&!stopRequested(r);
    }

    static boolean prioritizeAnalysisDelivery(CodingTaskContract contract,JsonNode remote,boolean sealing){
        var context=contract.runtimeContext();
        // Start sealing completed attachment turns before replaying the monitor backlog.
        // Keep text receipts and direct execution checkpoints on their original path.
        if(Boolean.TRUE.equals(context.get(CodingRuntimeContext.NATIVE_USER_ATTACHMENTS))
                && "turn_completed".equals(remote.path("native").path("status").asText())
                && !NativeExecutionCatalog.isDirect(contract) && !NativeSiloTaskService.textDelivery(contract))return true;
        return (CodingRuntimeContext.isNativeAnalysis(context)||Boolean.TRUE.equals(context.get(CodingRuntimeContext.NATIVE_USER_ATTACHMENTS)))
            &&(sealing||remote.hasNonNull("delivery")||remote.path("nodeValidation").path("valid").asBoolean());
    }
    private boolean stopRequested(Run r){
        var current=outcome(r);
        return current.status().terminal()||current.executionControl().stopReason()!=null;
    }
    private boolean poll(Run r,String channel,boolean yieldOnStop){
        return poll(r,channel,yieldOnStop,16);
    }

    private boolean poll(Run r,String channel,boolean yieldOnStop,int maxPages){
        return poll(r,channel,yieldOnStop,maxPages,false);
    }

    private boolean stopProjection(Run r){
        // Large event pages must yield before committing another observation after the task deadline.
        var budget=r.c.budget();
        if(budget.hasDeadline()&&!Instant.now().isBefore(budget.deadlineAt()))enforceDeadline(r);
        return stopRequested(r);
    }

    private boolean poll(Run r,String channel,boolean yieldOnStop,int maxPages,boolean archivedCore){
        if(yieldOnStop&&stopProjection(r))return false;
        maintainLease(r);
        var pollState=tasks.nativePollState(r.c.scope(),r.c.taskId(),r.lease,channel);
        var b=pollState.binding();
        long after=pollState.cursor();
        for(int page=0;page<maxPages;page++){
            if(yieldOnStop&&stopProjection(r))return false;
            maintainLease(r);
            int limit="core".equals(channel)&&NativeSiloTaskService.studio(r.c)?16:maxPages==1?32:128;
            String grant=b.path("grant").asText(),session=b.path("sessionId").asText();
            var response=channel.equals("core")?client(r).observations(grant,session,after,limit):client(r).receipts(grant,session,after,limit);
            var events=response.path("events");if(events.isEmpty())return true;
            var unprojected=json.createArrayNode();
            for(var event:events){
                if(yieldOnStop&&stopProjection(r))return false;
                String type=event.path("eventType").asText();
                if("core".equals(channel)&&"turn.completed".equals(type)&&NativeSiloTaskService.textDelivery(r.c)){
                    var payload=event.path("payload");
                    var ack=state(r,"native-s3:message-ack");
                    if(ack!=null&&ack.hasNonNull("taskId")&&ack.path("taskId").equals(event.path("taskId"))
                            &&b.hasNonNull("receiptSessionId")&&b.path("receiptSessionId").equals(event.path("sessionId"))
                            &&b.hasNonNull("receiptEpoch")&&b.path("receiptEpoch").equals(event.path("epoch"))
                            &&"completed".equals(payload.path("reason").asText())
                            &&payload.path("text").isTextual()&&!payload.path("text").asText().isBlank()
                            &&state(r,TEXT_COMPLETION)==null)
                        save(r,TEXT_COMPLETION,event);
                }
                boolean publicText="native.event".equals(type)
                    &&com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.publicText(event);
                if(archivedCore&&publicText&&"content_preview".equals(event.path("payload").path("event").path("type").asText()))
                    continue;
                if(!publicText && !com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.openCodeThought(event)
                        && Set.of("native.event","model.text.delta","model.usage").contains(type)){
                    if(!archivedCore)unprojected.add(event);
                    continue;
                }
                // The full core journal has already been transferred and hash verified.
                // Only operation accounting and the delivery milestones need individual projections.
                boolean runtimeIdentity="worker.ready".equals(type)&&(event.path("payload").path("runtimeImage").isTextual()
                    ||event.path("payload").path("native").isTextual());
                if(archivedCore&&!publicText&&!requiresSealedCoreProjection(type)&&!runtimeIdentity)continue;
                if (archivedCore && Set.of("command.started", "command.completed").contains(type)
                        && !pythonCommand(event.path("payload"))) continue;
                maintainLease(r);
                observe(r,channel,event,archivedCore,pollState);
            }
            if(yieldOnStop&&stopProjection(r))return false;
            if(!unprojected.isEmpty())evidence.archive(r.c,channel+"-events","native-"+channel+"-events.json",
                evidence.bytes(Map.of("events",unprojected,"nextEventId",response.path("nextEventId"))));
            maintainLease(r);
            after=response.path("nextEventId").asLong();if(outcome(r).executionControl().stopReason()==null)save(r,"native-s3:read:"+channel,Map.of("sequence",after));if(!response.path("hasMore").asBoolean())return true;
        }
        return true;
    }
    static boolean requiresSealedCoreProjection(String type){
        return type.startsWith("tool.") || Set.of("command.started","command.completed",
            "analysis.starter.initialized","analysis.framework.finished","native.node.validation",
            "delivery.previewed","delivery.sealed","delivery.evidence_binding.checked","s3.delivery.uploaded",
            "turn.completed","core.ready","context.configured","evidence.checked","agent.child.session","studio.draft.updated").contains(type);
    }
    private static boolean pythonCommand(JsonNode payload) {
        var command = payload.path("command");
        return (command.path("executable").asText() + " " + command.path("args")).matches("(?is).*(?:python|pytest).*");
    }
    private void observe(Run r,String channel,JsonNode event,boolean archivedCore,
                         DurableCodingTaskService.NativePollState pollState){
        var execution=pollState.binding();
        String type=event.path("eventType").asText();
        JsonNode p=channel.equals("provider")?event:event.path("payload");
        boolean commandEvent=channel.equals("core")&&Set.of("command.started","command.completed").contains(type);
        String command=null;
        if(commandEvent){
            command=p.path("command").path("executable").asText()+" "+p.path("command").path("args").toString();
            // The sealed journal retains these process events. They have no Python execution receipt to project.
        }
        boolean pythonCommand=commandEvent&&pythonCommand(p);
        var rawAsset=evidence.archive(r.c,channel+"-event-"+event.path("eventId").asText(),"native-"+channel+"-receipt.json",evidence.bytes(event)).id();
        if ("core".equals(channel) && "turn.completed".equals(type)) {
            var ack=state(r,"native-s3:message-ack");
            var binding = execution;
            if(ack!=null&&ack.hasNonNull("taskId")&&ack.path("taskId").equals(event.path("taskId"))
                    &&binding.hasNonNull("receiptSessionId")&&binding.path("receiptSessionId").equals(event.path("sessionId"))
                    &&binding.hasNonNull("receiptEpoch")&&binding.path("receiptEpoch").equals(event.path("epoch"))
                    &&"completed".equals(event.path("payload").path("reason").asText())
                    &&state(r,NATIVE_TURN_COMPLETION)==null&&!stopRequested(r))
                save(r,NATIVE_TURN_COMPLETION,Map.of("status","COMPLETED","eventId",event.path("eventId").asText(),"assetId",rawAsset));
        }
        String operation=null,group=null,telemetryId=null;CodingJournal.OperationKind kind=null;Counters actual=null;boolean complete=false,metered=false;
        var projected=new LinkedHashMap<String,Object>();projected.put("nativeEventType",type);projected.put("sessionId",execution.path("sessionId").asText());projected.put("detailAssetId",rawAsset);for(String field:List.of("nodeId","workerId","executionEpoch","workflowId","fencingToken"))if(execution.has(field))projected.put(field,json.convertValue(execution.get(field),Object.class));
        if(r.c.scope().attributes().get("traceId") instanceof String traceId)projected.put("traceId",traceId);
        String normalized="OBSERVATION",summary=type;
        if ("core".equals(channel) && "studio.draft.updated".equals(type) && NativeSiloTaskService.studio(r.c)
                && CodingEngineType.fromContext(r.c.runtimeContext()) == CodingEngineType.OPENCODE) {
            var ack = state(r, "native-s3:message-ack");
            if (ack != null && ack.hasNonNull("taskId") && ack.path("taskId").equals(event.path("taskId"))
                    && execution.path("receiptSessionId").equals(event.path("sessionId"))
                    && execution.path("receiptEpoch").equals(event.path("epoch"))
                    && p.path("files").isArray() && p.path("files").size() <= 32
                    && p.path("revision").asText().matches("[0-9a-f]{64}")) {
                var latest = state(r, STUDIO_DRAFT);
                if (!stopRequested(r) && (latest == null || event.path("eventId").asLong() > latest.path("eventId").asLong()))
                    save(r, STUDIO_DRAFT, Map.of("assetId",rawAsset,"eventId",event.path("eventId").asLong(),
                        "revision",p.path("revision").asText()));
                projected.put("revision",p.path("revision").asText());
                projected.put("changedFiles",p.path("files").size());
                normalized = "FILE_CHANGED";
                summary = "Python Studio draft updated";
            }
        }
        if("core".equals(channel)){
            var view=com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.observation(event);
            if(!view.isEmpty())projected.put("workbench",view);
            if(view.containsKey("thought")) normalized="AGENT_THOUGHT";
            if("native.event".equals(type)&&view.containsKey("text"))
                normalized=Boolean.TRUE.equals(view.get("textPreview"))?"AGENT_PUBLIC_TEXT_PREVIEW":"AGENT_PUBLIC_TEXT";
        }
        if(channel.equals("provider")&&type.equals("model.request.rejected")){
            group="model-admission";telemetryId=event.path("eventId").asText();
            normalized="ERROR_OCCURRED";summary=p.path("code").asText();
            for(String field:List.of("requestId","code","model","receivedBytes","limitBytes","providerDispatched","executionStage","turnMessageId"))
                if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
        }else if(channel.equals("provider")&&type.startsWith("model.request.")&&!type.equals("model.request.evidence_observed")){
            operation="model-"+p.path("requestId").asText();kind=CodingJournal.OperationKind.MODEL;complete=type.equals("model.request.completed");long tokens=p.path("usage").path("totalTokens").asLong();
            actual=new Counters(1,tokens,0,0,0,0,0,"0");metered=complete&&p.path("usage").path("totalTokens").isNumber();
            normalized=complete?"MODEL_REQUEST_COMPLETED":"MODEL_REQUEST_STARTED";summary=p.path("providerModel").asText(p.path("model").asText());group="model";telemetryId=p.path("requestId").asText();
            for(String field:List.of("requestId","gatewayRequestId","providerRequestId","modelAttemptId","model","providerModel","usage","usageStatus","durationMs","requestContext","requestedReasoningEffort","reasoningEffort","httpStatus","errorCode","errorType","responseTiming","failurePhase","transportErrorCode","providerDispatched","executionStage","turnMessageId","observedOutput"))if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
        }else if(channel.equals("provider")){
            if(type.equals("runtime.phase")&&p.path("phase").asText().matches("[A-Z_]{1,48}")){
                projected.put("phase",p.path("phase").asText());
                normalized="SESSION_TIMING";
            }
            summary=type+": "+p.path("tool").asText(p.path("name").asText(p.path("url").asText()));
            for(String field:List.of("tool","requestId","isError","skillId","name","version","source","bytes","url","sha256","size","path","assetId","retrieved_at","files"))if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
            if(type.equals("runtime.phase")&&projected.containsKey("phase"))summary=p.path("phase").asText();
            if(type.equals("worker.stopping")){
                var stopContext=json.createObjectNode();
                stopContext.set("workerStopDiagnostic",p);
                stopContext.set("workerTerminationReason",p.path("reason"));
                normalized="SESSION_TIMING";
                String detail=workerStopSummary(stopContext,json.missingNode());
                summary=detail.isBlank()?"Worker stopping ("+p.path("reason").asText()+")":detail;
            }
            if(type.equals("worker.stopped")){
                normalized="SESSION_TIMING";
                String detail=workerStopSummary(json.missingNode(),p.path("stopProof"));
                summary=detail.isBlank()?"Worker stop confirmation: "+p.path("workerState").asText():detail;
            }
            if(type.equals("template.workflow.delivered")){
                summary="Workflow dataset delivered";
                for(String field:List.of("datasetReference","reportCitation","executionId","templateId","rowCount","complete","evidenceRef"))
                    if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
            }
            if(type.equals("template.query.delivered")){
                normalized="TOOL_COMPLETED";
                summary="execute_published_template";
                for(String field:List.of("templateId","operationId","rowCount","complete","queryMs","sourceEvidenceId","evidenceRef","executionPath"))
                    if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
            }
            if(type.equals("native.node.validation")){
                summary="Node structure validation: "+p.path("status").asText();
                normalized="NODE_STRUCTURE_CHECK";
                projected.put("validationState",p.path("status").asText());
                for(String field:List.of("attempt","contractVersion","validatorVersion","sha256","previousSha256","inventorySha256","codes","terminal","code"))
                    if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
            }
            if(type.equals("native.execution.published_analysis")){
                normalized="PUBLISHED_ANALYSIS_EXECUTED";
                summary="Verified published program executed with the Analysis SDK";
                for(String field:List.of("tool","analysisId","version","sdkVersion","invocationId","artifactSha256",
                        "inputSnapshotVersion","resultSha256","inputs"))
                    if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
            }
            if(type.equals("native.coding.recovery.prepared")){
                normalized="SESSION_TIMING";
                summary="Native Coding recovery checkpoint prepared";
                for(String field:List.of("mode","nativeTaskId","files","bytes","sha256"))
                    if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
            }
            if(type.equals("delivery.sealed"))normalized="ARTIFACT_SEALED";
            if(type.equals("s3.delivery.uploaded"))normalized="ARTIFACT_UPLOADED";
        }else if(type.equals("task.failed")&&"OPENCODE".equals(p.path("engine").asText())){
            var stopContext=json.createObjectNode();
            stopContext.putObject("workerStopDiagnostic").set("nativeFailure",p);
            normalized="ERROR_OCCURRED";
            summary=workerStopSummary(stopContext,json.missingNode());
        }else if(type.startsWith("tool.")){
            String tool=p.path("toolName").asText();operation="tool-"+evidence.hash(p.path("toolCallId")).substring(0,32);kind=CodingJournal.OperationKind.TOOL;
            complete=Set.of("tool.completed","tool.failed").contains(type);
            // A terminal tool receipt fully accounts for this invocation's single tool call.
            metered=complete;
            actual=new Counters(0,0,1,0,0,0,0,"0");projected.put("toolCallId",p.path("toolCallId").asText());
            for(String field:List.of("nativeSessionId","todoCallId","activeItems","failureEvidenceSha256","receiptState","executionState","errorCode","rowCount","resultTable"))
                if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
            if(p.has("input"))projected.put("argumentSha256",evidence.hash(p.get("input")));
            if ("tool.started".equals(type)) {
                String action = com.chatchat.api.runtime.coding.monitor.ToolFeedbackView.analysisAction(tool,p.path("input"));
                if (!action.isEmpty()) projected.put("analysisAction",action);
                String preview=com.chatchat.api.runtime.coding.monitor.ToolFeedbackView.sqlPreview(tool,p.path("input"));
                if(!preview.isEmpty()) projected.put("sqlPreview",preview);
                String target = AnalysisUsage.target(tool,p.path("input"));
                if (!target.isBlank()) projected.put("retryTarget",evidence.hash(List.of(p.path("nativeSessionId").asText(),target)));
            } else if ("tool.failed".equals(type) && !p.path("error").asText().isBlank()) {
                projected.put("failureDigest",evidence.hash(List.of(p.path("error"),p.path("stderr"))));
            } else if ("tool.completed".equals(type) && AnalysisUsage.document(tool)) {
                projected.put("docLookup",AnalysisUsage.lookup(json,p.path("output").asText()));
            }
            if(p.has("output")){
                if ("execute".equals(tool) && "tool.completed".equals(type) && p.path("output").isTextual()) {
                    Integer rows = com.chatchat.api.runtime.coding.monitor.ToolFeedbackView.projectedRowCount(p.path("output").asText());
                    if (rows!=null) projected.put("rowCount",rows);
                }
                projected.put("resultSha256",evidence.hash(p.get("output")));
                projected.put("resultBytes",evidence.bytes(p.get("output")).length);
                if ("tool.completed".equals(type) && Set.of("runtime_python_analysis_query",
                        "runtime_python_analysis_explore","runtime_python_analysis_catalog").contains(tool) && p.path("output").isTextual()) {
                    try {
                        var receipt = json.readTree(p.path("output").asText());
                        var item=receipt.path("analysisItem");
                        String reason=item.path("reason").asText();
                        if (Set.of("UNCHANGED_RESULT","UNCHANGED_SQL_ERROR","NO_NEW_EVIDENCE","ITEM_NOTE").contains(reason)
                                && Set.of("COMPLETED","BLOCKED","FAILED","SKIPPED").contains(item.path("status").asText())) {
                            projected.put("analysisItemStatus",item.path("status").asText());
                            projected.put("analysisItemReason",reason);
                            projected.put("analysisItemDigest",evidence.hash(item));
                        }
                        String mode = receipt.path("computation").asText();
                        if (!"runtime_python_analysis_catalog".equals(tool) && "SUCCEEDED".equals(receipt.path("status").asText())
                                && Set.of("computed","reused").contains(mode)
                                && receipt.path("resultRef").path("sha256").asText().matches("[a-f0-9]{64}")) {
                            projected.put("sqlComputation",mode);
                            if ("computed".equals(mode)) projected.putAll(inputMetrics(receipt.path("inputs")));
                        }
                    } catch (java.io.IOException | RuntimeException ignored) {
                        // Legacy or truncated output has no reliable reuse telemetry.
                    }
                }
            }
            // These metadata callbacks reserve their calls in the same Runtime journal before dispatch.
            if(NativeSiloTaskService.studio(r.c)&&tool.matches("(?:runtime_resources_|runtime__|tenant_data__)?workspace_(?:metadata|validate)"))
                operation=null;
            normalized=type.equals("tool.failed")?"ERROR_OCCURRED":type.equals("tool.started")?"TOOL_STARTED":Set.of("editor","apply_patch").contains(tool)?"FILE_CHANGED":"TOOL_COMPLETED";summary=tool;
        }else if(pythonCommand){
            operation="cmd-"+p.path("recordId").asText();kind=CodingJournal.OperationKind.CODE;complete=type.equals("command.completed");actual=new Counters(0,0,0,1,0,0,p.path("stdout").path("size").asLong()+p.path("stderr").path("size").asLong(),"0");
            normalized=complete&&p.path("exitCode").asInt(-1)!=0?"ERROR_OCCURRED":complete?"COMMAND_COMPLETED":"COMMAND_STARTED";summary=command;projected.put("command",command);if(p.hasNonNull("exitCode"))projected.put("exitCode",p.path("exitCode").asInt());
            projected.put("pythonObserved",com.chatchat.api.runtime.coding.monitor.CodingMonitorMetrics.pythonProcess(p.path("command")));
            group="execution";telemetryId=p.path("recordId").asText();
        }else if(commandEvent){
            normalized=type.equals("command.started")?"COMMAND_STARTED":"COMMAND_COMPLETED";
            if(p.path("exitCode").isIntegralNumber())projected.put("exitCode",p.path("exitCode").asInt());
        }
        if("worker.ready".equals(type)){
            String image=p.path("runtimeImage").asText();
            if(image.matches("sha256:[a-f0-9]{64}"))projected.put("runtimeVersion",image);
            else if(p.path("native").isTextual())projected.put("runtimeVersion",p.path("native").asText());
        }
        if("evidence.checked".equals(type)){
            projected.put("toolCallId",p.path("toolCallId").asText());
            summary="Evidence check: "+p.path("result").path("status").asText();
            projected.put("status",p.path("result").path("status").asText());
        }
        if("model.request.evidence_observed".equals(type)){
            for(String field:List.of("requestId","requestSha256"))
                if(p.hasNonNull(field))projected.put(field,p.path(field).asText());
            summary="Model request received evidence receipts";
        }
        if(operation!=null&&pollState.replay())
            operation="replay-"+evidence.hash(List.of(execution.path("sessionId").asText(),operation));
        var proof=new LinkedHashMap<String,Object>();proof.put("taskId",r.c.taskId());proof.put("sessionId",execution.path("sessionId").asText());proof.put("operationId",operation==null?"observation":operation);proof.put("stopped",complete);proof.put("source",channel.equals("provider")?(type.startsWith("model.request.")&&operation!=null?"PROVIDER_HTTP_OBSERVATION":"RUNTIME_CAPABILITY_OBSERVATION"):"NATIVE_ROOT_HOST_OBSERVATION");proof.put("nativeEventId",event.path("eventId").asText());proof.put("rawAssetId",rawAsset);proof.put("sha256",evidence.hash(event));
        String ref=evidence.register(r.c,NativeS3ExecutionProofVerifier.TYPE,execution.path("sessionId").asText()+":"+channel+":"+event.path("eventId").asText(),proof,List.of(r.c.inputSnapshotRef()));
        if(operation!=null)projected.put("operationId",operation);
        if(p.hasNonNull("toolName"))projected.put("tool",p.path("toolName").asText());
        for(String field:List.of("status","startedAt","finishedAt","durationMs"))if(p.hasNonNull(field))projected.put(field,json.convertValue(p.get(field),Object.class));
        if(event.hasNonNull("timestamp"))projected.put("nativeOccurredAt",event.path("timestamp").asText());
        JsonNode telemetry=group==null?null:p.deepCopy();
        if (("core".equals(channel) && ("evidence.checked".equals(type)
                || "tool.started".equals(type) && "analysis__analyze_evidence".equals(p.path("toolName").asText())))
            || "provider".equals(channel) && "model.request.evidence_observed".equals(type)) {
            group="evidence-flow";
            telemetryId=evidence.hash(List.of(execution.path("sessionId").asText(),channel,event.path("eventId").asText()));
            var trace=json.createObjectNode();
            trace.put("type",type).put("session",execution.path("sessionId").asText())
                .put("occurredAt",event.path("timestamp").asText());
            for(String field:List.of("toolCallId","receiptSha256","receipts","input","result","requestId"))
                if(p.hasNonNull(field))trace.set(field,p.get(field).deepCopy());
            telemetry=trace;
        }
        if(("model".equals(group)||"model-admission".equals(group))&&telemetry instanceof ObjectNode receipt)
            receipt.put("nativeSessionId",execution.path("sessionId").asText());
        if("execution".equals(group)){
            var commandRecord=(ObjectNode)telemetry;commandRecord.put("command",summary);commandRecord.put("detailAssetId",rawAsset);commandRecord.put("nativeEventId",event.path("eventId").asText());
            commandRecord.put("pythonObserved",Boolean.TRUE.equals(projected.get("pythonObserved")));
            if(complete){enrichExecution(r,commandRecord);if(commandRecord.hasNonNull("exceptionSummary")){normalized="ERROR_OCCURRED";summary=commandRecord.path("exceptionSummary").asText();}}
        }
        if("FILE_CHANGED".equals(normalized)&&outcome(r).executionControl().stopReason()==null)save(r,"native-s3:edit:"+event.path("eventId").asText(),Map.of("nativeEventId",event.path("eventId").asText(),"detailAssetId",rawAsset));
        var usage=operation==null?null:new DurableCodingTaskService.NativeUsage(operation,kind,actual,complete,metered);
        maintainLease(r);
        var observation=new DurableCodingTaskService.NativeObservation(channel,event.path("eventId").asLong(),event.path("eventId").asText(),evidence.hash(event),ref,normalized,summary.substring(0,Math.min(2048,summary.length())),projected,usage,group,telemetryId,telemetry);
        var committed=guarded(r,()->tasks.recordNativeObservation(r.c.scope(),r.c.taskId(),r.lease,outcome(r).revision(),observation));
        if("model".equals(group)&&complete){
            var total=p.path("usage").path("totalTokens");
            String receiptId=execution.path("analysisModelBudget").asBoolean()||execution.path("codingModelBudget").asBoolean()?
                com.chatchat.api.enterprise.service.TokenQuotaLedger.nativeReceiptId(execution.path("sessionId").asText(),telemetryId):telemetryId;
            quota.settle(r.c.scope(),r.c.taskId(),receiptId,total.isIntegralNumber()&&total.canConvertToLong()&&total.longValue()>0?total.longValue():null,
                p.path("providerDispatched").isBoolean()&&!p.path("providerDispatched").booleanValue());
        }
        if("execution".equals(group)&&complete&&committed.executionControl().stopReason()==null)linkRepair(r,telemetry);
    }
    /** Derive diagnostics from the actual captured process streams. A shell
     * wrapper's zero exit code is retained, including when it masks Python. */
    private void enrichExecution(Run r,ObjectNode record){
        var b=state(r,BINDING);String id=record.path("recordId").asText();
        for(String stream:List.of("stdout","stderr")){
            var meta=record.path(stream);if(!meta.has("sha256"))continue;
            maintainLease(r);
            byte[] bytes=client(r).executionContent(b.path("grant").asText(),b.path("sessionId").asText(),id,stream,null,meta.path("size").asLong(),meta.path("sha256").asText());
            var asset=evidence.archive(r.c,"execution-"+id+"-"+stream,"command-"+id+"-"+stream+".txt",bytes);record.put(stream+"AssetId",asset.id());
            String output=new String(bytes,StandardCharsets.UTF_8);
            if(output.contains("Traceback (most recent call last):")){
                var match=java.util.regex.Pattern.compile("(?m)^([\\w.]+(?:Error|Exception)):[^\\r\\n]*").matcher(output);
                while(match.find())record.put("exceptionSummary",match.group().substring(0,Math.min(500,match.group().length())));
            }
        }
        record.put("pythonExceptionWithZeroShellExit",record.hasNonNull("exceptionSummary")&&record.path("exitCode").asInt(-1)==0);
        for(var source:record.path("sourceSnapshots")){
            maintainLease(r);
            byte[] bytes=client(r).executionContent(b.path("grant").asText(),b.path("sessionId").asText(),id,"source",source.path("path").asText(),source.path("size").asLong(),source.path("sha256").asText());
            var asset=evidence.archive(r.c,"source-"+id+"-"+source.path("sha256").asText(),source.path("path").asText().replace('/','_'),bytes);((ObjectNode)source).put("assetId",asset.id());
        }
    }
    private void linkRepair(Run r,JsonNode success){
        if(success.path("exitCode").asInt(-1)!=0||success.hasNonNull("exceptionSummary")
                ||success.path("sourceSnapshots").isEmpty())return;
        long end=success.path("nativeEventId").asLong();
        long edit=tasks.latestNativeEditBefore(r.c.scope(),r.c.taskId(),end);
        if(edit==0)return;
        for(var failed:tasks.nativeTelemetry(r.c.scope(),r.c.taskId(),"execution")){
            maintainLease(r);
            if(!failed.hasNonNull("exceptionSummary")&&failed.path("exitCode").asInt(0)==0)continue;
            long start=failed.path("nativeEventId").asLong();if(start>=edit||!failed.path("command").equals(success.path("command")))continue;
            var changed=new ArrayList<Map<String,Object>>();
            for(var before:failed.path("sourceSnapshots"))for(var after:success.path("sourceSnapshots"))if(before.path("path").equals(after.path("path"))&&!before.path("sha256").equals(after.path("sha256")))changed.add(Map.of("path",before.path("path").asText(),"beforeSha256",before.path("sha256").asText(),"afterSha256",after.path("sha256").asText(),"beforeAssetId",before.path("assetId").asText(),"afterAssetId",after.path("assetId").asText()));
            if(changed.isEmpty())continue;
            var repair=new LinkedHashMap<String,Object>();repair.put("verified",true);repair.put("failureEventId",failed.path("nativeEventId").asText());repair.put("editEventId",Long.toString(edit));repair.put("executionEventId",success.path("nativeEventId").asText());repair.put("exceptionSummary",failed.path("exceptionSummary").asText());repair.put("changedSources",changed);repair.put("failureStdoutAssetId",failed.path("stdoutAssetId").asText());repair.put("failureStderrAssetId",failed.path("stderrAssetId").asText());repair.put("rerunStdoutAssetId",success.path("stdoutAssetId").asText());repair.put("verification","CHANGED_SOURCE_SNAPSHOT_AND_SAME_COMMAND_RERUN_WITHOUT_OBSERVED_EXCEPTION");
            save(r,"native-s3:repair:"+failed.path("recordId").asText(),repair);
        }
    }
    private static boolean retryableDeliveryFailure(RuntimeException failure){
        if(failure instanceof NativeS3NodeClient.TransportException
                ||failure instanceof NativeS3NodeClient.NodeException nodeFailure&&nodeFailure.status()>=500)return true;
        for(Throwable cause=failure.getCause();cause!=null;cause=cause.getCause()){
            if(cause instanceof java.net.ConnectException||cause instanceof java.net.SocketTimeoutException
                    ||cause instanceof java.net.UnknownHostException)return true;
            if(cause instanceof io.minio.errors.ErrorResponseException storage&&storage.errorResponse()!=null
                    &&Set.of("SlowDown","InternalError","ServiceUnavailable","RequestTimeout").contains(storage.errorResponse().code()))return true;
        }
        return false;
    }
    // Only a verified, empty, completed report turn may receive a delivery rejection.
    // Never resend the objective, recreate a worker, or reinterpret a schema/permission failure.
    private boolean prepareCloseout(Run r,JsonNode remote,JsonNode turn,String code){
        if(!CodingRuntimeContext.isNativeAnalysis(r.c.runtimeContext())
                ||!r.c.objective().deliverables().equals(List.of("REPORT"))
                ||!turn.path("payload").path("text").asText().isBlank()
                ||state(r,CLOSEOUT)!=null||state(r,ANALYSIS_COMPLETION)==null
                ||!canContinueTurn(remote,turn)||!poll(r,"provider",true)||!closeoutAllowed(r))return false;
        var scope=r.c.scope();
        var task=r.c.taskId();
        var owner=com.chatchat.api.assets.UserAssetService.Owner.of(scope);
        if(evidence.assets.list(owner,com.chatchat.api.assets.UserAssetService.Kind.ARTIFACT,task,100).stream()
                .anyMatch(file->scope.runId().equals(file.runId())&&file.archivedNativeOriginal()
                    &&"AVAILABLE".equals(file.state())&&file.size()>0))return false;
        // The preview may have missed an incremental file. Preserve it before considering more model work.
        JsonNode staged;
        try{staged=liveDeliverables(scope,task,true);}
        catch(NativeS3NodeClient.NodeException | NativeS3NodeClient.TransportException unavailable){return false;}
        if(staged==null||!staged.isArray()||!staged.isEmpty())return false;
        save(r,CLOSEOUT,Map.of("code",code,"sessionId",turn.path("sessionId").asText(),
            "taskId",turn.path("taskId").asText(),"epoch",turn.path("epoch").asText(),
            "eventId",turn.path("eventId").asText()));
        return true;
    }
    private static boolean canContinueTurn(JsonNode remote,JsonNode turn){
        var nativeState=remote.path("native");
        return !workerStopped(remote)&&!invalidProviderRequest(remote)&&!outputLimitReached(remote)
            &&nativeState.path("messageReceipts").asBoolean()&&nativeState.path("turnFencing").asBoolean()
            &&"turn_completed".equals(nativeState.path("status").asText())
            &&List.of("taskId","epoch","sessionId").stream().allMatch(key->
                !turn.path(key).asText("").isBlank()&&turn.path(key).equals(nativeState.path(key)));
    }
    private boolean closeoutAllowed(Run r){
        var current=outcome(r);
        var budget=r.c.budget();
        var used=current.usage().consumed();
        return !current.status().terminal()&&!current.cancellationRequested()&&current.executionControl().stopReason()==null
            &&(!budget.hasDeadline()||Instant.now().isBefore(budget.deadlineAt()))
            &&remaining(budget.maxModelCalls(),used.modelCalls())!=0
            &&remaining(budget.maxModelTokens(),used.modelTokens())!=0
            &&(current.usage().meteringComplete()||CodingLimit.unlimited(budget.maxModelTokens()))
            &&activeIdentity(r.c)&&permitsBasicReport(r.c.scope(),r.c.taskId());
    }
    private void dispatchCloseout(Run r,JsonNode remote,JsonNode binding,JsonNode pending){
        boolean sent=state(r,CLOSEOUT_SEND)!=null;
        if(!remote.path("native").path("messageReceipts").asBoolean()
                ||!binding.path("sessionId").equals(state(r,ANALYSIS_COMPLETION).path("sessionId"))
                ||!pending.path("sessionId").equals(binding.path("receiptSessionId"))
                ||!pending.path("epoch").equals(binding.path("receiptEpoch"))
                ||!sent&&(!canContinueTurn(remote,pending)||!closeoutAllowed(r))){
            stop(r,WORKER_STOPPED_WITHOUT_DELIVERY,null);
            return;
        }
        var fence=json.createObjectNode();
        fence.set("taskId",pending.get("taskId"));
        fence.set("epoch",pending.get("epoch"));
        // Send only the actual validator code. On an ambiguous response probe the
        // original idempotency key; a missing receipt never authorizes a second turn.
        var ack=sendWithReceipt(r,remote,binding.path("grant").asText(),binding.path("sessionId").asText(),
            "delivery-rejection-v1",pending.path("code").asText(),!sent,CLOSEOUT_SEND,fence);
        if(ack==null){
            // A lost POST response and a transient receipt outage can occur together.
            // Persist the probe bound across controller restarts. Never retry the POST.
            int probes=pending.path("probes").asInt()+1;
            if(probes>=3)stop(r,WORKER_STOPPED_WITHOUT_DELIVERY,null);
            else save(r,CLOSEOUT,((ObjectNode)pending.deepCopy()).put("probes",probes));
            return;
        }
        if(!"accepted".equals(ack.path("status").asText())||ack.path("taskId").asText("").isBlank()
                ||ack.path("taskId").equals(pending.path("taskId")))throw new DeliveryRejected("Invalid closeout receipt");
        guarded(r,()->{
            save(r,"native-s3:message-ack",ack);
            save(r,NATIVE_TURN_COMPLETION,null);
            save(r,CLOSEOUT,((ObjectNode)pending.deepCopy()).set("ack",ack));
            return null;
        });
    }

    private boolean deliverRecoverably(Run r,JsonNode remote){
        try{return deliver(r,remote);}
        catch(RuntimeException unavailable){
            if(state(r,SEAL_INTENT)==null||!retryableDeliveryFailure(unavailable))throw unavailable;
            return false;
        }
    }
    private boolean deliver(Run r,JsonNode remote){
        if(stopDeliveryIfRequested(r))return true;
        var b=state(r,BINDING);String grant=b.path("grant").asText(),session=b.path("sessionId").asText();var ws=workspace.get(r.c.scope(),r.c.taskId());
        String version=state(r,"native-s3:delivery-version")==null?"v1":state(r,"native-s3:delivery-version").path("version").asText();
        JsonNode manifest;
        var intent=state(r,SEAL_INTENT);
        if(intent!=null&&(!session.equals(intent.path("sessionId").asText())||!version.equals(intent.path("version").asText())))
            throw new IllegalStateException("Native seal intent does not match the active delivery binding");
        if(remote.hasNonNull("delivery"))manifest=remote.get("delivery");else{
            if(intent==null){
                if(remote.path("deliveryInProgress").asBoolean())
                    throw new IllegalStateException("Native sealing has no Runtime validation intent");
                boolean direct = NativeExecutionCatalog.isDirect(r.c);
                var checkpoint = state(r, PLAN_CHECKPOINT);
                if (direct && checkpoint != null) {
                    if (state(r, NativeExecutionCatalog.DIRECT_RESULT) == null) {
                        var usage = outcome(r).usage();
                        if (!usage.meteringComplete() && !CodingLimit.unlimited(r.c.budget().maxModelTokens()) || usage.consumed().modelCalls() < 1
                                || !CodingLimit.permits(r.c.budget().maxModelCalls(), usage.consumed().modelCalls())
                                || !CodingLimit.permits(r.c.budget().maxModelTokens(), usage.consumed().modelTokens()))
                            throw new DeliveryRejected("NATIVE_PLAN_METERING_UNVERIFIED");
                        var result = executionCatalog.executeCheckpoint(r.c, checkpoint, r.lease);
                        if (result == null) return false;
                        save(r, NativeExecutionCatalog.DIRECT_RESULT, result);
                    }
                } else {
                    JsonNode preview;
                    boolean nodeProtocol=r.c.runtimeContext().containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT);
                    try{preview=client(r).preview(grant,session,version);}
                    catch(NativeS3NodeClient.TransportException unavailable){return false;}
                    catch(NativeS3NodeClient.NodeException invalid){
                        if(invalid.status()>=500)return false;
                        boolean selectionRejected="DELIVERY_SELECTION_INVALID".equals(invalid.protocolCode());
                        if((selectionRejected||"ARTIFACT_REQUIRED".equals(invalid.protocolCode())
                                ||"CODING_ARTIFACT_REQUIRED".equals(invalid.protocolCode()))
                                &&consoleDeliveryAllowed(r)){
                            if(!poll(r,"core",true))return stopDeliveryIfRequested(r);
                            var turn=boundCompletedTurn(r);
                            if(turn.isPresent() && (!selectionRejected || !turn.get().path("payload").path("text").asText("").isBlank())){
                                if(!selectionRejected&&!NativeDeliveryPolicy.outputByExtension(r.c.runtimeContext())
                                        &&prepareCloseout(r,remote,turn.get(),invalid.protocolCode()))return false;
                                stop(r,WORKER_STOPPED_WITHOUT_DELIVERY,null);
                                return true;
                            }
                        }
                        if(invalid.validationFeedback()==null)throw invalid;
                        if(deterministicCodingDelivery(r)&&!"CODING_ARTIFACT_REQUIRED".equals(invalid.protocolCode()))
                            throw new DeliveryRejected(invalid.validationFeedback());
                        if(recoveredCompletedTurn(r,remote)
                                ||CodingEngineType.fromContext(r.c.runtimeContext())==CodingEngineType.OPENCODE
                                &&com.chatchat.common.runtime.coding.VisualReportMode.active(r.c.runtimeContext())
                                &&("DELIVERY_SELECTION_INVALID".equals(invalid.protocolCode())
                                    ||"ARTIFACT_REQUIRED".equals(invalid.protocolCode())))
                            throw new DeliveryRejected(invalid.validationFeedback());
                        if(direct||nodeProtocol)throw new DeliveryRejected("INVALID_EXPLANATION_PLAN_ARTIFACT");
                        feedback(r,version,invalid.validationFeedback(),invalid.candidateSha256(),remote.path("native"));return false;
                    }
                    if(nodeProtocol)requireNodeValidation(r,remote,preview);
                    String rejection=nodeProtocol&&!CodingRuntimeContext.isNativeAnalysis(r.c.runtimeContext())?null:validateCandidate(r,preview);
                    if(rejection!=null){
                        if (direct||nodeProtocol||recoveredCompletedTurn(r,remote))
                            throw new DeliveryRejected(rejection);
                        feedback(r,version,rejection,evidence.hash(repairCandidate(preview.path("artifacts"),rejection)),remote.path("native"));return false;
                    }
                    if(direct){
                        checkpointPlan(r,remote,preview,grant,session,version);
                        return false;
                    }
                }
                save(r,SEAL_INTENT,Map.of("sessionId",session,"version",version));
            }
            if(stopDeliveryIfRequested(r))return true;
            assertCurrent(r);
            try{manifest=client(r).seal(grant,session,version);}
            catch(NativeS3NodeClient.TransportException unknown){return false;}
            catch(NativeS3NodeClient.NodeException rejected){if(rejected.status()>=500)return false;throw rejected;}
        }
        boolean priority=prioritizeAnalysisDelivery(r.c,remote,true);
        if(!priority&&!pollWhileActive(r)){
            if(!outcome(r).status().terminal())stop(r,false,"Task stopped during delivery");
            return true;
        }
        remote=client(r).status(grant,session);
        if(r.c.runtimeContext().containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)){
            var receipt=requireNodeValidation(r,remote,manifest);
            evidence.archive(r.c,"node-validation","node-validation-receipt.json",evidence.bytes(receipt));
            if (CodingEngineType.fromContext(r.c.runtimeContext()) == CodingEngineType.OPENCODE
                    && CodingRuntimeContext.isInterpretationPlanning(r.c.runtimeContext())
                    && receipt.path("normalizedInterpretation").isObject()) {
                save(r, NORMALIZED_INTERPRETATION, Map.of("sha256", receipt.path("artifacts").get(0).path("sha256").asText(),
                    "plan", receipt.path("normalizedInterpretation")));
            }
        }
        if(!remote.path("stopProof").path("running").isBoolean()||remote.path("stopProof").path("running").asBoolean(true))throw new IllegalStateException("Native Executor stop not confirmed");
        String stopRef=stopReference(r,remote);
        if(!priority)reconcile(r,stopRef);
        ws=workspace.get(r.c.scope(),r.c.taskId());JsonNode upload=remote.path("uploadReceipt");
        if("RUNNING".equals(ws.status())){
            if(!matchesDeliveryRules(r,manifest.path("artifacts")))
                throw new SecurityException("Sealed artifacts do not match the frozen Native delivery contract");
            var delivery=json.convertValue(manifest,SiloCodingWorkspaceService.Delivery.class);if(!b.path("receiptSessionId").asText().equals(delivery.sessionId())||!b.path("receiptEpoch").asText().equals(delivery.epoch()))throw new SecurityException("Delivery from a superseded Native receipt Session");var allocation=ws;var plans=guarded(r,()->workspace.plan(r.c.scope(),r.c.taskId(),allocation.epoch(),delivery));
            var plan=new LinkedHashMap<String,Object>();plan.put("manifestSha256",evidence.hash(manifest));plan.put("artifacts",plans);plan.putAll(workspace.metadataUploadPlan(r.c.scope(),r.c.taskId(),ws.epoch()));
            if(stopDeliveryIfRequested(r))return true;
            try{upload=client(r).upload(grant,session,json.valueToTree(plan));}
            catch(NativeS3NodeClient.TransportException unknown){return false;}
            catch(NativeS3NodeClient.NodeException rejected){if(rejected.status()>=500)return false;throw rejected;}
            var uploaded=upload;guarded(r,()->workspace.commit(r.c.scope(),r.c.taskId(),allocation.epoch(),json.convertValue(uploaded.path("artifacts"),new com.fasterxml.jackson.core.type.TypeReference<List<SiloCodingWorkspaceService.Uploaded>>(){})));
            if(priority)log.info("Native analysis artifacts received runId={} taskId={} sessionId={} version={}",r.c.scope().runId(),r.c.taskId(),session,version);
        }
        ws=workspace.get(r.c.scope(),r.c.taskId());if("RECEIVED_PENDING_BUSINESS_VALIDATION".equals(ws.status())){var verifying=ws;ws=guarded(r,()->workspace.verifyDeliveryIntegrity(r.c.scope(),r.c.taskId(),verifying.epoch()));}
        var meta=upload.path("evidence");byte[] journal=workspace.transferEvidence(r.c.scope(),r.c.taskId(),ws.epoch(),"evidence",meta.path("objectVersion").asText(),meta.path("size").asLong());
        if(!UserAssetService.hash(journal).equals(meta.path("sha256").asText()))throw new IllegalStateException("Native Silo journal hash differs");
        // A validated analysis can transfer its immutable delivery before replaying the monitor backlog.
        // Authoritative accounting and stop reconciliation still precede publication.
        if(!(priority?drainCompletedReceipts(r):poll(r,"provider",true))){
            if(!outcome(r).status().terminal())stop(r,false,"Task stopped during delivery");
            return true;
        }
        if(priority)reconcile(r,stopRef);
        archiveExecutions(r);
        var finalRemote=remote;var stateBeforeCommit=ws;
        guarded(r,()->{
            if(!"COMPLETED".equals(stateBeforeCommit.status()))workspace.finalizeSealed(r.c.scope(),r.c.taskId(),stateBeforeCommit.epoch(),stateBeforeCommit.deliveryHash(),journal,
                ignored->new SiloCodingWorkspaceService.StopObservation(finalRemote.path("stopProof").path("containerId").asText(),true,"NATIVE_EXECUTOR_OBSERVATION"));
            commit(r,stopRef);if(!Set.of(Status.COMPLETED,Status.PARTIAL).contains(outcome(r).status()))throw new IllegalStateException("Runtime stop/deadline prevents delivery completion");return null;
        });
        archiveRecoveryCheckpoint(r,stopRef);
        try{client(r).accept(grant,session,evidence.hash(manifest),true,outcome(r).validationRecordRef());}catch(RuntimeException ackUnknown){evidence.archive(r.c,"node-acceptance-ack","node-acceptance-ack.json",evidence.bytes(Map.of("acknowledgement","UNKNOWN","runtimeAcceptanceCommitted",true)));}return true;
    }

    private boolean stopDeliveryIfRequested(Run r){
        if(!stopRequested(r))return false;
        if(!outcome(r).status().terminal())stop(r,false,"Task stopped during delivery");
        return true;
    }

    private boolean drainCompletedReceipts(Run r){
        for(String channel:List.of("provider","core")){
            long before;
            do{
                before=cursor(r,channel);
                if(!poll(r,channel,true,16,"core".equals(channel)))return false;
            }while(cursor(r,channel)>before);
        }
        return !stopRequested(r);
    }
    private JsonNode requireNodeValidation(Run r,JsonNode remote,JsonNode manifest){
        var receipt=remote.path("nodeValidation");var binding=state(r,BINDING);
        var expected=receipt.path("artifacts");var actual=manifest.path("artifacts");
        if(!"native_node_validation.v1".equals(receipt.path("schemaVersion").asText())||!receipt.path("valid").asBoolean()
                ||!r.c.taskId().equals(receipt.path("taskId").asText())||!binding.path("sessionId").equals(receipt.path("sessionId"))
                ||!Objects.equals(r.c.runtimeContext().get(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT),receipt.path("contractVersion").asText())
                ||!workspace.get(r.c.scope(),r.c.taskId()).snapshotVersion().equals(receipt.path("inputSnapshotVersion").asText())
                ||!manifest.path("sessionId").equals(receipt.path("nativeSessionId"))||!manifest.path("epoch").equals(receipt.path("epoch"))
                ||!expected.isArray()||!actual.isArray()||expected.isEmpty()||expected.size()!=actual.size()){
            throw new DeliveryRejected("NODE_VALIDATION_RECEIPT_MISMATCH");
        }
        for(int index=0;index<expected.size();index++){
            var validated=expected.get(index);var delivered=actual.get(index);
            if(validated.path("size").asLong(0)<1||validated.path("size").asLong()>r.c.outputContract().maxResultBytes()
                    ||!validated.path("sha256").asText().matches("[a-f0-9]{64}")
                    ||List.of("path","type","size","sha256").stream().anyMatch(field->!validated.path(field).equals(delivered.path(field))))
                throw new DeliveryRejected("NODE_VALIDATION_RECEIPT_MISMATCH");
        }
        return receipt;
    }
    static JsonNode observedSessionBinding(JsonNode binding,JsonNode remote,String runId,String taskId) {
        var nativeState=remote.path("native");
        if(!nativeState.hasNonNull("sessionId")||!nativeState.hasNonNull("epoch")) return binding;
        var updated=(ObjectNode)binding.deepCopy();
        bindIdentity(updated,"runId",runId);
        bindIdentity(updated,"runtimeTaskId",taskId);
        if(remote.hasNonNull("sessionId")) bindIdentity(updated,"sessionId",remote.path("sessionId").asText());
        if(remote.hasNonNull("runtimeTaskId")) bindIdentity(updated,"runtimeTaskId",remote.path("runtimeTaskId").asText());
        if(remote.hasNonNull("workerId")) bindIdentity(updated,"workerId",remote.path("workerId").asText());
        bindIdentity(updated,"receiptSessionId",nativeState.path("sessionId").asText());
        bindIdentity(updated,"receiptEpoch",nativeState.path("epoch").asText());
        for(String field:List.of("engineType","engineVersion"))
            if(nativeState.hasNonNull(field))bindIdentity(updated,field,nativeState.path(field).asText());
        if(nativeState.hasNonNull("nativeSessionId"))
            bindIdentity(updated,"coreSessionId",nativeState.path("nativeSessionId").asText());
        if(nativeState.hasNonNull("taskId")) updated.put("observedRoundId",nativeState.path("taskId").asText());
        return updated;
    }

    private static void bindIdentity(ObjectNode binding,String name,String value) {
        if(value.isBlank()||binding.hasNonNull(name)&&!value.equals(binding.path(name).asText()))
            throw new SecurityException("Native session binding differs for "+name);
        binding.put(name,value);
    }

    private void checkpointPlan(Run r,JsonNode remote,JsonNode preview,String grant,String session,String version){
        var nativeTurn=remote.path("native");
        var artifact=preview.path("artifacts").path(0);
        String sha256=artifact.path("sha256").asText();
        String epoch=nativeTurn.path("epoch").asText();
        String round=nativeTurn.path("taskId").asText();
        assertCurrent(r);
        var node=client(r);
        var receipt=node.checkpointPlan(grant,session,version,epoch,round,sha256);
        var frozen=node.checkpointPlanContent(grant,session);
        var turn=receipt.path("turn");
        if(!"native_plan_checkpoint.v1".equals(receipt.path("schemaVersion").asText())
                ||!"PLAN_COMPLETED".equals(receipt.path("status").asText())
                ||!r.c.taskId().equals(receipt.path("taskId").asText())
                ||!session.equals(receipt.path("sessionId").asText())
                ||!version.equals(receipt.path("deliveryVersion").asText())
                ||!artifact.path("path").equals(receipt.path("path"))
                ||!artifact.path("size").equals(receipt.path("size"))
                ||!sha256.equals(receipt.path("sha256").asText())
                ||!receipt.equals(frozen.path("receipt"))
                ||!List.of("sessionId","nativeSessionId","epoch","taskId").stream()
                    .allMatch(key->nativeTurn.hasNonNull(key)&&nativeTurn.get(key).equals(turn.path(key))))
            throw new SecurityException("Native plan checkpoint identity differs");
        byte[] content=Base64.getDecoder().decode(frozen.path("data").asText());
        if(content.length!=receipt.path("size").asLong(-1)||!sha256.equals(UserAssetService.hash(content)))
            throw new SecurityException("Native plan checkpoint integrity differs");
        var binding=state(r,BINDING);
        if(!turn.path("nativeSessionId").equals(binding.path("coreSessionId"))
                ||!turn.path("taskId").equals(binding.path("observedRoundId")))
            throw new SecurityException("Checkpoint belongs to a different registered Native round");
        var checkpoint=(ObjectNode)frozen.deepCopy();
        var registration=checkpoint.putObject("registration");
        for(String key:List.of("runtimeTaskId","runId","sessionId","workerId","receiptSessionId","receiptEpoch",
                "coreSessionId","observedRoundId","executionEpoch","fencingToken")){
            if(!binding.hasNonNull(key)) throw new SecurityException("Incomplete Native checkpoint registration: "+key);
            registration.set(key,binding.get(key));
        }
        registration.put("checkpointId",evidence.hash(receipt));
        registration.put("checkpointFenceToken",r.lease.fencingToken());
        save(r,PLAN_CHECKPOINT,checkpoint);
        log.info("Native plan checkpoint committed taskId={} sessionId={} coreSessionId={} epoch={} roundId={} sha256={}",
            r.c.taskId(),session,turn.path("nativeSessionId").asText(),epoch,round,sha256);
    }

    private boolean matchesDeliveryRules(Run run,JsonNode artifacts){
        var rules=state(run,BINDING).path(CodingRuntimeContext.DELIVERY_RULES);
        if(!rules.isMissingNode())return NativeDeliveryPolicy.accepts(rules,artifacts);
        Object frozen=run.c.runtimeContext().get(CodingRuntimeContext.DELIVERY_RULES);
        return frozen==null||NativeDeliveryPolicy.accepts(json.valueToTree(frozen),artifacts);
    }

    private String validateCandidate(Run r,JsonNode preview){
        if(NativeSiloTaskService.studio(r.c))return validateStudio(r,preview);
        if(CodingRuntimeContext.isInterpretationPlanning(r.c.runtimeContext()))
            return validatePlanningDelivery(r,preview);
        if(!matchesDeliveryRules(r,preview.path("artifacts")))
            return "Delivery files do not match the frozen artifact contract. Check the declared directories, formats and counts.";
        var frozen=inputs.requireAuthorized(r.c);var types=new HashSet<String>();preview.path("artifacts").forEach(a->types.add(a.path("type").asText()));
        if(!state(r,BINDING).has(CodingRuntimeContext.DELIVERY_RULES)
                &&!NativeDeliveryPolicy.outputByExtension(r.c.runtimeContext())
                &&!types.containsAll((List<?>)frozen.get("artifactTypes")))return "Missing declared artifact types: "+frozen.get("artifactTypes");
        if(r.c.objective().deliverables().contains("REPORT")&&com.chatchat.common.runtime.coding.VisualReportMode.active(r.c.runtimeContext())){
            recordReportFormat(r,preview.path("artifacts"));
        }
        var schema=(Map<String,Object>)frozen.getOrDefault("resultSchema",Map.of());if(!types.contains("RESULT")||schema.isEmpty())return null;
        var b=state(r,BINDING);
        var diagnostics=new ArrayList<String>();
        // OpenCode places newer revisions last. Use the same order for preview and commit.
        var candidates=preview.path("artifacts");
        for(int i=candidates.size()-1;i>=0;i--){
            var a=candidates.get(i);
            if(!"RESULT".equals(a.path("type").asText()))continue;
            if(candidates.size()>1 && a.path("size").asLong()>8L*1024*1024
                    && com.chatchat.common.runtime.coding.ReportPresentation.NARRATIVE_SCHEMA.equals(schema))continue;
            String path=a.path("path").asText();
            byte[] content=client(r).previewContent(b.path("grant").asText(),b.path("sessionId").asText(),preview,path);
            String diagnostic=validateResultJson(content,schema,null);
            if(diagnostic==null)return null;
            if(diagnostics.size()<3)diagnostics.add(path+" - "+diagnostic);
        }
        return "RESULT validation failed. " + String.join(" | ",diagnostics);
    }

    private void recordReportFormat(Run run,JsonNode artifacts){
        var mode=com.chatchat.common.runtime.coding.ReportPresentation.outputMode(run.c.runtimeContext());
        boolean expectedMarkdown=mode==com.chatchat.common.runtime.coding.ReportPresentation.OutputMode.MARKDOWN_PNG;
        for(var artifact:artifacts){
            if(!"REPORT".equals(artifact.path("type").asText()))continue;
            boolean markdown=artifact.path("path").asText().toLowerCase(Locale.ROOT).endsWith(".md");
            if(markdown!=expectedMarkdown)
                log.info("Native report format differs from preference taskId={} preference={} actual={}",
                    run.c.taskId(),mode,markdown?"MARKDOWN":"HTML");
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.chatchat.agents.orchestration.AgentOrchestrator> planReviewers;

    private String validatePlanningDelivery(Run run, JsonNode preview) {
        var artifacts = preview.path("artifacts");
        var artifact = artifacts.path(0);
        String path = com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort.OUTPUT_PATH;
        long size = artifact.path("size").asLong(-1);
        if (artifacts.size()!=1 || !path.equals(artifact.path("path").asText())
                || !"RESULT".equals(artifact.path("type").asText()) || size<1
                || size>run.c.outputContract().maxResultBytes()) {
            return "Deliver exactly one bounded RESULT at " + path;
        }
        var binding = state(run,BINDING);
        byte[] content = client(run).previewContent(binding.path("grant").asText(),
            binding.path("sessionId").asText(), preview, path);
        if (content.length!=size || !UserAssetService.hash(content).equals(artifact.path("sha256").asText()))
            throw new SecurityException("Native interpretation plan preview integrity check failed");
        final JsonNode plan;
        try {
            plan = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(content);
        } catch (java.io.IOException invalid) {
            if (NativeExecutionCatalog.isDirect(run.c)) throw new DeliveryRejected("INVALID_EXPLANATION_PLAN_JSON");
            return planningFeedback("INVALID_JSON", "$", "Write a single JSON object with unique keys.");
        }
        if (NativeExecutionCatalog.isDirect(run.c)) {
            try {
                executionCatalog.validateExplanation(run.c, plan);
            } catch (IllegalArgumentException invalid) {
                throw new DeliveryRejected(invalid.getMessage());
            }
            return null;
        }
        var scope = run.c.scope();
        var frozen = workspace.get(scope, run.c.taskId()).inputs().get(0);
        final JsonNode context;
        try {
            context = json.readTree(evidence.assets.readTask(scope, run.c.taskId(), frozen.assetId()));
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("Frozen planning context is unreadable", invalid);
        }
        var receipt = planReviewers.getObject().reviewInterpretationPlanEnhancement(plan.toString(), context);
        if (!receipt.repairable() && "REJECTED".equals(receipt.status())) throw new SecurityException("Plan violates frozen tool authorization");
        return "PASSED".equals(receipt.status()) ? null : "RESULT validation failed. " + json.valueToTree(receipt);
    }

    private String planningFeedback(String code, String field, String rule) {
        var issue = new com.chatchat.agents.orchestration.planning.validation.PlanValidationFeedback.Issue(code, field, rule);
        var receipt = com.chatchat.agents.orchestration.planning.validation.PlanValidationFeedback.rejected(true, List.of(issue));
        return "RESULT validation failed. " + json.valueToTree(receipt);
    }

    static List<List<String>> repairCandidate(JsonNode artifacts,String rejection){
        boolean resultValidation=rejection.startsWith("RESULT validation failed.");
        return java.util.stream.StreamSupport.stream(artifacts.spliterator(),false)
            .filter(a->!resultValidation||"RESULT".equals(a.path("type").asText()))
            .map(a->resultValidation?List.of(a.path("sha256").asText())
                :List.of(a.path("path").asText(),a.path("type").asText(),a.path("sha256").asText()))
            .sorted(Comparator.comparing(a->String.join("\u0000",a))).toList();
    }
    private String validateResultJson(byte[] content,Map<String,Object> schema,List<Map<String,Object>> accepted){
        try{
            var data=json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(content);
            if(data==null||(!data.isArray()&&!data.isObject())||data.isEmpty()&&data.isArray())
                return "INVALID_RESULT_ROOT - write a JSON object or a nonempty array of objects";
            if(data.isArray()){
                int index=0;
                for(var row:data){
                    if(!row.isObject())return "TYPE_MISMATCH at /"+index+" - expected object";
                    com.chatchat.agents.orchestration.analysis.graph.WorkspaceResultSchema.validate(
                        json.convertValue(row,Object.class),schema,"/"+index++);
                }
            }else com.chatchat.agents.orchestration.analysis.graph.WorkspaceResultSchema.validate(json.convertValue(data,Object.class),schema);
            if(accepted!=null)accepted.addAll(json.convertValue(data.isArray()?data:json.createArrayNode().add(data),
                new com.fasterxml.jackson.core.type.TypeReference<List<Map<String,Object>>>(){}));
            return null;
        }catch(java.io.IOException invalid){
            return "INVALID_JSON - correct the JSON syntax and keep a single document";
        }catch(IllegalArgumentException mismatch){
            return mismatch.getMessage();
        }
    }
    static final String STUDIO_DRAFT="native-s3:studio-draft";

    Map<String,Object> readStudioDraft(KernelDataScope scope,String task,String assetId) {
        try {
            var payload = json.readTree(evidence.assets.readTask(scope,task,assetId)).path("payload");
            return Map.of("revision",payload.path("revision").asText(),"files",payload.path("files"));
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("Invalid archived Studio draft",invalid);
        }
    }
    private static final String STUDIO_PROPOSAL="output/studio-proposal.json";
    private String validateStudio(Run r,JsonNode preview){
        var artifacts=preview.path("artifacts");
        var item=artifacts.path(0);
        if(artifacts.size()!=1||!STUDIO_PROPOSAL.equals(item.path("path").asText())||!"RESULT".equals(item.path("type").asText())
                ||item.path("size").asLong(-1)<1||item.path("size").asLong()>r.c.outputContract().maxResultBytes())
            return "Deliver only the bounded Studio proposal JSON as RESULT at "+STUDIO_PROPOSAL;
        var binding=state(r,BINDING);
        byte[] bytes=client(r).previewContent(binding.path("grant").asText(),binding.path("sessionId").asText(),preview,STUDIO_PROPOSAL);
        String hash=UserAssetService.hash(bytes);
        if(!hash.equals(item.path("sha256").asText()))throw new SecurityException("Native Studio preview hash differs");
        String key="native-s3:studio-review:"+hash;
        if(evidence.exists(r.c,evidence.reference(r.c,"CODING_WORKSPACE_FILE_INDEX",key)))return null;
        try {
            var proposal=json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .forType(new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}).<Map<String,Object>>readValue(bytes);
            var review=studioWorkspace.getObject().reviewNativeResult(r.c,proposal);
            var validation=(Map<?,?>)review.get("validation");
            if(!Boolean.TRUE.equals(validation.get("valid"))){
                String details=Objects.toString(validation.get("diagnostics"),"Studio validation rejected the proposal");
                return details.substring(0,Math.min(4000,details.length()));
            }
            evidence.register(r.c,"CODING_WORKSPACE_FILE_INDEX",key,
                json.convertValue(review,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}),List.of(r.c.inputSnapshotRef()));
            return null;
        } catch(com.chatchat.api.datascience.sql.SqlGlotToolchain.UnconfirmedStopException unknown){throw unknown;}
        catch(java.io.IOException|IllegalArgumentException|org.springframework.web.server.ResponseStatusException rejected){
            return "Invalid Studio proposal: "+Objects.toString(rejected.getMessage(),"review failed").substring(0,
                Math.min(2000,Objects.toString(rejected.getMessage(),"review failed").length()));
        }
    }

    private static final class DeliveryRejected extends IllegalStateException {
        private DeliveryRejected(){this("Native delivery repair limit reached");}
        private DeliveryRejected(String reason){super("OUTPUT_CONTRACT_VIOLATION: " + reason);}
    }
    private void feedback(Run r,String version,String rejection,String candidateHash,JsonNode nativeTurn){
        String fingerprint=evidence.hash(Map.of("reason",rejection,"candidate",Objects.toString(candidateHash,"")));
        var previous=state(r,"native-s3:delivery-version");
        int repeats=previous!=null&&fingerprint.equals(previous.path("fingerprint").asText())
            ?previous.path("repeats").asInt()+1:1;
        var receipt=evidence.archive(r.c,"delivery-rejection-"+version,"delivery-rejection.json",
            evidence.bytes(Map.of("deliveryVersion",version,"reason",rejection,"fingerprint",fingerprint,
                "source","JAVA_DELIVERY_CONTRACT_VALIDATION")));
        if (CodingRuntimeContext.isNativeAnalysis(r.c.runtimeContext())
                || CodingEngineType.fromContext(r.c.runtimeContext()) == CodingEngineType.OPENCODE
                    && !NativeSiloTaskService.studio(r.c))
            throw new DeliveryRejected(rejection);
        int round=Integer.parseInt(version.substring(1));
        long studioRepairs=NativeSiloTaskService.studio(r.c)
            ? ((Number)((Map<?,?>)((Map<?,?>)inputs.requireAuthorized(r.c).get("studio")).get("sqlRepairPolicy")).get("maxRepairAttempts")).longValue():-1;
        if (CodingRuntimeContext.isInterpretationPlanning(r.c.runtimeContext()) && round >= 2)
            throw new DeliveryRejected(rejection);
        if(repeats>=3||round>=5||studioRepairs>=0&&round>studioRepairs)
            throw new DeliveryRejected();
        String nextStep;
        if(CodingRuntimeContext.isInterpretationPlanning(r.c.runtimeContext()))
            nextStep = "Correct the explanation in this same session and call submit_and_exit again. Leave the host-managed manifest alone.";
        else if(deterministicCodingDelivery(r))
            nextStep=" Correct the requested deliverable in this same session and finish again. Runtime will generate the manifest.";
        else
            nextStep=" Correct the deliverable and its selection manifest in this same session, then finish again.";
        var intent=json.createObjectNode().put("version",version).put("fingerprint",fingerprint).put("repeats",repeats)
            .put("receiptAssetId",receipt.id()).put("text","Actual Runtime delivery contract rejection: "+rejection+"."+nextStep);
        if(nativeTurn.path("turnFencing").asBoolean()){
            if(!nativeTurn.hasNonNull("taskId")||!nativeTurn.hasNonNull("epoch")
                    ||!"turn_completed".equals(nativeTurn.path("status").asText()))
                throw new IllegalStateException("Completed Native turn identity is required for continuation");
            intent.putObject("continuation").put("taskId",nativeTurn.path("taskId").asText())
                .put("epoch",nativeTurn.path("epoch").asText());
        }
        save(r,"native-s3:repair-intent",intent);
    }
    private static boolean workerStopped(JsonNode remote){
        var running=remote.path("stopProof").path("running");
        return running.isBoolean()&&!running.booleanValue();
    }
    private String stopReference(Run r,JsonNode remote){
        var proof=remote.path("stopProof");if(!proof.path("containerId").asText().matches("[a-f0-9]{64}")||!workerStopped(remote))throw new IllegalStateException("Actual scoped Executor stop proof required");
        String session=state(r,BINDING).path("sessionId").asText();
        // The independent recovery proof additionally fences allocation. Keep it
        // under its own key because prior physical-stop evidence is immutable.
        String key=(proof.path("allocationFenced").asBoolean()?"recovery-stop-":"stop-")+session;
        return evidence.register(r.c,NativeS3ExecutionProofVerifier.STOP_TYPE,key,Map.of("taskId",r.c.taskId(),"sessionId",session,"workerStopped",true,"containerId",proof.path("containerId").asText(),"stopProof",json.convertValue(proof,Map.class)),List.of(r.c.inputSnapshotRef()));
    }
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.api.runtime.coding.data.NativePublishedTemplate publishedTemplates;
    private void reconcile(Run r,String proof){
        for(String operation:tasks.unresolvedOperations(r.c.scope(),r.c.taskId())){
            if(com.chatchat.api.runtime.coding.data.NativePublishedTemplate.isOperation(operation)){
                publishedTemplates.reconcile(r.c, operation);
                continue;
            }
            tasks.reconcileStopped(r.c.scope(),r.c.taskId(),r.lease,outcome(r).revision(),operation,proof);
        }
    }
    private void archiveRecoveryCheckpoint(Run r,String stopRef){
        if(recoveryCheckpoints==null||CodingEngineType.fromContext(r.c.runtimeContext())!=CodingEngineType.OPENCODE
                ||state(r,"native-s3:disclosure-denied")!=null)return;
        var binding=state(r,BINDING);
        if(binding==null)return;
        try{
            recoveryCheckpoints.archive(r.c,client(r),binding.path("grant").asText(),binding.path("sessionId").asText(),stopRef);
        }catch(RuntimeException unavailable){
            log.warn("OpenCode recovery checkpoint incomplete taskId={} sessionId={} errorType={}",
                r.c.taskId(),binding.path("sessionId").asText(),unavailable.getClass().getSimpleName());
        }
    }

    private void archiveExecutions(Run r){
        var b=state(r,BINDING);var list=client(r).executions(b.path("grant").asText(),b.path("sessionId").asText());
        for(var record:list.path("executions")){
            if(!record.path("command").toString().matches("(?is).*(?:python|pytest).*"))continue;
            String id=record.path("recordId").asText();if(!record.has("stdout"))continue;
            for(String stream:List.of("stdout","stderr")){
                var meta=record.path(stream);byte[] bytes=client(r).executionContent(b.path("grant").asText(),b.path("sessionId").asText(),id,stream,null,meta.path("size").asLong(),meta.path("sha256").asText());
                evidence.archive(r.c,"execution-"+id+"-"+stream,"command-"+id+"-"+stream+".txt",bytes);
            }
            for(var source:record.path("sourceSnapshots")){
                maintainLease(r);
            byte[] bytes=client(r).executionContent(b.path("grant").asText(),b.path("sessionId").asText(),id,"source",source.path("path").asText(),source.path("size").asLong(),source.path("sha256").asText());
                evidence.archive(r.c,"source-"+id+"-"+source.path("sha256").asText(),source.path("path").asText().replace('/','_'),bytes);
            }
        }
    }
    private void commit(Run r,String stopRef){
        var ws=workspace.get(r.c.scope(),r.c.taskId());var rows=new ArrayList<Map<String,Object>>();String report="";
        var assetRows=new ArrayList<Map<String,Object>>();
        for(int i=0;i<ws.delivery().artifacts().size();i++){
            var a=ws.delivery().artifacts().get(i);String asset=ws.assetIds().get(i);assetRows.add(Map.of("path",a.path(),"type",a.type(),"assetId",asset,"sha256",a.sha256(),"size",a.size()));
            if(a.type().equals("REPORT")&&a.path().toLowerCase(Locale.ROOT).endsWith(".md")&&report.isEmpty())report=new String(evidence.assets.readTask(r.c.scope(),r.c.taskId(),asset),StandardCharsets.UTF_8);
        }
        if(NativeSiloTaskService.studio(r.c)){
            commitStudio(r,ws,assetRows,stopRef);
            return;
        }
        var schema=(Map<String,Object>)inputs.requireAuthorized(r.c).getOrDefault("resultSchema",Map.of());
        if(!schema.isEmpty())for(int i=assetRows.size()-1;i>=0;i--){
            var a=assetRows.get(i);
            if(!"RESULT".equals(a.get("type")))continue;
            if(assetRows.size()>1 && ((Number)a.get("size")).longValue()>8L*1024*1024
                    && com.chatchat.common.runtime.coding.ReportPresentation.NARRATIVE_SCHEMA.equals(schema))continue;
            byte[] bytes=evidence.assets.readTask(r.c.scope(),r.c.taskId(),a.get("assetId").toString());
            if(validateResultJson(bytes,schema,rows)==null)break;
        }
        if(!schema.isEmpty()&&rows.isEmpty())throw new IllegalStateException("Sealed RESULT no longer matches its validated schema");
        if(rows.isEmpty())rows.add(Map.of("reportMarkdown",report,"artifacts",assetRows,"businessEvaluated",false));
        byte[] rowBytes=evidence.bytes(rows);var rowAsset=evidence.archive(r.c,"result-rows","delivery-results.json",rowBytes);
        String code=evidence.register(r.c,"CODING_NATIVE_SOURCE_INVENTORY","code",Map.of("taskId",r.c.taskId(),"artifacts",assetRows.stream().filter(a->a.get("type").equals("SOURCE")||a.get("type").equals("TEST")).toList()),List.of(r.c.inputSnapshotRef()));
        String result=evidence.register(r.c,"CODING_STRUCTURED_DATASET","result",Map.of("taskId",r.c.taskId(),"delivery","NATIVE_SILO_ROWS","assetId",rowAsset.id(),"artifactSha256",rowAsset.sha256(),"size",rowAsset.size(),"rowCount",rows.size(),"schemaJson","{}"),List.of(r.c.inputSnapshotRef(),stopRef));
        String validation=evidence.register(r.c,"CODING_COMPUTATION_VALIDATION","validation",Map.of("taskId",r.c.taskId(),"status","INCONCLUSIVE","structuralChecksPassed",true,"businessEvaluated",false,"profile","artifact-integrity-v1","deliveryHash",ws.deliveryHash()),List.of(result,stopRef));
        var bundleRefs = new ArrayList<>(List.of(r.c.inputSnapshotRef(), code, stopRef, result, validation));
        var acquisition = state(r, NativeExecutionCatalog.DIRECT_RESULT);
        if (acquisition != null) {
            var item = json.convertValue(acquisition, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            bundleRefs.add(evidence.register(r.c, "CODING_JAVA_TEMPLATE_EXECUTION", "java-template-execution",
                item, List.of(r.c.inputSnapshotRef(), result)));
        }
        String bundle=evidence.bundle(r.c,bundleRefs);
        boolean partial=com.chatchat.common.runtime.coding.VisualReportMode.active(r.c.runtimeContext())
            &&CodingEngineType.fromContext(r.c.runtimeContext())!=CodingEngineType.OPENCODE
            &&NativeMarkdownReport.isPartial(report);
        var prior=outcome(r);var at=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);var proposed=new CodingTaskOutcome(prior.schemaVersion(),prior.taskId(),prior.scope(),prior.contractSha256(),partial?Status.PARTIAL:Status.COMPLETED,prior.revision()+1,prior.lastEventSequence()+1,prior.createdAt(),at,prior.startedAt(),at,false,partial?CodingErrorCode.OUTPUT_CONTRACT_VIOLATION:null,
            partial?"Native report archived with missing required figures":"Native delivery completed; Silo versions and SHA-256 verified",List.of("Delivery/structural acceptance only; business meaning is not evaluated by Runtime"),prior.inputSnapshotRef(),code,stopRef,result,validation,bundle,ValidationStatus.INCONCLUSIVE,
            new Reproducibility(ReproducibilityLevel.CONDITIONAL,List.of("Model generation is not deterministic"),List.of(r.c.environmentRef())),prior.usage(),new ExecutionControl(null,null,true,false),prior.parentTaskId(),prior.supersedesTaskId(),Map.of());
        tasks.commitOutcome(r.c.scope(),r.c.taskId(),r.lease,prior.revision(),proposed);
    }
    private void awaitTextCompletion(Run r) throws InterruptedException {
        var binding=state(r,BINDING);
        String grant=binding.path("grant").asText(), session=binding.path("sessionId").asText();
        var node=client(r);
        var remote=node.status(grant,session);
        if(!workerStopped(remote)){
            node.cancel(grant,session);
            long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            do {
                enforceDeadline(r);
                if(stopRequested(r)){stop(r,false,"Task stopped before text publication");return;}
                maintainLease(r);
                remote=node.status(grant,session);
                if(workerStopped(remote))break;
                Thread.sleep(250);
            } while(System.nanoTime()<until);
        }
        if(stopRequested(r)){stop(r,false,"Task stopped before text publication");return;}
        String stopRef=stopReference(r,remote);
        if(!poll(r,"provider",true)||!poll(r,"core",true)){
            stop(r,false,"Task stopped before text publication");return;
        }
        reconcile(r,stopRef);
        if(stopRequested(r)){stop(r,false,"Task stopped before text publication");return;}
        if(Boolean.TRUE.equals(r.c.runtimeContext().get(CodingRuntimeContext.NATIVE_ANALYSIS_TEXT)))
            archiveStoppedArtifacts(r,binding,remote,stopRef,true);
        if(stopRequested(r)){stop(r,false,"Task stopped before text publication");return;}
        var receipt=state(r,TEXT_COMPLETION);
        commitTextCompletion(r,binding,stopRef,receipt,receipt.path("payload").path("text").asText(),false);
    }

    private void commitTextCompletion(Run r,JsonNode binding,String stopRef,JsonNode receipt,String answer,boolean consoleDelivery){
        guarded(r,()->{
            var prior=outcome(r);
            if(prior.status().terminal())return null;
            if(prior.executionControl().stopReason()!=null)
                throw new IllegalStateException("Runtime stop prevents text publication");
            String visible=consoleDelivery
                ?com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.redactText(answer):answer;
            String resultField=NativeSiloTaskService.textDelivery(r.c)?"text":"reportMarkdown";
            boolean noOutput=consoleDelivery && visible.isBlank();
            byte[] rows=evidence.bytes(noOutput ? List.of() : List.of(Map.of(resultField,visible)));
            if(consoleDelivery)evidence.assets.checkTaskPreviewDisclosure(r.c.scope(),rows);
            if(rows.length>r.c.budget().maxOutputBytes())throw new DeliveryRejected("Native text exceeds the task output budget");
            var archived=evidence.archive(r.c,"text-turn","native-text-turn.json",evidence.bytes(receipt));
            var data=evidence.archive(r.c,"result-rows","native-text-result.json",rows);
            String result=evidence.register(r.c,"CODING_STRUCTURED_DATASET","text-result",
                Map.of("taskId",r.c.taskId(),"delivery","NATIVE_SILO_ROWS","assetId",data.id(),
                    "artifactSha256",data.sha256(),"size",data.size(),"rowCount",noOutput?0:1,"schemaJson","{}"),
                List.of(r.c.inputSnapshotRef(),stopRef));
            String code=evidence.register(r.c,"CODING_NATIVE_SOURCE_INVENTORY","text-source",
                Map.of("taskId",r.c.taskId(),"artifacts",List.of(),"required",false),List.of(result));
            String validation=evidence.register(r.c,"CODING_COMPUTATION_VALIDATION","text-validation",
                Map.of("taskId",r.c.taskId(),"status","INCONCLUSIVE","businessEvaluated",false,
                    "profile","native-text-completion","nativeTurnReceiptSha256",archived.sha256()),
                List.of(result,stopRef));
            String bundle=evidence.bundle(r.c,List.of(r.c.inputSnapshotRef(),code,stopRef,result,validation));
            var at=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            workspace.completeText(r.c.scope(),r.c.taskId(),binding.path("transportEpoch").asText());
            if(consoleDelivery)save(r,CONSOLE_DELIVERY,Map.of("resultRef",result,"noOutput",noOutput));
            tasks.commitOutcome(r.c.scope(),r.c.taskId(),r.lease,prior.revision(),new CodingTaskOutcome(
                prior.schemaVersion(),prior.taskId(),prior.scope(),prior.contractSha256(),Status.COMPLETED,
                prior.revision()+1,prior.lastEventSequence()+1,prior.createdAt(),at,prior.startedAt(),at,false,null,
                noOutput?"Native turn completed without deliverable files or text":consoleDelivery?"Native turn completed with console delivery":"Native text turn completed",List.of("Business validation was not performed"),
                prior.inputSnapshotRef(),code,stopRef,result,validation,bundle,ValidationStatus.INCONCLUSIVE,
                prior.reproducibility(),prior.usage(),new ExecutionControl(null,null,true,false),
                prior.parentTaskId(),prior.supersedesTaskId(),Map.of()));
            return null;
        });
        archiveRecoveryCheckpoint(r,stopRef);
    }
    private void commitStudio(Run r,SiloCodingWorkspaceService.State ws,List<Map<String,Object>> assets,String stopRef){
        if(assets.size()!=1||!STUDIO_PROPOSAL.equals(assets.get(0).get("path"))||!"RESULT".equals(assets.get(0).get("type")))
            throw new SecurityException("Native Studio result differs from the reviewed proposal");
        var file=assets.get(0);
        String result=evidence.reference(r.c,"CODING_WORKSPACE_FILE_INDEX","native-s3:studio-review:"+file.get("sha256"));
        if(!evidence.exists(r.c,result))
            throw new SecurityException("No Studio review matches the sealed proposal");
        String code=evidence.register(r.c,"CODING_NATIVE_SOURCE_INVENTORY","studio-code",Map.of("taskId",r.c.taskId(),"artifacts",assets),List.of(result));
        String validation=evidence.register(r.c,"CODING_WORKSPACE_VALIDATION","studio-validation",
            Map.of("taskId",r.c.taskId(),"status","INCONCLUSIVE","structuralChecksPassed",true,"codeExecuted",false,
                "deliveryHash",ws.deliveryHash(),"reviewRef",result),List.of(result,stopRef));
        String bundle=evidence.bundle(r.c,List.of(r.c.inputSnapshotRef(),code,stopRef,result,validation));
        var prior=outcome(r);var at=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        tasks.commitOutcome(r.c.scope(),r.c.taskId(),r.lease,prior.revision(),new CodingTaskOutcome(
            prior.schemaVersion(),prior.taskId(),prior.scope(),prior.contractSha256(),Status.COMPLETED,
            prior.revision()+1,prior.lastEventSequence()+1,prior.createdAt(),at,prior.startedAt(),at,false,null,
            "Studio source proposals parsed and staged for review",List.of("No code or database statements executed"),
            prior.inputSnapshotRef(),code,stopRef,result,validation,bundle,ValidationStatus.INCONCLUSIVE,
            prior.reproducibility(),prior.usage(),new ExecutionControl(null,null,true,false),
            prior.parentTaskId(),prior.supersedesTaskId(),Map.of()));
    }
    private void stop(Run r,boolean failed,String reason){
        stop(r,reason,null);
    }
    private boolean consoleDeliveryAllowed(Run r){
        var context=r.c.runtimeContext();
        boolean analysisText=NativeSiloTaskService.textDelivery(r.c)
            &&(Boolean.TRUE.equals(context.get(CodingRuntimeContext.NATIVE_ANALYSIS_TEXT))
                ||Boolean.TRUE.equals(context.get(CodingRuntimeContext.NATIVE_USER_ATTACHMENTS)));
        boolean narrative=CodingRuntimeContext.isNativeAnalysis(context)
            &&r.c.objective().deliverables().equals(List.of("RESULT"))
            &&!context.containsKey(CodingRuntimeContext.NATIVE_BUSINESS_NODE);
        return CodingEngineType.fromContext(context)==CodingEngineType.OPENCODE
            &&(r.c.objective().deliverables().equals(List.of("REPORT"))||analysisText||narrative)
            &&!NativeSiloTaskService.studio(r.c)
            &&!CodingRuntimeContext.isInterpretationPlanning(context)
            &&!NativeExecutionCatalog.isDirect(r.c)
            &&!context.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
            &&!context.containsKey(CodingRuntimeContext.PUBLISHED_ANALYSIS_PROGRAM)
            &&state(r,SEAL_INTENT)==null
            &&state(r,"native-s3:repair-intent")==null
            &&state(r,"native-s3:delivery-version")==null
            &&inputs.requireAuthorized(r.c).getOrDefault("resultSchema",Map.of()) instanceof Map<?,?> schema
            &&(narrative ? com.chatchat.common.runtime.coding.ReportPresentation.NARRATIVE_SCHEMA.equals(schema) : schema.isEmpty());
    }

    private Optional<JsonNode> boundCompletedTurn(Run r){
        var binding=state(r,BINDING);
        var ack=state(r,"native-s3:message-ack");
        if(ack==null||!ack.hasNonNull("taskId")||!binding.hasNonNull("receiptSessionId")
                ||!binding.hasNonNull("receiptEpoch"))return Optional.empty();
        return completedTurnReceipt(r.c.scope(),r.c.taskId(),outcome(r).lastEventSequence())
            .filter(event->ack.path("taskId").equals(event.path("taskId"))
                &&binding.path("receiptSessionId").equals(event.path("sessionId"))
                &&binding.path("receiptEpoch").equals(event.path("epoch")));
    }

    private boolean tryStoppedConsoleCompletion(Run r,JsonNode remote){
        if(!workerStopped(remote)||remote.hasNonNull("delivery")||remote.path("deliveryInProgress").asBoolean()
                ||remote.hasNonNull("nodeValidationTerminal")||!consoleDeliveryAllowed(r))return false;
        // A stopped Worker can still have completed the turn before its final journal was projected.
        try{
            if(!poll(r,"core",true))return stopDeliveryIfRequested(r);
            if(boundCompletedTurn(r).isEmpty())return false;
        }catch(NativeS3NodeClient.TransportException | NativeS3NodeClient.NodeException unavailable){
            return false;
        }
        stop(r,WORKER_STOPPED_WITHOUT_DELIVERY,remote);
        return true;
    }

    private void cancelWorkspace(Run r){
        var ws=workspace.get(r.c.scope(),r.c.taskId());
        if(!Set.of("COMPLETED","CANCELLED","FAILED").contains(ws.status()))
            workspace.cancel(r.c.scope(),r.c.taskId(),ws.epoch());
    }

    private void stop(Run r,String reason,JsonNode observedStop){
        var ownership=tasks.ownership(r.c.scope(),r.c.taskId());
        if(ownership.fencingToken()!=r.lease.fencingToken()||!Objects.equals(ownership.owner(),r.lease.owner())||!ownership.leaseUntil().isAfter(Instant.now()))throw new IllegalStateException("Stale Java controller cannot cancel a Native session");
        var b=state(r,BINDING);if(b==null){var prior=outcome(r);if(prior.executionControl().stopReason()!=null)tasks.finishStoppedWithoutExecution(r.c.scope(),r.c.taskId(),prior.revision());return;}
        boolean consoleCandidate=WORKER_STOPPED_WITHOUT_DELIVERY.equals(reason)
            &&!stopRequested(r)&&consoleDeliveryAllowed(r);
        if(!consoleCandidate)cancelWorkspace(r);
        String nodeId=b.path("nodeId").asText("default");
        JsonNode remote=observedStop;
        if(remote==null)try{
            if(!settings.hasLiveNode(nodeId))remote=recoveryStop(r,b,nodeId);
            else {
                remote=client(r).status(b.path("grant").asText(),b.path("sessionId").asText());
                if(!workerStopped(remote)){
                    client(r).cancel(b.path("grant").asText(),b.path("sessionId").asText());
                    remote=client(r).status(b.path("grant").asText(),b.path("sessionId").asText());
                }
            }
        }
        catch(NativeS3NodeClient.NodeException unavailable){
            if(!stopControlUnavailable(r,unavailable))throw unavailable;
            remote=recoveryStop(r,b,nodeId);
        }
        catch(NativeS3NodeClient.TransportException unavailable){
            if(!settings.hasLiveNode(nodeId)||Thread.currentThread().isInterrupted())throw unavailable;
            remote=recoveryStop(r,b,nodeId);
        }
        long stopDeadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while(!workerStopped(remote)&&!Set.of("RECOVERABLE","START_FAILED","STOPPED").contains(remote.path("workerState").asText())
                &&System.nanoTime()<stopDeadline){
            try{Thread.sleep(200);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("Stop reconciliation interrupted",interrupted);}
            long remaining=stopDeadline-System.nanoTime();
            if(remaining<=0)break;
            try{remote=client(r).stopStatus(b.path("grant").asText(),b.path("sessionId").asText(),Duration.ofNanos(remaining));}
            catch(NativeS3NodeClient.TransportException unknown){if(Thread.currentThread().isInterrupted())throw unknown;break;}
            catch(NativeS3NodeClient.NodeException unavailable){if(!stopControlUnavailable(r,unavailable))throw unavailable;break;}
        }
        var stopObservation=remote;
        if(!workerStopped(remote)||remote.path("stopProof").path("neverAllocated").asBoolean()
                &&!remote.path("stopProof").path("allocationFenced").asBoolean())
            remote=recoveryStop(r,b,nodeId);
        if(remote.path("stopProof").path("neverAllocated").asBoolean()
                &&state(r,"native-s3:message-intent")==null&&!tasks.hasStartedOperations(r.c.scope(),r.c.taskId())){
            if(consoleCandidate)cancelWorkspace(r);
            tasks.finishStoppedWithoutExecution(r.c.scope(),r.c.taskId(),outcome(r).revision(),startupFailure(r));return;
        }
        String proof=stopReference(r,remote);
        // The stop proof fences dispatch. Capture late usage before reconciling outstanding
        // starts. Normal poll cursors and operation IDs keep replay idempotent.
        if(outcome(r).executionControl().stopReason()!=null){
            try { poll(r,"provider",false); }
            catch(RuntimeException unavailable){
                log.warn("Final provider accounting incomplete for {} ({})",r.c.taskId(),unavailable.getClass().getSimpleName());
            }
        }
        reconcile(r,proof);
        var stopped=outcome(r);
        if(stopped.status().terminal())return;
        if(!consoleCandidate)archiveStoppedArtifacts(r,b,remote,proof,false);
        String stopDiagnostic=workerStopSummary(stopObservation,remote.path("stopProof"));
        // Finalize a durable stop while the verified proof and lease are current.
        // Optional historical telemetry can take longer than the control lease.
        if(stopped.executionControl().stopReason()!=null){
            if(consoleCandidate){
                cancelWorkspace(r);
                archiveStoppedArtifacts(r,b,remote,proof,false);
            }
            tasks.finishStoppedAfterReconciliation(r.c.scope(),r.c.taskId(),r.lease,stopped.revision(),
                stopDiagnostic.isBlank()?startupFailure(r):stopDiagnostic);
            archiveRecoveryCheckpoint(r,proof);
            return;
        }
        try{poll(r,"provider",false);poll(r,"core",false);}catch(RuntimeException unavailable){
            try{evidence.archive(r.c,"stop-telemetry-unavailable","stop-telemetry-unavailable.json",
                evidence.bytes(Map.of("workerStopVerified",true,"telemetryAvailable",false)));}
            catch(RuntimeException archiveUnavailable){/* The verified stop proof is already durable. */}
        }
        var prior=outcome(r);if(prior.status().terminal())return;
        // Late observations can add starts whose completion was lost with the Worker.
        reconcile(r,proof);
        if(consoleCandidate){
            enforceDeadline(r);
            var receipt=boundCompletedTurn(r);
            if(!stopRequested(r)&&receipt.isPresent()&&permitsBasicReport(r.c.scope(),r.c.taskId())){
                String answer=receipt.get().path("payload").path("text").asText();
                if(answer.isBlank()&&NativeSiloTaskService.textDelivery(r.c)){
                    var output=NativeCodingTasks.archivedExecutionOutput(tasks,evidence.assets,r.c.scope(),r.c.taskId());
                    answer=output.isEmpty()?"Agent 已正常结束，本次没有返回可展示的文本。"
                        :"## 控制台输出\n\n"+output.stream()
                            .map(text->text.lines().map(line->"    "+line).collect(java.util.stream.Collectors.joining("\n")))
                            .collect(java.util.stream.Collectors.joining("\n\n"));
                }
                boolean receiptOnly=answer.isBlank() && NativeDeliveryPolicy.outputByExtension(r.c.runtimeContext());
                if(answer.isBlank()&&!receiptOnly)reason="报告交付未完成：未找到可用报告，原生回合未返回正文。已停止自动执行。";
                else archiveStoppedArtifacts(r,b,remote,proof,true);
                enforceDeadline(r);
                if((receiptOnly||!answer.isBlank())&&!stopRequested(r)){
                    commitTextCompletion(r,b,proof,receipt.get(),answer,true);
                    return;
                }
            }
            cancelWorkspace(r);
            archiveStoppedArtifacts(r,b,remote,proof,false);
        }
        prior=outcome(r);if(prior.status().terminal())return;
        if(prior.executionControl().stopReason()!=null){
            tasks.finishStoppedAfterReconciliation(r.c.scope(),r.c.taskId(),r.lease,prior.revision(),
                stopDiagnostic.isBlank()?startupFailure(r):stopDiagnostic);
            archiveRecoveryCheckpoint(r,proof);
            return;
        }
        String failureSummary=reason;
        if(WORKER_STOPPED_WITHOUT_DELIVERY.equals(reason)){
            var latest=tasks.nativeTelemetry(r.c.scope(),r.c.taskId(),"model").stream()
                .filter(receipt->receipt.hasNonNull("finishedAt"))
                .max(Comparator.comparing(receipt->receipt.path("finishedAt").asText()));
            failureSummary=latest
                .filter(receipt->"FAILED".equals(receipt.path("status").asText()))
                .map(NativeS3CodingAdapter::modelFailureSummary).orElse(reason);
            var rejection=tasks.nativeTelemetry(r.c.scope(),r.c.taskId(),"model-admission").stream()
                .filter(receipt->receipt.path("timestamp").asText().compareTo(
                    latest.map(value->value.path("finishedAt").asText()).orElse(""))>=0)
                .max(Comparator.comparing(receipt->receipt.path("timestamp").asText()));
            failureSummary=rejection.map(NativeS3CodingAdapter::modelAdmissionFailureSummary).orElse(failureSummary);
            if(invalidProviderRequest(stopObservation) && rejection.isEmpty()) {
                failureSummary="模型服务拒绝了当前请求，已停止自动重算。"+stopDiagnostic;
            } else if(outputLimitReached(stopObservation) && rejection.isEmpty()) {
                failureSummary="OpenCode 原生续写后仍达到单次模型输出上限，未能完整提交成果。请分段生成长报告或拆分大型工具调用。";
            } else if(!stopDiagnostic.isBlank())failureSummary+=" ("+stopDiagnostic+")";
        }
        var archive=state(r,PARTIAL_DELIVERY);
        boolean preserved=prior.startedAt()!=null&&DurableCodingTaskService.hasArchivedOutput(archive);
        // A verified native completion and formal delivery are independent. Never
        // manufacture a successful result or consume a turn from a different run.
        boolean completed=prior.startedAt()!=null && CodingEngineType.fromContext(r.c.runtimeContext())==CodingEngineType.OPENCODE
            &&state(r,NATIVE_TURN_COMPLETION)!=null && boundCompletedTurn(r).isPresent();
        if(completed)failureSummary="OpenCode 回合已完成，平台交付未完成。"+failureSummary;
        var at=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);var proposal=new CodingTaskOutcome(prior.schemaVersion(),prior.taskId(),prior.scope(),prior.contractSha256(),(preserved||completed)?Status.PARTIAL:Status.FAILED,prior.revision()+1,prior.lastEventSequence()+1,prior.createdAt(),at,prior.startedAt(),at,false,
            completed&&!reason.startsWith("EVIDENCE_COMMIT_FAILED:")||reason.startsWith("OUTPUT_CONTRACT_VIOLATION")||reason.startsWith("STRUCTURE_REPAIR_")||"NODE_VALIDATION_RECEIPT_MISMATCH".equals(reason)?CodingErrorCode.OUTPUT_CONTRACT_VIOLATION:
                "NODE_VALIDATOR_FAILED".equals(reason)?CodingErrorCode.ADAPTER_UNAVAILABLE:
                reason.startsWith("EVIDENCE_COMMIT_FAILED:")?CodingErrorCode.EVIDENCE_COMMIT_FAILED:CodingErrorCode.EXECUTION_FAILED,
            failureSummary.substring(0,Math.min(2048,failureSummary.length())),List.of(preserved?"Original artifacts archived; formal delivery incomplete":completed?"Native turn completed; formal delivery incomplete":"Native run did not reach formal delivery"),prior.inputSnapshotRef(),null,proof,null,null,null,ValidationStatus.NOT_RUN,prior.reproducibility(),prior.usage(),new ExecutionControl(null,null,true,false),null,null,Map.of());
        tasks.commitOutcome(r.c.scope(),r.c.taskId(),r.lease,prior.revision(),proposal);
        archiveRecoveryCheckpoint(r,proof);
    }
    // A deterministic request rejection cannot be repaired by replaying the original
    // objective in a fresh workspace. Do not infer a rejection from free-form tool text.
    static boolean invalidProviderRequest(JsonNode observation) {
        if(observation==null)return false;
        for(var failure:List.of(observation.path("workerStopDiagnostic").path("nativeFailure"),
                                observation.path("native").path("failure"))){
            if(!"OPENCODE".equals(failure.path("engine").asText()))continue;
            if("provider.invalid-request".equals(failure.path("type").asText())
                    ||failure.path("httpStatus").asInt()==400)return true;
        }
        return false;
    }

    static boolean outputLimitReached(JsonNode observation) {
        if (observation == null) return false;
        var failure = observation.path("workerStopDiagnostic").path("nativeFailure");
        if (failure.isMissingNode() || failure.isNull()) failure = observation.path("native").path("failure");
        return "OPENCODE".equals(failure.path("engine").asText())
            && "output-limit".equals(failure.path("type").asText());
    }

    private static String workerStopSummary(JsonNode observation,JsonNode proof){
        if(outputLimitReached(observation))return "OpenCode output-limit — 原生续写后仍达到模型输出上限";
        var diagnostic=observation.path("workerStopDiagnostic");
        var details=new ArrayList<String>();
        String reason=switch(observation.path("workerTerminationReason").asText()){
            case "worker-lost" -> "Worker process exited";
            case "native-core-unavailable", "native-core-lost" -> "Native session became unavailable";
            case "operation-control-lost" -> "Worker lost operation control";
            case "lease-expired" -> "Worker execution lease expired";
            case "control-shutdown" -> "Broker shutdown stopped the Worker";
            case "broker-lost-after-completion" -> "Broker restarted after the native turn completed";
            default -> "";
        };
        if(!reason.isEmpty())details.add(reason);
        var stage=diagnostic.path("stage");
        if(Set.of("executor-inspect","native-status","operation-heartbeat").contains(stage.asText())){
            String status=diagnostic.path("httpStatus").isIntegralNumber()?" HTTP "+diagnostic.path("httpStatus").asInt():"";
            details.add(stage.asText()+status);
        }
        var nativeFailure=diagnostic.path("nativeFailure");
        if("OPENCODE".equals(nativeFailure.path("engine").asText())){
            String disposition="interrupted".equals(nativeFailure.path("outcome").asText())?"interrupted":"failed";
            var nativeReason=nativeFailure.path("reason").asText();
            if(Set.of("user","shutdown","superseded","inactivity").contains(nativeReason))disposition+=" ("+nativeReason+")";
            var type=nativeFailure.path("type").asText();
            if(type.matches("[A-Za-z][\\w.-]{0,63}"))disposition+=" "+type;
            if(nativeFailure.path("httpStatus").isIntegralNumber())disposition+=" HTTP "+nativeFailure.path("httpStatus").asInt();
            String message=nativeFailure.path("message").asText();
            if(!message.isBlank())disposition+=" — "+message.substring(0,Math.min(800,message.length()));
            details.add("OpenCode "+disposition);
        }else{
            var status=diagnostic.path("nativeStatus").asText();
            if(Set.of("failed","recoverable","cancelled").contains(status))details.add("Native session state "+status);
        }
        if(proof.path("oomKilled").isBoolean()&&proof.path("oomKilled").booleanValue())details.add("Container reported OOMKilled");
        var exitCode=proof.path("exitCode");
        if(exitCode.isIntegralNumber()&&exitCode.canConvertToInt())details.add("Worker exit code "+exitCode.intValue());
        return String.join(", ",details);
    }
    private boolean stopControlUnavailable(Run r,NativeS3NodeClient.NodeException failure){
        return Set.of(404,502,503,504).contains(failure.status())
            || failure.status()==403&&(outcome(r).executionControl().stopReason()==CodingErrorCode.CANCEL_REQUESTED
                ||state(r,STARTUP_FAILURE)!=null&&state(r,"native-s3:message-intent")==null
                    &&!tasks.hasStartedOperations(r.c.scope(),r.c.taskId()));
    }
    private void archiveStoppedArtifacts(Run r,JsonNode binding,JsonNode remote,String proof,boolean completedText){
        // The recovery endpoint only attests the stopped container. The Broker
        // checks revocation before it exposes the corresponding file inventory.
        var stop=remote.path("stopProof");
        if(!workerStopped(remote)||!stop.path("allocationFenced").asBoolean()||stop.path("neverAllocated").asBoolean()
                ||!settings.hasLiveNode(binding.path("nodeId").asText("default"))
                ||state(r,"native-s3:disclosure-denied")!=null||state(r,PARTIAL_DELIVERY)!=null)return;
        String session=binding.path("sessionId").asText(),grant=binding.path("grant").asText();
        String container=stop.path("containerId").asText();
        var files=new ArrayList<String>();
        boolean incomplete=false;
        try{
            var inventory=client(r).partialArtifacts(grant,session);
            var worker=inventory.path("workerId");
            if(!session.equals(inventory.path("sessionId").asText())
                    ||!container.equals(inventory.path("containerId").asText())
                    ||!worker.isTextual()||worker.asText().isBlank()
                    ||binding.hasNonNull("workerId")&&!binding.path("workerId").equals(worker)
                    ||remote.hasNonNull("workerId")&&!remote.path("workerId").equals(worker)
                    ||!inventory.path("artifacts").isArray()||inventory.path("artifacts").size()>32)
                throw new SecurityException("Stopped inventory is outside the current task");
            var observations=new SiloCodingWorkspaceService.StopObservation(container,true,"NATIVE_EXECUTOR_OBSERVATION");
            long bytes=0;
            for(var item:inventory.path("artifacts")){
                var artifact=json.convertValue(item,SiloCodingWorkspaceService.Artifact.class);
                bytes=Math.addExact(bytes,artifact.size());
                if(artifact.size()<1||bytes>16*1024*1024)throw new IllegalArgumentException("Stopped artifact size exceeds limit");
                maintainLease(r);
                try{
                    byte[] content=client(r).partialContent(grant,session,artifact.path());
                    String epoch=binding.path("transportEpoch").asText();
                    Supplier<UserAssetService.File> publish=()->guarded(r,()->completedText
                        ?workspace.archiveCompletedTextArtifact(r.c.scope(),r.c.taskId(),epoch,session,artifact,content,observations)
                        :workspace.archiveStoppedArtifact(r.c.scope(),r.c.taskId(),epoch,session,artifact,content,observations));
                    UserAssetService.File file;
                    try{file=publish.get();}
                    catch(RuntimeException transientFailure){
                        if(!retryableDeliveryFailure(transientFailure))throw transientFailure;
                        file=publish.get();
                    }
                    files.add(file.id());
                }catch(RuntimeException unavailable){
                    incomplete=true;
                    log.warn("Stopped Native artifact unavailable for task {} ({})",r.c.taskId(),unavailable.getClass().getSimpleName());
                }
            }
        }catch(RuntimeException unavailable){
            incomplete=true;
            log.warn("Stopped Native inventory unavailable for task {} ({})",r.c.taskId(),unavailable.getClass().getSimpleName());
        }
        // A final inventory can fail after the same run already published a stable preview.
        if(files.isEmpty() && !completedText){
            try{
                var scope=r.c.scope();
                if(permitsBasicReport(scope,r.c.taskId())){
                    for(var kind:List.of(UserAssetService.Kind.ARTIFACT,UserAssetService.Kind.CODE)){
                        evidence.assets.list(UserAssetService.Owner.of(scope),kind,r.c.taskId(),100).stream()
                            .filter(f->scope.runId().equals(f.runId()) && f.incrementalNativeArtifact()
                                && "AVAILABLE".equals(f.state()) && f.size()>0)
                            .limit(32-files.size()).forEach(f->files.add(f.id()));
                    }
                }
            }catch(RuntimeException unavailable){incomplete=true;}
        }
        tasks.recordNativePartialDelivery(r.c.scope(),r.c.taskId(),r.lease,proof,json.valueToTree(Map.of(
            "status",files.isEmpty()?(incomplete?"PARTIAL_ARCHIVE_FAILED":"NOT_ARCHIVED"):"PARTIALLY_ARCHIVED",
            "sessionId",session,"assetIds",files,"archiveIncomplete",incomplete)));
    }
    Map<String,Object> retryStoppedArchive(KernelDataScope scope,String task){
        if(!permitsBasicReport(scope,task))throw new SecurityException("Artifact archive recovery denied");
        var outcome=tasks.get(scope,task);
        if(!outcome.status().terminal()||outcome.status()==Status.COMPLETED
                ||!outcome.executionControl().executorStopped()||outcome.executionControl().reconciliationRequired())
            throw new IllegalStateException("Artifact archive recovery requires a verified stopped task");
        var contract=tasks.contract(scope,task);
        var binding=tasks.privateState(scope,task,BINDING);
        if(binding==null)throw new IllegalStateException("Original worker binding unavailable");
        String session=binding.path("sessionId").asText(),grant=binding.path("grant").asText();
        String proofRef=evidence.reference(contract,NativeS3ExecutionProofVerifier.STOP_TYPE,"recovery-stop-"+session);
        var proof=evidence.payload(contract,proofRef).orElseThrow(()->new IllegalStateException("Original execution fence unavailable"));
        String container=Objects.toString(proof.get("containerId"),"");
        if(!Boolean.TRUE.equals(proof.get("workerStopped"))||!task.equals(proof.get("taskId"))
                ||!session.equals(proof.get("sessionId"))||!container.matches("[a-f0-9]{64}"))
            throw new SecurityException("Artifact recovery stop proof differs");
        var node=settings.client(binding.path("nodeId").asText("default"));
        var inventory=node.partialArtifacts(grant,session);
        if(!session.equals(inventory.path("sessionId").asText())
                ||!container.equals(inventory.path("containerId").asText())||!inventory.path("artifacts").isArray()
                ||inventory.path("artifacts").size()>32)
            throw new SecurityException("Artifact recovery inventory differs");
        var observation=new SiloCodingWorkspaceService.StopObservation(container,true,"NATIVE_EXECUTOR_OBSERVATION");
        var recovered=new ArrayList<Map<String,Object>>();
        var deferred=new ArrayList<String>();
        var missing=new ArrayList<String>();
        long bytes=0;
        for(var item:inventory.path("artifacts")){
            var artifact=json.convertValue(item,SiloCodingWorkspaceService.Artifact.class);
            bytes=Math.addExact(bytes,artifact.size());
            if(artifact.size()<1||bytes>16*1024*1024)throw new SecurityException("Artifact recovery inventory exceeds bound");
            if(!permitsBasicReport(scope,task)||!binding.equals(tasks.privateState(scope,task,BINDING)))
                throw new SecurityException("Artifact recovery authorization changed");
            try{
                byte[] data=node.partialContent(grant,session,artifact.path());
                var file=workspace.archiveStoppedArtifact(scope,task,binding.path("transportEpoch").asText(),
                    session,artifact,data,observation);
                recovered.add(Map.of("id",file.id(),"path",artifact.path(),"sha256",file.sha256()));
            }catch(NativeS3NodeClient.NodeException unavailable){
                if(unavailable.status()==410)missing.add(artifact.path());
                else if(Set.of(408,429,500,502,503,504).contains(unavailable.status()))deferred.add(artifact.path());
                else throw unavailable;
            }catch(RuntimeException unavailable){
                boolean storageDeferred=unavailable instanceof org.springframework.web.server.ResponseStatusException storage
                    &&Set.of(503,507).contains(storage.getStatusCode().value());
                if(!storageDeferred&&!retryableDeliveryFailure(unavailable))throw unavailable;
                deferred.add(artifact.path());
            }
        }
        String status=!deferred.isEmpty()?"RETRY_PENDING":!missing.isEmpty()?"ORIGINAL_UNRECOVERABLE":
            recovered.isEmpty()?"NO_ELIGIBLE_ARTIFACTS":"ARCHIVED";
        var details=Map.<String,Object>of("taskId",task,"sessionId",session,"status",status,
            "artifacts",recovered,"pendingPaths",deferred,"unrecoverablePaths",missing);
        if(!recovered.isEmpty())evidence.register(contract,"NATIVE_STOPPED_ARTIFACT_REARCHIVE",
            evidence.hash(details),details,List.of(proofRef));
        return details;
    }

    private String startupFailure(Run r){
        var failure=state(r,STARTUP_FAILURE);
        return failure==null?null:failure.asText();
    }
    private static String modelAdmissionFailureSummary(JsonNode receipt) {
        return switch(receipt.path("code").asText()){
            case "OPENCODE_EMPTY_EXECUTION_LIMIT" -> "连续多轮执行仅返回空数组，未观察到新的资源调用，已停止本轮模型请求。请检查当前任务的资源授权和查询条件";
            case "BROKER_MODEL_PAYLOAD_TOO_LARGE" -> "模型请求超过网关大小限制（已接收 "+receipt.path("receivedBytes").asLong()
                +" 字节，上限 "+receipt.path("limitBytes").asLong()+" 字节），请求未发送给模型";
            case "RUNTIME_TOKEN_QUOTA_EXHAUSTED" -> "个人或角色 Token 额度不足（含待核对预留），模型请求未发出";
            case "RUNTIME_MODEL_AUTHORIZATION_REJECTED" -> "Runtime 模型调用授权被拒绝，模型请求未发出";
            case "RUNTIME_MODEL_AUTHORITY_UNAVAILABLE" -> "Runtime 模型授权服务暂不可用，模型请求未发出";
            default -> null;
        };
    }
    private static String modelFailureSummary(JsonNode receipt) {
        return switch(receipt.path("errorCode").asText("")){
            case "UPSTREAM_TIMEOUT", "GATEWAY_UPSTREAM_TIMEOUT", "GATEWAY_FIRST_PACKET_TIMEOUT" -> "模型上游连接或响应超时，分析未交付";
            case "RUNTIME_DEADLINE_EXCEEDED", "GATEWAY_RUNTIME_DEADLINE_EXCEEDED" -> "已到达 Runtime 请求截止时间，分析未交付";
            case "UPSTREAM_STREAM_ERROR", "GATEWAY_UPSTREAM_PROTOCOL_ERROR", "GATEWAY_UPSTREAM_ERROR_EVENT" -> "模型上游响应流异常，分析未交付";
            case "UPSTREAM_DNS_FAILURE" -> "模型上游地址解析失败，分析未交付";
            case "UPSTREAM_TLS_FAILURE" -> "模型上游 TLS 握手失败，分析未交付";
            default -> {
                int status=receipt.path("httpStatus").asInt(0);
                yield status>=400 ? "模型上游返回 HTTP "+status+"，分析未交付"
                    : status==0 ? "模型请求未收到上游 HTTP 响应，分析未交付"
                    : "模型上游响应未完整接收，分析未交付";
            }
        };
    }
    private JsonNode recoveryStop(Run r,JsonNode binding,String nodeId){
        assertCurrent(r);
        var remote=settings.recovery(nodeId).recoveryStop(binding.path("grant").asText(),binding.path("sessionId").asText());
        if(!binding.path("sessionId").equals(remote.path("sessionId"))
                ||!remote.path("stopProof").path("allocationFenced").asBoolean()||!workerStopped(remote))
            throw new IllegalStateException("NATIVE_RECOVERY_STOP_UNVERIFIED");
        return remote;
    }
    private void recordControlFailure(Run r,Exception failure){
        try{var data=Map.of("message","Native transport/stop reconciliation unavailable","exceptionType",failure.getClass().getSimpleName(),
            "reasonCode","STOP_RECONCILIATION_TIMEOUT".equals(failure.getMessage())?"STOP_RECONCILIATION_TIMEOUT":"NATIVE_CONTROL_UNAVAILABLE");var file=evidence.archive(r.c,"control-error","native-control-error.json",evidence.bytes(data));
            tasks.recordWorkerProgress(r.c.scope(),r.c.taskId(),r.lease,outcome(r).revision(),System.currentTimeMillis(),"SESSION_TIMING",null,evidence.hash(data),Map.of("normalizedType","ERROR_OCCURRED","summary","Native transport outcome unknown; stop must be reconciled","detailAssetId",file.id(),"source","JAVA_NATIVE_CONTROL"));
        }catch(RuntimeException ignored){/* Durable state stays nonterminal when stop is unknown. */}
    }
}
