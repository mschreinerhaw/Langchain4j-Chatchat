package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Browser projection of native observations. Raw provider and Core journals stay private. */
public final class AgentWorkbenchView {
    private static final int LIMIT = 8192;
    private static final Set<String> LOCAL_TOOLS = Set.of(
        "read_files", "list_files", "search_files", "search_codebase", "editor", "apply_patch", "execute_command", "run_commands",
        "runtime_python_execute", "read", "edit", "glob", "grep");
    private AgentWorkbenchView() {}

    public static boolean publicText(JsonNode event) {
        var agent = event.path("payload").path("event");
        return "text".equals(agent.path("contentType").asText())
            && "content_end".equals(agent.path("type").asText()) && agent.path("text").isTextual();
    }

    public static Map<String, Object> observation(JsonNode event) {
        var body = new LinkedHashMap<String, Object>();
        var payload = event.path("payload");
        switch (event.path("eventType").asText()) {
            case "native.event" -> {
                if (publicText(event)) copyText(body, "text", payload.path("event").path("text"));
            }
            case "turn.completed" -> {
                copyText(body, "text", payload.path("text"));
                copyText(body, "reason", payload.path("reason"));
            }
            case "context.configured" -> {
                if (payload.path("contextWindow").isIntegralNumber()) body.put("contextWindow", payload.path("contextWindow").asLong());
                copyText(body, "model", payload.path("model"));
            }
            case "command.started", "command.completed" -> {
                copyText(body, "recordId", payload.path("recordId"));
                copyText(body, "executable", payload.path("command").path("executable"));
                var args = payload.path("command").path("args");
                if (args.isArray()) copyText(body, "arguments", args.toString());
            }
            case "tool.started", "tool.completed", "tool.failed" -> {
                String tool = payload.path("toolName").asText();
                if (!LOCAL_TOOLS.contains(tool)) break;
                var input = payload.path("input");
                var paths = new ArrayList<String>();
                for (String field : List.of("path", "filePath", "file_path", "directory")) addPath(paths, input.path(field));
                for (var file : input.path("files")) addPath(paths, file.isTextual() ? file : file.path("path"));
                for (String field : List.of("command", "regex", "pattern", "query", "action", "mode"))
                    copyText(body, field, input.path(field));
                if ("run_commands".equals(tool) && input.path("commands").isArray())
                    copyText(body, "command", input.path("commands").toString());
                for (String field : List.of("patch", "diff")) {
                    copyText(body, field, input.path(field));
                    var patch = input.path(field);
                    if (patch.isTextual()) patch.asText().lines().limit(400).forEach(line -> {
                        for (String prefix : List.of("*** Update File: ", "*** Add File: ", "*** Delete File: ", "*** Move to: "))
                            if (line.startsWith(prefix)) addPath(paths, line.substring(prefix.length()));
                    });
                }
                if (!paths.isEmpty()) body.put("paths", paths.stream().distinct().limit(40).toList());
                copyText(body, "error", payload.path("error"));
                var output = payload.path("output");
                if (output.isTextual() && !Set.of("read_files", "read").contains(tool)) copyText(body, "result", output);
                if (output.isArray() && Set.of("editor", "apply_patch").contains(tool))
                    for (var item : output) {
                        if ("text".equals(item.path("type").asText())) {
                            copyText(body, "result", item.path("text"));
                            if (body.containsKey("result")) break;
                        }
                    }
            }
            default -> {}
        }
        return body;
    }

    private static void addPath(List<String> paths, JsonNode node) {
        if (node.isTextual()) addPath(paths, node.asText());
    }

    private static void addPath(List<String> paths, String value) {
        if (paths.size() >= 40) return;
        if (value.startsWith("/workspace/")) value = value.substring("/workspace/".length());
        if (value.startsWith("./")) value = value.substring(2);
        if (value.length() <= 320 && value.matches("[\\p{L}\\p{N}_ .@()+-]+(?:/[\\p{L}\\p{N}_ .@()+-]+)*")
                && java.util.Arrays.stream(value.split("/")).noneMatch(part -> part.startsWith(".")))
            paths.add(value);
    }

    private static void copyText(Map<String, Object> body, String field, JsonNode node) {
        if (node.isTextual()) copyText(body, field, node.asText());
    }

    private static void copyText(Map<String, Object> body, String field, String value) {
        if (value == null || value.isBlank()) return;
        body.put(field, visibleText(value));
    }

    public static String visibleText(String value) {
        String safe = redactText(value);
        return safe.length() <= LIMIT ? safe : safe.substring(0, LIMIT) + "\n[预览已截断]";
    }

    public static String redactText(String value) {
        return value
            .replaceAll("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+", "Bearer [REDACTED]")
            .replaceAll("(?i)([\\w.-]*(?:password|passwd|secret|api[_-]?key|access[_-]?token|authorization)[\\w.-]*[\"']?\\s*[:=]\\s*)[^\\r\\n]+", "$1[REDACTED]")
            .replaceAll("(?i)([a-z][a-z0-9+.-]*://)[^/\\s:@]+:[^/\\s@]+@", "$1[REDACTED]@")
            .replaceAll("(?<![\\w:/])/workspace(?=[\\s\"',):\\]}]|$)", ".")
            .replaceAll("(?i)(?:[A-Z]:[\\\\/]|(?<![\\w:/])/(?:mnt|run|tmp|home|root|srv|app|var|etc|opt|workspace|workspaces|data|usr)/)[^\\s\"'<>]*", "[路径已隐藏]");
    }
}
