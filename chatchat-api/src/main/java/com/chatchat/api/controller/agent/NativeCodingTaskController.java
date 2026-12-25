package com.chatchat.api.controller.agent;

import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks;
import com.chatchat.api.runtime.coding.nativecline.NativeS3NodeClient;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.response.ApiResponse;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.assets.SiloCodingWorkspaceService;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.server.ResponseStatusException;
import static com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.*;

/** Generic authenticated task API. No tenant, grant, path or Node key in DTOs. */
@RestController
@RequestMapping("/api/v1/coding/tasks")
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public final class NativeCodingTaskController {
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.chatchat.api.enterprise.controller.ReportExportController reportExports;
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.api.runtime.coding.data.NativePublishedTemplate templates;
    private final com.chatchat.api.runtime.coding.nativecline.NativeTaskCapabilities capabilities;
    private final NativeCodingTasks coding;private final CodingInvocationContext identity;
    public NativeCodingTaskController(NativeCodingTasks coding,CodingInvocationContext identity,com.chatchat.api.runtime.coding.nativecline.NativeTaskCapabilities capabilities){this.coding=coding;this.identity=identity;this.capabilities=capabilities;}
    public record Request(String requestId,List<String> fileIds,String instruction,String modelName,List<String> artifactTypes,Map<String,Object> resultSchema,String agentId,Boolean resourceExplorationApproved,String reportMode,Map<String,Object> reportPresentation,String publishedTemplateId,Integer maxDurationSeconds,String codingReasoningEffort){}
    public record ReplayRequest(String requestId,String instruction,String instructionSha256,String modelName,
        List<String> artifactTypes,String catalogPath,List<SiloCodingWorkspaceService.FrozenInput> inputs,Integer maxDurationSeconds){}
    public record FollowUpRequest(String requestId,String instruction,List<String> artifactTypes,Integer maxDurationSeconds){}
    private String actor(HttpServletRequest request,String key){var value=request.getAttribute(key);if(value==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);return value.toString();}
    private KernelDataScope scope(HttpServletRequest request,String run){
        if(run==null||!run.matches("[A-Za-z0-9_-]{1,128}"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return new KernelDataScope(actor(request,ApiAuthenticationFilter.CURRENT_TENANT_ID),actor(request,ApiAuthenticationFilter.CURRENT_USER_ID),null,null,run,null,Map.of());
    }
    private KernelDataScope submissionScope(HttpServletRequest http,String requestId){
        if(requestId==null||!requestId.matches("[A-Za-z0-9_-]{8,64}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Stable request ID required");
        String run="coding-"+UserAssetService.hash((actor(http,ApiAuthenticationFilter.CURRENT_TENANT_ID)+"\0"
            +actor(http,ApiAuthenticationFilter.CURRENT_USER_ID)+"\0"+requestId).getBytes(StandardCharsets.UTF_8));
        return scope(http,run);
    }
    @PostMapping public ResponseEntity<?> submit(HttpServletRequest http,@RequestBody Request request){
        if(request.requestId()==null||!request.requestId().matches("[A-Za-z0-9_-]{8,64}")||request.fileIds()!=null&&request.fileIds().size()>8)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Stable request ID and at most eight owned files required");
        if(request.maxDurationSeconds()!=null&&(request.maxDurationSeconds()<1||request.maxDurationSeconds()>3600))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"maxDurationSeconds must be between 1 and 3600");
        var scope=submissionScope(http,request.requestId());
        return identity.as(scope,Set.of(READ,SUBMIT),()->{
            var snapshot=new LinkedHashMap<String,Object>(capabilities.forAgent(scope,request.agentId(),request.modelName(),Boolean.TRUE.equals(request.resourceExplorationApproved()),request.instruction()));
            if(request.codingReasoningEffort()!=null) {
                try {
                    coding.applyReasoning(snapshot,request.modelName(),request.codingReasoningEffort(),
                        request.fileIds()==null?0:request.fileIds().size());
                } catch(IllegalArgumentException invalid) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid or unsupported codingReasoningEffort");
                }
            }
            if(request.publishedTemplateId()!=null) {
                try {
                    snapshot.put(com.chatchat.api.runtime.coding.data.NativePublishedTemplate.CONTEXT,
                        templates.capture(scope,request.agentId(),request.publishedTemplateId()));
                } catch (SecurityException denied) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Published template outside the task grant");
                }
            }
            if(request.reportMode()!=null){snapshot.put("reportMode",com.chatchat.common.runtime.coding.VisualReportMode.read(Map.of("reportMode",request.reportMode())));
                Map<String,?> options=request.reportPresentation()==null?Map.of():Map.of("reportPresentation",request.reportPresentation());
                snapshot.put("reportPresentation","visual".equals(request.reportMode())
                    ?com.chatchat.common.runtime.coding.ReportPresentation.forVisual(options)
                    :com.chatchat.common.runtime.coding.ReportPresentation.read(options));
            }
            var result=coding.submit(scope,request.requestId(),request.fileIds(),request.instruction(),request.modelName(),request.artifactTypes(),request.resultSchema(),snapshot,request.maxDurationSeconds());
            return ResponseEntity.accepted().body(ApiResponse.success(result));
        });
    }
    @PostMapping("/replay") public ResponseEntity<?> replay(HttpServletRequest http,@RequestBody ReplayRequest request){
        var scope=submissionScope(http,request.requestId());
        return identity.as(scope,Set.of(READ,SUBMIT),()->{
            try{
                var result=coding.replay(scope,request.requestId(),request.instruction(),request.instructionSha256(),
                    request.modelName(),request.artifactTypes(),request.catalogPath(),request.inputs(),request.maxDurationSeconds());
                return ResponseEntity.accepted().body(ApiResponse.success(result));
            }catch(SecurityException denied){
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Frozen input is outside the authorized inventory",denied);
            }catch(IllegalArgumentException invalid){
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,invalid.getMessage(),invalid);
            }
        });
    }
    private <T>T authorized(java.util.function.Supplier<T> action){try{return action.get();}catch(com.chatchat.common.runtime.coding.CodingContractException denied){
        if(Set.of(com.chatchat.common.runtime.coding.CodingErrorCode.NOT_FOUND,com.chatchat.common.runtime.coding.CodingErrorCode.AUTHORIZATION_DENIED).contains(denied.error().code()))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Task is outside this authenticated account");throw denied;
    }}
    @GetMapping("/runs/{runId}/{taskId}") public ApiResponse<?> get(HttpServletRequest http,@PathVariable("runId")String run,@PathVariable("taskId")String task){var scope=scope(http,run);return identity.as(scope,Set.of(READ),()->ApiResponse.success(authorized(()->coding.get(scope,task))));}
    @PostMapping("/runs/{runId}/{taskId}/follow-up")
    public ResponseEntity<?> followUp(HttpServletRequest http,@PathVariable("runId")String run,@PathVariable("taskId")String task,
            @RequestBody FollowUpRequest request){
        var scope=scope(http,run);
        return identity.as(scope,Set.of(READ,SUBMIT),()->{
            try {
                var child=authorized(()->coding.followUp(scope,task,request.requestId(),request.instruction(),
                    request.artifactTypes(),request.maxDurationSeconds()));
                return ResponseEntity.accepted().body(ApiResponse.success(child));
            }catch(SecurityException denied){
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Continuation is outside the authorized workspace",denied);
            }catch(IllegalArgumentException invalid){
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,invalid.getMessage(),invalid);
            }catch(IllegalStateException conflict){
                throw new ResponseStatusException(HttpStatus.CONFLICT,conflict.getMessage(),conflict);
            }
        });
    }
    @GetMapping("/runs/{runId}/{taskId}/delivery") public ApiResponse<?> delivery(HttpServletRequest http,@PathVariable("runId")String run,@PathVariable("taskId")String task){var scope=scope(http,run);return identity.as(scope,Set.of(READ),()->ApiResponse.success(authorized(()->coding.delivery(scope,task))));}
    @PostMapping("/runs/{runId}/{taskId}/delivery/rearchive")
    public ApiResponse<?> rearchive(HttpServletRequest request,@PathVariable("runId") String runId,@PathVariable("taskId") String taskId){
        var scope=scope(request,runId);
        return identity.as(scope,Set.of(READ,SUBMIT),()->{
            try{return ApiResponse.success(authorized(()->coding.retryStoppedArchive(scope,taskId)));}
            catch(SecurityException denied){throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Artifact recovery denied",denied);}
            catch(IllegalStateException conflict){throw new ResponseStatusException(HttpStatus.CONFLICT,"No verified stopped archive to recover",conflict);}
        });
    }
    @GetMapping("/runs/{runId}/{taskId}/live-results")
    public ResponseEntity<?> liveResults(HttpServletRequest http,@PathVariable("runId")String run,
            @PathVariable("taskId")String task) {
        var scope=scope(http,run);
        var result=identity.as(scope,Set.of(READ),()->authorized(()->coding.liveResults(scope,task)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(result));
    }
    public record QuestionReply(String id,boolean dismiss,Map<String,Object> answer) {}

    @PostMapping("/runs/{runId}/{taskId}/questions")
    public ApiResponse<?> answerQuestion(HttpServletRequest http,@PathVariable("runId")String run,
            @PathVariable("taskId")String task,@RequestBody QuestionReply reply) {
        var scope=scope(http,run);
        return identity.as(scope,reply.dismiss() ? Set.of(READ,SUBMIT,STOP) : Set.of(READ,SUBMIT),()->{
            try {
                return ApiResponse.success(authorized(()->coding.answerQuestion(
                    scope,task,reply.id(),reply.dismiss(),reply.answer())));
            } catch (SecurityException denied) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Agent question access denied");
            } catch (IllegalArgumentException invalid) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid Agent answer");
            } catch (NativeS3NodeClient.NodeException rejected) {
                var status = switch (rejected.status()) {
                    case 400 -> HttpStatus.BAD_REQUEST;
                    case 403 -> HttpStatus.FORBIDDEN;
                    case 404, 409 -> HttpStatus.CONFLICT;
                    default -> HttpStatus.SERVICE_UNAVAILABLE;
                };
                throw new ResponseStatusException(status,"Agent question response unavailable");
            } catch (NativeS3NodeClient.TransportException uncertain) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Agent response acknowledgement unavailable");
            } catch (IllegalStateException unavailable) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Agent question is no longer available");
            }
        });
    }

    @GetMapping("/runs/{runId}/{taskId}/delivery/{assetId}/content")
    public ResponseEntity<StreamingResponseBody> deliveryContent(HttpServletRequest http,@PathVariable("runId")String run,
            @PathVariable("taskId")String task,@PathVariable("assetId")String assetId){
        var scope=scope(http,run);
        var file=identity.as(scope,Set.of(READ),()->authorized(()->coding.deliveryAsset(scope,task,assetId)));
        if ("true".equals(http.getParameter("preview"))) {
            var name = file.fileName().toLowerCase(Locale.ROOT);
            if ("ARTIFACT".equals(file.kind()) && name.endsWith(".xlsx") && file.size() <= 4194304) {
                return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                    .body(out -> {
                        var bytes = new java.io.ByteArrayOutputStream();
                        coding.copyDeliveryAsset(scope,task,assetId,bytes);
                        ReportSheetPreview.write(bytes.toByteArray(),out);
                    });
            }
            if (!"ARTIFACT".equals(file.kind()) || !((name.endsWith(".png") && file.size() <= 8388608)
                    || ((name.endsWith(".md") || name.endsWith(".json") || name.endsWith(".txt") || name.endsWith(".csv"))
                    && file.size() <= 262144))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(name.endsWith(".png") ? MediaType.IMAGE_PNG : MediaType.TEXT_PLAIN)
                .header("X-Content-Type-Options","nosniff").header("Content-Security-Policy","default-src 'none'; sandbox")
                .body(out->coding.copyDeliveryAsset(scope,task,assetId,out));
        }
        reportExports.requireFileDownload(http,assetId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header("X-Content-Type-Options","nosniff").contentLength(file.size())
            .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(file.fileName(),StandardCharsets.UTF_8).build().toString())
            .body(out->coding.copyDeliveryAsset(scope,task,assetId,out));
    }
    @PostMapping("/runs/{runId}/{taskId}/cancel") public ApiResponse<?> cancel(HttpServletRequest http,@PathVariable("runId")String run,@PathVariable("taskId")String task){var scope=scope(http,run);return identity.as(scope,Set.of(READ,STOP),()->ApiResponse.success(authorized(()->coding.cancel(scope,task))));}
    @PostMapping("/runs/{runId}/{taskId}/resume") public ApiResponse<?> resume(HttpServletRequest http,@PathVariable("runId")String run,@PathVariable("taskId")String task){var scope=scope(http,run);return identity.as(scope,Set.of(READ,RECOVER),()->ApiResponse.success(authorized(()->coding.resume(scope,task))));}
}
