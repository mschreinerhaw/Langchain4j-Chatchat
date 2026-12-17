package com.chatchat.api.datascience.sql;

import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.interaction.service.*;
import com.chatchat.chat.task.core.AgentTaskSubmitRequest;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.evidence.RuntimeExecutionCheckpointPort;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;

/** A SQL metadata conversation, using the existing task, model, MCP and execution-evidence boundaries. */
@Service @RequiredArgsConstructor
public final class SqlStudioMetadataAssistant implements SqlMetadataAnswerPort {
    private final SqlStudioMetadataService metadata;
    private final RuntimeExecutionCheckpointPort checkpoints;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private SqlStudioReferenceResolver references;
    @org.springframework.beans.factory.annotation.Autowired
    public void setReferences(SqlStudioReferenceResolver value){references=value;}

    public SqlStudioMetadataService.Context prepare(HttpServletRequest request,String project,String previous,String selected,String dialect){
        if(previous!=null&&!previous.isBlank()){
            var original=metadata.get(request,project,previous);
            if(selected==null||selected.isBlank()||bindingIdentity(original).equals(bindingIdentity(metadata.get(request,project,selected))))return original;
        }
        if(selected!=null&&!selected.isBlank()){
            var original=metadata.get(request,project,selected);
            return metadata.create(request,project,new SqlStudioMetadataService.Create("QUERY",dialect,original.bindings().stream()
                .map(b->new SqlStudioMetadataService.BindingInput(b.serviceId(),b.assetRef(),"SOURCE",b.database(),b.schema())).toList()));
        }
        var providers=metadata.providers(request,project);
        require(providers.size()==1,"请选择一个提供元数据发现能力的 MCP 服务");
        var catalog=metadata.assets(request,project,providers.get(0).serviceId(),1,100,null).metadata();
        var assets=maps(catalog.get("items"));
        require("SUCCEEDED".equals(catalog.get("status"))&&!assets.isEmpty()&&assets.size()<=8&&!Boolean.TRUE.equals(catalog.get("hasMore")),"请先选择要探索的数据库");
        return metadata.create(request,project,new SqlStudioMetadataService.Create("QUERY",dialect,assets.stream()
            .map(a->new SqlStudioMetadataService.BindingInput(providers.get(0).serviceId(),a.get("assetRef").toString(),"SOURCE",null,null)).toList()));
    }

    private record Owned(String id,String project,AgentTaskSubmitRequest prepared){}
    private Owned owned(InteractionRequest request){
        Object id=request.getToolInput()==null?null:request.getToolInput().get("sqlMetadataGenerationId");
        if(!(id instanceof String value)){
            if(id!=null||request.getToolInput()!=null&&"explore".equals(request.getToolInput().get("sqlStudioAction")))throw new SecurityException("SQL metadata exploration requires its persisted generation identity");
            return null;
        }
        var rows=jdbc.query("select g.project_id,g.context_json from ds_sql_generation g join ds_sql_project p on p.id=g.project_id where g.id=? and p.tenant_id=? and p.owner_id=?",
            (row,index)->Map.of("project_id",row.getString("project_id"),"context_json",row.getString("context_json")),value,request.getTenantId(),request.getUserId());
        if(rows.size()!=1)throw new SecurityException("SQL metadata generation is not owned by this caller");
        try{
            var original=json.readValue(rows.get(0).get("context_json").toString(),AgentTaskSubmitRequest.class);
            if("SQL_WORKSPACE_V2".equals(original.getToolInput().get("codingWorkspaceProfile")))
                throw new SecurityException("Submit this SQL exploration through its Studio Coding endpoint");
            if(!"explore".equals(original.getToolInput().get("sqlStudioAction"))
                ||!Objects.equals(original.getSessionId(),request.getConversationId())
                ||!Objects.equals(original.getQuery(),request.getQuery())||!Objects.equals(original.getModelName(),request.getModelName()))
                throw new SecurityException("SQL metadata request differs from its persisted generation");
            return new Owned(value,rows.get(0).get("project_id").toString(),original);
        }catch(java.io.IOException invalid){throw new IllegalStateException("Cannot read SQL metadata generation",invalid);}
    }
    @Override public boolean supports(InteractionRequest request){return owned(request)!=null;}

    @Override public InteractionResponse answer(InteractionRequest request,InteractionContext context){
        Objects.requireNonNull(owned(request));
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OPENCODE_SQL_METADATA_WORKSPACE_REQUIRED");
    }

    public boolean notesOnly(SqlStudioService.Generation generation,String answer){
        if(!"explore".equals(generation.prepared().taskRequest().getToolInput().get("sqlStudioAction")))return false;
        try{return decode(answer).get("files") instanceof List<?> files&&files.isEmpty();}catch(IllegalArgumentException invalid){return false;}
    }
    public Map<String,Object> review(HttpServletRequest request,String project,SqlStudioService.Generation generation){
        var input=generation.prepared().taskRequest();String discovery=input.getToolInput().get("sqlMetadataDiscoveryId").toString();
        var scope=new KernelDataScope(input.getTenantId(),input.getUserId(),null,null,"sql-metadata:"+discovery,null,Map.of());
        var result=object(read(scope,"turn:"+generation.id()).get("result"));
        var diagnostics=read(scope,"diagnostics:"+generation.id());
        if(result.isEmpty()&&diagnostics.isEmpty())return Map.of("discoveryId",discovery);
        var context=metadata.get(request,project,discovery);
        if(result.isEmpty())return Map.of("discoveryId",discovery,"diagnostics",diagnostics);
        for(var binding:context.bindings())if(object(result.get("snapshots")).get(binding.bindingId()) instanceof String expected){
            var probe=metadata.operate(request,project,discovery,new SqlStudioMetadataService.Operation(binding.bindingId(),Map.of("operation","SEARCH","page",1,"pageSize",1,"includeColumns",false))).metadata();
            if(!expected.equals(probe.get("snapshotId")))throw new ResponseStatusException(HttpStatus.CONFLICT,"SNAPSHOT_CONFLICT: 元数据或授权范围已变化，旧结果不能作为当前 SQL 依据");
        }
        var reviewed=new LinkedHashMap<>(result);
        reviewed.put("diagnostics",diagnostics);
        var legacyAnswer=read(scope,"turn:"+generation.id()).get("answer");
        if(!result.containsKey("semanticValidation")&&legacyAnswer instanceof String answer&&decode(answer).get("files") instanceof List<?> files&&!files.isEmpty()){
            reviewed.put("semanticValidation","REVALIDATION_REQUIRED");reviewed.put("blockedSqlProposalCount",files.size());reviewed.put("fieldValidation","NOT_PUBLISHED");
        }
        return reviewed;
    }
    private static List<String> bindingIdentity(SqlStudioMetadataService.Context context){return context.bindings().stream().map(b->List.of(b.serviceId(),b.assetRef(),Objects.toString(b.database(),""),Objects.toString(b.schema(),"")).toString()).sorted().toList();}
    private Map<String,Object> read(KernelDataScope scope,String key){return decode(checkpoints.readExecutionCheckpoint(scope,key).orElse(null));}
    private Map<String,Object> decode(String value){if(value==null||value.isBlank())return new LinkedHashMap<>();String text=value.trim();if(text.startsWith("```json")&&text.endsWith("```"))text=text.substring(7,text.length()-3).trim();try{return json.readerFor(new TypeReference<LinkedHashMap<String,Object>>(){}).with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text);}catch(Exception invalid){throw new IllegalArgumentException("Return one valid JSON output object",invalid);}}
    @SuppressWarnings("unchecked") private static Map<String,Object> object(Object value){return value instanceof Map<?,?> map?(Map<String,Object>)map:Map.of();}
    private static List<Map<String,Object>> maps(Object value){if(!(value instanceof List<?> list))return List.of();return list.stream().filter(Map.class::isInstance).map(SqlStudioMetadataAssistant::object).toList();}
    private static void require(boolean valid,String message){if(!valid)throw new IllegalArgumentException(message);}
}
