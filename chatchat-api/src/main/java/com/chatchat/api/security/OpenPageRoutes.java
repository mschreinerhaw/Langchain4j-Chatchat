package com.chatchat.api.security;

import com.chatchat.api.enterprise.OpenPageService.Access;

/** Business routes reviewed for session-owned resources. All other APIs are closed to page tokens. */
final class OpenPageRoutes {
    private static final String ID = "[a-zA-Z0-9_-]{1,128}";

    private OpenPageRoutes() {}

    static boolean allows(Access scope, String method, String path, String requestedWorkspace) {
        if (requestedWorkspace != null && !scope.settings().workspace().equals(requestedWorkspace)) return false;
        return switch (method) {
            case "GET" -> path.equals("/api/v1/open-pages/session")
                || path.equals("/api/v1/workspaces") || path.equals("/api/v1/workspaces/preferences")
                || path.equals("/api/v1/workspaces/" + scope.settings().workspace() + "/manifest")
                || path.matches("/api/v1/conversations/(user/" + ID + "(/summaries(/page)?)?|" + ID + ")")
                || path.equals("/api/v1/interactions/modes")
                || path.matches("/api/v1/agent/tasks/" + ID + "(/(result|events|events/stream|plan|plan-dag|plan/versions))?")
                || path.equals("/api/v1/interactions/user-assets")
                || path.matches("/api/v1/interactions/user-assets/(space|" + ID + "(/(rows|content|report-bundle))?)")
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
}
