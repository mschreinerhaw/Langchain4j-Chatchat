package com.chatchat.api.security;

import com.chatchat.common.response.ApiResponse;
import com.chatchat.enterprise.entity.identity.SysPermission;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Enforces maintained API resource permissions after authentication.
 */
@Component
@RequiredArgsConstructor
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
@ConditionalOnProperty(prefix = "chatchat.api.auth", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ApiPermissionAuthorizationFilter extends OncePerRequestFilter {

    private static final String API_PREFIX = "/api/v1/";

    private final EnterpriseAdminService adminService;
    private final ObjectMapper objectMapper;
    private final AntPathMatcher pathMatcher = new AntPathMatcher();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = applicationPath(request);
        return "OPTIONS".equalsIgnoreCase(request.getMethod()) || !path.startsWith(API_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Object userId = request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_ID);
        if (userId == null) {
            filterChain.doFilter(request, response);
            return;
        }
        String path = applicationPath(request);
        String method = request.getMethod();
        if (request.getAttribute(com.chatchat.api.enterprise.OpenPageService.REQUEST_SCOPE) instanceof
                com.chatchat.api.enterprise.OpenPageService.Access scope) {
            if (path.equals("/api/v1/open-pages/session") || path.equals("/api/v1/open-pages/logout")
                || OpenPageRoutes.workspaceFeature(scope, method, path)) {
                filterChain.doFilter(request, response);
                return;
            }
        }
        if (path.equals("/api/v1/enterprise/open-pages") || path.startsWith("/api/v1/enterprise/open-pages/")) {
            // The endpoint requires the existing platform super-administrator policy.
            filterChain.doFilter(request, response);
            return;
        }
        if (("GET".equals(method) && ("/api/v1/report-exports/capability".equals(path)
                || "/api/v1/permission-center/report-exports".equals(path)
                || "/api/v1/permission-center/report-exports/audits".equals(path)))
            || ("POST".equals(method) && "/api/v1/report-exports/pdf".equals(path))
            || ("PUT".equals(method) && "/api/v1/permission-center/report-exports".equals(path))) {
            // Report export has tenant-specific policy and audits denials in the controller.
            filterChain.doFilter(request, response);
            return;
        }
        if (path.equals("/api/v1/shared-spaces") || path.startsWith("/api/v1/shared-spaces/")) {
            // The controller enforces tenant, member role and elevated Silo management scope.
            filterChain.doFilter(request, response);
            return;
        }
        String tokenPoolPath = "/api/v1/permission-center/token-pools/(USER|ROLE)/[^/]+";
        if (("GET".equals(method) || "PUT".equals(method)) && path.matches(tokenPoolPath)
                || "GET".equals(method) && path.matches(tokenPoolPath + "/changes")
                || "GET".equals(method) && path.equals("/api/v1/permission-center/token-pools/unresolved")
                || "POST".equals(method) && path.equals("/api/v1/permission-center/token-pools/reconcile")) {
            // The pool controller verifies tenant ownership and audits each balance change.
            filterChain.doFilter(request, response);
            return;
        }
        if (callerTaskRoute(method, path)
            && permissionCodes(request, userId).contains("workspace:chat:interact")
            && adminService.listPermissions().stream().anyMatch(permission -> "workspace:chat:interact".equals(permission.getPermissionCode())
                && "enabled".equalsIgnoreCase(permission.getStatus()))) {
            // ObjectAccessInterceptor still verifies every task ID against its persisted tenant/owner.
            filterChain.doFilter(request, response);
            return;
        }
        // New template workflows reuse maintained permission codes, independently of legacy draft POST policies.
        String capabilityPermission = templateCapabilityPermission(method, path);
        if (capabilityPermission != null) {
            boolean enabled = adminService.listPermissions().stream().anyMatch(permission ->
                capabilityPermission.equals(permission.getPermissionCode()) && "enabled".equalsIgnoreCase(permission.getStatus()));
            if (enabled && permissionCodes(request, userId).contains(capabilityPermission)) {
                filterChain.doFilter(request, response);
                return;
            }
            response.setStatus(HttpStatus.FORBIDDEN.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            objectMapper.writeValue(response.getWriter(), ApiResponse.error(403, "Template workflow permission denied"));
            return;
        }
        // The consolidated read model is shared by the existing role/resource/audit managers.
        // This exception covers these two GET routes only; mutations retain their database policies.
        if("GET".equals(method) && ("/api/v1/permission-center".equals(path) || "/api/v1/permission-center/audits".equals(path))) {
            var codes=permissionCodes(request, userId);
            if(codes.contains("system:permission-center:manage") || codes.contains("system:role:authorize") || codes.contains("system:role") && !path.endsWith("/audits")
                || codes.contains("system:resource-grants:manage") || path.endsWith("/audits") && codes.contains("audit")) {
                filterChain.doFilter(request,response);return;
            }
        }
        List<ResourcePermission> matches = adminService.listPermissions().stream()
            .filter(permission -> "enabled".equalsIgnoreCase(permission.getStatus()))
            .filter(permission -> methodMatches(permission.getHttpMethod(), method))
            .map(permission -> new ResourcePermission(permission, apiPattern(permission.getResourcePath())))
            .filter(candidate -> candidate.pattern() != null && pathMatcher.match(candidate.pattern(), path))
            .sorted(Comparator.comparing(ResourcePermission::pattern, pathMatcher.getPatternComparator(path)))
            .toList();
        if (matches.isEmpty()) {
            response.setStatus(HttpStatus.FORBIDDEN.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            objectMapper.writeValue(response.getWriter(),
                ApiResponse.error(403, "API resource has no enabled database permission policy"));
            return;
        }
        ResourcePermission required = matches.get(0);
        List<String> permissionCodes = permissionCodes(request, userId);
        if (permissionCodes.contains(required.permission().getPermissionCode())
            || callerCatalogPermissions(method, path).stream().anyMatch(permissionCodes::contains)
            || ("business".equals(request.getHeader(com.chatchat.api.workspace.WorkspaceOriginService.HEADER))
                && permissionCodes.contains("workspace:business:access")
                && (businessHistoryRoute(method, path) && permissionCodes.contains("workspace:chat:conversation")
                    || "GET".equals(method) && "/api/v1/search".equals(path)
                        && permissionCodes.contains("workspace:business:knowledge")))) {
            filterChain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), ApiResponse.error(403, "无权访问该资源"));
    }

    // The shared chat client persists history here. Leave every other data capability under its existing policy.
    static boolean businessHistoryRoute(String method, String path) {
        String root = "/api/v1/data/history";
        return switch (method) {
            case "POST" -> root.equals(path);
            case "PATCH" -> path.matches(root + "/[^/]+/[^/]+/status");
            case "DELETE" -> path.matches(root + "/[^/]+/[^/]+");
            default -> false;
        };
    }

    // Exact read routes only. Resource ACLs still filter every returned item in the controller.
    static List<String> callerCatalogPermissions(String method, String path) {
        if (!"GET".equalsIgnoreCase(method)) return List.of();
        String exploration = "workspace:data-exploration:access";
        if (path.matches("/api/v1/interactions/user-assets/[a-zA-Z0-9_-]{1,100}(/content)?")
            || path.matches("/api/v1/agent/runtime/runs/[a-zA-Z0-9_-]+/coding/[a-zA-Z0-9_-]+/visual-report"))
            return List.of(exploration);
        if (path.matches("/api/v1/ui-artifacts/[a-zA-Z0-9_-]{1,128}(/resources/[^/]+)?"))
            return List.of("workspace:chat:interact", "workspace:search:api", "capability:library", "capability:data-science", exploration);
        if ("/api/v1/ui-display/trend-semantics".equals(path))
            return List.of("workspace:chat:interact", "workspace:search:api", "capability:library", exploration);
        if (path.matches("/api/v1/interactions/resources/agents/[a-zA-Z0-9_-]{1,128}"))
            return List.of("platform:agents:published", "platform:agents:workshop", "platform:schedules:manage");
        return switch (path) {
            case "/api/v1/interactions/resources/agents" -> List.of("platform:agents:published", "platform:agents:workshop", "platform:schedules:manage");
            case "/api/v1/interactions/resources/skills" -> List.of("capability:library", "capability:data-science");
            default -> List.of();
        };
    }

    private List<String> permissionCodes(HttpServletRequest request, Object userId) {
        if (request.getAttribute(com.chatchat.api.enterprise.OpenPageService.REQUEST_SCOPE) instanceof
                com.chatchat.api.enterprise.OpenPageService.Access scope) return scope.user().permissionCodes();
        return adminService.getUserView(String.valueOf(userId)).permissionCodes();
    }

    static boolean nativeChatTaskRoute(String method, String path) {
        String task = "/api/v1/coding/tasks/runs/[A-Za-z0-9_-]{1,128}/(?:temporal-)?native-[a-f0-9]{64}";
        return "GET".equals(method) && path.matches(task + "/live-results")
            || "POST".equals(method) && path.matches(task + "/questions");
    }

    static boolean callerTaskRoute(String method, String path) {
        if (nativeChatTaskRoute(method,path)) return true;
        if("GET".equals(method) && path.matches("/api/v1/agent/knowledge/citations/[0-9a-f]{64}"))return true;
        String root = "/api/v1/agent/tasks";
        String id = "[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}";
        if ("GET".equals(method) && (root + "/runtime/todos").equals(path)) return true;
        if ("GET".equals(method)) return path.matches(root + "/" + id + "(/events(/stream)?|/result|/plan(-dag|/versions)?)?");
        return "POST".equals(method) && (root.equals(path) || path.matches(root + "/" + id + "/(cancel|retry|feedback|stage-review)")
            || path.matches(root + "/runtime/tasks/" + id + "/(confirm|reject)"));
    }

    private boolean methodMatches(String configured, String requested) {
        return configured == null || configured.isBlank() || "*".equals(configured)
            || configured.toUpperCase(Locale.ROOT).equals(requested.toUpperCase(Locale.ROOT));
    }

    static String templateCapabilityPermission(String method, String path) {
        if (path.equals("/api/v1/tool-categories") || path.startsWith("/api/v1/tool-categories/"))
            return "GET".equals(method) ? "mcp:publication:read" : "mcp:publication:edit";
        String root = "/api/v1/tool-publications/capabilities";
        if ("DELETE".equals(method) && !path.equals(root)
            && path.matches("/api/v1/tool-publications/[a-zA-Z0-9-]{1,64}")) return "mcp:publication:publish";
        // Draft PUT is the same edit permission as draft POST; keep this limited to one release ID.
        if ("PUT".equals(method) && !path.equals(root)
            && path.matches("/api/v1/tool-publications/[a-zA-Z0-9-]{1,64}")) return "mcp:publication:edit";
        if ("GET".equals(method) && (root + "/permission-catalog").equals(path)) return "system:resource-grants:manage";
        if (path.equals(root + "/agents") || path.startsWith(root + "/agents/")) {
            if (java.util.Set.of("GET", "PUT", "DELETE").contains(method)) return "platform:agents:workshop";
        }
        if ("POST".equals(method) && (path.equals(root + "/publications")
            || path.matches(root + "/publications/[a-zA-Z0-9-]{1,64}/offline"))) return "mcp:publication:publish";
        return null;
    }

    private String apiPattern(String resourcePath) {
        if (resourcePath == null || !resourcePath.startsWith(API_PREFIX)) {
            return null;
        }
        if (resourcePath.contains("*") || resourcePath.contains("?")) {
            return resourcePath;
        }
        return resourcePath.endsWith("/") ? resourcePath + "**" : resourcePath + "/**";
    }

    private String applicationPath(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    private record ResourcePermission(SysPermission permission, String pattern) {
    }
}
