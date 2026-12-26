package com.chatchat.api.runtime.coding.monitor;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CodingMonitorProjectionReplayTest {
    @Test void onlyNativeEventsDetermineOpenCodeExecution(){
        var rows=new java.util.ArrayList<Map<String,Object>>();
        for(String type:List.of("tool.failed","delivery.selection.invalid","TASK_FINISHED"))
            rows.add(Map.of("sequence",rows.size()+3,"nativeEventType",type,"status","FAILED"));
        assertThat(CodingMonitorProjection.nativeExecutionStatus(rows)).isEqualTo("UNCONFIRMED");
        rows.add(Map.of("sequence",2,"nativeEventType","turn.completed"));
        assertThat(CodingMonitorProjection.nativeExecutionStatus(rows)).isEqualTo("COMPLETED");
        rows.add(Map.of("sequence",6,"nativeEventType","task.accepted"));
        assertThat(CodingMonitorProjection.nativeExecutionStatus(rows)).isEqualTo("UNCONFIRMED");
        rows.add(Map.of("sequence",7,"nativeEventType","task.failed"));
        assertThat(CodingMonitorProjection.nativeExecutionStatus(rows)).isEqualTo("FAILED");
    }

    @Test void partialDeliveryIsNotExecutionFailure() {
        Map.of(CodingTaskOutcome.Status.PARTIAL,"TASK_PARTIAL",
               CodingTaskOutcome.Status.FAILED,"TASK_FAILED",
               CodingTaskOutcome.Status.COMPLETED,"TASK_COMPLETED",
               CodingTaskOutcome.Status.CANCELLED,"TASK_CANCELLED").forEach((status,type)->{
            Fixture f=new Fixture();
            var event=f.event("terminal");
            when(event.type()).thenReturn(CodingExecutionEvent.Type.TASK_FINISHED);
            when(event.status()).thenReturn(status);
            f.publish(event);
            assertThat(f.projection.events("tenant","owner","run","task",0,10).get(0)).containsEntry("type",type);
        });
    }

    @Test void replayUpgradesHistoricalFailureLabelWithoutChangingOutcome(){
        Fixture f=new Fixture();
        var event=f.event("partial");
        when(event.type()).thenReturn(CodingExecutionEvent.Type.TASK_FINISHED);
        when(event.status()).thenReturn(CodingTaskOutcome.Status.PARTIAL);
        f.publish(event);
        f.jdbc.update("update runtime_coding_event_view set normalized_type='TASK_FAILED', event_json=replace(event_json,'TASK_PARTIAL','TASK_FAILED')");
        f.publish(event);
        assertThat(f.jdbc.queryForObject("select normalized_type from runtime_coding_event_view",String.class)).isEqualTo("TASK_PARTIAL");
        assertThat(f.projection.events("tenant","owner","run","task",0,10).get(0))
            .containsEntry("type","TASK_PARTIAL").containsEntry("status","PARTIAL");
    }

    @Test void repeatedJournalReplayDoesNotAttemptDuplicateInserts() {
        Fixture f=new Fixture();
        for(int i=0;i<20;i++)f.publish(f.event("original"));
        assertThat(f.jdbc.queryForObject("select count(*) from runtime_coding_event_view",Integer.class)).isEqualTo(1);
        assertThat(f.insertAttempts()).isEqualTo(1);
        assertThat(f.projection.events("tenant","owner","run","task",0,10)).hasSize(1);
        assertThat(f.projection.events("tenant","other","run","task",0,10)).isEmpty();
    }

    @Test void conflictingSourceIdentityStillBlocksProjectionWithoutOverwritingOrDuplicateSql() {
        Fixture f=new Fixture();f.publish(f.event("original"));f.publish(f.event("conflicting"));
        assertThat(f.insertAttempts()).isEqualTo(1);
        assertThat(f.projection.events("tenant","owner","run","task",0,10).get(0)).containsEntry("summary","original");
        assertThat(f.projection.list("tenant","owner","","","",0,Long.MAX_VALUE,0,10)).containsEntry("projectionLagging",true);
    }

    @Test void listsTheStoredSubmitterForAnExistingTaskWithinTheAuthenticatedOwnerScope() {
        Fixture f = new Fixture();
        f.publish(f.event("original"));
        var items = (List<?>) f.projection.list("tenant", "owner", "alice", "", "", 0, Long.MAX_VALUE, 0, 10).get("items");
        assertThat(items).hasSize(1);
        var task = (Map<?, ?>) items.get(0);
        assertThat(task.get("submitterUsername")).isEqualTo("alice");
        assertThat(task.get("submitterUserId")).isEqualTo("owner");
        var fallback = (List<?>) f.projection.list("tenant", "owner", "", "", "", 0, Long.MAX_VALUE, 0, 10).get("items");
        assertThat(((Map<?, ?>) fallback.get(0)).get("submitterUserId")).isEqualTo("owner");
        assertThat((List<?>) f.projection.list("tenant", "other", "bob", "", "", 0, Long.MAX_VALUE, 0, 10).get("items")).isEmpty();
        assertThat((List<?>) f.projection.list("other", "owner", "alice", "", "", 0, Long.MAX_VALUE, 0, 10).get("items")).isEmpty();
    }

    @Test void endTimeCountsOldTasksAndGatewayTotalsUseActualReceiptsAndSelectedModel() {
        Fixture f=new Fixture();
        when(f.outcome.status()).thenReturn(CodingTaskOutcome.Status.COMPLETED);
        when(f.outcome.startedAt()).thenReturn(f.at);
        when(f.outcome.endedAt()).thenReturn(f.at.plusSeconds(30));
        var start=f.event("model started");
        when(start.payload()).thenReturn(Map.of("nativeEventType","model.request.started","requestId","request","sessionId","s","model","a"));
        var result=f.event("model completed");
        when(result.sequence()).thenReturn(2L);
        when(result.payload()).thenReturn(Map.of("nativeEventType","model.request.completed","requestId","request","sessionId","s",
            "model","a","usage",Map.of("totalTokens",17)));
        var resumed=f.event("another session");
        when(resumed.sequence()).thenReturn(3L);
        when(resumed.payload()).thenReturn(Map.of("nativeEventType","model.request.completed","requestId","request","sessionId","next",
            "model","b","usage",Map.of("totalTokens",40)));
        var tool=f.event("completed tool");
        when(tool.sequence()).thenReturn(4L);
        when(tool.payload()).thenReturn(Map.of("nativeEventType","tool.completed","toolCallId","tool","sessionId","next"));
        f.publish(start);f.publish(result);f.publish(resumed);f.publish(tool);
        long startTime=f.at.toEpochMilli(),endTime=f.at.plusSeconds(60).toEpochMilli();
        var oneModel=f.projection.overview("tenant","owner",startTime,endTime,"a","","",row->Map.of());
        assertThat(oneModel).containsEntry("requests",1L).containsEntry("tokens",17L).containsEntry("meteredRequests",1L)
            .containsEntry("tools",Map.of("numerator",1L,"denominator",1L))
            .containsEntry("business",Map.of("numerator",0L,"denominator",0L));
        var completed=f.projection.overview("tenant","owner",startTime+1000,endTime,"","","",row->Map.of());
        assertThat(completed).containsEntry("completion",Map.of("numerator",1L,"denominator",1L))
            .containsEntry("averageDurationMs",30000L).containsEntry("requests",null);
        assertThat(f.projection.list("tenant","owner","","","",startTime+1000,endTime,0,10,"finished","","","",
            row->Map.of("verdict","FAILED"))).containsEntry("total",1L);
        assertThat(f.projection.eventsBefore("tenant","owner","run","task",4,2))
            .extracting(row->row.get("sequence")).containsExactly(2,3);
        assertThat(f.projection.overview("tenant","other",startTime,endTime,"","","",row->Map.of()))
            .containsEntry("running",null).containsEntry("requests",null);
    }

    @Test void studioScopePrecedesCountingAndPagingAndKeepsOwnerBoundary(){
        Fixture f=new Fixture();
        int i=0;
        for(String run:List.of("python-studio-x","python-reuse-x","python-context-x","sql-generation-x","ordinary","sql-generation-other")){
            i++;
            f.jdbc.update("insert into runtime_coding_task_view(id,tenant_id,user_id,run_id,task_id,task_name,status,created_at,updated_at,revision,summary_json) values(?,?,?,?,?,?,?,?,?,?,?)",
                "id"+i,"tenant",i==6?"other":"owner",run,"native-"+i,"Python","RUNNING",i,i,1,"{\"status\":\"RUNNING\",\"runId\":\""+run+"\"}");
        }
        var python=f.projection.list("tenant","owner","alice","","RUNNING",0,10,1,1,"","","","","python",row->Map.of());
        assertThat(python).containsEntry("total",3L).containsEntry("studio","python");
        assertThat(python.get("items").toString()).contains("python-reuse-x").doesNotContain("python-context-x");
        var sql=f.projection.list("tenant","owner","alice","","",0,10,0,20,"","","","","sql",row->Map.of());
        assertThat(sql).containsEntry("total",1L);
        assertThat(sql.get("items").toString()).contains("sql-generation-x");
        for (int n : List.of(1, 4, 7, 8)) {
            String run = n==1 ? "python-studio-x" : n==4 ? "sql-generation-x" : "turn-"+n;
            String summary = "{\"deliveryMode\":\"TEXT\",\"status\":\"RUNNING\",\"runId\":\""+run+"\"}";
            if(n<7) f.jdbc.update("update runtime_coding_task_view set summary_json=? where id=?",summary,"id"+n);
            else f.jdbc.update("insert into runtime_coding_task_view(id,tenant_id,user_id,run_id,task_id,task_name,status,created_at,updated_at,revision,summary_json) values(?,?,?,?,?,?,?,?,?,?,?)",
                "id"+n,"tenant",n==8?"other":"owner",run,"native-"+n,"text","RUNNING",n,n,1,summary);
        }
        var coding=f.projection.list("tenant","owner","alice","","",0,10,0,1);
        assertThat(coding).containsEntry("total",1L);
        assertThat(coding.get("items").toString()).contains("ordinary");
        var text=f.projection.list("tenant","owner","alice","","",0,10,0,20,"","","","","text",row->Map.of());
        assertThat(text).containsEntry("total",1L);
        assertThat(text.get("items").toString()).contains("turn-7").doesNotContain("turn-8");
        var admin=f.projection.list("tenant","admin","admin","","",0,10,0,20,"","","","","text",true,row->Map.of());
        assertThat(admin).containsEntry("total",2L);
        assertThat(admin.get("items").toString()).contains("Agent 文本回合","readOnly=true");
        assertThat(f.projection.overview("tenant","owner",0,10,"","","",row->Map.of()).get("running").toString()).isEqualTo("1");
    }

    @Test void tenantObserverSeesScopedMetricsAndSanitizedTimelineOnly(){
        Fixture f=new Fixture();
        when(f.outcome.executionControl().stopReason()).thenReturn(null);
        f.publish(f.event("private-output"));
        var monitor=f.projection;
        assertThat(monitor.list("tenant","admin","admin","","",0,Long.MAX_VALUE,0,20)).containsEntry("total",0L);
        var page=monitor.list("tenant","admin","admin","task","ACTIVE",0,Long.MAX_VALUE,0,20,"","","","","",true,row->Map.of());
        assertThat(page).containsEntry("total",1L);
        assertThat(page.get("items").toString()).contains("submitterUserId=owner","readOnly=true","canStop=false")
            .doesNotContain("private-output","submitterUsername=admin");
        assertThat(monitor.overview("tenant","admin",0,Long.MAX_VALUE,"","","",true,row->Map.of()).get("running").toString()).isEqualTo("1");
        assertThat(monitor.observation("tenant","admin",false,"run","task",0)).isEmpty();
        assertThat(monitor.observation("other","admin",true,"run","task",0)).isEmpty();
        assertThat(monitor.observation("tenant","admin",true,"wrong","task",0)).isEmpty();
        assertThat(monitor.observation("tenant","admin",true,"","task",0).orElseThrow().get("events").toString())
            .contains("sequence=").doesNotContain("private-output","workbench","evidenceRefs","summary");
        assertThat(monitor.observation("tenant","owner",false,"","task",0).orElseThrow()).containsEntry("own",true);
    }

    @Test void aggregatesOnlyTheSameTenantOwnerAndRunAndCountsToolReceiptsOnce(){
        Fixture f=new Fixture();
        for(int n=0;n<5;n++){
            f.jdbc.update("insert into runtime_coding_task_view(id,tenant_id,user_id,run_id,task_id,task_name,status,created_at,updated_at,revision,summary_json,ended_at) values(?,?,?,?,?,?,?,?,?,?,?,?)",
                "v"+n,n==2?"else":"tenant",n==3?"else":"owner",n==4?"else":"run","t"+n,"title","COMPLETED",10+n,20+n,1,
                n==0?"{\"runId\":\"run\",\"tokens\":123,\"modelRequests\":1}":"{\"runId\":\"run\",\"confirmedTokenLowerBound\":7,\"modelRequests\":2}",20+n);
        }
        for(int n=0;n<3;n++)f.jdbc.update("insert into runtime_coding_event_view values(?,?,?,?,?,?)","v1",n,15,"tool.completed","TOOL",
            "{\"tool\":\"read\",\"resultSha256\":\"digest\",\"toolCallId\":\"call"+(n%2)+"\"}");
        f.jdbc.update("insert into runtime_coding_event_view values(?,?,?,?,?,?)","v1",4,15,"model.request.completed","MODEL",
            "{\"usage\":{\"inputTokens\":100}}");
        int seq=5;
        for(String mode:List.of("computed","reused","reused","unknown"))
            f.jdbc.update("insert into runtime_coding_event_view values(?,?,?,?,?,?)","v1",seq++,15,"tool.completed","TOOL",
                "{\"tool\":\"runtime_python_analysis_explore\",\"excelStreams\":1,\"parquetScans\":2,\"sqlComputation\":\""+mode+"\",\"toolCallId\":\""+mode+"\"}");
        var m=(Map<?,?>)f.projection.runMetrics(f.scope);
        assertThat(m.get("count")).isEqualTo(2);
        assertThat(m.get("requests")).isEqualTo(3L);
        assertThat(m.get("tokens")).isEqualTo(130L);
        assertThat(m.get("complete")).isEqualTo(false);
        var tools = new java.util.LinkedHashMap<>((Map<?,?>)m.get("tools"));
        assertThat(tools.remove("excelStreams")).isEqualTo(1L);
        assertThat(tools.remove("parquetScans")).isEqualTo(2L);
        assertThat(tools).isEqualTo(Map.of("read",2L,"hashedReads",2L,"repeatOutput",1L,
            "sqlComputed",1L,"sqlReused",1L,"sqlUnknown",1L,"runtime_python_files",3L,"inputTokens",100L,"inputReceipts",1L));
        assertThat(m.toString()).doesNotContain("digest","viewId");
    }

    @Test void analysisMetricsSeparateSuggestionsAndMatchOnlySequentialRetries() throws Exception {
        var mapper=new ObjectMapper();
        assertThat(AnalysisUsage.lookup(mapper,"{\"matches\":[\"near\"],\"hint\":\"retry\"}")).isEqualTo("miss");
        assertThat(AnalysisUsage.lookup(mapper,"{\"api\":\"join\"}")).isEqualTo("hit");
        assertThat(AnalysisUsage.lookup(mapper,"{\"status\":\"OK\",\"matches\":[{}]}")).isEqualTo("hit");
        assertThat(AnalysisUsage.lookup(mapper,"{")).isEqualTo("unknown");
        Fixture f=new Fixture();
        f.jdbc.update("insert into runtime_coding_task_view(id,tenant_id,user_id,run_id,task_id,task_name,status,created_at,updated_at,revision,summary_json,ended_at) values(?,?,?,?,?,?,?,?,?,?,?,?)",
                "v","tenant","owner","run","t","title","COMPLETED",10,20,1,"{\"runId\":\"run\",\"tokens\":12,\"modelRequests\":1}",20);
        int i=0;
        for(String s:List.of("started:a","started:b","failed:a","completed:b","started:c","failed:c","failed:c","started:d","completed:d")){
            var event=Map.of("tool","runtime_python_execute","toolCallId",s.split(":")[1],"sessionId","session",
                "retryTarget","same","failureDigest","digest");
            f.jdbc.update("insert into runtime_coding_event_view values(?,?,?,?,?,?)","v",i++,15,"tool."+s.split(":")[0],"TOOL",mapper.writeValueAsString(event));
        }
        for(String outcome:List.of("hit","miss","unknown"))
            f.jdbc.update("insert into runtime_coding_event_view values(?,?,?,?,?,?)","v",i++,15,"tool.completed","TOOL",
                mapper.writeValueAsString(Map.of("tool","runtime_python_analysis_get_api","toolCallId",outcome,"docLookup",outcome)));
        f.jdbc.update("insert into runtime_coding_event_view values(?,?,?,?,?,?)","v",i,15,"model.request.completed","MODEL",
                "{\"usage\":{\"inputTokens\":8,\"outputTokens\":4}}");
        var tools=(Map<?,?>)((Map<?,?>)f.projection.runMetrics(f.scope)).get("tools");
        for(String key:List.of("docHits","docMisses","docUnknown","repairSucceeded","repeatFailures"))
            assertThat(tools.get(key)).as(key).isEqualTo(1L);
        assertThat(tools.get("repairAttempts")).isEqualTo(2L);
        assertThat(tools.get("docCalls")).isEqualTo(3L);
        assertThat(tools.get("outputTokens")).isEqualTo(4L);
    }

    static class Fixture {
        final JdbcTemplate jdbc=spy(new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1")));
        final KernelDataScope scope=new KernelDataScope("tenant","owner",null,null,"run",null,Map.of());
        final CodingTaskContract contract=mock(CodingTaskContract.class,RETURNS_DEEP_STUBS);
        final CodingTaskOutcome outcome=mock(CodingTaskOutcome.class,RETURNS_DEEP_STUBS);
        final Instant at=Instant.parse("2026-11-15T00:00:00Z");
        final CodingMonitorProjection projection;
        Fixture(){
            when(contract.scope()).thenReturn(scope);when(contract.taskId()).thenReturn("task");when(contract.objective().instruction()).thenReturn("Replay test");
            when(outcome.status()).thenReturn(CodingTaskOutcome.Status.RUNNING);
            when(outcome.createdAt()).thenReturn(at);when(outcome.updatedAt()).thenReturn(at);when(outcome.revision()).thenReturn(1L);
            projection=new CodingMonitorProjection(jdbc,new ObjectMapper().findAndRegisterModules(),mock(DurableCodingTaskService.class),mock(JdbcRuntimeEvidenceStore.class));
            projection.schema();
        }
        CodingExecutionEvent event(String text){
            var event=mock(CodingExecutionEvent.class);
            when(event.scope()).thenReturn(scope);when(event.taskId()).thenReturn("task");when(event.eventId()).thenReturn("event-1");
            when(event.sequence()).thenReturn(1L);when(event.occurredAt()).thenReturn(at);when(event.type()).thenReturn(CodingExecutionEvent.Type.TASK_STARTED);
            when(event.status()).thenReturn(CodingTaskOutcome.Status.RUNNING);when(event.summary()).thenReturn(text);when(event.payload()).thenReturn(Map.of());when(event.evidenceRefs()).thenReturn(List.of());
            return event;
        }
        void publish(CodingExecutionEvent event){projection.committed(contract,outcome,List.of(event));projection.flush();}
        long insertAttempts(){return mockingDetails(jdbc).getInvocations().stream().filter(i->i.getMethod().getName().equals("update")&&i.getMethod().isVarArgs()&&i.getArguments()[0].toString().startsWith("insert into runtime_coding_event_view")).count();}
    }
}
