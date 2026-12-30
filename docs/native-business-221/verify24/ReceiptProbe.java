package com.chatchat.api.runtime.coding.nativecline;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.api.runtime.coding.nativecline.TemplateWorkflowDirectory.Entry;
import static org.mockito.Mockito.*;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import com.chatchat.agents.runtime.toolcall.TemplateInvocationBridge;
class ReceiptProbe {
 static final ObjectMapper json=new ObjectMapper();
 static final String executor="mcp_chatchat_mcp_server_api_template_execute";
 static Map<String,Object> map(JsonNode node){return json.convertValue(node,Map.class);}
 static void verifySnapshot(String id,JsonNode params,JsonNode receipt) throws Exception {
   var assets=mock(UserAssetService.class);
   var runtime=mock(ToolRuntimeService.class);
   var mcp=new TemplateWorkflowMcp(null,runtime,null,new NativeS3Evidence(assets,null,json),null,json,null);
   var method=TemplateWorkflowMcp.class.getDeclaredMethod("reuseSnapshot", CodingTaskContract.class,Map.class,Entry.class,Map.class,Map.class);
   method.setAccessible(true);
   var task=mock(CodingTaskContract.class);
   var scope=new KernelDataScope("isolated","analyst","request","session","run",null,Map.of());
   when(task.scope()).thenReturn(scope);
   when(task.taskId()).thenReturn("copy");
   var entry=new Entry("key","asset","isolated-target","discovery",executor,1L,"api",json.createObjectNode().put("templateKey","api_service:"+id));
   var data=new java.io.ByteArrayOutputStream();
   for(var row:receipt.path("rows")){
      data.write(json.writeValueAsBytes(row));data.write(10);
   }
   byte[] content=data.toByteArray();
   var snap=Map.of("executor",executor,"target",entry.target(),"template",id,"parameterHash",TemplateWorkflowMcp.parameterHash(json,map(params)),
       "file","local","rows",receipt.path("rows").size(),"sha256",UserAssetService.hash(content));
   when(assets.readTask(scope,"copy","local")).thenReturn(content);
   when(assets.store(any(),any(),eq("copy"),eq("run"),anyString(),anyString(),anyString(),any(byte[].class))).thenAnswer(inv -> {
     var file=mock(UserAssetService.File.class);
     when(file.sha256()).thenReturn(UserAssetService.hash(inv.getArgument(7)));
     when(file.id()).thenReturn("isolated-file");
     return file;
   });
   var output=new HashMap<String,Object>();
   output.put("executionId","e".repeat(64));
   for(var snaps:List.of(List.of(),List.of(snap,snap),List.of(snap))){
     when(task.runtimeContext()).thenReturn(Map.of("workflowSnapshots",snaps));
     if((boolean)method.invoke(mcp,task,Map.of("key",entry),entry,Map.of(),output)) throw new AssertionError();
     if((boolean)method.invoke(mcp,task,Map.of("key",entry),entry,map(params),output)!=(snaps.size()==1)) throw new AssertionError();
   }
   if(!"TASK_SNAPSHOT".equals(output.get("source"))||!"SUCCEEDED".equals(output.get("status"))||!Boolean.TRUE.equals(output.get("complete"))) throw new AssertionError();
   content[0]^=1;
   try{method.invoke(mcp,task,Map.of("key",entry),entry,map(params),output);throw new AssertionError();}
   catch(java.lang.reflect.InvocationTargetException ex){if(!(ex.getCause() instanceof SecurityException))throw ex;}
   verifyNoInteractions(runtime);
   System.out.println("TASK_SNAPSHOT match PASS, empty/ambiguous/changed/mutated blocked at reuse, no external runtime");
 }
 static int read(JsonNode sample, String id, JsonNode params){
   var receipt=sample.path("receipts").path(id);
   if(!params.isObject() || !params.equals(receipt.path("parameters"))) return -1;
   for (var t: sample.path("catalog")) if(t.path("templateId").asText().equals(id)){
     var schema=t.path("schema");
     var input=map(params);
     for(String key:input.keySet()) if(!schema.path("properties").has(key)) return -1;
     var prepared=new TemplateInvocationBridge().prepare(new TemplateInvocationBridge.BridgeRequest(
         executor,null,id,Map.of("templateId",id,"parameterSchema",map(schema)),
         Map.of("parameters",input),null,false,true,new TemplateInvocationBridge.EvidenceContext(
             sample.path("question").asText(),Map.of())));
     if(!params.equals(json.valueToTree(prepared.parameters())) ||
             !prepared.parameterEvidence().keySet().containsAll(input.keySet()) ||
             prepared.protocolTrace().get("unverifiedSubmittedFields") instanceof Collection<?> missing && !missing.isEmpty()) return -1;
     return receipt.path("rows").size();
   }
   return -1;
 }
 public static void main(String[] args)throws Exception {
   var missing=json.readTree(new java.io.File(args[0]));
   var good=json.readTree(new java.io.File(args[1]));
   if(!missing.path("receipts").isEmpty() || good.path("receipts").size()!=3) throw new AssertionError();
   int total=0;
   for(var it=good.get("receipts").fields();it.hasNext();){
     var item=it.next();var id=item.getKey();var params=item.getValue().get("parameters");
     var bad=(com.fasterxml.jackson.databind.node.ObjectNode)params.deepCopy();
     bad.remove(bad.fieldNames().next());
     if(read(missing,id,params)!=-1 || read(good,id,bad)!=-1 || read(good,id+"!",params)!=-1) throw new AssertionError();
     int rows=read(good,id,params);
     System.out.println("scope-mismatch rejected, missing-field rejected, unknown-id rejected, accepted rows="+rows);
     if(rows<=0) throw new AssertionError();
     verifySnapshot(id,params,item.getValue());
     total+=rows;
   }
   if(total!=59) throw new AssertionError();
 }
}
