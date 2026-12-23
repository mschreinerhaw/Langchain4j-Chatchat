package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.runtime.temporal.contract.nativecoding.NativeAnalysisProgress;
import io.temporal.api.workflow.v1.PendingActivityInfo;
import io.temporal.api.workflowservice.v1.*;
import io.temporal.client.WorkflowClient;
import io.temporal.common.converter.DataConverter;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Join Temporal visibility to the caller's tenant before fetching activity details. */
final class NativeWorkerSnapshot {
    static String alias(String identity) {
        return identity.isBlank() ? "" : "Worker-" +
            UserAssetService.hash(identity.getBytes(StandardCharsets.UTF_8)).substring(0,10);
    }

    static Map<String,Object> task(Map<String,Object> source) {
        var row=new LinkedHashMap<String,Object>();
        row.put("taskId",source.get("task_id"));
        row.put("runId",source.get("run_id"));
        row.put("name",source.get("task_name"));
        row.put("createdAt",source.get("created_at"));
        if(source.get("ended_at")!=null){
            row.put("endedAt",source.get("ended_at"));
            row.put("status",source.get("status"));
        }
        return row;
    }

    static void activity(Map<String,Object> row,PendingActivityInfo info,DataConverter converter) {
        String state=info.getState().name().replace("PENDING_ACTIVITY_STATE_","");
        row.put("state",state);
        row.put("attempt",info.getAttempt());
        if(!"STARTED".equals(state))return;
        row.put("worker",alias(info.getLastWorkerIdentity()));
        if(info.hasLastStartedTime())row.put("startedAt",info.getLastStartedTime().getSeconds()*1000L);
        if(!info.hasLastHeartbeatTime())return;
        row.put("heartbeatAt",info.getLastHeartbeatTime().getSeconds()*1000L);
        if(!info.hasHeartbeatDetails())return;
        try {
            var progress=converter.fromPayloads(0,Optional.of(info.getHeartbeatDetails()),
                NativeAnalysisProgress.class,NativeAnalysisProgress.class);
            if(progress==null||progress.attempt()!=info.getAttempt())return;
            if(progress.phase()!=null&&progress.phase().matches("[A-Z_]{1,48}"))row.put("phase",progress.phase());
            if(progress.nodeId()!=null&&progress.nodeId().matches("[a-zA-Z0-9_-]{1,64}"))
                row.put("node",progress.nodeId());
        }catch(RuntimeException ignored){
            // Control activities and older workers can send non-progress payloads.
        }
    }

    static Map<String,Object> read(WorkflowClient client,NativeTemporalProperties properties,String tenant,
                                    List<Map<String,Object>> candidates,List<Map<String,Object>> recent) {
        var result=new LinkedHashMap<String,Object>();
        var active=new ArrayList<Map<String,Object>>();
        result.put("active",active);
        result.put("recent",recent.stream().map(NativeWorkerSnapshot::task).toList());
        var scoped=new HashMap<String,Map<String,Object>>();
        for(var row:candidates){
            var scope=new KernelDataScope(tenant,(String)row.get("user_id"),null,null,(String)row.get("run_id"),null,null);
            scoped.put(NativeTemporalDispatcher.workflowId(scope,(String)row.get("task_id")),row);
        }
        try {
            var stub=client.getWorkflowServiceStubs().blockingStub().withDeadlineAfter(3,TimeUnit.SECONDS);
            var running=stub.listWorkflowExecutions(ListWorkflowExecutionsRequest.newBuilder()
                .setNamespace(properties.getNamespace()).setPageSize(200)
                .setQuery("ExecutionStatus = 'Running' AND WorkflowType = 'AnalysisTaskWorkflow.v1'").build());
            result.put("partial",!running.getNextPageToken().isEmpty()||candidates.size()>500);
            for(var workflow:running.getExecutionsList()){
                var source=scoped.get(workflow.getExecution().getWorkflowId());
                if(source==null||!properties.getTaskQueue().equals(workflow.getTaskQueue()))continue;
                var row=task(source);
                active.add(row);
                row.put("state","UNKNOWN");
                if(active.size()>32){result.put("partial",true);continue;}
                try {
                    var detail=stub.describeWorkflowExecution(DescribeWorkflowExecutionRequest.newBuilder()
                        .setNamespace(properties.getNamespace()).setExecution(workflow.getExecution()).build());
                    if(detail.getWorkflowExecutionInfo().hasCloseTime()){active.remove(row);continue;}
                    if(detail.getPendingActivitiesCount()==0)row.put("state","WORKFLOW");
                    else activity(row,detail.getPendingActivities(0),client.getOptions().getDataConverter());
                }catch(io.grpc.StatusRuntimeException unavailable){result.put("partial",true);}
            }
            result.put("available",true);
        }catch(io.grpc.StatusRuntimeException unavailable){result.put("available",false);}
        result.put("sampledAt",System.currentTimeMillis());
        return result;
    }
}
