package com.chatchat.api.controller.agent;

import com.chatchat.agents.runtime.coding.*;
import com.chatchat.api.assets.*;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.cline.ClineModelReceiptStore;
import com.chatchat.api.runtime.coding.execution.CodingExecutionFeedbackService;
import com.chatchat.api.runtime.coding.monitor.ToolFeedbackView;
import com.chatchat.api.runtime.coding.monitor.CodingMonitorProjection;
import com.chatchat.api.runtime.coding.monitor.NativeProjectArchive;
import com.chatchat.api.runtime.coding.monitor.EvidenceAcceptanceMetrics;
import com.chatchat.api.runtime.coding.monitor.CodingMonitorMetrics;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.response.ApiResponse;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** Java authority facade. Owner-scoped stops use the existing Coding SPI;
 * Node administration, provider keys and storage capabilities stay private. */
@RestController
@RequestMapping("/api/v1/coding-monitor")
@ConditionalOnProperty(prefix="chatchat.coding",name="enabled",havingValue="true")
public final class LightCodingMonitorController {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.api.runtime.coding.nativecline.NativeS3CodingAdapter nativeAdapter;
    private static final com.fasterxml.jackson.databind.ObjectMapper ERROR_JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private final DurableCodingTaskService tasks;private final CodingInvocationContext identity;
    private final CodingMonitorProjection projection;private final EnterpriseAdminService accounts;
    private final ObjectProvider<ClineModelReceiptStore> models;private final ObjectProvider<CodingExecutionFeedbackService> executions;
    private final ObjectProvider<UserAssetService> assets;
    private final CodingAgentSPI coding;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.chatchat.api.runtime.coding.nativecline.NativeTaskDispatch scheduler;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.chatchat.api.enterprise.service.TokenQuotaLedger quota;
    public LightCodingMonitorController(DurableCodingTaskService tasks,CodingInvocationContext identity,CodingMonitorProjection projection,
            EnterpriseAdminService accounts,ObjectProvider<ClineModelReceiptStore> models,ObjectProvider<CodingExecutionFeedbackService> executions,ObjectProvider<UserAssetService> assets,CodingAgentSPI coding){
        this.tasks=tasks;this.identity=identity;this.projection=projection;this.accounts=accounts;this.models=models;this.executions=executions;this.assets=assets;
        this.coding=coding;
    }
    private String attribute(HttpServletRequest request,String name){Object value=request.getAttribute(name);if(value==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);return value.toString();}
    private KernelDataScope scope(HttpServletRequest request,String run){
        if(run==null||run.isBlank()||run.length()>256)throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return new KernelDataScope(attribute(request,ApiAuthenticationFilter.CURRENT_TENANT_ID),attribute(request,ApiAuthenticationFilter.CURRENT_USER_ID),null,null,run,null,Map.of());
    }
    private <T>T read(KernelDataScope scope,String task,Supplier<T> operation){
        return identity.as(scope,Set.of(CodingTaskAccess.Action.READ),()->{
            try{var contract=tasks.contract(scope,task);
                if(!Objects.equals(scope.tenantId(),contract.scope().tenantId())||!Objects.equals(scope.userId(),contract.scope().userId())||!Objects.equals(scope.runId(),contract.scope().runId()))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }catch(CodingContractException denied){throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Task outside the authenticated account");}
            return operation.get();
        });
    }
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.api.security.ObjectAccessService objectAccess;

    private boolean tenantMonitor(HttpServletRequest request){
        return objectAccess!=null&&objectAccess.canManageTasks(request);
    }
    @GetMapping("/observation")
    public ApiResponse<?> observation(HttpServletRequest request,@RequestParam(name="runId",defaultValue="")String run,
            @RequestParam(name="taskId")String task,@RequestParam(name="after",defaultValue="0")long after){
        if(task.isBlank()||task.length()>256||run.length()>256||after<0)throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String tenant=attribute(request,ApiAuthenticationFilter.CURRENT_TENANT_ID);
        String user=attribute(request,ApiAuthenticationFilter.CURRENT_USER_ID);
        return ApiResponse.success(submitters.monitor(tenant,projection.observation(tenant,user,tenantMonitor(request),run,task,after)
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND))));
    }
    @GetMapping("/tasks") public ApiResponse<?> list(HttpServletRequest request,
            @RequestParam(name="name",defaultValue="")String name,@RequestParam(name="status",defaultValue="")String status,
            @RequestParam(name="from",defaultValue="0")long from,@RequestParam(name="to",defaultValue="9223372036854775807")long to,
            @RequestParam(name="page",defaultValue="0")int page,@RequestParam(name="size",defaultValue="20")int size,
            @RequestParam(name="metric",defaultValue="")String metric,@RequestParam(name="model",defaultValue="")String model,
            @RequestParam(name="runtime",defaultValue="")String runtime,@RequestParam(name="skill",defaultValue="")String skill,
            @RequestParam(name="studio",defaultValue="")String studio){
        if(!Set.of("","sql","python","text").contains(studio))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if(name.length()>256||from<0||to<from||page<0||page>100000)throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if(!status.isEmpty()&&!Set.of("ACTIVE","STOPPING").contains(status))
            try{CodingTaskOutcome.Status.valueOf(status);}catch(IllegalArgumentException invalid){throw new ResponseStatusException(HttpStatus.BAD_REQUEST);}
        String tenantId = attribute(request, ApiAuthenticationFilter.CURRENT_TENANT_ID);
        String userId = attribute(request, ApiAuthenticationFilter.CURRENT_USER_ID);
        String username = Objects.toString(request.getAttribute(ApiAuthenticationFilter.CURRENT_USERNAME), "");
        dimensions(model,runtime,skill);
        if(!Set.of("","finished","requests","tokens","duration","tools").contains(metric))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return ApiResponse.success(submitters.monitor(tenantId,projection.list(tenantId,userId,username,name,status,from,to,page,size,metric,model,runtime,skill,studio,tenantMonitor(request),
            row->Map.of())));
    }
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.chat.task.core.AgentTaskService interactionTasks;
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.api.agent.task.TaskSubmitterNames submitters;

    @GetMapping("/interaction-routing")
    public ApiResponse<?> interactionRouting(HttpServletRequest request,
            @RequestParam(name="active", defaultValue="false") boolean active) {
        String tenant = attribute(request, ApiAuthenticationFilter.CURRENT_TENANT_ID);
        String user = attribute(request, ApiAuthenticationFilter.CURRENT_USER_ID);
        var owners = new java.util.LinkedHashSet<String>();
        owners.add(user);
        var loginName = Objects.toString(request.getAttribute(ApiAuthenticationFilter.CURRENT_USERNAME), "");
        if (!loginName.isBlank()) owners.add(loginName);
        return ApiResponse.success(active ? interactionTasks.activeOwnedRouting(tenant, owners)
            : interactionTasks.recentOwnedRouting(tenant, owners));
    }

    private static void dimensions(String... values){
        if(Arrays.stream(values).anyMatch(value->value.length()>256))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
    @GetMapping("/overview") public ApiResponse<?> overview(HttpServletRequest request,
            @RequestParam("from")long from,@RequestParam("to")long to,
            @RequestParam(name="model",defaultValue="")String model,@RequestParam(name="runtime",defaultValue="")String runtime,
            @RequestParam(name="skill",defaultValue="")String skill){
        String tenant=attribute(request,ApiAuthenticationFilter.CURRENT_TENANT_ID);
        String user=attribute(request,ApiAuthenticationFilter.CURRENT_USER_ID);
        dimensions(model,runtime,skill);
        if(from<0||to<from||to-from>32L*86400000L)throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return ApiResponse.success(projection.overview(tenant,user,from,to,model,runtime,skill,tenantMonitor(request),row->Map.of()));
    }
    @GetMapping("/scheduler/workers") public ApiResponse<?> workers(HttpServletRequest request){
        String tenant=attribute(request,ApiAuthenticationFilter.CURRENT_TENANT_ID);
        attribute(request,ApiAuthenticationFilter.CURRENT_USER_ID);
        if(!tenantMonitor(request))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if(scheduler==null)return ApiResponse.success(Map.of("engine","local"));
        return ApiResponse.success(scheduler.workerTasks(tenant,projection.workerCandidates(tenant,false),
            projection.workerCandidates(tenant,true)));
    }

    @GetMapping("/scheduler/nodes") public ApiResponse<?> nodes(HttpServletRequest request){
        attribute(request,ApiAuthenticationFilter.CURRENT_TENANT_ID);attribute(request,ApiAuthenticationFilter.CURRENT_USER_ID);
        if(scheduler==null)return ApiResponse.success(Map.of("engine","local","nodes",List.of()));
        if(tenantMonitor(request))return ApiResponse.success(scheduler.monitoring());
        return ApiResponse.success(Map.of("engine","temporal","nodes",scheduler.nodes()));
    }
    @GetMapping("/tasks/{runId}/{taskId}") public ApiResponse<?> task(HttpServletRequest request,@PathVariable("runId") String runId,@PathVariable("taskId") String taskId){
        var scope=scope(request,runId);return read(scope,taskId,()->{
            var result=new LinkedHashMap<String,Object>();var contract=tasks.contract(scope,taskId);var outcome=tasks.get(scope,taskId);
            String instruction=contract.objective().instruction();
            var original=contract.runtimeContext().get("nativeUserObjective");
            String userTask=original instanceof String text&&!text.isBlank()?text:
                com.chatchat.common.runtime.coding.CodingRuntimeContext.isNativeAnalysis(contract.runtimeContext())?
                    instruction.split("\n",2)[0]:instruction;
            var visibleTask=com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.visibleText(userTask);
            result.put("taskId",taskId);result.put("runId",runId);result.put("name",visibleTask.split("\n",2)[0]);result.put("outcome",outcome);
            result.put("userTask",visibleTask);
            if(!instruction.equals(userTask))result.put("technicalObjective",
                com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.visibleText(instruction));
            String requested=com.chatchat.common.runtime.coding.CodingReasoning.requestedFromContext(contract.runtimeContext());
            if(requested!=null)result.put("requestedReasoningEffort",requested);
            var binding=tasks.privateState(scope,taskId,"native-s3:binding");result.put("sessionId",binding==null?null:binding.path("sessionId").asText(null));
            result.put("engineType",com.chatchat.common.runtime.coding.CodingEngineType.fromContext(contract.runtimeContext()).name());
            if(binding!=null&&binding.hasNonNull("engineVersion"))result.put("engineVersion",binding.path("engineVersion").asText());
            if(binding!=null)for(String field:List.of("workflowId","nodeId","executionEpoch","fencingToken","coreSessionId","observedRoundId"))
                result.put(field,binding.hasNonNull(field)?binding.path(field).asText():null);
            if(contract.runtimeContext().get("continuationParentTask") instanceof String parent)
                result.put("continuationParentTask",parent);
            result.put("canFollowUp",binding!=null&&binding.hasNonNull("coreSessionId")
                &&binding.hasNonNull("continuationInputSha256")&&outcome.status()==CodingTaskOutcome.Status.COMPLETED
                &&outcome.executionControl().executorStopped()
                &&com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks.supportsContinuation(contract));
            if(contract.objective().deliverables()!=null)result.put("artifactTypes",contract.objective().deliverables());
            if(contract.runtimeContext().get("reportPresentation") instanceof Map<?,?> presentation
                    && presentation.get("chartOutputMode") instanceof String mode
                    && contract.objective().deliverables().contains("REPORT"))
                result.put("chartOutputMode",mode);
            boolean nativeTask=com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService.supports(contract);
            if(com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService.textDelivery(contract)){
                result.put("deliveryMode","TEXT");
                result.put("formalArtifactDeliveryStatus","NOT_APPLICABLE");
                result.put("nativeTurnCompleted",tasks.privateState(scope,taskId,
                    com.chatchat.api.runtime.coding.nativecline.NativeS3CodingAdapter.TEXT_COMPLETION)!=null);
            }
            if(outcome.resultDatasetRef()!=null){
                var reportValidation=tasks.privateState(scope,taskId,"native-s3:report-validation");
                if(reportValidation!=null)result.put("reportValidation",reportValidation);
            }
            var nativeTurn=tasks.privateState(scope,taskId,
                com.chatchat.api.runtime.coding.nativecline.NativeS3CodingAdapter.NATIVE_TURN_COMPLETION);
            if(nativeTurn!=null)result.put("nativeExecution",nativeTurn);
            if(!result.containsKey("formalArtifactDeliveryStatus"))
                result.put("formalArtifactDeliveryStatus",outcome.resultDatasetRef()!=null
                    &&outcome.status()==CodingTaskOutcome.Status.PARTIAL?"PARTIAL_ARCHIVE":
                    outcome.status()==CodingTaskOutcome.Status.COMPLETED
                    &&outcome.resultDatasetRef()!=null?"ARCHIVED":outcome.status().terminal()?"NOT_ARCHIVED":"PENDING");
            var partial=tasks.privateState(scope,taskId,
                com.chatchat.api.runtime.coding.nativecline.NativeS3CodingAdapter.PARTIAL_DELIVERY);
            if(partial!=null&&!"NOT_ARCHIVED".equals(partial.path("status").asText()))
                result.put("formalArtifactDeliveryStatus",partial.path("status").asText());
            var evidenceRows=nativeTask?tasks.nativeTelemetry(scope,taskId,"evidence-flow"):List.<com.fasterxml.jackson.databind.JsonNode>of();
            if(nativeTask)result.put("evidenceAcceptance",EvidenceAcceptanceMetrics.summarize(evidenceRows,outcome,
                new EvidenceAcceptanceMetrics.Assessment(null,null)));
            result.put("evidenceTrace",CodingMonitorMetrics.evidenceTrace(evidenceRows));
            if(quota!=null)try{result.put("settlement",quota.monitorSettlement(scope,taskId));}
            catch(org.springframework.dao.DataAccessException unavailable){/* The ledger observation is optional. */}
            if(projection!=null){
                result.put("observed",projection.observed(scope,taskId));
                result.put("runMetrics",projection.runMetrics(scope));
            }
            if(nativeTask&&!outcome.status().terminal()&&outcome.executionControl().stopReason()==null){
                var wait=tasks.privateState(scope,taskId,DurableCodingTaskService.NATIVE_MODEL_WAIT);
                if(wait!=null&&wait.isObject()){
                    result.put("modelWait",wait);
                    if("RUNTIME_CODING_STAGE_BUDGET_EXHAUSTED".equals(wait.path("reason").asText()))result.put("executionPhase","PAUSED_BUDGET");
                }
            }
            if(nativeTask&&scheduler!=null)result.put("workflow",scheduler.status(scope,taskId));
            if(nativeTask){
                var receipts=tasks.nativeTelemetry(scope,taskId,"model");
                result.put("modelReceipts",receipts);
                boolean missingDetails=receipts.stream().anyMatch(row->"FAILED".equals(row.path("status").asText())
                    &&!row.hasNonNull("providerErrorMessage"));
                if(missingDetails||(outcome.status()==CodingTaskOutcome.Status.FAILED
                        &&receipts.stream().noneMatch(row->row.hasNonNull("providerErrorMessage"))))
                    result.put("clineModelErrors",archivedClineErrors(scope,taskId));
            }
            else{
                var store=models.getIfAvailable();var receipts=new ArrayList<CodingModelCallTelemetry>();
                if(store!=null)for(var op:tasks.startedModelOperations(scope,taskId))store.telemetry(contract,op.operationId(),op.fencingToken()).ifPresent(receipts::add);
                result.put("modelReceipts",receipts);
            }
            var execution=executions.getIfAvailable();
            result.put("executions",nativeTask?tasks.nativeTelemetry(scope,taskId,"execution"):execution==null?List.of():execution.timeline(scope,taskId));
            result.put("repairs",nativeTask?tasks.nativeTelemetry(scope,taskId,"repair"):List.of());
            result.put("readOnly",false);result.put("canStop",!outcome.status().terminal());return ApiResponse.success(result);
        });
    }
    private List<Map<String,Object>> archivedClineErrors(KernelDataScope scope,String task){
        var service=assets.getIfAvailable();
        if(service==null)return List.of();
        var errors=new ArrayList<Map<String,Object>>();
        for(var event:projection.recentClineErrors(scope,task)){
            if(!(event.get("detailAssetId") instanceof String assetId))continue;
            try{
                var file=service.get(UserAssetService.Owner.of(scope),assetId);
                if(!"LOG".equals(file.kind())||file.size()>64*1024)continue;
                var document=ERROR_JSON.readTree(service.readTask(scope,task,assetId));
                if(!"model.error".equals(document.path("eventType").asText()))continue;
                var error=document.path("payload").path("error");
                if(!error.path("message").isTextual())continue;
                String message=CodingArtifactRedactor.redactModelError(error.path("message").asText());
                var item=new LinkedHashMap<String,Object>();
                item.put("message",message.substring(0,Math.min(2048,message.length())));
                item.put("messageTruncated",message.length()>2048);
                if(error.path("code").isIntegralNumber())item.put("code",error.path("code").numberValue());
                else if(error.path("code").isTextual())
                    item.put("code",CodingArtifactRedactor.redactModelError(error.path("code").asText()).codePoints()
                        .limit(128).collect(StringBuilder::new,StringBuilder::appendCodePoint,StringBuilder::append).toString());
                item.put("occurredAt",event.get("occurredAt"));
                item.put("sessionId",event.get("sessionId"));
                item.put("sequence",event.get("sequence"));
                errors.add(item);
            }catch(java.io.IOException|RuntimeException unavailable){/* An unavailable historical asset cannot block task details. */}
        }
        return List.copyOf(errors);
    }
    @PostMapping("/tasks/{runId}/{taskId}/cancel") public ApiResponse<?> cancel(HttpServletRequest request,
            @PathVariable("runId")String runId,@PathVariable("taskId")String taskId){
        var scope=scope(request,runId);
        // Exact owner/tenant/run validation happens before granting execution control.
        return read(scope,taskId,()->identity.as(scope,EnumSet.of(CodingTaskAccess.Action.READ,
                CodingTaskAccess.Action.STOP,CodingTaskAccess.Action.RECOVER,CodingTaskAccess.Action.WORKER,
                CodingTaskAccess.Action.EVIDENCE),()->{
            var outcome=tasks.get(scope,taskId);
            if(!outcome.status().terminal()){
                coding.cancel(scope,taskId,"Stopped by authenticated owner from Coding monitor");
                // Existing adapters reconcile old stop requests; never dispatch a new objective.
                if(!tasks.get(scope,taskId).status().terminal())try{coding.resume(scope,taskId);}
                catch(RuntimeException unavailable){/* Stop remains durable, not falsely terminal. */}
                outcome=tasks.get(scope,taskId);
            }
            return ApiResponse.success(Map.of("taskId",taskId,"runId",runId,"outcome",outcome,
                "stopState",outcome.status().terminal()?"TERMINAL":"STOPPING",
                "message",outcome.status().terminal()?"任务已结束":"停止请求已记录，等待执行节点确认；可重试停止"));
        }));
    }
    @PostMapping("/tasks/{runId}/{taskId}/resume-model")
    public ApiResponse<?> resumeModel(HttpServletRequest request,@PathVariable("runId") String runId,
                                      @PathVariable("taskId") String taskId){
        var scope=scope(request,runId);
        return read(scope,taskId,()->identity.as(scope,EnumSet.of(CodingTaskAccess.Action.READ,CodingTaskAccess.Action.RECOVER),()->{
            var wait=tasks.privateState(scope,taskId,DurableCodingTaskService.NATIVE_MODEL_WAIT);
            var outcome=tasks.get(scope,taskId);
            if(wait==null||!wait.isObject()||outcome.status().terminal()||outcome.executionControl().stopReason()!=null)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Task is no longer waiting for model recovery");
            return ApiResponse.success(coding.resume(scope,taskId));
        }));
    }
    @GetMapping("/tasks/{runId}/{taskId}/tool-feedback")
    public ResponseEntity<?> toolFeedback(HttpServletRequest request,@PathVariable("runId") String runId,
            @PathVariable("taskId") String taskId,@RequestParam("sequences") List<Long> sequences,
            @RequestParam(name="audit",defaultValue="false") boolean audit) {
        if(sequences.isEmpty() || sequences.size()>16 || sequences.stream().anyMatch(n->n==null||n<1))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var scope=scope(request,runId);
        return read(scope,taskId,()->{
            var service=assets.getIfAvailable();
            if(service==null)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            var feedback=new LinkedHashMap<String,Object>();
            for(long sequence:new LinkedHashSet<>(sequences)){
                var rows=projection.events(scope.tenantId(),scope.userId(),runId,taskId,sequence-1,1);
                if(rows.isEmpty())continue;
                var row=rows.get(0);
                if(!Long.toString(sequence).equals(String.valueOf(row.get("sequence")))
                        || !ToolFeedbackView.supports(Objects.toString(row.get("tool"),""))
                        || !(row.get("detailAssetId") instanceof String assetId))continue;
                try{
                    var file=service.get(UserAssetService.Owner.of(scope),assetId);
                    if(!"LOG".equals(file.kind()))continue;
                    if(file.size()>256*1024){
                        if(audit)feedback.put(Long.toString(sequence),Map.of("archive","SIZE_LIMIT"));
                        continue;
                    }
                    var document=ERROR_JSON.readTree(service.readTask(scope,taskId,assetId));
                    var view=audit?ToolFeedbackView.audit(document,row):ToolFeedbackView.project(document,row);
                    if(!view.isEmpty())feedback.put(Long.toString(sequence),view);
                }catch(java.io.IOException|RuntimeException unavailable){ /* Missing archives do not hide other events. */ }
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(feedback));
        });
    }

    @GetMapping("/tasks/{runId}/{taskId}/events") public ApiResponse<?> events(HttpServletRequest request,@PathVariable("runId") String runId,@PathVariable("taskId") String taskId,
            @RequestParam(name="afterSequence",defaultValue="0")long afterSequence,@RequestParam(name="limit",defaultValue="128")int limit,
            @RequestParam(name="beforeSequence",required=false)Long beforeSequence){
        var scope=scope(request,runId);return read(scope,taskId,()->{
            if(afterSequence<0||beforeSequence!=null&&(beforeSequence<1||afterSequence!=0))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            var events=beforeSequence==null?projection.events(scope.tenantId(),scope.userId(),runId,taskId,afterSequence,limit):
                projection.eventsBefore(scope.tenantId(),scope.userId(),runId,taskId,beforeSequence,limit);
            return ApiResponse.success(Map.of("events",events,"nextSequence",events.isEmpty()?afterSequence:events.get(events.size()-1).get("sequence")));
        });
    }
    @GetMapping(value="/tasks/{runId}/{taskId}/events/stream",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(HttpServletRequest request,@PathVariable("runId") String runId,@PathVariable("taskId") String taskId,@RequestParam(name="afterSequence",defaultValue="0")long afterSequence){
        var scope=scope(request,runId);String cursor=request.getHeader("Last-Event-ID");
        if(cursor!=null)try{afterSequence=Math.max(afterSequence,Long.parseLong(cursor));}catch(NumberFormatException invalid){throw new ResponseStatusException(HttpStatus.BAD_REQUEST);}
        if(afterSequence<0)throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        long after=afterSequence;String authorization=Objects.toString(request.getHeader("Authorization"),"");
        String token=authorization.startsWith("Bearer ")?authorization.substring(7):"";
        return read(scope,taskId,()->{
            var emitter=new SseEmitter(30000L);var subscription=new AtomicReference<CodingAgentSPI.Subscription>();var closed=new AtomicBoolean();
            Runnable close=()->{closed.set(true);var active=subscription.getAndSet(null);if(active!=null)active.close();};
            emitter.onCompletion(close);emitter.onTimeout(close);emitter.onError(error->close.run());
            var active=tasks.subscribe(scope,taskId,after,new CodingAgentSPI.Observer(){
                public void onEvent(CodingExecutionEvent event){
                    try{
                        boolean valid=accounts.resolveSessionByToken(token).filter(user->user.id().equals(scope.userId())&&user.tenantId().equals(scope.tenantId())&&"enabled".equalsIgnoreCase(user.status())).isPresent();
                        if(!valid){emitter.send(SseEmitter.event().name("authentication-required").data(Map.of("status",401)));emitter.complete();close.run();return;}
                        emitter.send(SseEmitter.event().id(Long.toString(event.sequence())).name("coding-event").data(CodingMonitorProjection.event(event)));
                    }catch(Exception disconnected){emitter.complete();close.run();}
                }
                public void onError(CodingAgentSPI.Error error){try{emitter.send(SseEmitter.event().name("stream-error").data(Map.of("code",error.code(),"retryable",error.retryable())));}catch(Exception ignored){}emitter.complete();}
                public void onClosed(){emitter.complete();}
            });subscription.set(active);if(closed.get())close.run();return emitter;
        });
    }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private NativeProjectArchive projects;

    @GetMapping("/tasks/{runId}/{taskId}/project")
    public ApiResponse<?> project(HttpServletRequest request,@PathVariable String runId,@PathVariable String taskId) {
        var scope=scope(request,runId);
        if (projects==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return read(scope,taskId,()->ApiResponse.success(projects.index(scope,taskId)));
    }

    @PostMapping("/tasks/{runId}/{taskId}/project")
    public ApiResponse<?> restore(HttpServletRequest request,@PathVariable String runId,@PathVariable String taskId,
                                  @RequestBody NativeProjectArchive.Selection change) {
        var scope=scope(request,runId);
        if (projects==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return read(scope,taskId,()->ApiResponse.success(projects.select(scope,taskId,change)));
    }

    @GetMapping("/tasks/{runId}/{taskId}/project.zip")
    public ResponseEntity<byte[]> projectZip(HttpServletRequest request,@PathVariable String runId,@PathVariable String taskId,
                                              @RequestParam String expected) {
        var scope=scope(request,runId);
        if (projects==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return read(scope,taskId,()->ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .contentType(MediaType.parseMediaType("application/zip"))
            .header("X-Content-Type-Options","nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=project.zip")
            .body(projects.download(scope,taskId,expected)));
    }

    @GetMapping("/tasks/{runId}/{taskId}/artifacts") public ApiResponse<?> artifacts(HttpServletRequest request,@PathVariable("runId") String runId,@PathVariable("taskId") String taskId){
        var scope=scope(request,runId);return read(scope,taskId,()->{
            var service=assets.getIfAvailable();if(service==null)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            // Keep early downloads and final deliverables visible even when a
            // long native run has archived hundreds of individual log receipts.
            var selected=new LinkedHashMap<String,UserAssetService.File>();
            for(var kind:List.of(UserAssetService.Kind.CODE,UserAssetService.Kind.ARTIFACT,UserAssetService.Kind.CONTEXT,UserAssetService.Kind.DATASET,UserAssetService.Kind.LOG))
                for(var file:service.list(UserAssetService.Owner.of(scope),kind,taskId,kind==UserAssetService.Kind.LOG?20:100))
                    if(runId.equals(file.runId())&&!file.privateNativeJournal())selected.put(file.id(),file);
            var mirroredInputs = new java.util.HashSet<String>();
            for (var file : selected.values()) {
                var reference = file.sourceRef();
                if (!"DATASET".equals(file.kind()) || reference == null || !reference.startsWith("coding-node-input:")) continue;
                var pieces = reference.split(":", -1);
                if (pieces.length != 2 && pieces.length != 3) continue;
                var original = selected.get(pieces[1]);
                // Studio snapshots are CONTEXT assets. Keep the actual mounted DATASET
                // and fold only its verified original, never unrelated files with equal bytes.
                if (original != null && Set.of("DATASET", "CONTEXT").contains(original.kind()) && "AVAILABLE".equals(file.state())
                        && "AVAILABLE".equals(original.state()) && file.sha256().equals(original.sha256())
                        && file.fileName().equals(original.fileName()) && file.size() == original.size()
                        && !Objects.toString(original.sourceRef(), "").startsWith("coding-node-input:")) {
                    mirroredInputs.add(original.id());
                }
            }
            var files = com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks.preferredArtifactVersions(
                selected.values().stream().filter(file -> !mirroredInputs.contains(file.id())).toList());
            var inputs = files.stream().filter(file -> Set.of("DATASET", "CONTEXT").contains(file.kind())).toList();
            return ApiResponse.success(Map.of("files", files,
                "dataSupplyFiles", inputs.size(), "dataSupplyBytes", inputs.stream().mapToLong(UserAssetService.File::size).sum(),
                "duplicateAssetRegistrations", mirroredInputs.size(), "validationStatus", tasks.get(scope,taskId).validationStatus()));
        });
    }
    @GetMapping("/tasks/{runId}/{taskId}/terminal/{recordId}")
    public ApiResponse<?> terminal(HttpServletRequest request,@PathVariable("runId") String runId,
            @PathVariable("taskId") String taskId,@PathVariable("recordId") String recordId,
            @RequestParam("stream") String stream){
        if(!recordId.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")||!Set.of("stdout","stderr").contains(stream))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var scope=scope(request,runId);
        return read(scope,taskId,()->{
            if(nativeAdapter==null)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            return ApiResponse.success(Map.of("text",nativeAdapter.liveProcessOutput(scope,taskId,recordId,stream)));
        });
    }
    @GetMapping("/tasks/{runId}/{taskId}/artifacts/{assetId}/content")
    public ResponseEntity<StreamingResponseBody> content(HttpServletRequest request,@PathVariable("runId") String runId,@PathVariable("taskId") String taskId,@PathVariable("assetId") String assetId,
            @RequestParam(name="download",defaultValue="false")boolean download,
            @RequestParam(name="view",required=false)String view,
            @RequestParam(name="terminalOffset",required=false)Integer terminalOffset){
        var scope=scope(request,runId);return read(scope,taskId,()->{
            var service=assets.getIfAvailable();if(service==null)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            var file=service.get(UserAssetService.Owner.of(scope),assetId);
            if(!taskId.equals(file.taskId())||!runId.equals(file.runId()))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            if(file.privateNativeJournal())throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Use the structured monitor event view");
            if("terminal".equals(view)&&!file.commandLog())throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            if(file.commandLog()){
                if(file.size()>2L*1024*1024)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
                String source=new String(service.readTask(scope,taskId,assetId),java.nio.charset.StandardCharsets.UTF_8);
                var reply=ResponseEntity.ok().header("X-Content-Type-Options","nosniff").cacheControl(CacheControl.noStore());
                String text;
                if(terminalOffset==null){
                    text=com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.visibleText(source);
                }else{
                    String safe=com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.redactText(source);
                    int start=terminalOffset;
                    if(start<0||start>safe.length()||start<safe.length()&&Character.isLowSurrogate(safe.charAt(start)))
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                    int limit=Math.min(safe.length(),start+16_384);
                    if(limit<safe.length()&&Character.isLowSurrogate(safe.charAt(limit)))limit--;
                    if(limit<safe.length())reply.header("X-Terminal-Next-Offset",Integer.toString(limit));
                    text=safe.substring(start,limit);
                }
                var bytes=text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                return reply
                    .contentType(MediaType.TEXT_PLAIN).contentLength(bytes.length).body(output->output.write(bytes));
            }
            if(download&&file.hasHtmlContent()&&!file.archivedNativeOriginal())
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,"HTML reports are available for viewing and PDF export");
            if(!download&&file.size()>2L*1024*1024)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Preview is bounded; download the full artifact");
            String lower=file.fileName().toLowerCase(Locale.ROOT);
            MediaType type=lower.endsWith(".png")?MediaType.IMAGE_PNG:lower.endsWith(".json")?MediaType.APPLICATION_JSON:
                lower.endsWith(".pdf")?MediaType.APPLICATION_PDF:lower.endsWith(".webp")?MediaType.valueOf("image/webp"):
                lower.endsWith(".jpg")||lower.endsWith(".jpeg")?MediaType.IMAGE_JPEG:lower.endsWith(".gif")?MediaType.IMAGE_GIF:MediaType.TEXT_PLAIN;
            var disposition=(download?ContentDisposition.attachment():ContentDisposition.inline()).filename(file.fileName(),java.nio.charset.StandardCharsets.UTF_8).build();
            return ResponseEntity.ok().header("X-Content-Type-Options","nosniff").cacheControl(CacheControl.noStore()).contentLength(file.size()).contentType(download?MediaType.APPLICATION_OCTET_STREAM:type)
                .header(HttpHeaders.CONTENT_DISPOSITION,disposition.toString()).body(output->service.copyTask(scope,taskId,assetId,output));
        });
    }
}
