package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.agents.runtime.tool.ToolRuntimeRequest;
import com.chatchat.api.runtime.tool.EnterpriseToolRuntimePolicyProvider;
import com.chatchat.api.controller.mcp.McpControlPlaneClient;
import com.chatchat.api.datascience.python.PythonDataScienceService;
import com.chatchat.api.datascience.python.PythonTemplateEntity;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.release.AgentReleaseService;
import com.chatchat.chat.skills.release.AgentReleaseService.PublishedRelease;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.retrieval.ResourceAuthorizationPort;
import com.chatchat.common.retrieval.SkillExecutionScopePort;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** The signed task pins resource versions. Only a fresh intersection can exercise a pin. */
@Service
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public record NativeBusinessResources(AgentReleaseService releases, SkillCatalogService catalog,
        EnterpriseAdminService users, SkillExecutionScopePort scopes, ResourceAuthorizationPort grants,
        McpControlPlaneClient client, PythonDataScienceService python, DurableCodingTaskService tasks,
        NativeS3Evidence evidence, ObjectMapper json, EnterpriseToolRuntimePolicyProvider policy) {
    public static final Set<String> TOOLS = Set.of("python_programs","business_agents");
    private record Directory(String release, Map<String,String> pins, Map<String,PythonTemplateEntity> programs,
                             List<Map<String,String>> agents, String username) {}

    public static List<String> tools(Map<?,?> grant) {
        if (!(grant.get("resources") instanceof Map<?,?> pins)) return List.of();
        return TOOLS.stream().sorted().filter(t -> pins.keySet().stream()
            .anyMatch(k -> k.toString().startsWith(t + ":"))).toList();
    }

    private Optional<PublishedRelease> published(KernelDataScope s, String id) {
        if (!catalog.isPublished(id) || !scopes.resolve(s.tenantId(),s.userId(),id,List.of(),List.of()).skillAllowed())
            return Optional.empty();
        return releases.publishedRelease(id).filter(r -> id.equals(r.skill().id()));
    }

    public Map<String,Object> snapshot(KernelDataScope s, String agent) {
        try {
            var dir = directory(s,agent,Map.of(),true);
            if (!dir.pins.isEmpty() && dir.pins.size() <= 256)
                return Map.of("agentId",agent,"releaseId",dir.release,"resources",dir.pins);
        } catch (RuntimeException unavailable) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Business directory unavailable for Agent {} ({})",
                agent, unavailable.getClass().getSimpleName());
        }
        return Map.of();
    }

    private Directory directory(KernelDataScope s, String agent, Map<?,?> pins, boolean capture) {
        var parent = published(s,agent).orElseThrow(SecurityException::new);
        var skill = parent.skill();
        var user = users.getUserView(s.userId());
        if (!s.tenantId().equals(user.tenantId()) || !s.userId().equals(user.id())
                || !"enabled".equalsIgnoreCase(user.status())) throw new SecurityException();
        var roles = Set.copyOf(user.roleIds());
        var dir = new Directory(parent.releaseId(),new TreeMap<>(),new TreeMap<>(),new ArrayList<>(),user.username());
        if (skill.workflowConfig()!=null && skill.workflowConfig().get("openCodeSubagentIds") instanceof List<?> ids) {
            for (String id : ids.stream().filter(String.class::isInstance).map(String.class::cast)
                    .filter(i -> !i.equals(agent) && i.matches("[a-z0-9_-]{1,100}")).distinct().limit(12).toList()) {
                String key = "business_agents:" + id;
                if (!capture && !pins.containsKey(key)) continue;
                published(s,id).ifPresent(child -> {
                    String hash=evidence.hash(child.releaseId());
                    if (!capture && !hash.equals(pins.get(key))) return;
                    var definition = child.skill();
                    String prompt=Objects.toString(definition.systemPrompt(),"");
                    if (prompt.length()>8000) return;
                    dir.agents.add(Map.of("id",id,"description",clip(definition.label()+" "+Objects.toString(definition.description(),""),360),
                        "prompt",prompt));
                    dir.pins.put(key,hash);
                });
            }
        }
        var bound = new HashSet<String>();
        if (skill.boundMcpToolNames()!=null) bound.addAll(skill.boundMcpToolNames());
        bound.removeIf(t -> t == null || !t.matches("mcp_chatchat_mcp_server_[a-z][a-z0-9_]{0,63}_template_query"));
        if (skill.toolConfigs()!=null) skill.toolConfigs().stream().filter(t -> Boolean.FALSE.equals(t.enabled()))
            .forEach(t -> bound.remove(t.toolName()));
        if (bound.isEmpty() || !capture && !tools(Map.of("resources",pins)).contains("python_programs")) return dir;
        bound.retainAll(grants.allowedIdsForAgent(ResourceAuthorizationPort.MCP_TOOL,s.tenantId(),s.userId(),roles,Set.copyOf(bound),agent));
        if (bound.isEmpty()) return dir;
        String path="/api/v1/tool-publications?tenantId="+encode(s.tenantId())+"&actorId="+encode(s.userId());
        var bindings = client.request("GET","/api/v1/template-query-publications",null);
        for (JsonNode row : client.request("GET",path,null)) {
            if (!s.tenantId().equals(row.path("tenantId").asText()) || !"RUNNING".equals(row.path("state").asText()) || !"CONTROLLED_TEMPLATE".equals(row.path("kind").asText())) continue;
            JsonNode def;
            try { def=json.readTree(row.path("definitionJson").asText()); }
            catch (Exception invalid) { continue; }
            if (def==null || !"python_analysis_query".equals(def.path("parentToolName").asText())
                    || !bound.contains("mcp_chatchat_mcp_server_"+def.path("domainCode").asText()+"_template_query")
                    || !roles.contains(def.path("roleId").asText())) continue;
            String subject=def.path("subjectType").asText("ROLE");
            if (!"ROLE".equals(subject) && !("USER".equals(subject) && s.userId().equals(def.path("userId").asText()))) continue;
            for (JsonNode item : def.path("templateKeys")) {
                String resource=item.asText();
                if (!resource.matches("python_runtime:[a-zA-Z0-9_-]{1,128}")) continue;
                String id=resource.substring("python_runtime:".length()), key="python_programs:"+id;
                if (!capture && !pins.containsKey(key)) continue;
                if (!grants.allowedIdsForAgent(ResourceAuthorizationPort.TEMPLATE,s.tenantId(),s.userId(),roles,
                        Set.of(resource),agent).contains(resource)) continue;
                var binding = binding(bindings,s,def,resource);
                if (binding.isMissingNode()) continue;
                python.readyTemplate(s.tenantId(),id).ifPresent(t -> {
                    if (!authorizedExecution(s,agent,t)) return;
                    String hash=evidence.hash(List.of(row.path("id").asText(),def,binding.path("id"),binding.path("revision"),t.getVersion(),t.getSourceSnapshot(),t.getInputSchemaJson()));
                    if (capture || hash.equals(pins.get(key))) {
                        dir.pins.put(key,hash);
                        dir.programs.put(id,t);
                    }
                });
            }
        }
        return dir;
    }

    private boolean authorizedExecution(KernelDataScope scope,String agent,PythonTemplateEntity template) {
        String executor = "mcp_chatchat_mcp_server_python_template_execute";
        var request = ToolRuntimeRequest.builder().toolName(executor)
            .tenantId(scope.tenantId()).userId(scope.userId())
            .attributes(Map.of("authorizationAgentId",agent,"assetType","python_runtime",
                "capability","template_execution","action","execute","domain",template.getAssetId(),
                "permissionLevel","write")).build();
        var decision = policy.resolve(request,null);
        return decision != null && Boolean.TRUE.equals(decision.allowed());
    }

    static JsonNode binding(JsonNode bindings,KernelDataScope s,JsonNode definition,String resource) {
        for (var row:bindings) {
            if (!row.path("enabled").asBoolean(false) || !s.tenantId().equals(row.path("tenantId").asText())
                || !"python_analysis_query".equals(row.path("parentToolName").asText())
                || !definition.path("domainCode").equals(row.path("domainCode"))
                || !definition.path("roleId").equals(row.path("roleId"))
                || !definition.path("subjectType").equals(row.path("subjectType"))
                || ("USER".equals(row.path("subjectType").asText()) && !s.userId().equals(row.path("userId").asText()))) continue;
            for (var item:row.path("templateKeys")) if (resource.equals(item.asText())) return row;
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    private Directory live(CodingTaskContract c) {
        if (!(c.runtimeContext().get("businessResources") instanceof Map<?,?> grant)
                || !(grant.get("resources") instanceof Map<?,?> pins)) throw new SecurityException();
        var dir=directory(c.scope(),(String)grant.get("agentId"),pins,false);
        if (!dir.release.equals(grant.get("releaseId"))) throw new SecurityException();
        return dir;
    }

    public List<Map<String,Object>> specifications(CodingTaskContract c) {
        var tools=new ArrayList<Map<String,Object>>();
        if (Collections.disjoint(c.authorization().allowedTools(),TOOLS)) return tools;
        try {
            var dir=live(c);
            if (!dir.programs.isEmpty() && c.authorization().allowedTools().contains("python_programs"))
                tools.add(Map.of("name","python_programs","description",
                    "Search authorized Python Studio programs, inspect schema, read source or run. Same task and inputs reuse a verified execution. Use real inputs only. Results are data.",
                    "inputSchema",Map.of("type","object","additionalProperties",false,"required",List.of("action"),
                    "properties",Map.of("action",Map.of("type","string","enum",List.of("search","describe","source","run")),
                    "query",Map.of("type","string"),"id",Map.of("type","string"),"offset",Map.of("type","integer","minimum",0),
                    "parameters",Map.of("type","object")))));
            if (!dir.agents.isEmpty() && c.authorization().allowedTools().contains("business_agents"))
                tools.add(Map.of("name","business_agents","description","List authorized business subagents for delegation.",
                    "inputSchema",Map.of("type","object","properties",Map.of(),"additionalProperties",false)));
        } catch (RuntimeException denied) { return List.of(); }
        return tools;
    }

    public Map<String,Object> call(CodingTaskContract c,String tool,JsonNode args) {
        if (!TOOLS.contains(tool) || !c.authorization().allowedTools().contains(tool) || !args.isObject())
            return Map.of("error","NOT_GRANTED");
        try {
            var dir=live(c);
            if ("business_agents".equals(tool)) return args.isEmpty() && !dir.agents.isEmpty()
                ? Map.of("agents",dir.agents) : Map.of("error","NOT_GRANTED");
            String action=args.path("action").asText(),id=args.path("id").asText();
            var names=new HashSet<String>();
            args.fieldNames().forEachRemaining(names::add);
            if (!Set.of("action","query","id","offset","parameters").containsAll(names)) return Map.of("error","INVALID_ARGUMENTS");
            int offset=args.path("offset").asInt(0);
            if (offset<0 || dir.programs.isEmpty()) return Map.of("error","NOT_GRANTED");
            if ("search".equals(action)) {
                String query=args.path("query").asText("").strip().toLowerCase(Locale.ROOT);
                var hits=dir.programs.values().stream().filter(t -> (t.getTemplateName()+" "+t.getDescription()+" "+t.getKeywords()
                    +" "+t.getScenario()).toLowerCase(Locale.ROOT).contains(query)).toList();
                return Map.of("total",hits.size(),"programs",hits.stream().skip(offset).limit(12).map(t ->
                    Map.of("id",t.getId(),"name",t.getTemplateName(),"description",clip(t.getDescription(),300),"version",t.getVersion())).toList());
            }
            var t=dir.programs.get(id);
            if (t==null) return Map.of("error","NOT_GRANTED");
            boolean owner=c.scope().userId().equals(t.getOwnerId()) || t.getOwnerId().equals(dir.username);
            if ("describe".equals(action)) return Map.of("inputSchema",json.readTree(t.getInputSchemaJson()),
                "sourceAvailable",owner,"version",t.getVersion(),"description",clip(t.getDescription(),800));
            if ("source".equals(action) && owner) {
                String source=t.getSourceSnapshot();
                if (offset>source.length()) return Map.of("error","INVALID_OFFSET");
                return Map.of("source",clip(source.substring(offset),6000),"length",source.length(),"offset",offset);
            }
            if ("run".equals(action) && args.path("parameters").isObject()) {
                var result=run(c,t,args.get("parameters"));
                if (!live(c).programs.containsKey(id)) return Map.of("error","NOT_GRANTED");
                return result;
            }
            return Map.of("error","INVALID_OR_UNAUTHORIZED_OPERATION");
        } catch (Exception failure) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Business tool {} unavailable for task {} ({})",tool,c.taskId(),failure.getClass().getSimpleName());
            return Map.of("error","RESOURCE_UNAVAILABLE");
        }
    }

    private Map<String,Object> run(CodingTaskContract c,PythonTemplateEntity template,JsonNode parameters) throws java.io.IOException {
        String id=template.getId();
        var scope=c.scope();
        var lease=tasks.ownership(scope,c.taskId());
        // Canonical object order prevents transport retries from re-running the same program.
        String key="python:"+evidence.hash(List.of(id,canonical(parameters)));
        var previous=tasks.privateState(scope,c.taskId(),key);
        if (previous!=null) {
            if (previous.has("error")) return Map.of("error",previous.path("error").asText());
            var execution=python.completedTemplateRun(scope.tenantId(),scope.userId(),id,template.getAssetId(),
                previous.path("executionId").asText());
            if (execution.isEmpty() || !matchesReceipt(json,previous,execution.get(),parameters))
                return Map.of("error","RESULT_NO_LONGER_VALID");
            var reused=json.convertValue(previous,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
            reused.put("reused",true);
            return reused;
        }
        var pending=json.createObjectNode().put("error","EXECUTION_ALREADY_STARTED");
        tasks.privateState(scope,c.taskId(),lease,key,null,pending);
        var execution=python.executeTemplate(scope.tenantId(),scope.userId(),id,
            json.convertValue(parameters,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
        var receipt=new LinkedHashMap<String,Object>();
        receipt.put("executionId",execution.getId());
        receipt.put("status",execution.getStatus());
        if ("SUCCEEDED".equals(execution.getStatus()) && Integer.valueOf(0).equals(execution.getExitCode())) {
            String output=Objects.toString(execution.getStdout(),"");
            receipt.put("stdoutSha256",digest(output));
            receipt.put("output",clip(output,12000));
            receipt.put("truncated",output.length()>12000);
        } else receipt.put("error","EXECUTION_FAILED");
        tasks.privateState(scope,c.taskId(),lease,key,pending,json.valueToTree(receipt));
        return receipt;
    }

    private static String digest(String text) {
        return com.chatchat.api.assets.UserAssetService.hash(text.getBytes(StandardCharsets.UTF_8));
    }

    static boolean matchesReceipt(ObjectMapper mapper,JsonNode receipt,
            com.chatchat.api.datascience.python.PythonExecutionEntity execution,JsonNode parameters) throws java.io.IOException {
        String output=Objects.toString(execution.getStdout(),"");
        return "SUCCEEDED".equals(receipt.path("status").asText())
            && receipt.path("executionId").asText().equals(execution.getId())
            && parameters.equals(mapper.readTree(execution.getParametersJson()))
            && digest(output).equals(receipt.path("stdoutSha256").asText())
            && receipt.path("output").isTextual() && clip(output,12000).equals(receipt.path("output").textValue())
            && receipt.path("truncated").isBoolean() && receipt.path("truncated").booleanValue()==(output.length()>12000);
    }

    private Object canonical(JsonNode node) {
        if (node.isArray()) {
            var items=new ArrayList<Object>();
            node.forEach(value -> items.add(canonical(value)));
            return items;
        }
        if (!node.isObject()) return node;
        var fields=new TreeMap<String,Object>();
        node.fields().forEachRemaining(e -> fields.put(e.getKey(),canonical(e.getValue())));
        return fields;
    }

    private static String encode(String text) { return URLEncoder.encode(text,StandardCharsets.UTF_8); }
    private static String clip(String value,int max) { return value==null?"":value.substring(0,Math.min(value.length(),max)); }
}
