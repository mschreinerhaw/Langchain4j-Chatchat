package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.skills.model.SkillDefinition;
import java.util.List;
import java.util.Map;

/** Classifies the current turn. Installed capabilities are candidates, never an authorization decision. */
public final class TaskRouter {
    public enum Type { CHAT, FILE_ANALYSIS, MCP_ANALYSIS, CODING }

    public record Route(Type type, boolean attachments, boolean mcp, boolean execution,
                        boolean report, String reason, long routingMs, int routingModelRequests) {}

    private TaskRouter() {}

    public static boolean hasAttachments(InteractionRequest request) {
        return !currentAttachments(request).isEmpty();
    }

    public static List<String> currentAttachments(InteractionRequest request) {
        return attachmentIds(input(request).get("__userAssetIds"));
    }

    public static List<String> availableAttachments(InteractionRequest request, InteractionContext context) {
        var current = currentAttachments(request);
        if (!current.isEmpty() || context.history() == null) return current;
        for (int i = context.history().size() - 1; i >= 0; i--) {
            var message = context.history().get(i);
            if (!"assistant".equals(message.role()) || message.memoryContext() == null) continue;
            var previous = attachmentIds(message.memoryContext().get("turnAttachmentIds"));
            if (!previous.isEmpty()) return previous;
        }
        return List.of();
    }

    public static void selectAttachments(InteractionRequest request, InteractionContext context) {
        var selected = availableAttachments(request, context);
        if (selected.isEmpty()) throw new IllegalArgumentException("请为本轮选择要分析的附件。");
        var values = new java.util.LinkedHashMap<>(input(request));
        values.put("__userAssetIds", selected);
        request.setToolInput(values);
    }

    public static void withoutAttachments(InteractionRequest request) {
        if (!input(request).containsKey("__userAssetIds")) return;
        var values = new java.util.LinkedHashMap<>(input(request));
        values.remove("__userAssetIds");
        request.setToolInput(values);
    }

    private static List<String> attachmentIds(Object value) {
        if (!(value instanceof List<?> ids) || ids.isEmpty()) return List.of();
        if (ids.stream().anyMatch(id -> !(id instanceof String text) || text.isBlank()))
            throw new IllegalArgumentException("附件标识无效。");
        return ids.stream().map(String.class::cast).toList();
    }

    public static boolean explicitTool(InteractionRequest request) {
        return request.getToolName() != null && !request.getToolName().isBlank();
    }

    public static boolean needsClassification(InteractionRequest request, InteractionContext context, SkillDefinition skill) {
        return !availableAttachments(request, context).isEmpty() || skill != null
            || Boolean.TRUE.equals(input(request).get("documentWorkflow"));
    }

    public static boolean publicWebSearchRequested(InteractionRequest request, InteractionContext context) {
        return Boolean.TRUE.equals(input(request).get("webSearch")) && availableAttachments(request, context).isEmpty();
    }

    static Route publicWebSearch(long routingMs, int routingRequests) {
        return new Route(Type.MCP_ANALYSIS, false, true, false, false, "PUBLIC_WEB_SEARCH", routingMs, routingRequests);
    }

    public static boolean publicWebSearch(Route route) {
        return "PUBLIC_WEB_SEARCH".equals(route.reason());
    }

    public static Route direct() {
        return new Route(Type.CHAT, false, false, false, false, "DIRECT_MODEL", 0, 0);
    }

    public static Route selected(InteractionRequest request, InteractionContext context) {
        var plan = context.problemAnalysisPlan();
        boolean files = hasAttachments(request) || plan != null && plan.fileAnalysis() != null;
        return new Route(Type.MCP_ANALYSIS, files, true, true, reportRequested(request),
            plan == null ? "EXPLICIT_TOOL" : "ACCEPTED_PLAN", 0, 0);
    }

    static void reportRoute(InteractionRequest request, Route route) {
        if (request.getRouteObserver() != null) request.getRouteObserver().accept(route);
    }

    public static boolean reportRequested(InteractionRequest request) {
        return "visual".equals(input(request).get("reportMode"));
    }

    private static Map<String, Object> input(InteractionRequest request) {
        return request.getToolInput() == null ? Map.of() : request.getToolInput();
    }
}
