package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.*;

/** Task-local, fenced admissions. Never hold the journal lock during external I/O. */
public record ExplorationBudget(DurableCodingTaskService tasks, NativeS3Evidence evidence,
                                CodingTaskContract task, int limit) {
    static final String KEY = "analysis:business-admissions:v1";
    public static final String EXHAUSTED = "TASK_EXPLORATION_EXHAUSTED";
    public ExplorationBudget {
        if (limit < 5 || limit > 9) throw new IllegalArgumentException("Expected exploration limit 5..9");
    }
    private JsonNode state() {
        return tasks.privateState(task.scope(),task.taskId(),KEY);
    }
    private int ceiling(JsonNode state) {
        if (state == null) return limit;
        int n=state.path("limit").asInt();
        if (n<5 || n>9 || !state.path("calls").isArray()) throw new IllegalStateException("Invalid task budget");
        return n;
    }
    public boolean available(){
        var prior=state();
        return prior==null || prior.path("calls").size()<ceiling(prior);
    }
    public boolean reserve(String tool) {
        return evidence.atomic(task,()->reserveLocked(tool));
    }
    public boolean reserveLocked(String tool) {
        var prior=state();
        int max=ceiling(prior);
        var next=JsonNodeFactory.instance.objectNode().put("limit",max);
        var calls=next.putArray("calls");
        if(prior!=null)prior.path("calls").forEach(calls::add);
        if(calls.size()>=max)return false;
        calls.add(tool);
        tasks.privateState(task.scope(),task.taskId(),tasks.ownership(task.scope(),task.taskId()),KEY,prior,next);
        return true;
    }
    public Map<String,Object> balance(){
        var snapshot=state();
        int max=ceiling(snapshot), used=snapshot==null?0:snapshot.path("calls").size();
        return Map.of("scope","TASK_BUSINESS","limit",max,"used",used,"remaining",max-used);
    }
    public static Map<String,Object> exhausted(){
        return Map.of("status","BUDGET_EXHAUSTED","errorCode",EXHAUSTED,"executed",false,
            "upstreamDispatched",false,"retryableInScope",false,
            "detail","No new business fetches for this task. Use authorized snapshots, previous results and local computation. Disclose remaining gaps.");
    }
    public Map<String,Object> receipt(Map<String,Object> data){
        var result=new LinkedHashMap<String,Object>(data);
        result.put("explorationBudget",balance());
        return result;
    }
    public Map<String,Object> describe(Map<String,Object> spec){
        var result=new LinkedHashMap<String,Object>(spec);
        var b=balance();
        result.put("description",spec.get("description")+" Shared business fetch budget at listing: "
            +b.get("remaining")+"/"+b.get("limit")+". Check the latest explorationBudget. Metadata and verified reuse are free.");
        return result;
    }
}
