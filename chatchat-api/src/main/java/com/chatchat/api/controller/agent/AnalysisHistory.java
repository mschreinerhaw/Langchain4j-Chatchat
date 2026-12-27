package com.chatchat.api.controller.agent;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.knowledge.CodingMarketAccess;
import com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView;
import com.chatchat.api.runtime.coding.nativecline.NativeS3Evidence;
import com.chatchat.common.runtime.coding.*;
import com.fasterxml.jackson.databind.*;
import java.util.*;

/** Read only the signed task's journal. No caller-supplied object keys or run IDs. */
final class AnalysisHistory {
    private final DurableCodingTaskService tasks;
    private final NativeS3Evidence store;
    private final ObjectMapper json;
    private final CodingMarketAccess market;
    AnalysisHistory(DurableCodingTaskService tasks,NativeS3Evidence store,ObjectMapper json,CodingMarketAccess market){
        this.tasks=tasks;this.store=store;this.json=json;this.market=market;
    }
    private static final Set<String> SOURCE=Set.of("runtime_python_analysis_query","runtime_python_execute","execute","todowrite");
    private static final Set<String> EVENTS=Set.of("tool.started","tool.completed","tool.failed");
    private static Map<String,Object> missing(){
        return Map.of("action","UNKNOWN","error","NO_VERIFIABLE_STEP");
    }
    private static String marketTool(String name){
        return name.replaceFirst("^runtime_(direct|resources)_","");
    }
    private boolean allowed(CodingTaskContract c,CodingExecutionEvent e){
        var p=e.payload();
        if(!EVENTS.contains(String.valueOf(p.get("nativeEventType"))))return false;
        var name=String.valueOf(p.get("tool"));
        if(SOURCE.contains(name))return true;
        var tool=marketTool(name);
        return market!=null && CodingMarketAccess.TOOLS.contains(tool) && c.authorization().allowedTools().contains(tool);
    }
    static Map<String,Object> summary(CodingExecutionEvent e){
        var out=new LinkedHashMap<String,Object>();
        out.put("sequence",e.sequence());
        for(String field:List.of("tool","toolCallId","sessionId","nativeSessionId","todoCallId","activeItems","failureEvidenceSha256","receiptState","nativeEventType","argumentSha256","resultSha256",
                "analysisItemStatus","analysisItemReason","sqlComputation","failureDigest","executionState","errorCode","rowCount","resultTable"))
            if(e.payload().containsKey(field))out.put(field,e.payload().get(field));
        return out;
    }
    Map<String,Object> inspect(CodingTaskContract c,JsonNode args){
        for(String k:List.of("sequence","compareSequence","beforeSequence","offset")){
            var n=args.get(k);
            if(n!=null&&(!n.isIntegralNumber()||!n.canConvertToInt()||n.intValue()<(k.equals("offset")?0:1)))return missing();
        }
        long last=tasks.get(c.scope(),c.taskId()).lastEventSequence();
        if(!args.has("sequence")){
            long end=Math.min(last,args.path("beforeSequence").asLong(last+1)-1);
            if(end<1)return Map.of("steps",List.of());
            long start=Math.max(0,end-64);
            var steps=tasks.events(c.scope(),c.taskId(),start,(int)(end-start)).stream()
                .filter(e->allowed(c,e)).map(AnalysisHistory::summary).toList();
            return Map.of("steps",steps,"beforeSequence",start+1,"hasEarlier",start>0,"snapshot",c.inputSnapshotRef());
        }
        try {
            var one=read(c,args.path("sequence").longValue(),last);
            if(one==null)return missing();
            var view=summary(one.event());
            view.put("snapshot",c.inputSnapshotRef());
            view.putAll(page(one.content(),args.path("offset").asInt()));
            if(args.has("compareSequence")){
                var other=read(c,args.path("compareSequence").longValue(),last);
                if(other==null || !one.isInput() || !other.isInput() ||
                    !one.event().payload().get("tool").equals(other.event().payload().get("tool")))return missing();
                view.put("comparison",difference(other.content(),one.content()));
                view.put("compareSequence",other.event().sequence());
            }
            return view;
        }catch(java.io.IOException unavailable){return missing();}
    }
    private record Step(CodingExecutionEvent event,String content,boolean isInput){}
    private Step read(CodingTaskContract c,long sequence,long last)throws java.io.IOException{
        if(sequence<1||sequence>last)return null;
        var rows=tasks.events(c.scope(),c.taskId(),sequence-1,1);
        if(rows.isEmpty())return null;
        var e=rows.get(0);
        if(e.sequence()!=sequence||!allowed(c,e))return null;
        var p=e.payload();
        var tool=p.get("tool").toString();
        if(!SOURCE.contains(tool))market.requireCurrent(c,marketTool(tool));
        if(!(p.get("detailAssetId") instanceof String asset))return null;
        var f=store.assets.get(UserAssetService.Owner.of(c.scope()),asset);
        if(!"LOG".equals(f.kind()) || !("native-s3:core-event-"+p.get("nativeEventId")+":"+f.sha256()).equals(f.sourceRef()))return null;
        var event=json.readTree(store.assets.readTask(c.scope(),c.taskId(),asset));
        var data=event.path("payload");
        if(!event.path("eventId").asText().equals(p.get("nativeEventId"))||
            !event.path("eventType").asText().equals(p.get("nativeEventType"))||
            !tool.equals(data.path("toolName").asText())||!data.path("toolCallId").asText().equals(p.get("toolCallId")))return null;
        boolean input="tool.started".equals(p.get("nativeEventType"));
        var content=json.createObjectNode();
        if(input){
            var params=data.path("input");
            if(params.isTextual())params=json.readTree(params.asText());
            if(params==null||!params.isObject())return null;
            var keys=switch(tool){
                case "execute","runtime_python_execute" -> List.of("code","source","path","module","timeout");
                case "runtime_python_analysis_query" -> List.of("sql","tables","maxRows","offset","resultPath");
                case "todowrite" -> List.of("todos");
                default -> List.of("limit","offset","dataset","start_date","end_date","history_mode","exchange","filters","query");
            };
            for(String k:keys)if(params.has(k))content.set(k,params.get(k));
        }else{
            var raw=data.hasNonNull("error")?data.get("error"):data.path("output");
            if(raw.isTextual()){
                try{raw=json.readTree(raw.asText());}
                catch(java.io.IOException ex){if("tool.failed".equals(p.get("nativeEventType")))content.put("error",raw.asText());}
            }
            if(raw!=null && raw.isObject())for(String k:List.of("status","code","errorCode","detail","issue","executed","explorationBudget","retryableInScope","rows","resultTable","resultRef","computation","analysisItem","_runtimeTrace"))
                if(raw.has(k) && (!k.equals("rows")||raw.path(k).isIntegralNumber()))content.set(k,raw.get(k));
        }
        return new Step(e,safe(content).toString(),input);
    }
    static JsonNode safe(JsonNode node){
        if(node.isTextual())return com.fasterxml.jackson.databind.node.TextNode.valueOf(
            AgentWorkbenchView.redactText(node.asText()).replaceAll("(?i)(cookie|token|sessionid|credential)[\"']?\\s*[:=]\\s*[^\\r\\n]+","$1=[REDACTED]"));
        if(node.isObject()){
            var result=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            node.fields().forEachRemaining(entry->{
                var key=entry.getKey();
                if(key.matches("(?i).*(cookie|token|secret|passwd|password|credential|authorization|api[_-]?key|sessionid).*"))
                    result.put(key,"[REDACTED]");
                else result.set(key,safe(entry.getValue()));
            });
            return result;
        }
        if(node.isArray()){
            var result=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            node.forEach(value->result.add(safe(value)));
            return result;
        }
        return node;
    }
    static Map<String,Object> page(String content,int offset){
        var result=new LinkedHashMap<String,Object>();
        int start=Math.min(offset,content.length()),end=start+Math.min(4096,content.length()-start);
        if(end<content.length()&&Character.isHighSurrogate(content.charAt(end-1)))end--;
        result.put("redacted",true);result.put("offset",start);result.put("content",content.substring(start,end));
        boolean more=end<content.length();
        result.put("hasMore",more);
        result.put("totalChars",content.length());
        if(more)result.put("nextOffset",end);
        else if("{}".equals(content) || content.isEmpty()){
            result.put("contentState","NO_PROJECTED_FIELDS");
            result.put("guidance","No displayable fields in this event. This is not an empty dataset. Check the paired call or result by toolCallId. No more pages.");
        }else if(start==end){
            result.put("contentState","END_OF_CONTENT");
            result.put("guidance","No further content for this sequence. Use the prior page or a different event.");
        }
        return result;
    }
    static Map<String,Object> difference(String a,String b){
        int i=0;
        while(i<Math.min(a.length(),b.length())&&a.charAt(i)==b.charAt(i))i++;
        if(i==a.length()&&i==b.length())return Map.of("visibleInputChanged",false);
        return Map.of("visibleInputChanged",true,"firstDifference",i,
            "before",a.substring(Math.max(0,i-48),Math.min(a.length(),i+96)),
            "after",b.substring(Math.max(0,i-48),Math.min(b.length(),i+96)));
    }
}
