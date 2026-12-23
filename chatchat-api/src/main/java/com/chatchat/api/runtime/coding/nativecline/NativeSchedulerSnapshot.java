package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.JsonNode;
import io.temporal.api.enums.v1.DescribeTaskQueueMode;
import io.temporal.api.enums.v1.TaskQueueType;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.api.workflowservice.v1.DescribeTaskQueueRequest;
import io.temporal.api.workflowservice.v1.DescribeTaskQueueResponse;
import io.temporal.client.WorkflowClient;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Operational aggregates only. Do not publish poller identities or raw RPC errors. */
final class NativeSchedulerSnapshot {
    private Map<String,Object> cached;
    private long sampled;
    synchronized Map<String,Object> read(WorkflowClient client,NativeTemporalProperties properties,
                                         Supplier<List<Map<String,Object>>> nodes){
        if(cached!=null && System.nanoTime()-sampled<TimeUnit.SECONDS.toNanos(10))return cached;
        var queues=new ArrayList<Map<String,Object>>();
        String name=properties.getTaskQueue();
        describe(queues,client,properties.getNamespace(),name,TaskQueueType.TASK_QUEUE_TYPE_WORKFLOW,
            TaskQueueType.TASK_QUEUE_TYPE_ACTIVITY);
        describe(queues,client,properties.getNamespace(),name+".control",TaskQueueType.TASK_QUEUE_TYPE_ACTIVITY);
        describe(queues,client,properties.getNamespace(),NativeMcpTemporalDispatch.queue(properties),
            TaskQueueType.TASK_QUEUE_TYPE_WORKFLOW,TaskQueueType.TASK_QUEUE_TYPE_ACTIVITY);
        cached=Map.of("engine","temporal","namespace",properties.getNamespace(),"queues",queues,
            "nodes",nodes.get(),"observedAt",System.currentTimeMillis(),
            "network",NativeNetworkSnapshot.read(java.nio.file.Path.of(
                "/run/ros-runtime-switches/network-monitor.json"),System.currentTimeMillis()));
        sampled=System.nanoTime();
        return cached;
    }

    private static void describe(List<Map<String,Object>> rows,WorkflowClient client,String namespace,String name,
                                 TaskQueueType... types){
        DescribeTaskQueueResponse response=null;
        try{
            var request=DescribeTaskQueueRequest.newBuilder().setNamespace(namespace)
                .setTaskQueue(TaskQueue.newBuilder().setName(name))
                .setApiMode(DescribeTaskQueueMode.DESCRIBE_TASK_QUEUE_MODE_ENHANCED)
                .setReportStats(true).setReportPollers(true).addAllTaskQueueTypes(Arrays.asList(types)).build();
            response=client.getWorkflowServiceStubs().blockingStub().withDeadlineAfter(2,TimeUnit.SECONDS)
                .describeTaskQueue(request);
        }catch(io.grpc.StatusRuntimeException unavailable){
            // Keep healthy node and queue readings even when this RPC times out or is unsupported.
        }
        for(var type:types)rows.add(queue(name,type,response));
    }

    static Map<String,Object> queue(String name,TaskQueueType type,DescribeTaskQueueResponse response){
        var row=new LinkedHashMap<String,Object>();
        row.put("queue",name);
        row.put("type",type==TaskQueueType.TASK_QUEUE_TYPE_WORKFLOW?"workflow":"activity");
        if(response==null)return row;
        var entries=response.getVersionsInfoMap().values().stream()
            .map(v->v.getTypesInfoMap().get(type.getNumber())).filter(Objects::nonNull).toList();
        if(entries.isEmpty())return row;
        row.put("pollers",entries.stream().mapToInt(v->v.getPollersCount()).sum());
        row.put("workers",entries.stream().flatMap(v->v.getPollersList().stream())
            .filter(p->!p.getIdentity().isBlank())
            .map(p->Map.of("id",NativeWorkerSnapshot.alias(p.getIdentity()),
                "lastAccess",p.getLastAccessTime().getSeconds()*1000L)).toList());
        if(entries.stream().anyMatch(v->!v.hasStats()))return row;
        long backlog=0,oldest=0;
        double added=0,dispatched=0;
        for(var entry:entries){
            var stats=entry.getStats();
            backlog+=stats.getApproximateBacklogCount();
            oldest=Math.max(oldest,stats.getApproximateBacklogAge().getSeconds());
            added+=stats.getTasksAddRate();
            dispatched+=stats.getTasksDispatchRate();
        }
        row.put("backlog",backlog);
        row.put("oldestSeconds",oldest);
        row.put("addedPerSecond",added);
        row.put("dispatchedPerSecond",dispatched);
        return row;
    }

    static void admission(Map<String,Object> row,JsonNode capacity){
        row.put("draining",capacity.path("draining").asBoolean(false));
        var a=capacity.path("admission");
        if(!a.isObject())return;
        String pressure=a.path("pressure").asText("");
        if(!pressure.isEmpty())row.put("pressure",Set.of("memory","disk").contains(pressure)?pressure:"unavailable");
        for(String key:List.of("queued","oldestWaitMs","diskAvailableBytes","diskRequiredBytes",
            "memoryAvailableBytes","memoryRequiredBytes")){
            if(a.path(key).isIntegralNumber())row.put(key,a.path(key).longValue());
        }
    }
}
