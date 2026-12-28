package com.chatchat.api.controller.datascience;

import com.chatchat.api.datascience.python.*;
import com.chatchat.chat.skills.domain.application.DomainSkillService;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.common.constants.AppConstants;
import com.chatchat.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.*;

import java.util.*;

@RestController
@RequiredArgsConstructor
@RequestMapping(AppConstants.API_V1 + "/data-science/python")
public class PythonDataScienceController {
    private final PythonDataScienceService service;
    private final PythonCodeAssistantService codeAssistant;
    private final PythonAssistantHistory assistantHistory;
    private final DomainSkillService domainSkillService;
    private final PythonDefaultEnvironmentService defaultEnvironments;

    @PostMapping("/assets/{id}/default")
    public ApiResponse<?> setDefaultEnvironment(@PathVariable("id") String id, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return defaultEnvironments.setDefault(s.tenant(), s.user(), id);
        });
    }

    @GetMapping("/workbench")
    public ApiResponse<PythonDataScienceService.Workbench> workbench(HttpServletRequest request,
            @RequestParam(name = "checkRuntime", defaultValue = "true") boolean checkRuntime) {
        Scope s = scope(request);
        return ApiResponse.success(service.workbench(s.tenant(), s.user(), checkRuntime));
    }

    @GetMapping("/runtime-assets")
    public ApiResponse<?> runtimeAssets(HttpServletRequest request) {
        Scope s = scope(request);
        return ApiResponse.success(service.runtimeAssets(s.tenant(), s.user()));
    }

    public record CodeToolRequest(String assetId, String source) { }

    @PostMapping("/code-tools/ruff-format")
    public ApiResponse<?> ruffFormat(@RequestBody CodeToolRequest body, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.codeTool(s.tenant(), s.user(), body.assetId(), body.source(), true);
        });
    }

    @PostMapping("/code-tools/ruff-check")
    public ApiResponse<?> ruffCheck(@RequestBody CodeToolRequest body, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.codeTool(s.tenant(), s.user(), body.assetId(), body.source(), false);
        });
    }

    @PutMapping("/assets/{id}")
    public ApiResponse<?> updateAsset(@PathVariable("id") String id,
            @RequestBody PythonDataScienceService.AssetRequest body, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.updateAsset(s.tenant(), s.user(), id, body);
        });
    }

    @DeleteMapping("/assets/{id}")
    public ApiResponse<?> deleteAsset(@PathVariable("id") String id, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.deleteAsset(s.tenant(), s.user(), id);
        });
    }

    @PostMapping("/assets")
    public ApiResponse<?> createAsset(@RequestBody PythonDataScienceService.AssetRequest body, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.createAsset(s.tenant(), s.user(), body);
        });
    }

    @PostMapping("/scripts")
    public ApiResponse<?> saveScript(@RequestBody PythonDataScienceService.ScriptRequest body, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.saveScript(s.tenant(), s.user(), body);
        });
    }

    @DeleteMapping("/scripts/{id}")
    public ApiResponse<?> deleteScript(@PathVariable("id") String id, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            service.deleteScript(s.tenant(), s.user(), id);
            return true;
        });
    }

    @PostMapping("/script-folders")
    public ApiResponse<?> saveFolder(@RequestBody PythonDataScienceService.FolderRequest body, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.saveFolder(s.tenant(), s.user(), body);
        });
    }

    @DeleteMapping("/script-folders/{id}")
    public ApiResponse<?> deleteFolder(@PathVariable("id") String id, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            service.deleteFolder(s.tenant(), s.user(), id);
            return true;
        });
    }

    @GetMapping("/scripts/{id}/versions")
    public ApiResponse<?> versions(@PathVariable("id") String id, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.versions(s.tenant(), s.user(), id);
        });
    }

    @GetMapping("/scripts/{id}/template")
    public ApiResponse<?> template(@PathVariable("id") String id, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.templateForScript(s.tenant(), s.user(), id);
        });
    }

    @PostMapping("/executions/{runId}/stop")
    public ApiResponse<?> stop(@PathVariable("runId") java.util.UUID runId, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.stopPreview(s.tenant(), s.user(), runId.toString());
        });
    }

    @PostMapping("/scripts/{id}/execute")
    public ApiResponse<?> execute(@PathVariable("id") String id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            Map<String, Object> requestBody = body == null ? Map.of() : body;
            Object nested = requestBody.get("parameters");
            Map<String, Object> parameters;
            if (nested instanceof Map<?, ?> map) {
                parameters = new LinkedHashMap<>();
                map.forEach((key, value) -> parameters.put(String.valueOf(key), value));
            } else parameters = requestBody;
            String inputSchema = nested instanceof Map<?, ?> ? String.valueOf(requestBody.getOrDefault("inputSchema", "{}")) : "{}";
            String expectedAsset = nested instanceof Map && requestBody.get("assetId") instanceof String value ? value : null;
            Integer version = nested instanceof Map && requestBody.get("expectedVersion") instanceof Integer value ? value : null;
            String runId = nested instanceof Map && requestBody.get("runId") instanceof String value
                    ? java.util.UUID.fromString(value).toString() : null;
            return service.testScript(s.tenant(), s.user(), id, parameters, inputSchema, expectedAsset, version, runId);
        });
    }

    @PostMapping("/scripts/{id}/publish")
    public ApiResponse<?> publish(@PathVariable("id") String id, @RequestBody PythonDataScienceService.PublishRequest body, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.publish(s.tenant(), s.user(), id, body);
        });
    }

    @GetMapping("/models")
    public ApiResponse<?> models() {
        return ApiResponse.success(codeAssistant.models());
    }

    @GetMapping("/assist/skills")
    public ApiResponse<?> assistSkills(HttpServletRequest request) {
        Scope s = scope(request);
        return ApiResponse.success(domainSkillService.publishedOptions(s.tenant()).stream()
            .map(skill -> new AssistSkillOption(skill.getId(), skill.getName(), skill.getCategory(), skill.getDescription()))
            .toList());
    }

    @PostMapping("/assist/plan")
    public ApiResponse<?> assistPlan(@RequestBody PythonCodeAssistantService.AssistRequest body, HttpServletRequest request) {
        return call(() -> {
            Scope s = assistantScope(request);
            return codeAssistant.plan(s.tenant(), s.user(), body);
        });
    }

    @PostMapping("/assist")
    public ApiResponse<?> assist(@RequestBody PythonCodeAssistantService.AssistRequest body, HttpServletRequest request) {
        return call(() -> {
            Scope s = assistantScope(request);
            var answer=codeAssistant.assist(s.tenant(), s.user(), body);
            assistantHistory.record(request,body,answer);
            return answer;
        });
    }
    @GetMapping("/assist/coding/capabilities")
    public ApiResponse<?> codingCapabilities(HttpServletRequest request) {
        scope(request);return ApiResponse.success(codeAssistant.codingCapabilities());
    }
    @PostMapping("/assist/coding")
    public ApiResponse<?> startCoding(@RequestBody PythonCodeAssistantService.CodingAssistRequest body,HttpServletRequest request) {
        return call(()->{Scope s=assistantScope(request);return codeAssistant.startCoding(s.tenant(),s.user(),body);});
    }
    @GetMapping("/assist/coding/{task}")
    public ApiResponse<?> codingResult(@PathVariable("task") String task,
            @RequestParam(name="draftRevision",required=false) String draftRevision,HttpServletRequest request) {
        return call(()->{Scope s=assistantScope(request);return codeAssistant.codingResult(s.tenant(),s.user(),task,false,draftRevision);});
    }
    @PostMapping("/assist/coding/{task}/cancel")
    public ApiResponse<?> cancelCoding(@PathVariable("task") String task,HttpServletRequest request) {
        return call(()->{Scope s=assistantScope(request);return codeAssistant.codingResult(s.tenant(),s.user(),task,true);});
    }
    @PostMapping("/assist/coding/{task}/resume")
    public ApiResponse<?> resumeCoding(@PathVariable("task") String task,HttpServletRequest request) {
        return call(()->{Scope s=assistantScope(request);return codeAssistant.resumeCoding(s.tenant(),s.user(),task);});
    }

    private record AssistSkillOption(String id, String name, String category, String description) { }

    @PostMapping(value = "/data-files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<?> uploadDataFile(@RequestPart("file") MultipartFile file, @RequestParam(name = "purpose", defaultValue = "") String purpose, @RequestParam(name = "retention", defaultValue = "PERMANENT") String retention, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.uploadDataFile(s.tenant(), s.user(), file, purpose, retention);
        });
    }

    @GetMapping("/data-files/{id}/download")
    public ResponseEntity<byte[]> downloadDataFile(@PathVariable("id") String id, HttpServletRequest request) {
        Scope s = scope(request);
        var data = service.downloadDataFile(s.tenant(), s.user(), id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(data.content().length).header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(data.fileName(), java.nio.charset.StandardCharsets.UTF_8).build().toString()).body(data.content());
    }

    @DeleteMapping("/data-files/{id}")
    public ApiResponse<?> deleteDataFile(@PathVariable("id") String id, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            service.deleteDataFile(s.tenant(), s.user(), id);
            return true;
        });
    }

    @PostMapping("/system-examples/{id}/data")
    public ApiResponse<?> importExampleData(@PathVariable("id") String id, HttpServletRequest request) {
        return call(() -> {
            Scope s = scope(request);
            return service.importExampleData(s.tenant(), s.user(), id);
        });
    }

    // Native grants, Skills and model bindings use the authenticated account ID.
    // Legacy Python asset ownership remains on its existing storage identity.
    private Scope assistantScope(HttpServletRequest r) {
        String tenant=attr(r,ApiAuthenticationFilter.CURRENT_TENANT_ID,"");
        String user=attr(r,ApiAuthenticationFilter.CURRENT_USER_ID,"");
        if(tenant.isBlank()||user.isBlank())throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED,"Authenticated Python assistant identity required");
        return new Scope(tenant,user);
    }

    private Scope scope(HttpServletRequest r) {
        return new Scope(attr(r, ApiAuthenticationFilter.CURRENT_TENANT_ID, "default"), first(attr(r, ApiAuthenticationFilter.CURRENT_USERNAME, ""), attr(r, ApiAuthenticationFilter.CURRENT_USER_ID, "default")));
    }

    private String attr(HttpServletRequest r, String key, String fallback) {
        Object value = r.getAttribute(key);
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    private String first(String... values) {
        return Arrays.stream(values).filter(v -> v != null && !v.isBlank()).findFirst().orElse("default");
    }

    private ApiResponse<?> call(Action action) {
        try {
            return ApiResponse.success(action.run());
        } catch (IllegalArgumentException ex) {
            return ApiResponse.badRequest(ex.getMessage());
        } catch (IllegalStateException ex) {
            return ApiResponse.error(409, ex.getMessage());
        }
    }

    @GetMapping("/environments")
    public ApiResponse<?> environments() {
        return call(service::publishedEnvironments);
    }

    private interface Action {
        Object run();
    }

    private record Scope(String tenant, String user) {
    }
}
