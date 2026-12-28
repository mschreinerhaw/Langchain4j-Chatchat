package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.common.runtime.coding.CodingExecutionEvent;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Read projection of committed Native receipts for the existing parent task
 * progress stream. Shell output is opt-in and requires an explicit disclosure check. */
public final class NativeCodingProgress {
    private static final Set<String> PLANNING_MILESTONES = Set.of("MODEL_REQUEST_STARTED",
        "MODEL_REQUEST_COMPLETED", "FILE_CHANGED", "NODE_STRUCTURE_CHECK",
        "ARTIFACT_SEALED", "ARTIFACT_UPLOADED");
    private static final Set<String> PLANNING_READS = Set.of("read_files", "search_codebase");
    private static final Set<String> TOOL_RECEIPTS = Set.of("TOOL_STARTED", "TOOL_COMPLETED", "ERROR_OCCURRED");
    private NativeCodingProgress(){}

    static Consumer<Map<String, Object>> planning(String node, Consumer<Map<String, Object>> progress) {
        return trace -> {
            if (!(trace.get("payload") instanceof Map<?, ?> receipt)) return;
            String type = Objects.toString(receipt.get("normalizedType"), "");
            String stage = Objects.toString(receipt.get("stage"), "");
            boolean recovery = type.isEmpty() && "RECOVERY_RECONCILED".equals(trace.get("codingEventType"))
                && Set.of("WAITING_MODEL", "RECOVERING_MODEL").contains(stage);
            boolean planningRead = TOOL_RECEIPTS.contains(type)
                && PLANNING_READS.contains(Objects.toString(receipt.get("tool"), ""));
            if (!Boolean.TRUE.equals(trace.get("openCode")) && !recovery && !planningRead
                    && !PLANNING_MILESTONES.contains(type)) return;
            var scoped = new LinkedHashMap<>(trace);
            scoped.put("nodeType", node);
            progress.accept(Collections.unmodifiableMap(scoped));
        };
    }
    /** Same journal envelope consumed by chat and exploration, including snapshots after refresh. */
    public static Map<String,Object> eventView(CodingExecutionEvent event){
        return eventView(event, false);
    }

    public static Map<String,Object> eventView(CodingExecutionEvent event, boolean openCode){
        return eventView(event, openCode, null);
    }

    public static Map<String,Object> eventView(CodingExecutionEvent event, boolean openCode, String nodeType){
        return eventView(event, openCode, nodeType, ignored -> false);
    }

    static Map<String,Object> eventView(CodingExecutionEvent event, boolean openCode, String nodeType,
            Predicate<String> shellDisclosure){
        var metadata = new LinkedHashMap<>(trace(event, openCode, shellDisclosure));
        if (nodeType != null) metadata.put("nodeType", nodeType);
        return Map.of("eventId",event.eventId(),"sequence",event.sequence(),"type","RUNTIME_OBSERVATION",
            "createTime",event.occurredAt().toString(),"runId",event.scope().runId(),
            "payload",Map.of("metadata",Collections.unmodifiableMap(metadata)));
    }
    public static Map<String,Object> trace(CodingExecutionEvent event){
        return trace(event, false);
    }

    public static Map<String,Object> trace(CodingExecutionEvent event, boolean openCode){
        return trace(event, openCode, ignored -> false);
    }

    public static Map<String,Object> trace(CodingExecutionEvent event, boolean openCode, Predicate<String> shellDisclosure){
        var payload=new LinkedHashMap<String,Object>();
        for(String key:List.of("stage","normalizedType","nativeEventType","nativeEventId","nativeEvidenceRef","sessionId","operationId","tool","toolCallId","requestId","model","providerModel","executionStage","status","startedAt","finishedAt","durationMs","exitCode","nativeOccurredAt","argumentSha256","resultSha256","resultBytes","errorCode")){
            Object value=event.payload().get(key);
            if(value instanceof Number||value instanceof Boolean||value instanceof String text&&text.length()<=512)payload.put(key,value);
        }
        if (openCode) {
            for (String key : List.of("analysisAction","executionState","sqlComputation")) {
                if (event.payload().get(key) instanceof String value && value.matches("[A-Za-z_]{1,32}(:s[0-9]{1,4}(,s[0-9]{1,4}){0,3})?"))
                    payload.put(key,value);
            }
            if ("tool.started".equals(payload.get("nativeEventType"))
                    && event.payload().get("sqlPreview") instanceof String sql && sql.length()<=8256
                    && shellDisclosure.test(sql)) payload.put("publicSql",sql);
            if (event.payload().get("rowCount") instanceof Number count && count.longValue()>=0)
                payload.put("rowCount",count);
        }
        if("template.workflow.delivered".equals(payload.get("nativeEventType")))
            for(String key:List.of("datasetReference","reportCitation","sha256","size","executionId","templateId","rowCount","complete","evidenceRef")){
                Object value=event.payload().get(key);
                if(value instanceof Number||value instanceof Boolean||value instanceof String text&&text.length()<=512)payload.put(key,value);
            }
        if("template.query.delivered".equals(payload.get("nativeEventType")))
            for(String key:List.of("assetId","sha256","templateId","operationId","rowCount","complete","queryMs","evidenceRef","executionPath")){
                Object value=event.payload().get(key);
                if(value instanceof Number||value instanceof Boolean||value instanceof String text&&text.length()<=512)payload.put(key,value);
            }
        if("NODE_STRUCTURE_CHECK".equals(payload.get("normalizedType")))
            for(String key:List.of("validationState","attempt","terminal")){
                Object value=event.payload().get(key);
                if(value instanceof Boolean||value instanceof Number||value instanceof String text&&text.length()<=128)payload.put(key,value);
            }
        if (openCode && Set.of("AGENT_PUBLIC_TEXT", "AGENT_PUBLIC_TEXT_PREVIEW")
                .contains(Objects.toString(payload.get("normalizedType"), ""))
                && event.payload().get("workbench") instanceof Map<?, ?> workbench
                && workbench.get("text") instanceof String text && !text.isBlank()) {
            payload.put("publicText", com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.visibleText(text));
            if (workbench.get("textPart") instanceof String part
                    && part.matches("ses_[A-Za-z0-9_-]{1,128}:msg_[A-Za-z0-9_-]{1,128}:[0-9]{1,16}")) {
                payload.put("publicTextPart", part);
            }
        }
        if (openCode && event.payload().get("workbench") instanceof Map<?, ?> view) {
            String detail = null;
            if ("AGENT_THOUGHT".equals(payload.get("normalizedType")) && view.get("thought") instanceof String thought) {
                detail = thought;
            } else if ("tool.started".equals(payload.get("nativeEventType"))) {
                if (view.get("command") instanceof String command) detail = command;
                else if (view.get("paths") instanceof List<?> paths)
                    detail = String.join(", ", paths.stream().filter(String.class::isInstance).map(String.class::cast).toList());
            }
            if (detail != null && !detail.isBlank()) {
                String safe = com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.visibleText(detail);
                if (shellDisclosure.test(safe)) payload.put("publicActivity", safe);
            }
        }
        if (openCode && Set.of("shell", "bash").contains(Objects.toString(payload.get("tool"), ""))
                && Set.of("tool.completed", "tool.failed").contains(Objects.toString(payload.get("nativeEventType"), ""))
                && event.payload().get("workbench") instanceof Map<?, ?> workbench) {
            if (workbench.get("exitCode") instanceof Integer code) payload.put("exitCode", code);
            if (workbench.get("result") instanceof String result && !result.isBlank()) {
                String safe = com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.visibleText(result).strip();
                int end = safe.offsetByCodePoints(0, Math.min(1200, safe.codePointCount(0, safe.length())));
                if (!safe.isBlank() && shellDisclosure.test(safe)) {
                    payload.put("publicShellOutput", safe.substring(0, end));
                    if (end < safe.length()) payload.put("shellOutputTruncated", true);
                }
            }
        }
        var trace=new LinkedHashMap<String,Object>();
        if (openCode) trace.put("openCode", true);
        trace.put("eventKind","CODING_TRACE");trace.put("eventId",event.eventId());trace.put("taskId",event.taskId());trace.put("runId",event.scope().runId());
        String operation=Objects.toString(payload.get("operationId"),event.operationId());
        trace.put("stepId",operation==null?event.taskId():operation);if(operation!=null)trace.put("operationId",operation);
        trace.put("sequence",event.sequence());trace.put("occurredAt",event.occurredAt().toString());trace.put("codingEventType",event.type().name());trace.put("eventState",event.status().name());
        trace.put("summary",payload.getOrDefault("normalizedType",event.type().name()));trace.put("payload",Collections.unmodifiableMap(payload));trace.put("evidenceRefs",event.evidenceRefs());
        return Collections.unmodifiableMap(trace);
    }
}
