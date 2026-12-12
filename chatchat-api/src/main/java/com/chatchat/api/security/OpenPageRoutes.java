package com.chatchat.api.security;

import com.chatchat.api.enterprise.OpenPageService.Access;

/** Business routes reviewed for session-owned resources. All other APIs are closed to page tokens. */
final class OpenPageRoutes {
    private static final String ID = "[a-zA-Z0-9_-]{1,128}";
    private static final String BUSINESS_NOTES = "/api/v1/workspaces/business/notes/(guides|outcomes)";

    private OpenPageRoutes() {}

    static boolean allows(Access scope, String method, String path, String requestedWorkspace) {
        if (requestedWorkspace != null && !scope.settings().workspace().equals(requestedWorkspace)) return false;
        if (workspaceFeature(scope, method, path)) return true;
        return switch (method) {
            case "GET" -> path.equals("/api/v1/open-pages/session")
                || path.equals("/api/v1/workspaces") || path.equals("/api/v1/workspaces/preferences")
                || path.equals("/api/v1/workspaces/" + scope.settings().workspace() + "/manifest")
                || path.matches("/api/v1/conversations/(user/" + ID + "(/summaries(/page)?)?|" + ID + ")")
                || path.equals("/api/v1/interactions/modes")
                || path.matches("/api/v1/agent/tasks/" + ID + "(/(result|events|events/stream|plan|plan-dag|plan/versions))?")
                || path.equals("/api/v1/interactions/user-assets")
                || path.matches("/api/v1/interactions/user-assets/(space|" + ID + "(/(rows|content|report-bundle|markdown-zip))?)")
                || path.matches("/api/v1/ui-artifacts/" + ID + "(/resources/" + ID + ")?")
                || path.equals("/api/v1/report-exports/capability")
                || path.matches("/api/v1/workspaces/context/(CONVERSATION|TASK|UI_ARTIFACT)/" + ID);
            case "POST" -> path.equals("/api/v1/open-pages/logout") || path.equals("/api/v1/conversations")
                || path.equals("/api/v1/images/upload")
                || path.equals("/api/v1/interactions/user-assets") || path.equals("/api/v1/agent/tasks")
                || path.equals("/api/v1/report-exports/pdf")
                || path.equals("/api/v1/interactions/chat") || path.equals("/api/v1/interactions/chat/stream")
                || path.matches("/api/v1/agent/tasks/" + ID + "/cancel");
            case "PUT" -> path.equals("/api/v1/workspaces/preferences");
            case "DELETE" -> path.matches("/api/v1/conversations/" + ID);
            default -> false;
        };
    }

    static boolean workspaceFeature(Access scope, String method, String path) {
        var permissions = scope.user().permissionCodes();
        if (permissions.contains("workspace:chat:interact")
            && ApiPermissionAuthorizationFilter.nativeChatTaskRoute(method,path)) return true;
        if ("GET".equals(method) && permissions.contains("workspace:chat:interact")
            && (path.equals("/api/v1/ui-display/trend-semantics")
                || path.equals("/api/v1/agent/tasks/runtime/todos")
                || path.matches("/api/v1/interactions/resources/agents(/" + ID + ")?"))) return true;
        if (!"business".equals(scope.settings().workspace()) || !permissions.contains("workspace:business:access"))
            return false;
        if (permissions.contains("workspace:chat:conversation")
            && (ApiPermissionAuthorizationFilter.businessHistoryRoute(method, path)
                || "DELETE".equals(method) && path.matches("/api/v1/conversations/" + ID + "/messages/" + ID)
                || "PATCH".equals(method) && path.matches("/api/v1/conversations/" + ID + "/messages/" + ID + "/visualization-preference")))
            return true;
        if ("POST".equals(method)) {
            if (permissions.contains("capability:data-science:images")
                && path.matches("/api/v1/interactions/user-assets/" + ID + "/image-analysis")) return true;
            if (permissions.contains("workspace:chat:interact")
                && path.matches("/api/v1/agent/tasks/" + ID + "/feedback")) return true;
        }
        return switch (method) {
            case "GET" -> path.matches(BUSINESS_NOTES)
                || (permissions.contains("capability:library") && path.equals("/api/v1/interactions/resources/skills"))
                || (permissions.contains("workspace:business:knowledge")
                    && (path.equals("/api/v1/search") || path.equals("/api/v1/workspaces/business/knowledge-bases")));
            case "POST" -> path.matches(BUSINESS_NOTES);
            case "PUT", "DELETE" -> path.matches(BUSINESS_NOTES + "/" + ID);
            default -> false;
        };
    }
}
