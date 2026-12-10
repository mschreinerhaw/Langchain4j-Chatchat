package com.chatchat.api.controller.system;

import com.chatchat.api.enterprise.OpenPageService;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.chat.uiartifact.UiArtifactRepository;
import com.chatchat.chat.uiartifact.UiArtifactService;
import com.chatchat.common.constants.AppConstants;
import com.chatchat.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequiredArgsConstructor
@RequestMapping(AppConstants.API_V1 + "/ui-artifacts")
public class UiArtifactController {

    private final UiArtifactService artifactService;
    private final UiArtifactRepository artifacts;
    private final ObjectAccessService access;

    @GetMapping("/{artifactId}")
    public ApiResponse<Object> manifest(@PathVariable("artifactId") String artifactId,
                                        HttpServletRequest request) {
        requireOpenSessionOwner(request, artifactId);
        return artifactService.manifest(currentTenantId(request), artifactId)
            .<ApiResponse<Object>>map(ApiResponse::success)
            .orElseGet(() -> ApiResponse.notFound("UI artifact not found: " + artifactId));
    }

    @GetMapping("/{artifactId}/resources/{resourceId}")
    public ApiResponse<Object> resource(@PathVariable("artifactId") String artifactId,
                                        @PathVariable("resourceId") String resourceId,
                                        HttpServletRequest request) {
        requireOpenSessionOwner(request, artifactId);
        return artifactService.resource(currentTenantId(request), artifactId, resourceId)
            .map(ApiResponse::success)
            .orElseGet(() -> ApiResponse.notFound("UI artifact resource not found: " + resourceId));
    }

    @DeleteMapping("/{artifactId}")
    public ApiResponse<Object> delete(@PathVariable("artifactId") String artifactId,
                                      HttpServletRequest request) {
        if (!artifactService.delete(currentTenantId(request), artifactId)) {
            return ApiResponse.notFound("UI artifact not found: " + artifactId);
        }
        return ApiResponse.success(java.util.Map.of("artifactId", artifactId, "status", "DELETED"));
    }

    private String currentTenantId(HttpServletRequest request) {
        Object tenantId = request.getAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID);
        return tenantId == null || String.valueOf(tenantId).isBlank() ? "default" : String.valueOf(tenantId).trim();
    }

    private void requireOpenSessionOwner(HttpServletRequest request, String artifactId) {
        if (!(request.getAttribute(OpenPageService.REQUEST_SCOPE) instanceof OpenPageService.Access)) return;
        String taskId = artifacts.findByArtifactIdAndTenantId(artifactId, currentTenantId(request))
            .map(artifact -> artifact.getTaskId()).filter(id -> !id.isBlank())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "UI artifact not found"));
        access.requireTask(request, taskId);
    }
}
