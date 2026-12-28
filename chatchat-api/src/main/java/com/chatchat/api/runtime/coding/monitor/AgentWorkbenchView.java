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
        "runtime_python_execute", "runtime_browser_test",
        "shell", "bash", "read", "write", "edit", "glob", "grep");
    static final Set<String> FILE_TOOLS = Set.of("runtime_python_files", "runtime_python_excel",
        "runtime_python_excel_inspect", "runtime_python_excel_read", "runtime_python_excel_profile", "runtime_python_excel_search");
    private AgentWorkbenchView() {}

    public static boolean publicText(JsonNode event) {
        var agent = event.path("payload").path("event");
        String type = agent.path("type").asText();
        return "text".equals(agent.path("contentType").asText()) && agent.path("text").isTextual()
            && ("content_end".equals(type) || "content_preview".equals(type) && validTextPart(agent));
    }

    public static boolean openCodeThought(JsonNode event) {
        var agent = event.path("payload").path("event");
        return "content_end".equals(agent.path("type").asText())
            && "opencode_thought".equals(agent.path("contentType").asText())
            && validTextPart(agent) && agent.path("text").isTextual();
    }

    private static boolean validTextPart(JsonNode agent) {
        return agent.path("part").asText().matches("ses_[A-Za-z0-9_-]{1,128}:msg_[A-Za-z0-9_-]{1,128}:[0-9]{1,16}");
    }

    public static Map<String, Object> observation(JsonNode event) {
        var body = new LinkedHashMap<String, Object>();
        var payload = event.path("payload");
        switch (event.path("eventType").asText()) {
            case "native.event" -> {
                if (openCodeThought(event)) {
                    var agent = payload.path("event");
                    copyText(body, "thought", agent.path("text"));
                    body.put("textPart", agent.path("part").asText());
                } else if (publicText(event)) {
                    var agent = payload.path("event");
                    copyText(body, "text", agent.path("text"));
                    if (validTextPart(agent)) {
                        body.put("textPart", agent.path("part").asText());
                        body.put("textPreview", "content_preview".equals(agent.path("type").asText()));
                    }
                }
            }
            case "turn.completed" -> {
                copyText(body, "text", payload.path("text"));
                copyText(body, "reason", payload.path("reason"));
            }
            case "agent.child.session" -> {
                if (!payload.path("nativeSessionId").asText().matches("ses_[A-Za-z0-9_-]{1,128}")) break;
                String state = payload.path("state").asText();
                if (!Set.of("created", "running", "completed", "failed", "cancelled").contains(state)) break;
                body.put("nativeSessionId", payload.path("nativeSessionId").asText());
                if (payload.path("parentSessionId").asText().matches("ses_[A-Za-z0-9_-]{1,128}"))
                    body.put("parentSessionId", payload.path("parentSessionId").asText());
                body.put("state", state);
            }
            case "context.configured" -> {
                String state = payload.path("guideState").asText("");
                if (state.matches("STARTED|VERIFIED|FAILED|SKIPPED")) {
                    body.put("guideState", state);
                    String reason = payload.path("guideReason").asText("");
                    if (reason.matches("[A-Z_]{1,32}")) body.put("guideReason", reason);
                    String digest = payload.path("guideHash").asText("");
                    if ("VERIFIED".equals(state) && digest.matches("[a-f0-9]{64}")) {
                        body.put("guideHash", digest);
                        String guide = payload.path("guideText").asText("");
                        if (guide.length() <= 16384 && guide.startsWith("# Analysis Workspace\n")
                                && guide.endsWith("<!-- end runtime analysis brief -->")) body.put("guideText", guide);
                    }
                }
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
                if (!(LOCAL_TOOLS.contains(tool) || FILE_TOOLS.contains(tool))) break;
                if (payload.path("nativeSessionId").asText().matches("ses_[A-Za-z0-9_-]{1,128}"))
                    body.put("nativeSessionId", payload.path("nativeSessionId").asText());
                var input = payload.path("input");
                if (FILE_TOOLS.contains(tool)) {
                    fileObservation(body, event.path("eventType").asText(), input, payload);
                    break;
                }
                var paths = new ArrayList<String>();
                if ("runtime_browser_test".equals(tool)) {
                    copyText(body, "viewport", input.path("viewport"));
                    for (var asset : input.path("assets")) addPath(paths, asset);
                }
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
                if (Set.of("runtime_python_execute", "shell", "bash").contains(tool)) {
                    if (payload.path("exitCode").isIntegralNumber()) body.put("exitCode", payload.path("exitCode").asInt());
                    copyText(body, "signal", payload.path("signal"));
                    if (payload.path("stderr").isTextual()) {
                        var lines = payload.path("stderr").asText().lines().toList();
                        copyText(body, "stderr", String.join("\n", lines.subList(Math.max(0, lines.size() - 10), lines.size())));
                    }
                }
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

    // File tool responses can contain actual data. Project only fixed labels and error codes.
    private static void fileObservation(Map<String, Object> body, String event, JsonNode input, JsonNode payload) {
        if ("tool.started".equals(event)) {
            String operation = input.path("operation").asText(input.has("compareWith") ? "compare" : input.has("name") ? "preview" : "list");
            operation = switch (payload.path("toolName").asText()) {
                case "runtime_python_excel" -> "workbook";
                case "runtime_python_excel_inspect" -> "inspect";
                case "runtime_python_excel_read" -> "range";
                case "runtime_python_excel_profile" -> "profile";
                case "runtime_python_excel_search" -> "search";
                default -> operation;
            };
            body.put("result", switch (operation) {
                case "inspect" -> "查看工作表目录";
                case "range" -> "读取工作表范围";
                case "search" -> "定位匹配单元格";
                case "profile" -> input.has("sheet") ? "统计指定工作表" : "统计多个工作表";
                case "workbook" -> input.path("allSheets").asBoolean() ? "统计多个工作表" :
                    input.has("sheet") ? "统计指定工作表" : "查看工作表目录";
                case "list" -> "查看已挂载文件";
                case "compare" -> "比较文件版本";
                case "preview" -> "预览文件";
                case "first" -> "读取首行";
                case "stats" -> "统计字段";
                case "recent" -> "复用文件回执";
                default -> "检查文件";
            });
        } else if ("tool.failed".equals(event)) {
            String message = payload.path("error").asText("");
            var reasons = Map.of(
                "AMBIGUOUS_FILE", "存在同名文件，请使用完整挂载路径。",
                "DISTINCT_FILES_REQUIRED", "无法唯一确定两个版本，请指定两个不同的挂载路径。",
                "DATASET_NOT_FOUND", "未找到所选文件，请核对当前挂载清单。",
                "DATASET_INCOMPLETE", "数据集不完整。",
                "UNSUPPORTED_ENCODING", "文件编码无法识别。",
                "SCHEMA_MISMATCH", "文件校验或解析失败，请检查版本、表头和分隔符。",
                "RESOURCE_LIMIT", "文件回执过大，请缩小字段范围。",
                "INVALID_REQUEST", "文件工具参数无效，请检查操作和路径。",
                "RECEIPT_UNAVAILABLE", "当前文件版本没有可复用的回执。");
            body.put("error", reasons.entrySet().stream().filter(e -> message.contains(e.getKey()))
                .map(e -> e.getKey() + " · " + e.getValue()).findFirst().orElse("文件检查失败，未返回可识别的错误码。"));
        } else {
            boolean cached = payload.path("output").asText("").startsWith("{\"cached\":true");
            body.put("result", cached ? "已复用文件检查回执" : "文件检查完成");
        }
    }

    private static void addPath(List<String> paths, JsonNode node) {
        if (node.isTextual()) addPath(paths, node.asText());
    }

    private static void addPath(List<String> paths, String value) {
        if (paths.size() >= 40) return;
        if (value.startsWith("/tmp/opencode/")) value = value.substring("/tmp/opencode/".length());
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
