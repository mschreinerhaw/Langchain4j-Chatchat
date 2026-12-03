package com.chatchat.api.controller.agent;

import com.chatchat.agents.runtime.AgentRuntime;
import com.chatchat.agents.runtime.coding.*;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Authenticated projections of the existing task journal. No parallel task state or queue. */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(prefix="chatchat.coding",name="enabled",havingValue="true")
@RequestMapping("/api/v1/agent/runtime/runs/{runId}/coding")
public class CodingTaskMonitorController {
    private static final List<String> WORKFLOW_NODES = List.of("INTERPRETATION", "CATALOG_SELECTION", "PARAMETER_BINDING",
        "WORKFLOW_ASSEMBLY", "DATA_ACQUISITION", "DATA_ANALYSIS");
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.enterprise.service.EnterpriseAdminService enterpriseAdmin;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.api.runtime.coding.execution.CodingExecutionFeedbackService feedback;
    private final AgentRuntime runtime;
    private final DurableCodingTaskService tasks;
    private final CodingAgentSPI coding;
    private final CodingInvocationContext identity;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.api.runtime.coding.data.CodingInputSnapshotService inputs;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.api.runtime.coding.data.CodingDataSupplyService dataSupply;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService nativeInputs;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.api.runtime.coding.cline.ClineModelReceiptStore modelReceipts;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.api.runtime.coding.evidence.CodingEvidenceCollector evidenceCollector;

    @GetMapping("/status")
    public ApiResponse<CodingOperationalStatus> status(@PathVariable("runId") String runId, HttpServletRequest request) {
        var run = runtime.find(runId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Object tenant = request.getAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID);
        Object viewer = request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_ID);
        if (tenant == null || viewer == null || run.request() == null
                || !Objects.equals(tenant, run.request().getTenantId()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        boolean owner = Objects.equals(viewer, run.request().getUserId());
        if (!owner && (enterpriseAdmin == null || !enterpriseAdmin.hasPermission(viewer.toString(), "platform:tasks:all")))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var scope = new KernelDataScope(tenant.toString(), run.request().getUserId(), null, null, runId, null, Map.of());
        return identity.as(scope, EnumSet.of(CodingTaskAccess.Action.READ), () -> {
            var ids = new LinkedHashSet<String>();
            for (var observation : runtime.observations(runId)) {
                var meta = observation.metadata();
                if (String.valueOf(meta.get("eventKind")).startsWith("CODING_") && meta.get("taskId") instanceof String id)
                    ids.add(id);
            }
            var result = new ArrayList<CodingOperationalStatus.Task>();
            for (String id : ids) {
                try {
                    result.add(CodingOperationalStatus.Task.from(tasks.get(scope, id)));
                } catch (CodingContractException unavailable) {
                    // Input preparation is observed before a durable delegation is admitted.
                    if (unavailable.error().code() != CodingErrorCode.NOT_FOUND) throw unavailable;
                }
            }
            return ApiResponse.success(new CodingOperationalStatus(runId, owner, result));
        });
    }

    @GetMapping("/{taskId}/visual-report")
    public ApiResponse<?> reviewVisualReport(@PathVariable("runId") String runId,@PathVariable("taskId") String taskId,
            @RequestParam("resultRef") String resultRef,HttpServletRequest request) {
        return authorizedTask(runId,taskId,request,scope->{
            tasks.get(scope,taskId);
            if(evidenceCollector==null)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            return ApiResponse.success(evidenceCollector.reviewVisualReport(scope,taskId,resultRef));
        });
    }

    @GetMapping("/{taskId}/inputs")
    public ApiResponse<?> inputFiles(@PathVariable("runId") String runId,@PathVariable("taskId") String taskId,
            @RequestParam(name="operationId",required=false) String operation,HttpServletRequest request) {
        return authorizedTask(runId,taskId,request,scope->{
            var contract=tasks.contract(scope,taskId);
            if(operation!=null && !operation.matches("cline-[0-9a-f]{64}"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            if(com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService.supports(contract)) {
                if(nativeInputs==null)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
                return ApiResponse.success(Map.of("binding","TASK_FROZEN","snapshots",nativeInputs.describeInputs(contract)));
            }
            if(inputs==null)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            boolean frozen=operation!=null && tasks.privateState(scope,taskId,"inputs:"+operation)!=null;
            var snapshots=dataSupply!=null?dataSupply.snapshots(contract,frozen?operation:null):List.of(inputs.requireAuthorized(contract));
            return ApiResponse.success(Map.of("binding",frozen?"OPERATION_FROZEN":"TASK_LATEST","snapshots",
                snapshots.stream().map(s->{var description=new LinkedHashMap<String,Object>(inputs.describe(scope,taskId,s));
                    description.put("reference",s.reference());description.put("fileName",s.fileName());return description;}).toList()));
        });
    }

    @GetMapping
    public ApiResponse<?> list(@PathVariable("runId") String runId, HttpServletRequest request) {
        return authorized(runId,request,scope -> {
            var result = new ArrayList<Map<String,Object>>();
            for (String id : tasks.taskIds(scope)) {
                try {
                    result.add(taskDetail(scope,id));
                } catch (CodingContractException unavailable) {
                    if (unavailable.error().code() != CodingErrorCode.NOT_FOUND) throw unavailable;
                }
            }
            var progress = runtime.observations(runId).stream().map(observation -> observation.metadata())
                .filter(meta -> "WORKFLOW_NODE".equals(meta.get("eventKind"))).toList();
            return ApiResponse.success(Map.of("tasks",result,"source","DURABLE_CODING_JOURNAL",
                "workflowNodes",workflowNodes(progress,result)));
        });
    }

    static List<Map<String,Object>> workflowNodes(List<Map<String,Object>> progress,List<Map<String,Object>> tasks) {
        if (progress.isEmpty() && tasks.stream().noneMatch(task -> task.containsKey("nodeType"))) return List.of();
        var nodes = new ArrayList<Map<String,Object>>();
        for (String type : WORKFLOW_NODES) {
            var events = progress.stream().filter(event -> type.equals(event.get("nodeType"))).toList();
            var children = tasks.stream().filter(task -> type.equals(task.get("nodeType"))).toList();
            var summary = new LinkedHashMap<String,Object>();
            summary.put("nodeType",type);
            var latest = events.isEmpty() ? Map.<String,Object>of() : events.get(events.size()-1);
            String state = Objects.toString(latest.get("eventState"),"NOT_STARTED");
            if (!children.isEmpty()) {
                if (children.stream().anyMatch(task -> task.get("modelWait") instanceof com.fasterxml.jackson.databind.JsonNode wait
                        && !wait.hasNonNull("resumeRequestedAt"))) state = "WAITING_MODEL";
                else if (children.stream().anyMatch(task -> task.containsKey("modelWait"))) state = "RECOVERING_MODEL";
                else if (children.stream().anyMatch(task -> !((CodingTaskOutcome)task.get("outcome")).status().terminal())) state = "RUNNING";
                else if (events.isEmpty() || "RUNNING".equals(state)) {
                    var outcome = (CodingTaskOutcome)children.get(children.size()-1).get("outcome");
                    state = outcome.status().name();
                }
            }
            summary.put("status",state);
            var elapsed = latest.get("durationMs");
            if (elapsed == null && events.size()>1 && events.get(0).get("createdAt") instanceof Number started
                    && latest.get("createdAt") instanceof Number ended && !"RUNNING".equals(state))
                elapsed = Math.max(0,ended.longValue()-started.longValue());
            if (elapsed == null && !children.isEmpty()) {
                var outcomes = children.stream().map(task -> (CodingTaskOutcome)task.get("outcome")).toList();
                if (outcomes.stream().allMatch(outcome -> outcome.startedAt()!=null && outcome.endedAt()!=null)) {
                    var started = outcomes.stream().map(CodingTaskOutcome::startedAt).min(Comparator.naturalOrder()).orElseThrow();
                    var ended = outcomes.stream().map(CodingTaskOutcome::endedAt).max(Comparator.naturalOrder()).orElseThrow();
                    elapsed = java.time.Duration.between(started,ended).toMillis();
                }
            }
            if (elapsed!=null)summary.put("durationMs",elapsed);
            for(String count:List.of("executedSteps","successfulSteps","failedSteps"))
                if(latest.containsKey(count))summary.put(count,latest.get(count));
            summary.put("taskIds",children.stream().map(task -> task.get("taskId")).toList());
            nodes.add(summary);
        }
        return List.copyOf(nodes);
    }

    @GetMapping("/{taskId}/events")
    public ApiResponse<?> events(@PathVariable("runId") String runId, @PathVariable("taskId") String taskId,
            @RequestParam(name="afterSequence",defaultValue="0") long after,
            @RequestParam(name="limit",defaultValue="128") int limit, HttpServletRequest request) {
        return authorizedTask(runId,taskId,request,scope -> {
            var page = tasks.events(scope,taskId,after,limit);
            long cursor = page.isEmpty() ? after : page.get(page.size()-1).sequence();
            return ApiResponse.success(Map.of("events",page,"nextSequence",cursor,
                "hasMore",cursor < tasks.get(scope,taskId).lastEventSequence()));
        });
    }

    @PostMapping("/{taskId}/cancel")
    public ApiResponse<?> cancel(@PathVariable("runId") String runId, @PathVariable("taskId") String taskId,
            HttpServletRequest request) {
        return authorizedTask(runId,taskId,request,scope -> ApiResponse.success(coding.cancel(scope,taskId,"Cancelled from task monitor")));
    }

    @PostMapping("/{taskId}/resume")
    public ApiResponse<?> resume(@PathVariable("runId") String runId, @PathVariable("taskId") String taskId,
            HttpServletRequest request) {
        return authorizedTask(runId,taskId,request,scope -> ApiResponse.success(coding.resume(scope,taskId)));
    }

    /** Known owner-scoped durable tasks also include direct asset analysis, without an Agent parent run. */
    @GetMapping("/{taskId}")
    public ApiResponse<?> task(@PathVariable("runId") String runId,@PathVariable("taskId") String taskId,HttpServletRequest request){
        return authorizedTask(runId,taskId,request,scope->ApiResponse.success(taskDetail(scope,taskId)));
    }
    private Map<String,Object> taskDetail(KernelDataScope scope,String id){
        var outcome = tasks.get(scope,id);
        var contract = tasks.contract(scope,id);
        var item = new LinkedHashMap<String,Object>();
        item.put("taskId",id); item.put("outcome",outcome);
        item.put("objective",contract.objective().instruction().split("\n",2)[0]);
        item.put("configuration",contract.runtimeContext());
        String node=CodingRuntimeContext.businessNode(contract.runtimeContext());
        if(node!=null)item.put("nodeType",node);
        var binding=tasks.privateState(scope,id,"native-s3:binding");
        if(binding!=null&&binding.hasNonNull("sessionId"))item.put("sessionId",binding.path("sessionId").asText());
        if(!outcome.status().terminal()&&outcome.executionControl().stopReason()==null){
            var wait=tasks.privateState(scope,id,DurableCodingTaskService.NATIVE_MODEL_WAIT);
            if(wait!=null&&wait.isObject())item.put("modelWait",wait);
        }
        if(node!=null&&outcome.usage().consumed().modelCalls()>0){
            var metered=tasks.nativeTelemetry(scope,id,"model").stream()
                .filter(row -> row.path("usage").path("inputTokens").isIntegralNumber()
                    && row.path("usage").path("outputTokens").isIntegralNumber()).toList();
            if(metered.size()==outcome.usage().consumed().modelCalls()){
                item.put("inputTokens",metered.stream().mapToLong(row -> row.path("usage").path("inputTokens").asLong()).sum());
                item.put("outputTokens",metered.stream().mapToLong(row -> row.path("usage").path("outputTokens").asLong()).sum());
            }
        }
        if(feedback!=null)item.put("executions",feedback.timeline(scope,id));
        if(modelReceipts!=null) {
            var calls=new ArrayList<CodingModelCallTelemetry>();
            for(var operation:tasks.startedModelOperations(scope,id))
                modelReceipts.telemetry(contract,operation.operationId(),operation.fencingToken()).ifPresent(calls::add);
            item.put("modelReceipts",calls);
        }
        item.put("allowedTools",contract.authorization().allowedTools());
        item.put("canCancel",!outcome.status().terminal() && !outcome.cancellationRequested());
        item.put("canRetry",false); // Retries require the existing parent workflow and its original authorization.
        item.put("canResume",!outcome.status().terminal());
        item.put("attemptId",id+":fence-"+tasks.ownership(scope,id).fencingToken());

        return item;
    }
    private <T> T authorizedTask(String runId,String taskId,HttpServletRequest request,Function<KernelDataScope,T> operation){
        if(runtime.find(runId).isPresent())return authorized(runId,request,operation);
        Object tenant=request.getAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID),user=request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_ID);
        if(tenant==null||user==null)throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var scope=new KernelDataScope(tenant.toString(),user.toString(),null,null,runId,null,Map.of());
        return identity.as(scope,EnumSet.of(CodingTaskAccess.Action.READ,CodingTaskAccess.Action.STOP,CodingTaskAccess.Action.RECOVER,CodingTaskAccess.Action.WORKER,CodingTaskAccess.Action.EVIDENCE),()->{
            var contract=tasks.contract(scope,taskId); // existing durable store isolates tenant/user/run; no synthetic parent run
            if(!scope.tenantId().equals(contract.scope().tenantId())||!scope.userId().equals(contract.scope().userId())||!scope.runId().equals(contract.scope().runId()))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            return operation.apply(scope);
        });
    }

    private <T> T authorized(String runId,HttpServletRequest request,Function<KernelDataScope,T> operation) {
        var run = runtime.find(runId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Object tenant=request.getAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID);
        Object user=request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_ID);
        if (tenant==null || user==null || run.request()==null || !Objects.equals(tenant,run.request().getTenantId())
                || !Objects.equals(user,run.request().getUserId())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var scope=new KernelDataScope(tenant.toString(),user.toString(),null,null,runId,null,Map.of());
        return identity.as(scope,EnumSet.of(CodingTaskAccess.Action.READ,CodingTaskAccess.Action.STOP,
            CodingTaskAccess.Action.RECOVER,CodingTaskAccess.Action.WORKER,CodingTaskAccess.Action.EVIDENCE),() -> operation.apply(scope));
    }
}
