package com.chatchat.api.runtime.coding.monitor;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.common.runtime.coding.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.kernel.KernelDataScope;
import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Rebuildable query projection of the existing Coding journal, in its database.
 * It cannot create, finish, cancel or resume a task. No prompts/code/log bodies
 * are copied into the list. Failures and backlogs never block an Agent call. */
@Service
@ConditionalOnProperty(prefix="chatchat.coding",name="enabled",havingValue="true")
public final class CodingMonitorProjection implements DurableCodingTaskService.ProjectionListener {
    private record Update(CodingTaskContract contract,CodingTaskOutcome outcome,List<CodingExecutionEvent> events){}
    private final JdbcTemplate jdbc;private final ObjectMapper json;private final JdbcRuntimeEvidenceStore source;
    private final ConcurrentLinkedQueue<Update> queue=new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued=new AtomicInteger();private volatile boolean lagging;
    private String backfillCursor="";private long backfillFinishedAt;
    public CodingMonitorProjection(JdbcTemplate jdbc,ObjectMapper json,DurableCodingTaskService tasks,JdbcRuntimeEvidenceStore source){
        this.jdbc=jdbc;this.json=json.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);this.source=source;tasks.setProjectionListener(this);
    }
    @PostConstruct void schema(){
        jdbc.execute("create table if not exists runtime_coding_task_view (id varchar(64) primary key,tenant_id varchar(128) not null,user_id varchar(128) not null,run_id varchar(256) not null,task_id varchar(256) not null,task_name varchar(256) not null,status varchar(32) not null,created_at bigint not null,updated_at bigint not null,revision bigint not null,summary_json text not null)");
        jdbc.execute("create index if not exists idx_coding_view_run on runtime_coding_task_view(tenant_id,user_id,run_id)");
        jdbc.execute("create index if not exists idx_coding_view_owner_time on runtime_coding_task_view(tenant_id,user_id,created_at,id)");
        jdbc.execute("alter table runtime_coding_task_view add column if not exists ended_at bigint");
        jdbc.execute("create index if not exists idx_coding_view_owner_end on runtime_coding_task_view(tenant_id,user_id,ended_at)");
        jdbc.execute("create table if not exists runtime_coding_event_view (view_id varchar(64) not null,sequence bigint not null,occurred_at bigint not null,native_type varchar(128),normalized_type varchar(64) not null,event_json text not null,primary key(view_id,sequence))");
    }
    @Override public void committed(CodingTaskContract contract,CodingTaskOutcome outcome,List<CodingExecutionEvent> events){
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()){
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){
                @Override public void afterCommit(){enqueue(contract,outcome,events);}
            });return;
        }
        enqueue(contract,outcome,events);
    }
    private void enqueue(CodingTaskContract contract,CodingTaskOutcome outcome,List<CodingExecutionEvent> events){
        if(queued.incrementAndGet()>1024){queued.decrementAndGet();lagging=true;return;}
        queue.add(new Update(contract,outcome,events));
    }
    @Scheduled(fixedDelay=500) public synchronized void flush(){
        int processed=0;Update update;
        while(processed++<128&&(update=queue.peek())!=null){
            try{write(update);queue.poll();queued.decrementAndGet();}
            catch(RuntimeException unavailable){lagging=true;return;}
        }
        if(queue.isEmpty())lagging=false;
    }
    /** Backfill/rebuild from existing owner journals, including after a missed
     * projection notification. This never starts or recovers an execution. */
    @Scheduled(fixedDelay=2000,initialDelay=2000) public synchronized void backfill(){
        if(backfillFinishedAt>0&&System.currentTimeMillis()-backfillFinishedAt<300000)return;
        var rows=jdbc.queryForList("select p.id,p.tenant_id,p.user_id,p.run_id from runtime_evidence_partition p join runtime_evidence_entry e on e.partition_id=p.id where p.id>? and e.entry_kind='EXEC_CHECKPOINT' and e.record_json like ? order by p.id limit 64",backfillCursor,"%\"key\":\"coding.tasks.v1\"%");
        for(var row:rows){
            try{
                var scope=new KernelDataScope(row.get("tenant_id").toString(),row.get("user_id").toString(),null,null,row.get("run_id").toString(),null,Map.of());
                var text=source.readExecutionCheckpoint(scope,DurableCodingTaskService.CHECKPOINT_KEY);
                if(text.isPresent())for(var task:json.readTree(text.get()).path("tasks")){
                    var contract=json.treeToValue(task.path("contract"),CodingTaskContract.class);
                    var outcome=json.treeToValue(task.path("outcome"),CodingTaskOutcome.class);
                    var events=new ArrayList<CodingExecutionEvent>();for(var event:task.path("events"))events.add(json.treeToValue(event,CodingExecutionEvent.class));
                    write(new Update(contract,outcome,events));
                }
                backfillCursor=row.get("id").toString();
            }catch(Exception unavailable){lagging=true;return;}
        }
        if(rows.size()<64){backfillCursor="";backfillFinishedAt=System.currentTimeMillis();}
    }
    private void write(Update update){
        var contract=update.contract();var outcome=update.outcome();var scope=contract.scope();String id=id(scope.tenantId(),scope.userId(),scope.runId(),contract.taskId());
        // Polling/backfill replays the whole journal. Duplicate-key exceptions are
        // logged by PostgreSQL even when Java catches them; never use them as the
        // normal replay path. Read once, retaining the source identity check.
        Map<Long,String> existing=new HashMap<>();
        jdbc.query("select sequence,event_json from runtime_coding_event_view where view_id=?",
            (org.springframework.jdbc.core.RowCallbackHandler) row -> existing.put(row.getLong("sequence"),row.getString("event_json")),id);
        for(var event:update.events()){
            var view=event(event);String encoded=encode(view);
            String known=existing.get(event.sequence());
            if(known!=null){
                if(!encoded.equals(known)){
                    var before=decode(known); var after=decode(encoded);
                    // Upgrade only the obsolete terminal label, never the source status or identity.
                    if("TASK_FAILED".equals(before.get("type")) && "PARTIAL".equals(before.get("status"))
                            && "TASK_FINISHED".equals(before.get("nativeEventType")) && "TASK_PARTIAL".equals(after.get("type")))
                        before.put("type","TASK_PARTIAL");
                    if(!after.entrySet().containsAll(before.entrySet()))
                        throw new IllegalStateException("Monitor event source identity conflict");
                    jdbc.update("update runtime_coding_event_view set event_json=?,normalized_type=? where view_id=? and sequence=? and event_json=?",
                        encoded,view.get("type"),id,event.sequence(),known);
                    existing.put(event.sequence(),encoded);
                }
                continue;
            }
            try{jdbc.update("insert into runtime_coding_event_view(view_id,sequence,occurred_at,native_type,normalized_type,event_json) values(?,?,?,?,?,?)",
                id,event.sequence(),event.occurredAt().toEpochMilli(),view.get("nativeEventType"),view.get("type"),encoded);}
            catch(org.springframework.dao.DuplicateKeyException duplicate){
                String prior=jdbc.queryForObject("select event_json from runtime_coding_event_view where view_id=? and sequence=?",String.class,id,event.sequence());
                if(!encoded.equals(prior))throw new IllegalStateException("Monitor event source identity conflict");
            }
            existing.put(event.sequence(),encoded);
        }
        Object original=contract.runtimeContext().get("nativeUserObjective");
        String objective=original instanceof String text&&!text.isBlank()?text:contract.objective().instruction();
        String name=AgentWorkbenchView.visibleText(objective).strip().split("\\R",2)[0];if(name.length()>256)name=name.substring(0,256);
        var summary=new LinkedHashMap<String,Object>();summary.put("taskId",contract.taskId());summary.put("runId",scope.runId());summary.put("name",name);
        summary.put("status",outcome.status());summary.put("createdAt",outcome.createdAt());summary.put("startedAt",outcome.startedAt());summary.put("updatedAt",outcome.updatedAt());summary.put("endedAt",outcome.endedAt());
        summary.put("canStop",!outcome.status().terminal());
        summary.put("stopPending",!outcome.status().terminal()&&(outcome.cancellationRequested()||outcome.executionControl().stopReason()!=null));
        summary.put("modelRequests",outcome.usage().consumed().modelCalls());summary.put("tokens",outcome.usage().meteringComplete()?outcome.usage().consumed().modelTokens():null);
        summary.put("confirmedTokenLowerBound",outcome.usage().consumed().modelTokens());
        var providerRows=jdbc.queryForList("select event_json from runtime_coding_event_view where view_id=? and normalized_type='MODEL_REQUEST_COMPLETED'",id);
        if(!providerRows.isEmpty()){
            long tokens=0;boolean complete=providerRows.size()==outcome.usage().consumed().modelCalls();
            for(var row:providerRows){Object raw=decode(row.get("event_json")).get("usage");
                if(raw instanceof Map<?,?> usage&&usage.get("inputTokens") instanceof Number input&&usage.get("outputTokens") instanceof Number output)tokens=Math.addExact(tokens,Math.addExact(input.longValue(),output.longValue()));
                else complete=false;
            }
            summary.put("tokens",complete?tokens:null);summary.put("confirmedTokenLowerBound",tokens);
        }
        summary.put("validationStatus",outcome.validationStatus());summary.put("lastSequence",outcome.lastEventSequence());summary.put("sourceRevision",outcome.revision());
        if(com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService.textDelivery(contract))summary.put("deliveryMode","TEXT");
        summary.put("inputSnapshotRef",outcome.inputSnapshotRef());summary.put("resultDatasetRef",outcome.resultDatasetRef());
        var observedEvents=existing.values().stream().map(this::decode).toList();
        summary.put("observed",CodingMonitorMetrics.observed(observedEvents));
        if(CodingEngineType.fromContext(contract.runtimeContext())==CodingEngineType.OPENCODE)
            summary.put("nativeExecutionStatus",nativeExecutionStatus(observedEvents));
        if(outcome.startedAt()!=null&&outcome.endedAt()!=null&&!outcome.endedAt().isBefore(outcome.startedAt()))
            summary.put("durationMs",outcome.endedAt().toEpochMilli()-outcome.startedAt().toEpochMilli());
        summary.put("source","DURABLE_CODING_JOURNAL");summary.put("lastError",outcome.reasonCode());
        summary.put("engineType",CodingEngineType.fromContext(contract.runtimeContext()).name());
        if(outcome.status()==CodingTaskOutcome.Status.FAILED||outcome.status()==CodingTaskOutcome.Status.BUDGET_EXCEEDED
                ||outcome.status()==CodingTaskOutcome.Status.PARTIAL)
            summary.put("failureSummary",AgentWorkbenchView.visibleText(outcome.summary()));
        var latest=jdbc.queryForList("select event_json from runtime_coding_event_view where view_id=? order by sequence desc limit 1",id);
        var latestEvent=latest.isEmpty()?Map.<String,Object>of():decode(latest.get(0).get("event_json"));
        summary.put("currentAction",latestEvent.getOrDefault("summary",outcome.summary()));
        if(!outcome.status().terminal()&&!Boolean.TRUE.equals(summary.get("stopPending"))&&latestEvent.containsKey("modelRecoveryState"))
            summary.put("modelRecoveryState",latestEvent.get("modelRecoveryState"));
        Long ended=outcome.endedAt()==null?null:outcome.endedAt().toEpochMilli();
        int changed=jdbc.update("update runtime_coding_task_view set task_name=?,status=?,updated_at=?,revision=?,summary_json=?,ended_at=? where id=? and revision<=?",
            name,outcome.status().name(),outcome.updatedAt().toEpochMilli(),outcome.revision(),encode(summary),ended,id,outcome.revision());
        if(changed==0&&jdbc.queryForObject("select count(*) from runtime_coding_task_view where id=?",Integer.class,id)==0)
            try{jdbc.update("insert into runtime_coding_task_view(id,tenant_id,user_id,run_id,task_id,task_name,status,created_at,updated_at,revision,summary_json,ended_at) values(?,?,?,?,?,?,?,?,?,?,?,?)",
                id,scope.tenantId(),scope.userId(),scope.runId(),contract.taskId(),name,outcome.status().name(),outcome.createdAt().toEpochMilli(),outcome.updatedAt().toEpochMilli(),outcome.revision(),encode(summary),ended);}
            catch(org.springframework.dao.DuplicateKeyException concurrent){/* A newer journal projection won. */}
    }
    /** Only tenant-scoped identifiers and display fields, never the full execution payload. */
    public List<Map<String,Object>> workerCandidates(String tenant,boolean finished){
        String filter=finished?"ended_at is not null order by ended_at desc limit 10":
            "ended_at is null order by updated_at desc limit 501";
        return jdbc.queryForList("select user_id,run_id,task_id,task_name,status,created_at,ended_at "+
            "from runtime_coding_task_view where tenant_id=? and task_id like 'temporal-native-%' and "+filter,tenant);
    }

    public Map<String,Object> list(String tenant,String user,String username,String query,String status,long from,long to,int page,int size){
        return list(tenant,user,username,query,status,from,to,page,size,"","","","",row->Map.of());
    }
    public Map<String,Object> list(String tenant,String user,String username,String query,String status,long from,long to,int page,int size,
            String metric,String model,String runtime,String skill,Function<Map<String,Object>,Map<String,Object>> assess){
        return list(tenant,user,username,query,status,from,to,page,size,metric,model,runtime,skill,"",assess);
    }
    public Map<String,Object> list(String tenant,String user,String username,String query,String status,long from,long to,int page,int size,
            String metric,String model,String runtime,String skill,String studio,Function<Map<String,Object>,Map<String,Object>> assess){
        return list(tenant,user,username,query,status,from,to,page,size,metric,model,runtime,skill,studio,false,assess);
    }
    public Map<String,Object> list(String tenant,String user,String username,String query,String status,long from,long to,int page,int size,
            String metric,String model,String runtime,String skill,String studio,boolean tenantWide,Function<Map<String,Object>,Map<String,Object>> assess){
        size=Math.max(1,Math.min(size,100));page=Math.max(0,page);
        String timeColumn=Set.of("finished","duration").contains(metric)?"ended_at":"created_at";
        String where=" where tenant_id=? and (?=1 or user_id=?) and (lower(task_name) like ? or lower(run_id) like ? or lower(task_id) like ?) and (?='' or status=?) and "+timeColumn+">=? and "+timeColumn+"<=?";
        // Studio owns these run namespaces across legacy and OpenCode task IDs.
        where+=switch(studio){
            case "" -> CODING_ONLY;
            case "text" -> OUTSIDE_STUDIO + " and " + TEXT_MODE;
            case "sql" -> " and " + SQL_STUDIO;
            case "python" -> " and " + PYTHON_STUDIO;
            default -> throw new IllegalArgumentException("Unknown Studio");
        };
        String filter=Objects.toString(status,"");
        if("ACTIVE".equals(filter)){
            filter="RUNNING";
            where+=" and summary_json not like '%\"stopPending\":true%'";
        }else if("STOPPING".equals(filter)){
            filter="";
            where+=" and status in ('CREATED','RUNNING') and summary_json like '%\"stopPending\":true%'";
        }
        String term="%"+Objects.toString(query,"").toLowerCase(Locale.ROOT)+"%";
        Object[] args={tenant,tenantWide&&(studio.isEmpty()||"text".equals(studio))?1:0,user,term,term,term,filter,filter,from,to};
        if(!metric.isBlank()||!model.isBlank()||!runtime.isBlank()||!skill.isBlank()){
            var items=new ArrayList<Map<String,Object>>();
            long[] total={0};
            int pageSize=size, offset=Math.multiplyExact(page,size);
            jdbc.query("select summary_json,user_id from runtime_coding_task_view"+where+" order by created_at desc,id",
                (org.springframework.jdbc.core.RowCallbackHandler) raw->{
                    var row=decode(raw.getString(1));var judgment=assess.apply(row);
                    if(matches(row,judgment,metric,model,runtime,skill)){
                        long position=total[0]++;
                        if(position>=offset&&items.size()<pageSize)items.add(listItem(row,raw.getString(2),user,username,judgment));
                    }
                },args);
            if(studio.isEmpty())attachRuns(tenant,items,false);
            return Map.of("studio",studio,"items",items,"total",total[0],"page",page,"size",size,"projectionLagging",lagging);
        }
        var parameters=new ArrayList<>(Arrays.asList(args));parameters.add(size);parameters.add(Math.multiplyExact(page,size));
        var items = jdbc.queryForList("select summary_json,user_id from runtime_coding_task_view"+where+
            " order by created_at desc,id limit ? offset ?",parameters.toArray()).stream().map(row -> {
                var item=decode(row.get("summary_json"));
                return listItem(item,row.get("user_id").toString(),user,username,assess.apply(item));
            }).toList();
        if(studio.isEmpty())attachRuns(tenant,items,false);
        return Map.of("studio",studio,"items",items,"total",jdbc.queryForObject("select count(*) from runtime_coding_task_view"+where,Long.class,args),"page",page,"size",size,"projectionLagging",lagging);
    }
    private static Map<String,Object> listItem(Map<String,Object> row,String user,String viewer,String username,Map<String,Object> assessment){
        if(!user.equals(viewer))return observerSummary(row,user);
        var item=new LinkedHashMap<>(row);
        item.remove("inputSnapshotRef");item.remove("resultDatasetRef");
        item.put("submitterUserId",user);
        item.put("independentVerdict",assessment.get("verdict"));
        if(username!=null&&!username.isBlank())item.put("submitterUsername",username);
        return item;
    }
    // An administrator can observe execution without acquiring the owner's task capabilities.
    private static Map<String,Object> observerSummary(Map<String,Object> row,String owner){
        var item=new LinkedHashMap<>(row);
        item.keySet().retainAll(Set.of("name","runId","taskId","status","modelRequests","tokens","confirmedTokenLowerBound",
            "createdAt","startedAt","endedAt","updatedAt","durationMs","engineType","nativeExecutionStatus","stopPending","deliveryMode","lastSequence"));
        var observed=CodingMonitorMetrics.map(row.get("observed"));
        var counts=new LinkedHashMap<String,Object>();
        for(String key:List.of("models","toolCalls","pythonExecutions"))
            if(observed.containsKey(key))counts.put(key,observed.get(key));
        item.put("observed",counts);
        item.put("submitterUserId",owner);
        if("TEXT".equals(row.get("deliveryMode")))item.put("name","Agent 文本回合");
        item.put("readOnly",true);
        item.put("canStop",false);
        return item;
    }
    public Optional<Map<String,Object>> observation(String tenant,String viewer,boolean tenantWide,String run,String task,long after){
        var rows=jdbc.queryForList("select run_id,user_id,summary_json from runtime_coding_task_view "+
            "where tenant_id=? and (?=1 or user_id=?) and task_id=? and (?='' or run_id=?) limit 2",
            tenant,tenantWide?1:0,viewer,task,run,run);
        if(rows.size()!=1)return Optional.empty();
        var row=rows.get(0);
        String owner=row.get("user_id").toString(),runId=row.get("run_id").toString();
        if(owner.equals(viewer))return Optional.of(Map.of("own",true,"runId",runId));
        var timeline=events(tenant,owner,runId,task,after,100).stream().map(event->{
            var safe=new LinkedHashMap<>(event);
            safe.keySet().retainAll(Set.of("sequence","occurredAt","nativeEventType","type","tool","status","durationMs","exitCode"));
            return safe;
        }).toList();
        var summary=observerSummary(decode(row.get("summary_json")),owner);
        attachRuns(tenant,List.of(summary),true);
        return Optional.of(Map.of("summary",summary,"events",timeline));
    }
    // The keys are obtained only from an authorized page or an owner-checked contract.
    private static final List<String> INPUT_METRICS = List.of("arrowInputs","compatInputs","excelStreams",
        "textStreams","parquetScans","cachedInputs");

    private static final String SQL_STUDIO = "run_id like 'sql-generation-%'";
    private static final String PYTHON_STUDIO = "(run_id like 'python-studio-%' or run_id like 'python-reuse-%' or run_id like 'python-context-%')";
    private static final String OUTSIDE_STUDIO = " and not (" + SQL_STUDIO + " or " + PYTHON_STUDIO + ")";
    // summary_json is written by the compact projection serializer, including for historical turns.
    private static final String TEXT_MODE = "summary_json like '%\"deliveryMode\":\"TEXT\"%'";
    private static final String CODING_ONLY = OUTSIDE_STUDIO + " and not (" + TEXT_MODE + ")";

    private record RunKey(String owner,String run){}
    private static RunKey runKey(Map<String,Object> item){
        return new RunKey((String)item.get("submitterUserId"),(String)item.get("runId"));
    }
    public Object runMetrics(KernelDataScope scope){
        var item=new HashMap<String,Object>();
        item.put("submitterUserId",scope.userId());
        item.put("runId",scope.runId());
        attachRuns(scope.tenantId(),List.of(item),true);
        return item.get("runMetrics");
    }
    private void attachRuns(String tenant,List<Map<String,Object>> items,boolean details){
        var keys=items.stream().map(CodingMonitorProjection::runKey)
            .filter(k->k.owner()!=null&&k.run()!=null&&!k.run().isBlank()).distinct().toList();
        if(keys.isEmpty())return;
        var args=new ArrayList<Object>();
        args.add(tenant);
        for(var k:keys){args.add(k.owner());args.add(k.run());}
        String where=String.join(" or ",Collections.nCopies(keys.size(),"(user_id=? and run_id=?)"));
        var groups=new HashMap<RunKey,List<Map<String,Object>>>();
        jdbc.query("select id,user_id,run_id,task_id,created_at,ended_at,summary_json from runtime_coding_task_view "+
            "where tenant_id=? and ("+where+") order by created_at,id",(org.springframework.jdbc.core.RowCallbackHandler) rs->{
                var key=new RunKey(rs.getString("user_id"),rs.getString("run_id"));
                var row=decode(rs.getString("summary_json"));
                var turn=new LinkedHashMap<String,Object>();
                for(String k:List.of("modelRequests","tokens","confirmedTokenLowerBound","deliveryMode","durationMs","status"))
                    if(row.get(k)!=null)turn.put(k,row.get(k));
                turn.put("taskId",rs.getString("task_id"));
                turn.put("viewId",rs.getString("id"));
                turn.put("created",rs.getLong("created_at"));
                long end=rs.getLong("ended_at");
                if(!rs.wasNull())turn.put("ended",end);
                groups.computeIfAbsent(key,k->new ArrayList<>()).add(turn);
            },args.toArray());
        var results=new HashMap<RunKey,Map<String,Object>>();
        groups.forEach((key,turns)->{
            var result=new LinkedHashMap<String,Object>();
            long requests=0,tokens=0,end=0;
            boolean complete=true,finished=true;
            for(var turn:turns){
                requests+=CodingMonitorMetrics.number(turn.get("modelRequests"));
                tokens+=CodingMonitorMetrics.number(turn.getOrDefault("tokens",turn.get("confirmedTokenLowerBound")));
                complete&=turn.containsKey("tokens");
                finished&=turn.containsKey("ended");
                end=Math.max(end,CodingMonitorMetrics.number(turn.get("ended")));
            }
            result.put("requests",requests);
            result.put("tokens",tokens);
            result.put("complete",complete);
            result.put("count",turns.size());
            result.put("start",turns.get(0).get("created"));
            if(finished)result.put("end",end);
            if(details){
                result.put("tools",toolBreakdown(turns));
                turns.forEach(t->t.remove("viewId"));
                result.put("turns",turns);
            }
            results.put(key,result);
        });
        for(var item:items){
            var metrics=results.get(runKey(item));
            if(metrics!=null)item.put("runMetrics",metrics);
        }
    }
    private Map<String,Long> toolBreakdown(List<Map<String,Object>> turns){
        var counts=new TreeMap<String,Long>();
        var calls=new HashSet<List<String>>();
        var reads=new HashSet<String>();
        var analysis=new AnalysisUsage(counts);
        var cycles=new CycleUsage();
        var ids=turns.stream().map(t->t.get("viewId")).toArray();
        String params=String.join(",",Collections.nCopies(ids.length,"?"));
        jdbc.query("select view_id,sequence,native_type,event_json from runtime_coding_event_view where view_id in ("+params+
            ") and native_type in ('tool.started','tool.completed','tool.failed','model.request.completed') order by view_id,sequence",
            (org.springframework.jdbc.core.RowCallbackHandler) rs->{
                var event=decode(rs.getString("event_json"));
                if ("model.request.completed".equals(rs.getString("native_type"))) {
                    cycles.observe(rs.getString("view_id"),"model.request.completed",event);
                    if(event.get("usage") instanceof Map<?,?> u && u.get("inputTokens") instanceof Number input){
                        counts.merge("inputTokens",input.longValue(),Long::sum);
                        counts.merge("inputReceipts",1L,Long::sum);
                    }
                    if(event.get("usage") instanceof Map<?,?> u && u.get("outputTokens") instanceof Number output){
                        counts.merge("outputTokens",output.longValue(),Long::sum);
                        counts.merge("outputReceipts",1L,Long::sum);
                    }
                    for(String key:List.of("analysisRunGuide","frontendReport")){
                        if(event.get(key+"Visible") instanceof Boolean visible){
                            counts.merge(key+"Observed",1L,Long::sum);
                            if(visible) counts.merge(key+"Visible",1L,Long::sum);
                        }
                    }
                    for(String key:List.of("businessSkillsStaged","analysisConfigsStaged","mcpSkillReads"))
                        if(event.get(key) instanceof Number count) counts.merge(key,count.longValue(),Long::max);
                    if(event.get("reportOutputMode") instanceof String mode && !mode.equals("HTML_JS"))
                        counts.merge("nonInteractiveRequests",1L,Long::sum);
                    if (event.get("analysisQueryVisible") instanceof Boolean visible) {
                        counts.merge("queryObserved", 1L, Long::sum);
                        if (visible) counts.merge("queryVisible", 1L, Long::sum);
                    }
                    return;
                }
                if ("tool.started".equals(rs.getString("native_type"))) {
                    cycles.observe(rs.getString("view_id"),"tool.started",event);
                    analysis.observe(rs.getString("view_id"),rs.getLong("sequence"),"tool.started",event);
                    return;
                }
                String call=CodingMonitorMetrics.string(event.get("toolCallId"));
                if(!calls.add(List.of(rs.getString("view_id"),CodingMonitorMetrics.string(event.get("sessionId")),
                    call.isBlank()?"#"+rs.getLong("sequence"):call)))return;
                String tool=CodingMonitorMetrics.string(event.get("tool"));
                cycles.observe(rs.getString("view_id"),rs.getString("native_type"),event);
                analysis.observe(rs.getString("view_id"),rs.getLong("sequence"),rs.getString("native_type"),event);
                if ("tool.completed".equals(rs.getString("native_type"))) {
                    switch(tool){
                        case "skill" -> counts.merge("skillLoaded",1L,Long::sum);
                        case "runtime_python_analysis_run_guide" -> counts.merge("analysisRunGuideUsed",1L,Long::sum);
                        case "runtime_python_frontend_generate_report" -> counts.merge("frontendReportUsed",1L,Long::sum);
                    }
                }
                if ("runtime_python_analysis_query".equals(tool)) {
                    counts.merge("queryCalls", 1L, Long::sum);
                    if ("tool.failed".equals(rs.getString("native_type")))
                        counts.merge("queryErrors", 1L, Long::sum);
                }
                if(Set.of("runtime_python_analysis_query","runtime_python_analysis_explore").contains(tool)
                        && "tool.completed".equals(rs.getString("native_type"))){
                    String metric=switch(CodingMonitorMetrics.string(event.get("sqlComputation"))){
                        case "computed" -> "sqlComputed";
                        case "reused" -> "sqlReused";
                        default -> "sqlUnknown";
                    };
                    counts.merge(metric,1L,Long::sum);
                    if ("sqlComputed".equals(metric)) for (String key : INPUT_METRICS) {
                        if (event.get(key) instanceof Number n && n.longValue()>0 && n.longValue()<=64)
                            counts.merge(key,n.longValue(),Long::sum);
                    }
                }
                String category=AgentWorkbenchView.FILE_TOOLS.contains(tool) ? "runtime_python_files" : switch(tool){
                    case "runtime_python_analysis_query","runtime_python_analysis_explore","runtime_python_analysis_profile",
                         "runtime_python_analysis_catalog","runtime_python_analysis_discover" -> "runtime_python_files";
                    case "runtime_python_execute","glob","read","write","shell","edit","apply_patch" -> tool;
                    default -> "other";
                };
                counts.merge(category,1L,Long::sum);
                if("tool.failed".equals(rs.getString("native_type"))){
                    counts.merge("failed",1L,Long::sum);
                }else if("read".equals(tool)){
                    String digest=CodingMonitorMetrics.string(event.get("resultSha256"));
                    if(!digest.isBlank()){
                        counts.merge("hashedReads",1L,Long::sum);
                        if(!reads.add(digest))counts.merge("repeatOutput",1L,Long::sum);
                    }
                }
            },ids);
        cycles.addTo(counts);
        return counts;
    }
    private static boolean matches(Map<String,Object> row,Map<String,Object> assessment,String metric,
            String model,String runtime,String skill){
        var observed=CodingMonitorMetrics.map(row.get("observed"));
        if(!dimension(observed.get("models"),model)||!dimension(observed.get("runtimeVersions"),runtime)
            ||!dimension(observed.get("skillVersions"),skill))return false;
        var usage=usage(observed,model);
        return switch(metric){
            case "finished"->CodingTaskOutcome.Status.valueOf(row.get("status").toString()).terminal();
            case "requests"->CodingMonitorMetrics.number(usage.get("gatewayRequests"))>0;
            case "tokens"->CodingMonitorMetrics.number(usage.get("meteredRequests"))>0;
            case "duration"->row.containsKey("durationMs");
            case "tools"->observed.containsKey("toolRate");
            case "repair"->assessment.containsKey("repair");
            case "assessed"->assessment.containsKey("verdict");
            default->true;
        };
    }
    private static boolean dimension(Object values,String wanted){
        return wanted.isBlank()||values instanceof Collection<?> options&&options.contains(wanted);
    }
    private static Map<?,?> usage(Map<?,?> observed,String model){
        return model.isBlank()?observed:CodingMonitorMetrics.map(CodingMonitorMetrics.map(observed.get("modelUsage")).get(model));
    }
    public Map<String,Object> overview(String tenant,String user,long from,long to,String model,String runtime,String skill,
            Function<Map<String,Object>,Map<String,Object>> assess){
        return overview(tenant,user,from,to,model,runtime,skill,false,assess);
    }
    public Map<String,Object> overview(String tenant,String user,long from,long to,String model,String runtime,String skill,
            boolean tenantWide,Function<Map<String,Object>,Map<String,Object>> assess){
        var counts=new long[13];var independent=new long[4];
        var models=new TreeSet<String>();var runtimes=new TreeSet<String>();var skills=new TreeSet<String>();
        jdbc.query("select created_at,ended_at,summary_json from runtime_coding_task_view where tenant_id=? and (?=1 or user_id=?) "+
                "and ((created_at between ? and ?) or (ended_at between ? and ?) or status='RUNNING')" + CODING_ONLY,
            (org.springframework.jdbc.core.RowCallbackHandler) raw->{
                var row=decode(raw.getString("summary_json"));var observed=CodingMonitorMetrics.map(row.get("observed"));
                collect(models,observed.get("models"));collect(runtimes,observed.get("runtimeVersions"));
                collect(skills,observed.get("skillVersions"));
                if(!matches(row,Map.of(),"",model,runtime,skill))return;
                counts[12]++;
                String status=row.get("status").toString();
                if("RUNNING".equals(status)&&!Boolean.TRUE.equals(row.get("stopPending")))counts[0]++;
                long ended=raw.getLong("ended_at");
                if(!raw.wasNull()&&ended>=from&&ended<=to){
                    if(CodingTaskOutcome.Status.valueOf(status).terminal()){
                        counts[1]++;if("COMPLETED".equals(status))counts[2]++;
                    }
                    if(row.get("durationMs") instanceof Number elapsed){counts[6]+=elapsed.longValue();counts[7]++;}
                }
                long created=raw.getLong("created_at");
                if(created<from||created>to)return;
                var usage=usage(observed,model);
                counts[3]+=CodingMonitorMetrics.number(usage.get("gatewayRequests"));
                counts[4]+=CodingMonitorMetrics.number(usage.get("providerTokens"));
                counts[5]+=CodingMonitorMetrics.number(usage.get("meteredRequests"));
                var rate=CodingMonitorMetrics.map(observed.get("toolRate"));
                counts[8]+=CodingMonitorMetrics.number(rate.get("numerator"));
                counts[9]+=CodingMonitorMetrics.number(rate.get("denominator"));
                var judgment=assess.apply(row);
                if(judgment.containsKey("verdict")){counts[10]++;if("PASSED".equals(judgment.get("verdict")))counts[11]++;}
                for(int i=0;i<2;i++){
                    var evaluated=CodingMonitorMetrics.map(judgment.get(i==0?"repair":"evidenceUse"));
                    independent[i*2]+=CodingMonitorMetrics.number(evaluated.get("numerator"));
                    independent[i*2+1]+=CodingMonitorMetrics.number(evaluated.get("denominator"));
                }
            },tenant,tenantWide?1:0,user,from,to,from,to);
        var view=new LinkedHashMap<String,Object>();
        view.put("running",counts[12]==0?null:counts[0]);view.put("completion",CodingMonitorMetrics.rate(counts[2],counts[1]));
        view.put("requests",counts[3]==0?null:counts[3]);view.put("tokens",counts[5]==0?null:counts[4]);view.put("meteredRequests",counts[5]);
        view.put("averageDurationMs",counts[7]==0?null:counts[6]/counts[7]);view.put("durationSamples",counts[7]);
        view.put("tools",CodingMonitorMetrics.rate(counts[8],counts[9]));view.put("business",CodingMonitorMetrics.rate(counts[11],counts[10]));
        view.put("repair",CodingMonitorMetrics.rate(independent[0],independent[1]));
        view.put("evidenceUse",CodingMonitorMetrics.rate(independent[2],independent[3]));
        view.put("models",models);view.put("runtimeVersions",runtimes);view.put("skillVersions",skills);
        view.put("projectionLagging",lagging);
        return view;
    }
    private static void collect(Set<String> destination,Object source){
        if(source instanceof Collection<?> values)for(Object value:values)
            if(value instanceof String text)destination.add(text);
    }
    public List<Map<String,Object>> events(String tenant,String user,String run,String task,long after,int limit){
        return jdbc.queryForList("select event_json from runtime_coding_event_view where view_id=? and sequence>? order by sequence limit ?",id(tenant,user,run,task),after,Math.max(1,Math.min(limit,256))).stream().map(row->decode(row.get("event_json"))).toList();
    }
    public List<Map<String,Object>> eventsBefore(String tenant,String user,String run,String task,long before,int limit){
        var rows=new ArrayList<>(jdbc.queryForList("select event_json from runtime_coding_event_view where view_id=? and sequence<? order by sequence desc limit ?",
            id(tenant,user,run,task),before,Math.max(1,Math.min(limit,256))).stream().map(row->decode(row.get("event_json"))).toList());
        Collections.reverse(rows);return rows;
    }
    public List<Map<String,Object>> recentClineErrors(KernelDataScope scope,String task){
        return jdbc.queryForList("select event_json from runtime_coding_event_view where view_id=? and native_type=? order by sequence desc limit 8",
            id(scope.tenantId(),scope.userId(),scope.runId(),task),"model.error").stream().map(row->decode(row.get("event_json"))).toList();
    }
    public Map<?,?> observed(KernelDataScope scope,String task){
        var rows=jdbc.queryForList("select summary_json from runtime_coding_task_view where id=?",
            id(scope.tenantId(),scope.userId(),scope.runId(),task));
        return rows.isEmpty()?Map.of():CodingMonitorMetrics.map(decode(rows.get(0).get("summary_json")).get("observed"));
    }
    // Task lifecycle, delivery checks and individual tool errors are not engine verdicts.
    static String nativeExecutionStatus(List<Map<String,Object>> events){
        long last=-1;
        String status="UNCONFIRMED";
        for(var row:events){
            if(!(row.get("sequence") instanceof Number sequence)||sequence.longValue()<=last)continue;
            String value=switch(String.valueOf(row.get("nativeEventType"))){
                case "turn.completed" -> "COMPLETED";
                case "task.failed" -> "FAILED";
                case "task.accepted" -> "UNCONFIRMED";
                default -> null;
            };
            if(value!=null){last=sequence.longValue();status=value;}
        }
        return status;
    }

    public static Map<String,Object> event(CodingExecutionEvent event){
        var payload=event.payload();var result=new LinkedHashMap<String,Object>();
        if (payload.get("requestContext") instanceof Map<?,?> context) {
            for (String key : List.of("analysisGuideCount", "analysisGuideChars", "analysisCoreCount", "analysisCommandCount"))
                if (context.get(key) instanceof Number count) result.put(key, count.longValue());
            if (context.get("analysisGuideSha256") instanceof String hash && hash.matches("[a-f0-9]{64}"))
                result.put("analysisGuideSha256", hash);
            for(String key:List.of("analysisQueryVisible","analysisRunGuideVisible","frontendReportVisible"))
                if(context.get(key) instanceof Boolean visible) result.put(key,visible);
            for(String key:List.of("businessSkillsStaged","analysisConfigsStaged","mcpSkillReads"))
                if(context.get(key) instanceof Number count) result.put(key,count.longValue());
            if(context.get("reportOutputMode") instanceof String mode) result.put("reportOutputMode",mode);
        }
        result.put("eventId",event.eventId());result.put("sequence",event.sequence());result.put("occurredAt",event.occurredAt());result.put("taskId",event.taskId());result.put("runId",event.scope().runId());
        result.put("nativeEventType",payload.getOrDefault("nativeEventType",event.type().name()));
        result.put("nativeEventId",payload.get("nativeEventId"));result.put("sessionId",payload.get("sessionId"));result.put("toolCallId",payload.get("toolCallId"));
        if(payload.get("nativeOccurredAt") instanceof String time)result.put("nativeOccurredAt",time);
        if(payload.get("phase") instanceof String phase)result.put("phase",phase);
        if(payload.get("failureEvidenceSha256") instanceof String digest && digest.matches("[a-f0-9]{64}"))
            result.put("failureEvidenceSha256",digest);
        if(payload.get("executionState") instanceof String execution && Set.of("BUDGET_EXHAUSTED","UNKNOWN","NOT_EXECUTED","SKIPPED","FAILED","SUCCEEDED","UNVERIFIED").contains(execution))
            result.put("executionState",execution);
        if(payload.get("receiptState") instanceof String receipt && Set.of("ERROR","RECEIVED").contains(receipt))
            result.put("receiptState",receipt);
        if(payload.get("todoCallId") instanceof String todo && todo.matches("[A-Za-z0-9_.:-]{1,160}")){
            result.put("todoCallId",todo);
            if(payload.get("activeItems") instanceof List<?> items)
                result.put("activeItems",items.stream().filter(Number.class::isInstance).limit(64).toList());
        }
        if(payload.get("analysisItemStatus") instanceof String state && Set.of("COMPLETED","BLOCKED","SKIPPED","FAILED").contains(state)
                && payload.get("analysisItemReason") instanceof String reason && Set.of("UNCHANGED_RESULT","UNCHANGED_SQL_ERROR","NO_NEW_EVIDENCE","ITEM_NOTE").contains(reason)) {
            result.put("analysisItemStatus",state);
            result.put("analysisItemReason",reason);
        }
        if(payload.get("sqlComputation") instanceof String mode && Set.of("computed","reused").contains(mode))
            result.put("sqlComputation",mode);
        for (String key : INPUT_METRICS)
            if(payload.get(key) instanceof Number n && n.longValue()>0 && n.longValue()<=64)
                result.put(key,n.longValue());
        if(payload.get("resultBytes") instanceof Number size)result.put("resultBytes",size);
        if(payload.get("docLookup") instanceof String lookup && Set.of("hit","miss","unknown").contains(lookup))
            result.put("docLookup",lookup);
        for(String key:List.of("retryTarget","failureDigest","argumentSha256"))
            if(payload.get(key) instanceof String hash && hash.matches("[a-f0-9]{64}"))result.put(key,hash);
        if(payload.get("resultSha256") instanceof String sha256&&sha256.matches("[a-f0-9]{64}"))
            result.put("resultSha256",sha256);
        result.put("type",payload.getOrDefault("normalizedType",switch(event.type()){
            case TASK_STARTED->"TASK_STARTED";case EXECUTION_STARTED->event.operationId()!=null&&event.operationId().startsWith("model-")?"OBSERVATION":"COMMAND_STARTED";case EXECUTION_FINISHED->event.operationId()!=null&&event.operationId().startsWith("model-")?"OBSERVATION":"COMMAND_COMPLETED";
            case CODE_COMMITTED->"FILE_CHANGED";case VALIDATION_RECORDED->"DELIVERY_VALIDATED";
            case TASK_FINISHED->switch(event.status()){
                case COMPLETED -> "TASK_COMPLETED";
                case PARTIAL -> "TASK_PARTIAL";
                case CANCELLED -> "TASK_CANCELLED";
                case FAILED, BUDGET_EXCEEDED -> "TASK_FAILED";
                default -> "OBSERVATION";
            };
            default->"OBSERVATION";}));
        result.put("status",event.status());result.put("summary",Objects.toString(payload.getOrDefault("summary",event.summary()),""));result.put("evidenceRefs",event.evidenceRefs());
        if (Set.of("WAITING_MODEL","RECOVERING_MODEL").contains(String.valueOf(payload.get("stage"))))
            result.put("modelRecoveryState",payload.get("stage"));
        if("native.node.validation".equals(payload.get("nativeEventType")))
            for(String field:List.of("attempt","contractVersion","validatorVersion","sha256","previousSha256","inventorySha256","codes","terminal","code"))
                if(payload.containsKey(field))result.put(field,payload.get(field));
        for(String key:List.of("detailAssetId","nativeEvidenceRef","requestId","model","providerModel","executionStage","usage","durationMs","exitCode","command","path","fileSha256","errorSummary","repairEvidence","source"))
            if(payload.containsKey(key)){Object value=payload.get(key);result.put(key,value instanceof String text&&text.length()>4096?text.substring(0,4096):value);}
        for(String key:List.of("workerId","traceId","executionEpoch","gatewayRequestId","providerDispatched","requestSha256","runtimeVersion","skillId","version","name","tool"))
            if(payload.get(key) instanceof String value&&value.length()<=256)result.put(key,value);
        if(payload.get("providerDispatched") instanceof Boolean value)result.put("providerDispatched",value);
        if(payload.get("pythonObserved") instanceof Boolean value)result.put("pythonObserved",value);
        if(payload.get("workbench") instanceof Map<?,?> value)result.put("workbench",value);
        if(payload.get("status") instanceof String value&&value.matches("[A-Z0-9_]{1,64}"))result.put("observedStatus",value);
        return Collections.unmodifiableMap(result);
    }
    private String encode(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalArgumentException("Invalid monitor projection",e);}}
    private Map<String,Object> decode(Object value){try{return json.readValue(value.toString(),new com.fasterxml.jackson.core.type.TypeReference<>(){});}catch(Exception e){throw new IllegalStateException("Invalid monitor projection",e);}}
    private static String id(String tenant,String user,String run,String task){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((tenant+"\0"+user+"\0"+run+"\0"+task).getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
}
