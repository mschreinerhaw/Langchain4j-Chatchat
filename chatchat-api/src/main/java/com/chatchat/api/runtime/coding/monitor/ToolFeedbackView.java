package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Owner-only projection of archived, registered tool events. No raw journals or row previews. */
public final class ToolFeedbackView {
    private ToolFeedbackView() {}
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ANALYSIS = Set.of("query","explore","catalog","profile","discover",
        "get_api","get_examples","search_docs","search_error");
    private static final String PREFIX = "runtime_python_analysis_";
    // Only describe the literal call site. Never run or return arbitrary wrapper code.
    private static final Pattern CALL = Pattern.compile(
        "^\\s*(?:const|let|var)\\s+([a-zA-Z_$][\\w$]*)\\s*=\\s*await\\s+tools\\.(runtime_python_analysis_\\w+)\\s*\\(\\s*\\{");
    private static final Pattern SQL = Pattern.compile(
        "\\s*(?:sql|\"sql\"|'sql')\\s*:\\s*([\u0060'\"])((?:[^\\x60'\"\\\\]|(?!\\1)['\"\\x60]|\\\\.){1,16384}+)\\1\\s*[,}]");

    private static void projectedQuery(Map<String,Object> view, String output) {
        if (output.length()>65536) return;
        int marker=output.lastIndexOf("\n[Runtime query] ");
        try {
            var data=JSON.readTree(marker<0 ? output : output.substring(marker+17));
            if (data==null) return;
            if (data.isArray() && output.contains("\n[Runtime: preview only.")) {
                view.put("previewRows",data.size());
            } else if (data.isObject() && (marker>=0 || "analysis.query".equals(data.path("tool").asText()))) {
                if(data.path("rows").canConvertToInt())view.put("rows",data.get("rows").asInt());
                if(data.path("previewComplete").isBoolean())view.put("previewComplete",data.get("previewComplete").asBoolean());
                if(data.path("pagination").isObject())view.put("pagination",true);
            }
        } catch(java.io.IOException ignored) { /* Never display unparsed wrapper output. */ }
    }

    public static boolean supports(String tool) {
        return tool!=null && !tool.isBlank() && tool.length()<=512;
    }

    private static boolean specialized(String tool) {
        return "execute".equals(tool) || "read".equals(tool) || tool.startsWith(PREFIX) && ANALYSIS.contains(tool.substring(PREFIX.length()))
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
        if (specialized(tool)) view.putAll(specific(tool,type,event));
        if ("tool.started".equals(type)) {
            JsonNode input = decode(p.path("input"));
            if (input.isObject() && !tool.startsWith(PREFIX) && !"execute".equals(tool)) {
                var args = parameters(input,0,new int[]{40});
                args.forEach(view::putIfAbsent);
            } else if (!input.isMissingNode() && !input.isObject()) {
                view.put("input","[非结构化输入已隐藏]");
            }
        } else {
            diagnostics(view,p,"tool.failed".equals(type));
        }
        return view;
    }

    private static JsonNode decode(JsonNode node) {
        if (node.isTextual() && node.asText().stripLeading().startsWith("{")) {
            try { return JSON.readTree(node.asText()); }
            catch (java.io.IOException ignored) { /* Incomplete archive. */ }
        }
        return node;
    }

    // Unknown tools default to parameter names only. Never expose form values or request bodies.
    private static final Set<String> SAFE_FIELDS = Set.of("action","operation","name","path","fileName",
        "templateId","executionId","assetId","ref","page","pageSize","offset","limit","scriptName",
        "method","format","timeoutMs","startRow","endRow","sheet","mode","type","version","line");
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_][\\p{L}\\d_.-]{0,63}");
    private static final Pattern SENSITIVE = Pattern.compile(
        "(?i)(?:password|passwd|pwd|secret|token|cookie|authorization|api[_-]?key|captcha|sessionId|验证码|密码|口令)[\\w.-]*[\"']?\\s*[:=]\\s*[^\\r\\n]*");

    private static String clean(String value) {
        String safe=AgentWorkbenchView.visibleText(SENSITIVE.matcher(value).replaceAll("[REDACTED]"));
        return safe.length()>1024 ? safe.substring(0,1024)+"…[截断]" : safe;
    }

    private static Map<String,Object> parameters(JsonNode input,int depth,int[] budget) {
        var result=new LinkedHashMap<String,Object>();
        var fields=input.fields();
        while (fields.hasNext()) {
            if (--budget[0]<0) { result.put("…","[截断]"); break; }
            var entry=fields.next();
            String key=entry.getKey();
            if (!IDENTIFIER.matcher(key).matches()) continue;
            JsonNode value=entry.getValue();
            if (value.isObject() && depth<3 && Set.of("input","parameters","params","arguments","options").contains(key))
                result.put(key,parameters(value,depth+1,budget));
            else if (SAFE_FIELDS.contains(key) && value.isValueNode())
                result.put(key,value.isTextual()?clean(value.asText().split("[?#]",2)[0]):value);
            else result.put(key,value.isArray()?"[数组 "+value.size()+" 项]":"[已隐藏]");
        }
        return result;
    }

    private static final Pattern CODE=Pattern.compile("[A-Za-z0-9_.-]{1,96}");
    private static final Pattern PREFIX_CODE=Pattern.compile("^([A-Z][A-Z0-9_]{2,95})(?:\\s*[:：·-]\\s*|$)");
    private static String first(JsonNode node,String... keys) {
        for (String key:keys) {
            String value=node.path(key).asText("");
            if (!value.isBlank()) return value;
        }
        return "";
    }

    private static void diagnostics(Map<String,Object> view,JsonNode payload,boolean failed) {
        JsonNode data=decode(payload.path(failed?"error":"output"));
        JsonNode error=decode(data.path("error"));
        String status=first(data,"status");
        if (CODE.matcher(status).matches()) view.put("status",status);
        int exit=data.path("exitCode").asInt(payload.path("exitCode").asInt(0));
        boolean rejected=failed || error.isObject() || (error.isTextual() && !error.asText().isBlank())
            || data.path("isError").asBoolean() || !data.path("success").asBoolean(true) || exit!=0
            || !Set.of("","0","200","SUCCESS").contains(first(data,"errorCode")) || status.matches("(?i)(?:.*_)?(?:failed|error|denied|unavailable|expired|timeout)");
        if (!rejected) return;
        if (!failed) view.put("resultError",true);
        if (exit!=0) view.put("exitCode",exit);
        String code=first(error,"errorCode","code");
        if (code.isEmpty()) code=first(data,"errorCode","code");
        if (code.isEmpty()) code=first(payload,"errorCode","code");
        String message=first(error,"detail","message","reason","errorMessage");
        if (message.isEmpty()) message=first(data,"detail","message","reason","errorMessage");
        if (message.isEmpty()) message=first(payload,"errorMessage","message","reason");
        String raw=error.isTextual()?error.asText():failed?data.asText(""):"";
        var prefix=PREFIX_CODE.matcher(raw);
        if (prefix.find()) {
            if (code.isEmpty()) code=prefix.group(1);
            raw=raw.substring(prefix.end());
        }
        if (message.isEmpty()) message=raw;
        if (message.equals(code)) message="";
        if (code.isEmpty() && status.matches("[A-Z][A-Z_0-9]+") && !Set.of("FAILED","ERROR","SUCCESS","SUCCEEDED").contains(status)) code=status;
        view.remove("code");
        view.remove("error");
        view.remove("message");
        if (view.get("detail") instanceof String detail) view.put("detail",clean(detail));
        if (CODE.matcher(code).matches()) view.put("code",code);
        else view.put("fallbackCode","TOOL_FAILED");
        if (!message.isBlank() && !message.stripLeading().startsWith("{") && !message.stripLeading().startsWith("[")) {
            view.put("error",clean(message.split("(?i)\\bArguments provided:|\\n(?:Traceback|\\s*at )",2)[0].strip()));
        }
    }

    private static Map<String,Object> specific(String tool,String type,JsonNode event) {
        var p=event.path("payload");
        var view = new LinkedHashMap<String,Object>();
        var input = p.path("input");
        if ("read".equals(tool)) {
            if ("tool.started".equals(type)) pick(view,input,"path","offset","limit");
            return view;
        }
        if ("execute".equals(tool)) {
            if ("tool.started".equals(type)) {
                String code = input.path("code").asText("");
                var call = CALL.matcher(code);
                if (!call.find() || !specialized(call.group(2))) return Map.of();
                view.put("requestedTool",call.group(2));
                var sql = SQL.matcher(code).region(call.end(),code.length());
                if (sql.lookingAt() && !sql.group(2).contains("${")) {
                    String literal=sql.group(2);
                    try {
                        if ("\"".equals(sql.group(1))) literal=JSON.readValue("\""+literal+"\"",String.class);
                        else if(literal.contains("\\")) return view;
                        view.put("sql",AgentWorkbenchView.redactText(literal));
                    } catch(java.io.IOException ignored) { /* Not a literal. */ }
                }
                if (Pattern.compile("\\breturn\\s+JSON\\.stringify\\(\\s*"+Pattern.quote(call.group(1))+
                    "\\.rows\\s*\\)\\s*;?\\s*$").matcher(code).find()) view.put("returnsRowCount",true);
            } else if ("tool.completed".equals(type)) {
                String output = p.path("output").asText("");
                if (output.matches("[0-9]{1,9}")) view.put("scalar",output);
                else projectedQuery(view,output);
            }
            return view;
        }
        if ("tool.started".equals(type)) {
            if (tool.startsWith(PREFIX)) {
                if (input.path("sql").isTextual()) {
                    String sql = AgentWorkbenchView.redactText(input.path("sql").asText());
                    view.put("sql", sql.length()<=16384 ? sql : sql.substring(0,16384)+"\n[预览已截断]");
                }
                if (input.has("parameters")) view.put("parameterCount",input.path("parameters").size());
                pick(view,input,"tables","maxRows","title","resultFormat","resultPath","reportPath",
                    "engine","query","dataset","semantics","field","all","offset","limit","left","right","leftKeys","rightKeys");
            } else {
                pick(view,input,"name","operation","sheet","headerRow","startRow","endRow","startColumn","endColumn",
                    "range","path","viewport","dashboardChecks","fileName","title","theme","scene","layout","tableRef","x","y","chartType");
                if (input.path("sections").isTextual()) view.put("sectionsType","string");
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
                // Shared diagnostics handle the error text for all tools.
                if ("runtime_python_execute".equals(tool)) {
                    // Never project stderr, source lines or customer values into the summary.
                    String trace = p.path("stderr").asText("");
                    var exception = Pattern.compile("(?m)^(?:[\\w.]+\\.)?([A-Za-z]+Error): ([^\\r\\n]*)").matcher(trace);
                    while (exception.find()) {
                        String kind=exception.group(1), message=exception.group(2);
                        String detail = switch (kind) {
                            case "ValueError" -> message.startsWith("Choose one of (") && message.contains("'financial'")
                                ? "Unknown Report theme. Use financial." : "";
                            case "InvalidOperationError" -> message.contains("sum") && message.contains("dtype") && message.contains("str")
                                ? "Cannot sum text. Verify and cast numeric values first." : "";
                            case "TypeError" -> message.startsWith("tuple indices must be integers")
                                ? "Tuple indexed by name. Use a position or a named row." : "";
                            default -> "";
                        };
                        view.put("detail",kind+(detail.isEmpty()?"":": "+detail));
                    }
                }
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
