package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.common.runtime.coding.CodingExecutionEvent;
import java.util.*;
import java.util.function.Consumer;

/** Read projection of committed Native receipts for the existing parent task
 * progress stream. Never publishes grants, tool arguments, source or stdout. */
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
        var metadata = new LinkedHashMap<>(trace(event, openCode));
        if (nodeType != null) metadata.put("nodeType", nodeType);
        return Map.of("eventId",event.eventId(),"sequence",event.sequence(),"type","RUNTIME_OBSERVATION",
            "createTime",event.occurredAt().toString(),"runId",event.scope().runId(),
            "payload",Map.of("metadata",Collections.unmodifiableMap(metadata)));
    }
    public static Map<String,Object> trace(CodingExecutionEvent event){
        return trace(event, false);
    }

    public static Map<String,Object> trace(CodingExecutionEvent event, boolean openCode){
        var payload=new LinkedHashMap<String,Object>();
        for(String key:List.of("stage","normalizedType","nativeEventType","nativeEventId","nativeEvidenceRef","sessionId","operationId","tool","toolCallId","requestId","model","providerModel","status","startedAt","finishedAt","durationMs","exitCode","nativeOccurredAt","argumentSha256","resultSha256","resultBytes","errorCode")){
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
