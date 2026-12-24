package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Owner-only projection of archived, registered tool events. No raw journals or row previews. */
public final class ToolFeedbackView {
    private ToolFeedbackView() {}
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ANALYSIS = Set.of("query","explore","catalog","profile","discover",
        "get_api","get_examples","search_docs","search_error");
    private static final String PREFIX = "runtime_python_analysis_";
    public static boolean supports(String tool) {
        return tool.startsWith(PREFIX) && ANALYSIS.contains(tool.substring(PREFIX.length()))
            || AgentWorkbenchView.FILE_TOOLS.contains(tool)
            || Set.of("runtime_python_frontend_generate_report","runtime_python_frontend_generate_chart",
                      "runtime_python_dashboard","runtime_python_execute","runtime_browser_test").contains(tool);
    }

    public static Map<String,Object> project(JsonNode event, Map<String,Object> row) {
        String tool = event.path("payload").path("toolName").asText();
        String type = event.path("eventType").asText();
        var p = event.path("payload");
        if (!supports(tool) || !tool.equals(row.get("tool")) || !type.equals(row.get("nativeEventType"))
            || !Set.of("tool.started","tool.completed","tool.failed").contains(type)
            || !event.path("eventId").asText().equals(String.valueOf(row.get("nativeEventId")))
            || p.path("toolCallId").asText().isBlank() || !p.path("toolCallId").asText().equals(row.get("toolCallId")))
            return Map.of();
        var view = new LinkedHashMap<String,Object>();
        var input = p.path("input");
        if ("tool.started".equals(type)) {
            if (tool.startsWith(PREFIX)) {
                if (input.path("sql").isTextual()) {
                    String sql = AgentWorkbenchView.redactText(input.path("sql").asText());
                    view.put("sql", sql.length()<=16384 ? sql : sql.substring(0,16384)+"\n[预览已截断]");
                }
                if (input.has("parameters")) view.put("parameterCount",input.path("parameters").size());
                pick(view,input,"tables","maxRows","title","resultFormat","resultPath","reportPath",
                    "engine","query","dataset","all","offset","limit","left","right","leftKeys","rightKeys");
            } else {
                pick(view,input,"name","operation","sheet","headerRow","startRow","endRow","startColumn","endColumn",
                    "range","path","viewport","dashboardChecks","fileName","title","theme","scene","layout","tableRef","x","y","chartType");
                if (input.path("sections").isArray()) {
                    var sections = JSON.createArrayNode();
                    for (var s : input.path("sections")) {
                        if (sections.size()>=20) break;
                        var part = new LinkedHashMap<String,Object>();
                        pick(part,s,"title","component","tableRef","fields","columns","x","y","chartType","intent");
                        if (s.has("charts")) part.put("charts",s.path("charts").size());
                        sections.add(JSON.valueToTree(part));
                    }
                    view.put("sections",AgentWorkbenchView.visibleText(sections.toString()));
                }
            }
        } else if (AgentWorkbenchView.FILE_TOOLS.contains(tool)) {
            view.putAll(AgentWorkbenchView.observation(event));
        } else {
            JsonNode raw = "tool.failed".equals(type) ? p.path("error") : p.path("output");
            JsonNode data = raw;
            if (raw.isTextual()) {
                try { data = JSON.readTree(raw.asText()); }
                catch (java.io.IOException ignored) { data = null; }
            }
            if (data!=null && data.isObject()) {
                pick(view,data,"status","code","detail","error","message","durationMs","computation","reuseSource",
                    "rows","fields","resultTable","resultFormat","previewComplete","evidenceNote","reuseFeedback",
                    "reference","docs","recovery","query","engine","source","matched","exitCode","viewport",
                    "errors","correctedRefs","next");
                if (tool.startsWith(PREFIX) && Set.of("get_api","get_examples","search_docs","search_error").contains(tool.substring(PREFIX.length())))
                    pick(view,data,"results","matches","entries","signature","examples","content","items","text","documentation");
                if (data.has("report")) pick(view,data.path("report"),"path","revision","sections","charts","chartTypes","evidence","validation");
                if (data.has("resultRef")) pick(view,data.path("resultRef"),"path","sha256");
                if (data.path("tables").isArray()) {
                    var tables = JSON.createArrayNode();
                    for (var table : data.path("tables")) {
                        if (tables.size()>=32) break;
                        var part = new LinkedHashMap<String,Object>();
                        pick(part,table,"tableName","sheet","headerRow","fields","sampleFields","rowCount");
                        tables.add(JSON.valueToTree(part));
                    }
                    view.put("tables",AgentWorkbenchView.visibleText(tables.toString()));
                }
            } else if ("tool.failed".equals(type) && raw.isTextual()) {
                view.put("error",AgentWorkbenchView.visibleText(raw.asText()));
            }
        }
        return view;
    }
    private static void pick(Map<String,Object> target, JsonNode node, String... fields) {
        for (String key : fields) {
            JsonNode value = node.get(key);
            if (value==null || value.isNull()) continue;
            if (value.isBoolean()) target.put(key,value.booleanValue());
            else if (value.isNumber()) target.put(key,value.numberValue());
            else target.put(key,AgentWorkbenchView.visibleText(value.isTextual()?value.asText():value.toString()));
        }
    }
}
