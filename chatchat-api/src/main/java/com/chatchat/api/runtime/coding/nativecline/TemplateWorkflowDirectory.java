package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.plan.template.*;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.api.service.AgentTemplateToolPolicy;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.service.McpToolCandidateRetriever;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.mcp.capability.McpDynamicCapabilityRoute;
import com.chatchat.common.mcp.catalog.McpToolCatalogQueryPort;
import com.chatchat.api.runtime.coding.CapabilityDisclosure;
import com.chatchat.common.retrieval.ResourceAuthorizationPort;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.common.tool.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Join caller-visible assets with published, Agent-bound workflow contracts. No connection data leaves Java. */
@Service
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public record TemplateWorkflowDirectory(NativeBusinessResources business, McpToolCandidateRetriever policy,
        AgentTemplateToolPolicy direct, ToolRegistry registry, McpToolCatalogQueryPort catalog, WorkflowCatalogIndex index) {
    static final String POLICY = "template_workflow:policy";
    static final String PIN = "template_workflow:catalog";

    public static boolean hasCatalog(Map<String,?> capabilities) {
        return capabilities.get("businessResources") instanceof Map<?,?> grant
            && grant.get("resources") instanceof Map<?,?> pins && pins.containsKey(PIN);
    }
    private static final TemplateWorkflowPluginRegistry PLUGINS = TemplateWorkflowPluginRegistry.load();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(TemplateWorkflowDirectory.class);

    record Entry(String id,String assetId,String target,String discovery,String executor,long revision,
                 String plugin,JsonNode row) {
        String template() { return row.path("templateKey").asText().split(":",2)[1]; }
        String label() { return row.path("assetName").asText(); }
    }
    record Directory(String release,Map<String,Entry> entries,String policy) {}
    record Selection(Map<String,Entry> entries,List<WorkflowCatalogIndex.Hit> hits,String ranking) {
        Selection(Map<String,Entry> entries,List<WorkflowCatalogIndex.Hit> hits) { this(entries,hits,""); }
    }

    private String scopeId(KernelDataScope scope,String agent,String release,Map<?,?> pins) {
        return business.evidence().hash(List.of(scope.tenantId(),scope.userId(),agent,release,pins.get(PIN),pins.get(POLICY)));
    }

    public Map<String,Object> snapshot(KernelDataScope scope,String agent,Map<String,Object> original) {
        try {
            var d = resolve(scope,agent,null);
            if (d.entries.isEmpty()) return original;
            var pins = new TreeMap<String,String>();
            if (original.get("resources") instanceof Map<?,?> existing) {
                if (existing.size()>=256 || !d.release.equals(original.get("releaseId"))) return original;
                existing.forEach((k,v)->pins.put(k.toString(),v.toString()));
            }
            pins.put(PIN,business.evidence().hash(d.entries.keySet()));
            if(index.enabled() && d.policy!=null && pins.size()<256) {
                pins.put(POLICY,d.policy);
                index.publish(scopeId(scope,agent,d.release,pins),d.policy,d.entries.values(),scope.tenantId());
            }
            if (pins.size() < 256 && d.policy != null) {
                try {
                    pins.put(WorkflowSnapshotLineage.PIN, WorkflowSnapshotLineage.policy(this, scope, d.policy));
                } catch (RuntimeException unavailable) {
                    if (Thread.currentThread().isInterrupted() || unavailable instanceof java.util.concurrent.CancellationException)
                        throw unavailable;
                    LOG.debug("No reusable snapshot policy for agent={}", agent);
                }
            }
            return Map.of("agentId",agent,"releaseId",d.release,"resources",pins);
        } catch (RuntimeException failure) {
            if (Thread.currentThread().isInterrupted() || failure instanceof java.util.concurrent.CancellationException) throw failure;
            LOG.warn("Template directory unavailable for {} ({})",agent,failure.getClass().getSimpleName());
            return original;
        }
    }

    Map<String,Entry> live(CodingTaskContract task) {
        if (!(task.runtimeContext().get("businessResources") instanceof Map<?,?> grant)
                || !(grant.get("resources") instanceof Map<?,?> pins) || !pins.containsKey(PIN)) throw new SecurityException();
        var d = resolve(task.scope(),(String)grant.get("agentId"),null);
        if(pins.containsKey(POLICY) && !Objects.equals(d.policy,pins.get(POLICY))) throw new SecurityException();
        if (!d.release.equals(grant.get("releaseId")) || !business.evidence().hash(d.entries.keySet()).equals(pins.get(PIN)))
            throw new SecurityException();
        return d.entries;
    }

    Map<String,Entry> historical(CodingTaskContract task, String agent) {
        if (!(task.runtimeContext().get("businessResources") instanceof Map<?,?> grant)
            || !agent.equals(grant.get("agentId")) || !(grant.get("resources") instanceof Map<?,?> pins)
            || !pins.containsKey(WorkflowSnapshotLineage.PIN)) throw new SecurityException();
        var current = resolve(task.scope(), agent, null);
        if (current.policy == null || !current.release.equals(grant.get("releaseId"))
            || !business.evidence().hash(current.entries.keySet()).equals(pins.get(PIN))
            || !WorkflowSnapshotLineage.policy(this, task.scope(), current.policy).equals(pins.get(WorkflowSnapshotLineage.PIN)))
            throw new SecurityException();
        return current.entries;
    }

    Selection select(CodingTaskContract task,JsonNode args,String after) {
        if (!(task.runtimeContext().get("businessResources") instanceof Map<?,?> grant)
                || !(grant.get("resources") instanceof Map<?,?> pins) || !pins.containsKey(PIN)) throw new SecurityException();
        if(!pins.containsKey(POLICY)) return null; // Existing tasks retain their original full-snapshot checks.
        String agent=(String)grant.get("agentId"), release=(String)grant.get("releaseId");
        String scope=scopeId(task.scope(),agent,release,pins);
        var window=index.select(scope,args,after);
        if(window==null) {
            var verified=live(task);
            index.publish(scope,(String)pins.get(POLICY),verified.values(),task.scope().tenantId());
            window=index.select(scope,args,after);
            if(window==null) return null;
        }
        var keys=new TreeSet<String>();
        if(window.anchor()!=null) keys.add(window.anchor().key());
        for(var hit:window.hits()) keys.add(hit.key());
        var current=resolve(task.scope(),agent,keys);
        return verifySelection(current,release,(String)pins.get(POLICY),window);
    }

    static Selection verifySelection(Directory current,String release,String policy,WorkflowCatalogIndex.Window window) {
        if(!release.equals(current.release) || !window.policy().equals(current.policy)
                || !window.policy().equals(policy)) throw new SecurityException();
        if(window.anchor()!=null) requireCurrent(current,window.anchor());
        var visible=new TreeMap<String,Entry>();
        for(var hit:window.hits()) visible.put(hit.id(),requireCurrent(current,hit));
        return new Selection(visible,window.hits(),window.ranking());
    }

    private static Entry requireCurrent(Directory current,WorkflowCatalogIndex.Hit hit) {
        var entry=current.entries.get(hit.id());
        if(entry==null || !hit.key().equals(entry.row.path("templateKey").asText())) throw new SecurityException();
        return entry;
    }

    private Directory resolve(KernelDataScope s,String agent,Set<String> requested) {
        var release = business.published(s,agent).orElseThrow(SecurityException::new);
        var result = new Directory(release.releaseId(),new TreeMap<>(),null);
        var skill = release.skill();
        var bound = new HashSet<String>();
        if (skill.boundMcpToolNames()!=null) bound.addAll(skill.boundMcpToolNames());
        if (skill.toolConfigs()!=null) {
            skill.toolConfigs().stream().filter(t->Boolean.TRUE.equals(t.enabled())).forEach(t->bound.add(t.toolName()));
            skill.toolConfigs().stream().filter(t->Boolean.FALSE.equals(t.enabled())).forEach(t->bound.remove(t.toolName()));
        }
        if (bound.isEmpty()) return result;
        var user = business.users().getUserView(s.userId());
        if (!s.tenantId().equals(user.tenantId()) || !s.userId().equals(user.id()) || !"enabled".equalsIgnoreCase(user.status()))
            throw new SecurityException();
        var roles = Set.copyOf(user.roleIds());
        var request = InteractionRequest.builder().tenantId(s.tenantId()).userId(s.userId()).skillId(agent)
                .availableTools(List.copyOf(bound)).query("").build();
        // Relevance ranking is not an ACL. Discover all granted bindings, even outside the top-K.
        if(bound.stream().noneMatch(n->TemplateToolNames.remote(n)!=null ||
                registry.hasTool(n) && TemplateWorkflowMetadata.fixedScope(registry.getToolMetadata(n)).isPresent())) return result;
        var allowed = new HashSet<>(policy.retrieve(request,List.copyOf(bound),0).allowedNames());
        allowed.retainAll(bound);
        var disabled=new HashSet<String>();
        if(skill.toolConfigs()!=null) skill.toolConfigs().stream().filter(t->Boolean.FALSE.equals(t.enabled()))
                .forEach(t->disabled.add(t.toolName()));
        // Published groups may carry a publisher-declared executor dependency.
        var registered=catalog.registeredTools();
        var parents=new HashSet<String>();
        for(var tool:registered) if(allowed.contains(tool.localToolName())) {
            var metadata=registry.getToolMetadata(tool.localToolName());
            if(TemplateWorkflowMetadata.fixedScope(metadata).isPresent())
                McpDynamicCapabilityRoute.fromToolMetadata(TemplateWorkflowMetadata.publisher(metadata))
                    .ifPresent(r->parents.add(r.parentToolName()));
        }
        if(!parents.isEmpty()) {
            var dependencies=registered.stream().map(McpToolCatalogQueryPort.RegisteredTool::localToolName)
                .filter(n->!bound.contains(n) && !disabled.contains(n) && registry.hasTool(n))
                .filter(n->parents.contains(TemplateWorkflowMetadata.publisher(registry.getToolMetadata(n)).get("templateDiscoveryTool")))
                .distinct().toList();
            if(!dependencies.isEmpty()) {
                var authorized=policy.retrieve(request,dependencies,0).allowedNames();
                dependencies.stream().filter(authorized::contains).forEach(allowed::add);
            }
        }
        var tools = registered.stream().filter(t->allowed.contains(t.localToolName())
                && registry.hasTool(t.localToolName())).toList();
        var providers = tools.stream().filter(t->bound.contains(t.localToolName())
                && TemplateWorkflowMetadata.fixedScope(registry.getToolMetadata(t.localToolName())).isPresent()).toList();
        var names = new HashSet<String>();
        tools.stream().filter(t->bound.contains(t.localToolName()) && TemplateToolNames.remote(t.localToolName())!=null)
                .forEach(t->names.add(t.remoteToolName()));
        if (providers.isEmpty() && names.isEmpty()) return result;
        String suffix = "?tenantId="+encode(s.tenantId())+"&actorId="+encode(s.userId());
        if (!names.isEmpty()) {
            var authorized = direct.allowed(s.tenantId(),s.userId(),agent,names);
            for (var row:business.client().request("GET","/api/v1/template-capabilities/publications"+suffix,null)) {
                String name=row.path("toolName").asText();
                if (!"RUNNING".equals(row.path("state").asText()) || !authorized.contains(name)) continue;
                var local = TemplateToolNames.local(name);
                if (allowed.contains(local) && registry.hasTool(local) && row.path("reviewed").asBoolean()
                        && business.client().request("POST","/api/v1/template-capabilities/snapshot-access",
                            business.json().valueToTree(Map.of("tenantId",s.tenantId(),"actorId",s.userId(),"agentId",agent,
                                "releases",Map.of(name,row.path("id").asText())))).asBoolean(false))
                    add(result,row,"",local,"published-capability",row.path("id").asText());
            }
        }
        if (providers.isEmpty()) return result;
        var bindings=business.client().request("GET","/api/v1/template-query-publications",null);
        // Resolve Workflow Plugin and binding identity before fetching any definitions.
        record Route(String discovery,String executor,String plugin,String revision) {}
        var routes=new TreeMap<String,List<Route>>();
        for(var provider:providers) {
            String name=provider.localToolName();
            var meta=registry.getToolMetadata(name);
            var route=McpDynamicCapabilityRoute.fromToolMetadata(TemplateWorkflowMetadata.publisher(meta)).orElse(null);
            if(route==null) continue;
            var discovery=new TemplateWorkflowTool(name,ToolWorkflowRole.TEMPLATE_DISCOVERY,
                ToolWorkflowContract.declaredProtocolFamily(meta).orElse(null),TemplateWorkflowMetadata.assetType(meta),route.parentToolName());
            var matches=new TreeMap<String,String>();
            for(var candidate:tools) {
                if(!provider.serviceId().equals(candidate.serviceId())) continue;
                var executor=candidate.localToolName();
                var m=registry.getToolMetadata(executor);
                if(ToolWorkflowContract.resolveRole(executor,m)!=ToolWorkflowRole.TEMPLATE_EXECUTION
                        || !bound.contains(executor) && !route.parentToolName().equals(TemplateWorkflowMetadata.publisher(m).get("templateDiscoveryTool"))) continue;
                var descriptor=new TemplateWorkflowTool(executor,ToolWorkflowRole.TEMPLATE_EXECUTION,
                    ToolWorkflowContract.declaredProtocolFamily(m).orElse(null),TemplateWorkflowMetadata.assetType(m));
                PLUGINS.resolve(descriptor).filter(p->bound.contains(executor) ? p.accepts(discovery,descriptor)
                        : p.acceptsDiscoveryRelation(discovery,descriptor,route.parentToolName()))
                    .ifPresent(p->matches.put(executor,p.id()));
            }
            if(matches.size()!=1) continue;
            for(var binding:bindings) {
                if(!binding.path("enabled").asBoolean() || !s.tenantId().equals(binding.path("tenantId").asText())
                        || !provider.serviceId().equals(binding.path("serviceId").asText())
                        || !provider.remoteToolName().equals(binding.path("toolName").asText())
                        || !route.parentToolName().equals(binding.path("parentToolName").asText())
                        || !roles.contains(binding.path("roleId").asText())
                        || !("ROLE".equals(binding.path("subjectType").asText()) ||
                            ("USER".equals(binding.path("subjectType").asText()) && s.userId().equals(binding.path("userId").asText())))) continue;
                var selected=new Route(name,matches.firstKey(),matches.firstEntry().getValue(),
                    binding.path("id").asText()+":"+binding.path("revision").asText());
                for(var key:binding.path("templateKeys")) if(key.isTextual() && !key.asText().isBlank())
                    routes.computeIfAbsent(key.asText(),k->new ArrayList<>()).add(selected);
            }
        }
        if(routes.isEmpty()) return result;
        var keys=new TreeSet<>(business.grants().allowedIdsForAgent(ResourceAuthorizationPort.TEMPLATE,
                s.tenantId(),s.userId(),roles,Set.copyOf(routes.keySet()),agent));
        keys.retainAll(routes.keySet());
        if(keys.isEmpty()) return result;
        // Hash the complete active binding set before narrowing the read. Order from the control plane is not stable.
        var versions=new TreeMap<String,List<String>>();
        var routeIds=new HashMap<Route,String>();
        for(String key:keys) for(var route:routes.get(key)) {
            String version=routeIds.computeIfAbsent(route,r->business.evidence().hash(List.of(
                    r.discovery(),r.executor(),r.plugin(),r.revision(),registry.getToolRevision(r.executor()))));
            versions.computeIfAbsent(version,ignored->new ArrayList<>()).add(key);
        }
        String policyVersion=business.evidence().hash(List.of(new TreeSet<>(roles),result.entries.keySet(),versions));
        var scoped=new Directory(result.release,result.entries,policyVersion);
        if(requested!=null) keys.retainAll(requested);
        if(keys.isEmpty()) return scoped;
        var rows=business.client().request("POST","/api/v1/template-capabilities/assigned"+suffix,
                business.json().valueToTree(keys));
        if(!rows.isArray()) throw new SecurityException();
        for(var row:rows) {
            var key=row.path("templateKey").asText();
            if(!keys.contains(key)) throw new SecurityException();
            for(var route:routes.get(key))
                add(result,row,route.discovery(),route.executor(),route.plugin(),route.revision());
        }
        LOG.debug("Authorized template directory agent={} groups={} entries={}",agent,providers.size(),result.entries.size());
        return scoped;
    }

    private void add(Directory d,JsonNode row,String discovery,String executor,String plugin,String release) {
        String key=row.path("key").asText(), resource=row.path("templateKey").asText();
        int pos=key.lastIndexOf('@');
        if(pos<=0 || pos==key.length()-1 || !resource.matches("[^:]+:.+") || row.path("revision").asText().isBlank()) return;
        try {
            for (String field : List.of("templateKey","assetName","title","description"))
                CapabilityDisclosure.check(row.path(field).asText());
            CapabilityDisclosure.checkSchema(row.path("inputSchema"));
            CapabilityDisclosure.checkSchema(row.path("parameterSchema"));
        } catch (SecurityException unsafe) {
            return;
        }
        String target=key.substring(pos+1);
        String asset=business.evidence().hash(List.of(resource.split(":",2)[0],target));
        String id=business.evidence().hash(List.of(key,resource,row.path("revision").asText(),release,discovery,executor,plugin));
        d.entries.put(id,new Entry(id,asset,target,discovery,executor,registry.getToolRevision(executor),plugin,row));
    }
    private static String encode(String text) { return URLEncoder.encode(text,StandardCharsets.UTF_8); }
}
