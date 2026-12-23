package com.chatchat.mcpserver.python;

import com.chatchat.common.response.ApiResponse;
import lombok.RequiredArgsConstructor;
import com.chatchat.mcpserver.search.index.McpTemplateLuceneIndexService;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;

import java.util.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/python")
public class PythonAdminController {
    private final PythonCapabilityService service;
    private final McpTemplateLuceneIndexService indexes;
    private final PythonDataFileService dataFiles;
    private final PythonManagedExecutionService managed;

    @GetMapping("/environments")
    public ApiResponse<?> environments(@RequestParam(name = "published", defaultValue = "false") boolean published,
            @RequestParam(name = "includeUnavailable", defaultValue = "false") boolean includeUnavailable) {
        return ApiResponse.success(service.environments(published, includeUnavailable));
    }

    @GetMapping("/environments/{id}")
    public ApiResponse<?> environment(@PathVariable("id") String id) {
        return ApiResponse.success(service.environmentState(id));
    }
    @GetMapping("/environments/{id}/runtime")
    public ApiResponse<?> environmentRuntime(@PathVariable("id") String id) {
        return ApiResponse.success(service.environmentRuntime(id));
    }

    @PostMapping("/environments")
    public ApiResponse<?> createEnvironment(@RequestBody PythonCapabilityService.EnvironmentRequest r) {
        return ApiResponse.success(service.saveEnvironment(r));
    }

    @PutMapping("/environments/{id}")
    public ApiResponse<?> updateEnvironment(@PathVariable("id") String id, @RequestBody PythonCapabilityService.EnvironmentRequest r) {
        return ApiResponse.success(service.saveEnvironment(new PythonCapabilityService.EnvironmentRequest(id, r.name(), r.description(), r.dockerImage(), r.pythonVersion(), r.cpuLimit(), r.memoryLimit(), r.diskLimit(), r.tmpfsLimit(), r.runtimeUser(), r.networkPolicy(), r.networkName(), r.requirements(), r.timeoutSeconds())));
    }

    @PostMapping("/environments/{id}/published")
    public ApiResponse<?> publishEnvironment(@PathVariable("id") String id, @RequestParam(name = "published") boolean published) {
        return ApiResponse.success(service.publishEnvironment(id, published));
    }

    @DeleteMapping("/environments/{id}")
    public ApiResponse<Void> deleteEnvironment(@PathVariable("id") String id) {
        service.deleteEnvironment(id);
        return ApiResponse.success(null, "环境已删除");
    }

    @DeleteMapping("/templates/{id}")
    public ApiResponse<Void> deleteTemplate(@PathVariable("id") String id) {
        service.deleteTemplate(id);
        indexes.refreshTemplateIndex();
        return ApiResponse.success(null, "模板已删除");
    }

    @GetMapping("/templates")
    public ApiResponse<?> templates() {
        return ApiResponse.success(service.templates());
    }

    @GetMapping("/templates/search")
    public ApiResponse<?> searchTemplates(@RequestParam(name = "query", defaultValue = "") String query, @RequestParam(name = "categoryId", defaultValue = "") String categoryId, @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ApiResponse.success(service.searchTemplates(query, categoryId, limit));
    }

    @GetMapping("/templates/index")
    public ApiResponse<?> indexOverview() {
        return ApiResponse.success(service.indexOverview());
    }

    @PostMapping("/templates/index/rebuild")
    public ApiResponse<?> rebuildIndex() {
        indexes.refreshTemplateIndex();
        return ApiResponse.success(service.indexOverview(), "Python 模板索引已重建");
    }

    @PutMapping("/templates/{id}/metadata")
    public ApiResponse<?> updateMetadata(@PathVariable("id") String id, @RequestBody PythonCapabilityService.TemplateMetadataRequest r) {
        PythonTemplate result = service.updateTemplateMetadata(id, r);
        indexes.refreshTemplateIndex();
        return ApiResponse.success(result);
    }

    @PutMapping("/templates/{id}")
    public ApiResponse<?> synchronize(@PathVariable("id") String id, @RequestBody PythonCapabilityService.TemplateSyncRequest r) {
        return ApiResponse.success(service.synchronizeTemplate(id, r));
    }

    @PostMapping("/templates/{id}/enabled")
    public ApiResponse<?> enabled(@PathVariable("id") String id, @RequestParam(name = "enabled") boolean enabled) {
        PythonTemplate result = service.setTemplateEnabled(id, enabled);
        indexes.refreshTemplateIndex();
        return ApiResponse.success(result);
    }

    @PostMapping("/templates/{id}/execute")
    public ApiResponse<?> execute(@PathVariable("id") String id, @RequestHeader("X-Tenant-Scope") String tenant, @RequestHeader("X-Owner-Scope") String owner, @RequestBody(required = false) Map<String, Object> args) {
        return ApiResponse.success(service.executeTemplateForUser(id, scope(tenant), scope(owner), args));
    }

    @PostMapping("/runtime/assets/provision")
    public ApiResponse<?> provision(@RequestBody PythonCapabilityService.ProvisionRequest r) {
        return ApiResponse.success(service.provision(r));
    }

    public record PreviewStop(String tenantId, String ownerId, java.util.UUID runId) {}

    @PostMapping("/runtime/preview/stop")
    public ApiResponse<?> stopPreview(@RequestBody PreviewStop stop) {
        return ApiResponse.success(service.stopPreview(stop.tenantId(), stop.ownerId(), stop.runId()));
    }

    @PostMapping("/runtime/preview")
    public ApiResponse<?> preview(@RequestBody PythonCapabilityService.PreviewRequest r) {
        return ApiResponse.success(service.preview(r));
    }

    @PostMapping("/runtime/operations")
    public ApiResponse<?> startOperation(@RequestHeader("X-Tenant-Scope") String tenant,
                                         @RequestHeader("X-Owner-Scope") String owner,
                                         @RequestBody PythonManagedExecutionService.StartCommand request) {
        return ApiResponse.success(managed.start(request, scope(tenant), scope(owner)));
    }

    @GetMapping("/runtime/operations/{id}")
    public ApiResponse<?> getOperation(@PathVariable("id") String id,
                                       @RequestHeader("X-Tenant-Scope") String tenant,
                                       @RequestHeader("X-Owner-Scope") String owner,
                                       @RequestParam("runId") String runId, @RequestParam("taskId") String taskId) {
        return ApiResponse.success(managed.get(scope(tenant), scope(owner), runId, taskId, id));
    }

    @PostMapping("/runtime/operations/{id}/cancel")
    public ApiResponse<?> cancelOperation(@PathVariable("id") String id,
                                          @RequestHeader("X-Tenant-Scope") String tenant,
                                          @RequestHeader("X-Owner-Scope") String owner,
                                          @RequestParam("runId") String runId, @RequestParam("taskId") String taskId,
                                          @RequestParam("fencingToken") long fencingToken) {
        return ApiResponse.success(managed.cancel(scope(tenant), scope(owner), runId, taskId, id, fencingToken));
    }

    @GetMapping(value = "/runtime/operations/{id}/artifacts/{channel}/{file}", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> artifact(@PathVariable("id") String id, @PathVariable("channel") String channel,
                                           @PathVariable("file") String file,
                                           @RequestHeader("X-Tenant-Scope") String tenant,
                                           @RequestHeader("X-Owner-Scope") String owner,
                                           @RequestParam("runId") String runId, @RequestParam("taskId") String taskId) {
        byte[] stopped = managed.noStartArtifact(scope(tenant), scope(owner), runId, taskId, id, channel, file);
        if (stopped != null) return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(stopped.length)
                .body(output -> output.write(stopped));
        java.nio.file.Path path = managed.artifactPath(scope(tenant), scope(owner), runId, taskId, id, channel, file);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(path.toFile().length())
                .body(output -> java.nio.file.Files.copy(path, output));
    }

    @PostMapping(value = "/data-files/{id}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ApiResponse<?> uploadDataFile(@PathVariable("id") String id, @RequestHeader("X-Tenant-Scope") String tenant, @RequestHeader("X-Owner-Scope") String owner, @RequestHeader("X-File-Name") String fileName, @RequestHeader("X-File-Sha256") String hash, @RequestBody byte[] encrypted) {
        return ApiResponse.success(dataFiles.store(scope(tenant), scope(owner), id, fileName, hash, encrypted));
    }
    @GetMapping("/input-capabilities")
    public ApiResponse<?> inputCapabilities(){return ApiResponse.success(dataFiles.inputCapabilities());}
    public record SharedInput(String fileName,String sha256,long sizeBytes) { }
    @PostMapping("/data-files/{id}/shared")
    public ApiResponse<?> registerShared(@PathVariable("id") String id,@RequestHeader("X-Tenant-Scope") String tenant,
            @RequestHeader("X-Owner-Scope") String owner,@RequestBody SharedInput input) {
        return ApiResponse.success(dataFiles.registerShared(scope(tenant),scope(owner),id,input.fileName(),input.sha256(),input.sizeBytes()));
    }

    @GetMapping(value = "/data-files/{id}/content", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> downloadDataFile(@PathVariable("id") String id, @RequestHeader("X-Tenant-Scope") String tenant, @RequestHeader("X-Owner-Scope") String owner) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).body(dataFiles.content(scope(tenant), scope(owner), id));
    }

    @DeleteMapping("/data-files/{id}")
    public ApiResponse<?> deleteDataFile(@PathVariable("id") String id, @RequestHeader("X-Tenant-Scope") String tenant, @RequestHeader("X-Owner-Scope") String owner) {
        dataFiles.delete(scope(tenant), scope(owner), id);
        return ApiResponse.success(true);
    }

    private String scope(String encoded) {
        try {
            String value = new String(Base64.getUrlDecoder().decode(encoded), java.nio.charset.StandardCharsets.UTF_8);
            if (value.isBlank() || value.length() > 256 || value.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException();
            return value;
        } catch (Exception ex) {
            throw new IllegalArgumentException("非法内部数据作用域");
        }
    }
}
