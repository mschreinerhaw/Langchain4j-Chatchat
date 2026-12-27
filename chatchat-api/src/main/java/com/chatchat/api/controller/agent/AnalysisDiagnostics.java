package com.chatchat.api.controller.agent;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.nativecline.NativeS3Evidence;
import com.chatchat.api.runtime.coding.knowledge.CodingMarketAccess;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.*;
import java.util.*;

/** No upstream access. Only the current signed task may resolve a trace. */
final class AnalysisDiagnostics {
    static final String TOOL="analysis_diagnose";
    static final String TYPE="analysis-receipt-v1";
    private final NativeS3Evidence store;
    private final ObjectMapper json;
    AnalysisDiagnostics(NativeS3Evidence store,ObjectMapper json){this.store=store;this.json=json;}

    static Map<String,Object> spec(){
        return Map.of("name",TOOL,"description","Read-only task evidence. Inspect recent traces, check an original market page by traceId, compare processedRows, or assess repeated failures and missing definitions. issue=history lists task steps. Use sequence for the archived call or result, only a returned nextOffset as offset for more text in the same event (hasMore=false ends it) and compareSequence for changed inputs. Never refetches data. Caller assessments are not verified business facts.",
            "inputSchema",Map.of("type","object","additionalProperties",false,"properties",Map.of(
                "sequence",Map.of("type","integer","minimum",1),
                "compareSequence",Map.of("type","integer","minimum",1),
                "beforeSequence",Map.of("type","integer","minimum",1),
                "traceId",Map.of("type","string","description","Opaque traceId returned by this task. Omit for recent receipts."),
                "processedRows",Map.of("type","integer","minimum",0),
                "offset",Map.of("type","integer","minimum",0),
                "issue",Map.of("type","string","enum",List.of("execution","data","semantics","progress","reuse","receipt","history")),
                "gap",Map.of("type","string","enum",List.of("unverified","ambiguous","confirmed_missing")),
                "goal",Map.of("type","string","maxLength",160))));
    }
    Map<String,Object> record(CodingTaskContract c,String tool,JsonNode rpc,Map<String,?> value,UserAssetService.File f){
        var trace=UUID.randomUUID().toString();
        var receipt=new LinkedHashMap<String,Object>();
        receipt.put("traceId",trace);
        receipt.put("tool",tool);
        receipt.put("rpcId",rpc.path("id").asText());
        receipt.put("requestHash",store.hash(List.of(tool,rpc.path("params").path("arguments"))));
        receipt.put("rawSha256",f.sha256());
        receipt.put("rawBytes",f.size());
        var tree=json.valueToTree(value);
        var rows=rows(tree);
        if(rows.isArray())receipt.put("parsedRows",rows.size());
        var reported=tree.path("dataObservation").path("returnedRowCount");
        if(reported.isIntegralNumber())receipt.put("reportedRows",reported.asLong());
        String code=tree.path("errorCode").asText(tree.path("code").asText(""));
        if(code.matches("[A-Z][A-Z0-9_]{1,63}"))receipt.put("code",code);
        receipt.put("state",("TASK_SEARCH_QUOTA".equals(code)||"BUDGET_EXHAUSTED".equals(tree.path("status").asText()))?"BUDGET_EXHAUSTED":Set.of("ERROR","FAILED","ACCESS_DENIED","UNAVAILABLE").contains(tree.path("status").asText())||tree.hasNonNull("error")?"FAILED":
            rows.isArray()&&rows.isEmpty()?"EMPTY_PAGE":"RETURNED");
        var saved=new LinkedHashMap<>(receipt);
        saved.put("assetId",f.id());
        store.register(c,TYPE,trace,saved,List.of());
        return receipt;
    }
    private static JsonNode rows(JsonNode tree){
        if(tree.isArray())return tree;
        for(String key:List.of("items","rows","results","records","data"))
            if(tree.path(key).isArray())return tree.path(key);
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }
    private static int limit(String name,int fallback){
        return Math.max(1,Math.min(100,Integer.getInteger("runtime.analysis."+name,fallback)));
    }
    static String progress(JsonNode obs){
        if(obs.path("newEvidence").asBoolean(true))return "CONTINUE";
        int rounds=obs.path("rounds").asInt();
        return switch(obs.path("kind").asText()){
            case "duplicate" -> rounds>=limit("duplicate",2)?"REUSE_RESULT":"CONTINUE";
            case "error" -> rounds>=limit("errors",3)?"CHANGE_STRATEGY":"REPAIR_CODE";
            case "stalled","diagnostic" -> rounds>=limit("stalled",3)?"CHANGE_STRATEGY":"CONTINUE";
            default -> "UNKNOWN";
        };
    }
    Map<String,Object> inspect(CodingTaskContract c,JsonNode args,JsonNode context,CodingMarketAccess market){
        var result=new LinkedHashMap<String,Object>();
        String action="UNKNOWN";
        var recent=new ArrayList<Map<String,Object>>();
        String trace=args.path("traceId").asText("");
        if(!args.isObject()||args.size()>6||args.path("goal").asText().length()>160
            ||(!trace.isEmpty()&&!trace.matches("[0-9a-f-]{36}")))return Map.of("action","UNKNOWN","error","INVALID_ARGUMENT");
        var ids=new LinkedHashSet<String>();
        if(!trace.isEmpty())ids.add(trace);
        else for(var id:context.path("recent"))if(ids.size()<6&&id.asText().matches("[0-9a-f-]{36}"))ids.add(id.asText());
        var seen=new HashSet<String>();
        for(String id:ids){
            var saved=store.payload(c,store.reference(c,TYPE,id)).orElse(null);
            if(saved==null)continue;
            var item=new LinkedHashMap<>(saved);
            String tool=String.valueOf(item.get("tool"));
            if(!c.authorization().allowedTools().contains(tool))continue;
            String file=(String)item.remove("assetId");
            if(CodingMarketAccess.TOOLS.contains(tool)){
                if(market==null)continue;
                market.requireCurrent(c,tool);
                if(!trace.isEmpty()){
                    byte[] raw=store.assets.readTask(c.scope(),c.taskId(),file);
                    if(!UserAssetService.hash(raw).equals(item.get("rawSha256")))return Map.of("action","UNKNOWN","error","EVIDENCE_MISMATCH");
                    try{
                        JsonNode tree=json.readTree(raw),rows=rows(tree);
                        result.put("verified",true);
                        if("FAILED".equals(item.get("state")) && "INVALID_REQUEST".equals(item.get("code"))
                            && tree.path("executed").isBoolean() && !tree.path("executed").asBoolean())
                            result.put("rejection",tree);
                        if(rows.isArray()){
                            int start=Math.max(0,args.path("offset").asInt());
                            var page=json.createArrayNode();
                            for(int i=start;i<rows.size()&&page.size()<5;i++){
                                if(store.bytes(rows.get(i)).length+store.bytes(page).length>4000)break;
                                page.add(rows.get(i));
                            }
                            result.put("page",page);
                            if(!rows.isEmpty()){
                                var keys=new ArrayList<String>();
                                rows.get(0).fieldNames().forEachRemaining(k->{if(keys.size()<64&&k.length()<=128)keys.add(k);});
                                result.put("sampleFields",keys);
                            }
                            if(start+page.size()<rows.size()){
                                if(page.isEmpty())result.put("pageTooWide",true);
                                else result.put("nextOffset",start+page.size());
                            }
                        }
                    }catch(java.io.IOException ex){return Map.of("action","REPAIR_CODE","error","INVALID_ARCHIVE");}
                }
            }
            if(!seen.add(item.get("requestHash")+":"+item.get("rawSha256")))item.put("sameReceipt",true);
            recent.add(item);
        }
        result.put("receipts",recent);
        if(!trace.isEmpty()&&recent.isEmpty())return Map.of("action","UNKNOWN","missing","NO_VERIFIABLE_TRACE");
        if(!recent.isEmpty()){
            var first=recent.get(0);
            action=switch(String.valueOf(first.get("state"))){
                case "BUDGET_EXHAUSTED" -> "SKIP_ANALYSIS";
                case "EMPTY_PAGE" -> "CHANGE_STRATEGY";
                case "FAILED" -> "REPAIR_CODE";
                default -> "REUSE_RESULT";
            };
            if(!trace.isEmpty()&&args.path("processedRows").isIntegralNumber()){
                result.put("callerProcessedRows",args.path("processedRows").asInt());
                if(first.get("parsedRows") instanceof Number n&&n.longValue()>0&&args.path("processedRows").asLong()==0){
                    result.put("check","EMPTY_PROJECTION_OR_FILTER");
                    action="REPAIR_CODE";
                }
            }
        }else result.put("missing","NO_RECENT_RESOURCE_TRACE");
        if(context.has("observed") && !"SKIP_ANALYSIS".equals(action)){
            var obs=context.path("observed");
            result.put("observation",obs);
            action=progress(obs);
        }
        if("semantics".equals(args.path("issue").asText())){
            result.put("basis","Caller assessment only. Verify authorized analysis_catalog fullDefinition, field labels, grain, relationships and Skills. Never infer internal rules from the web.");
            action="confirmed_missing".equals(args.path("gap").asText())?"SKIP_ANALYSIS":"REQUEST_CLARIFICATION";
            result.put("missing","User-confirmed definition or relationship for this item");
        }
        result.put("action",action);
        return result;
    }
}
