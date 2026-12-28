package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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


    // Chat receives only a closed operation vocabulary and anonymous SDK table aliases.
    // A Code Mode call site describes intent, not proof of a downstream dispatch.
    private static final Pattern INNER_TOOL = Pattern.compile(
        "^\\s*(?:(?:const|let|var)\\s+[\\w$]+\\s*=\\s*|return\\s+)?(?:await\\s+)?tools\\.([a-z_]{1,96})\\s*\\(");
    private static final Pattern SOURCES = Pattern.compile("(?i)\\b(?:from|join)\\s+(s[0-9]{1,4})(?=\\s|[,);]|$)");
    private static final Pattern AGGREGATE = Pattern.compile("\\b(?:count|sum|avg|min|max)\\s*\\(");
    private static final Pattern SQL_TEXT = Pattern.compile("'(?:[^']*+)'|--[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL);

    // Project only an SDK query or a static Code Mode query. Never send the wrapper or result rows.
    private static final Pattern PRIVATE_SQL = Pattern.compile(
        "'(?:''|[^'])*+'|\"(?:\"\"|[^\"])*+\"|--[^\\r\\n]*|/\\*.*?\\*/|(?<![\\p{L}_0-9])\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?",
        Pattern.DOTALL);
    private static final Pattern QUERY_OPTIONS = Pattern.compile(
        "\\s*(?:['\"]?tables['\"]?\\s*:\\s*\\{[\\w\\s'\":,.-]{0,2048}+\\}|['\"]?(?:limit|offset)['\"]?\\s*:\\s*\\d+)\\s*,");
    public static String sqlPreview(String tool, JsonNode input) {
        String sql;
        if ((PREFIX+"query").equals(tool)) sql=input.path("sql").asText("");
        else if ("execute".equals(tool)) {
            String code=input.path("code").asText("");
            if(code.length()>65536)return "";
            var inner=INNER_TOOL.matcher(code);
            if(!inner.find() || !(PREFIX+"query").equals(inner.group(1)))return "";
            int i=inner.end();
            while(i<code.length() && Character.isWhitespace(code.charAt(i)))i++;
            if(i>=code.length() || code.charAt(i)!='{')return "";
            int offset=i+1;
            var option=QUERY_OPTIONS.matcher(code);
            while(option.region(offset,code.length()).lookingAt())offset=option.end();
            var literal=SQL.matcher(code).region(offset,code.length());
            if(!literal.lookingAt())return "";
            sql=literal.group(2);
            if("\"".equals(literal.group(1))) {
                try { sql=JSON.readValue("\""+sql+"\"",String.class); }
                catch(java.io.IOException invalid){ return ""; }
            }
        } else return "";
        if(sql.length()>16384 || sql.contains("$") || sql.contains("\\") || sql.contains("\u0060"))return "";
        String safe=PRIVATE_SQL.matcher(sql).replaceAll(m ->
            m.group().startsWith("--") || m.group().startsWith("/*") ? " " : "?").strip();
        if(safe.contains("'") || safe.contains("\"") || safe.contains("/*") || safe.contains("*/")
            || !safe.matches("(?is)^(select|with)\\b.*"))return "";
        safe=AgentWorkbenchView.redactText(SENSITIVE.matcher(safe).replaceAll("[REDACTED]"));
        return safe.length()>8192?safe.substring(0,8192)+"\n[SQL 预览已截断]":safe;
    }

    public static String analysisAction(String tool, JsonNode input) {
        String sql = "";
        if ("execute".equals(tool)) {
            String code = input.path("code").asText("");
            if (code.length() > 65536) return "";
            var inner = INNER_TOOL.matcher(code);
            if (!inner.find()) return "";
            tool = inner.group(1);
            if ((PREFIX+"query").equals(tool)) {
                int brace=inner.end();
                while(brace<code.length() && Character.isWhitespace(code.charAt(brace))) brace++;
                if(brace<code.length() && code.charAt(brace)=='{'){
                    var literal=SQL.matcher(code).region(brace+1,code.length());
                    if(literal.lookingAt() && !literal.group(2).contains("$"+"{")) sql=literal.group(2);
                }
            }
        } else if ((PREFIX+"query").equals(tool)) {
            sql = input.path("sql").asText("");
        }
        if (sql.isBlank() || sql.length()>16384) {
            if (tool.startsWith("runtime_direct_")) tool=tool.substring("runtime_direct_".length());
            return switch(tool) {
                case "runtime_python_analysis_query" -> "SQL";
                case "runtime_python_analysis_catalog","runtime_python_analysis_discover","runtime_python_analysis_profile" -> "CATALOG";
                case "market_get_history" -> "HISTORY";
                case "market_get_snapshot","market_get_indicators" -> "MARKET";
                case "market_search","market_resolve_security" -> "LOOKUP";
                case "web_search","web_fetch" -> "WEB";
                case "runtime_python_execute" -> "PYTHON";
                case "runtime_python_frontend_generate_report" -> "REPORT";
                case "runtime_python_frontend_generate_chart" -> "CHART";
                case "runtime_analysis_diagnose" -> "DIAGNOSE";
                default -> "";
            };
        }
        String text=SQL_TEXT.matcher(sql).replaceAll(" ").toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+"," ");
        String action=text.contains("group by")?"GROUP":AGGREGATE.matcher(text).find()?"AGGREGATE":
            text.contains(" join ")?"JOIN":text.contains(" where ")?"FILTER":"DETAIL";
        var sources=new LinkedHashSet<String>();
        var tables=SOURCES.matcher(text);
        while(sources.size()<4 && tables.find()) sources.add(tables.group(1));
        return sources.isEmpty()?action:action+":"+String.join(",",sources);
    }

    public static Integer projectedRowCount(String output) {
        var facts = new LinkedHashMap<String,Object>();
        projectedQuery(facts,output);
        return facts.get("rows") instanceof Integer rows && rows>=0 ? rows : null;
    }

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

    private static boolean matches(JsonNode event, Map<String,Object> row) {
        String tool = event.path("payload").path("toolName").asText();
        String type = event.path("eventType").asText();
        var p = event.path("payload");
        return supports(tool) && tool.equals(row.get("tool")) && type.equals(row.get("nativeEventType"))
            && Set.of("tool.started","tool.completed","tool.failed").contains(type)
            && event.path("eventId").asText().equals(String.valueOf(row.get("nativeEventId")))
            && !p.path("toolCallId").asText().isBlank() && p.path("toolCallId").asText().equals(row.get("toolCallId"));
    }

    // Diagnostic downloads use the same owner-scoped archive and event identity checks as previews.
    public static Map<String,Object> audit(JsonNode event,Map<String,Object> row) {
        if (!matches(event,row)) return Map.of("archive","IDENTITY_MISMATCH");
        var payload=event.path("payload");
        var result=new LinkedHashMap<String,Object>();
        result.put("archive","AVAILABLE");
        var preview=project(event,row);
        var diagnostics=new LinkedHashMap<String,Object>();
        for (String key:List.of("code","fallbackCode","resultError","status","detail","error","exitCode","parameterCount"))
            if (preview.containsKey(key)) diagnostics.put(key,preview.get(key));
        if (!diagnostics.isEmpty()) result.put("diagnostics",diagnostics);
        var frames=new LinkedHashSet<String>();
        for (String key:List.of("input","output","error","stderr","stack","stackTrace","exitCode","signal","durationMs")) {
            JsonNode raw=payload.path(key);
            if (raw.isMissingNode() || raw.isNull()) continue;
            boolean trace=Set.of("stderr","stack","stackTrace").contains(key);
            if (trace || key.equals("error")) stackFrames(raw.asText(),frames);
            if (raw.isTextual()) {
                int size=raw.textValue().length();
                result.put(key+"Chars",size);
                int limit=switch(key) {case "output" -> 16384; case "error" -> 2048; case "stderr" -> 4096; default -> Integer.MAX_VALUE;};
                if (size>=limit) result.put(key+"PossiblyTruncated",true);
            }
            if (trace) continue;
            JsonNode node=decode(raw);
            if (key.equals("error") && node.isTextual()) continue;
            if (node.isTextual() && key.equals("output") && node.asText().matches("-?[0-9]{1,9}|true|false"))
                result.put(key,node.asText());
            else if (key.equals("input") && payload.path("toolName").asText().startsWith(PREFIX) && node.isObject()) {
                var input=((com.fasterxml.jackson.databind.node.ObjectNode)node).deepCopy();
                input.remove("parameters");
                result.put(key,inspect(input,key,0,new int[]{160},result));
            } else result.put(key,inspect(node,key,0,new int[]{160},result));
        }
        if (payload.path("truncated").asBoolean()) result.put("sourceTruncated",true);
        if (!frames.isEmpty()) result.put("stackFrames",frames);
        if (preview.get("sql") instanceof String sql) result.put("sql",AgentWorkbenchView.redactText(SENSITIVE.matcher(sql).replaceAll("[REDACTED]")));
        return result;
    }

    // Stack locations only. Never export source lines, locals, absolute host paths or bare stderr.
    private static final Pattern FRAME=Pattern.compile(
        "(?m)^\\s*File \"(?:[^\"\\r\\n]*[/\\\\])?([\\w.-]+)\", line (\\d+)(?:, in ([\\w.<>]+))?|^\\s*at ([\\w.$<>]+)\\(([\\w.-]+:\\d+)\\)");
    private static void stackFrames(String trace,Set<String> frames) {
        var matcher=FRAME.matcher(trace);
        while (frames.size()<32 && matcher.find())
            frames.add(matcher.group(1)==null ? matcher.group(4)+" ("+matcher.group(5)+")"
                : matcher.group(1)+":"+matcher.group(2)+(matcher.group(3)==null?"":" "+matcher.group(3)));
    }

    private static final Set<String> CONTAINERS=Set.of("parameters","params","input","arguments","options","output",
        "result","metadata","pagination","error","errors","validation","steps","results","report","resultRef","tables");
    private static final Set<String> METRICS=Set.of("exitCode","durationMs","rows","rowCount","total","count","size",
        "success","ok","isError","previewComplete","truncated","hasNext","hasMore","bytes","status","code","errorCode");
    private static Object inspect(JsonNode node,String key,int depth,int[] budget,Map<String,Object> audit) {
        if (node.isContainerNode()) {
            if (depth>=6) { audit.put("previewTruncated",true); return "[层级已截断]"; }
            if (!CONTAINERS.contains(key) || (node.isArray() && Set.of("parameters","output","result","input").contains(key)))
                return "[已隐藏 "+node.size()+" 项]";
            if (node.isArray()) {
                var values=new java.util.ArrayList<>();
                for (var item:node) {
                    if (--budget[0]<0) { audit.put("previewTruncated",true); break; }
                    values.add(inspect(item,key,depth+1,budget,audit));
                }
                return values;
            }
            var fields=new LinkedHashMap<String,Object>();
            var entries=node.fields();
            while (entries.hasNext()) {
                if (--budget[0]<0) { audit.put("previewTruncated",true); break; }
                var entry=entries.next();
                String field=entry.getKey();
                if (!IDENTIFIER.matcher(field).matches()) { audit.put("hiddenKeys",true); continue; }
                if (Set.of("stack","stackTrace","stderr").contains(field)) {
                    var nested=new LinkedHashSet<String>();
                    stackFrames(entry.getValue().asText(),nested);
                    fields.put(field,nested);
                } else if ("code".equals(field) && !"error".equals(key) && !"output".equals(key)) fields.put(field,"[已隐藏]");
                else fields.put(field,inspect(entry.getValue(),field,depth+1,budget,audit));
            }
            return fields;
        }
        if (node.isNull()) return node;
        if ("timeout".equals(key) && node.isIntegralNumber() && node.canConvertToLong()
                && node.longValue() >= 0) return node;
        if (SAFE_FIELDS.contains(key)||METRICS.contains(key)||key.equals("signal")) {
            if (node.isBoolean()||node.isNumber()) return node;
            String value=node.asText();
            if (value.length()>256) audit.put("previewTruncated",true);
            if (!METRICS.contains(key)||CODE.matcher(value).matches())
                return clean(value.split("[?#]",2)[0].replaceAll("(?i)\\bBasic\\s+\\S+","[REDACTED]"))
                    .replaceFirst("(?s)^(.{256}).+$","$1…");
        }
        return "[已隐藏]";
    }

    public static Map<String,Object> project(JsonNode event, Map<String,Object> row) {
        String tool = event.path("payload").path("toolName").asText();
        String type = event.path("eventType").asText();
        var p = event.path("payload");
        if (!matches(event,row)) return Map.of();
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
        String safe=AgentWorkbenchView.visibleText(SENSITIVE.matcher(value).replaceAll("[REDACTED]"))
            .replaceAll("(?i)\\bBasic\\s+\\S+|\\bsk-[A-Za-z0-9_-]{8,}","[REDACTED]");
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
            else if ("timeout".equals(key) && value.isIntegralNumber() && value.canConvertToLong()
                    && value.longValue() >= 0) result.put(key,value);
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
