package com.chatchat.mcpserver.templatepublication.admin;

import com.chatchat.platform.spring.mcp.ToolReleaseSchemas;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.retrieval.ResourceAuthorizationPort;
import com.chatchat.common.security.InternalCredentialProperties;
import com.chatchat.common.security.McpCallerSignature;
import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.tool.ToolOutput;
import com.chatchat.common.tool.TemplateToolNames;
import com.chatchat.mcpserver.templatepublication.catalog.TemplateAssetCatalogService;
import com.chatchat.mcpserver.templatepublication.catalog.TemplateCallerScope;
import com.chatchat.mcpserver.mcp.McpInvocationContext;
import com.chatchat.mcpserver.templatepublication.binding.TemplateQueryBindingService;
import com.chatchat.mcpserver.templatepublication.policy.TemplateQueryToolNamePolicy;
import com.chatchat.mcpserver.templatepublication.publisher.TemplateCapabilityPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** Template-first publications reuse immutable release persistence and the existing executor registry. */
@Service @RequiredArgsConstructor
public class TemplateCapabilityService {
    public static final String KIND = "TEMPLATE_CAPABILITY";
    public static final String AGENT_TOOL = "AGENT_TOOL";
    private final ToolReleaseRepository releases;
    private final TemplateAssetCatalogService catalog;
    private final TemplateCallerScope callers;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final ToolRegistry tools;
    private final ResourceAuthorizationPort permissions;
    private final InternalCredentialProperties credentials;
    private final ObjectProvider<TemplateCapabilityPublisher> publisher;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.chatchat.mcpserver.audit.InvocationAuditService audit;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.chatchat.mcpserver.license.McpLicenseService license;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ObjectProvider<com.chatchat.mcpserver.sql.template.SqlTemplateAuthoringService> sqlAuthors;
    @org.springframework.beans.factory.annotation.Autowired
    private TemplateQueryBindingService legacyBindings;

    public List<Map<String,Object>> assigned(String tenant,String actor,Set<String> keys) {
        try (var ignored = callers.open(tenant,actor)) {
            return catalog.assignedTemplates(Set.copyOf(keys)).stream()
                .map(TemplateAssetCatalogService.BoundTemplate::publicView).toList();
        }
    }

    public List<Map<String, Object>> templates(String tenant, String actor, boolean management) {
        try (var ignored = callers.open(tenant, actor)) {
            return catalog.businessTemplates(management).stream().map(TemplateAssetCatalogService.BoundTemplate::publicView).toList();
        }
    }

    public List<Map<String, Object>> publications(String tenant, String actor) {
        return releases.findByTenantIdOrderByCreatedAtDesc(tenant).stream()
            .filter(row -> KIND.equals(row.getKind()) && actor.equals(row.getActorId()))
            .map(this::view).toList();
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> previewCompatibility(String tenant, String actor) {
        try (var ignored = callers.open(tenant, actor)) {
            var history = releases.findByTenantIdOrderByCreatedAtDesc(tenant);
            var current = new HashMap<String, ToolRelease>();
            var legacy = new HashMap<String, List<String>>();
            var caller = McpInvocationContext.current();
            var callerRoles = Arrays.asList(Objects.toString(caller.roles(), "").split(","));
            for (var release : history) {
                if (release.getPublishedAt() == null) continue;
                var snapshot = definition(release);
                if (KIND.equals(release.getKind()) && actor.equals(release.getActorId())) {
                    current.putIfAbsent(snapshot.path("key").asText(), release);
                } else if ("CONTROLLED_TEMPLATE".equals(release.getKind()) && "RUNNING".equals(release.getState())) {
                    var domainCode = snapshot.path("domainCode").asText();
                    if (domainCode.isBlank() || !callerRoles.contains(snapshot.path("roleId").asText())
                            || ("USER".equals(snapshot.path("subjectType").asText())
                                && !actor.equals(snapshot.path("userId").asText()))) continue;
                    var toolName = TemplateQueryToolNamePolicy.toolName(domainCode);
                    var authorized = legacyBindings.resolvePolicy(caller, toolName).allowedTemplates();
                    snapshot.path("templateKeys").forEach(key -> {
                        String value = key.asText();
                        int divider = value.indexOf(':');
                        if (divider > 0 && authorized.getOrDefault(value.substring(0, divider), Set.of())
                                .contains(value.substring(divider + 1))) {
                            legacy.computeIfAbsent(value, ignoredKey -> new ArrayList<>()).add(release.getId());
                        }
                    });
                }
            }
            return catalog.businessTemplates(false).stream().map(template -> {
                var prior = current.get(template.key());
                var sources = legacy.getOrDefault(template.templateKey(), List.of());
                var row = new LinkedHashMap<>(template.publicView());
                row.put("legacyDirectoryReleaseIds", sources);
                if (prior != null) {
                    var snapshot = definition(prior);
                    row.put("previousReleaseId", prior.getId());
                    row.put("previousRevision", snapshot.path("revision").asText());
                    row.put("previousInputSchema", snapshot.path("inputSchema"));
                    boolean active = "RUNNING".equals(prior.getState());
                    if (active && template.matchesRevision(snapshot.path("revision").asText()) && reviewedRelease(prior, snapshot)) {
                        row.put("status", "ELIGIBLE");
                    } else {
                        row.put("status", active ? "REVIEW_REQUIRED" : "INACTIVE_RELEASE");
                    }
                } else {
                    row.put("status", sources.isEmpty() ? "NO_PUBLICATION" : "REVIEW_REQUIRED");
                }
                return Map.copyOf(row);
            }).toList();
        }
    }

    @Transactional
    public synchronized Map<String, Object> publish(String tenant, String actor, String key, String expectedRevision) {
        try (var ignored = callers.open(tenant, actor)) {
            var template = catalog.businessTemplates(false).stream().filter(item -> item.key().equals(key))
                .findFirst().orElseThrow(() -> new SecurityException("Template or asset is not authorized"));
            if (!template.revision().equals(expectedRevision)) throw new IllegalArgumentException("Template changed; refresh and confirm the current version");
            Map<String,Object> sqlEvidence=null;
            Map<String,Object> sqlSnapshot=null;
            if(template.binding().get("sqlRevisionId") instanceof String id) {
                if(sqlAuthors==null)throw new IllegalStateException("SQL publication gate is unavailable");
                sqlEvidence=sqlAuthors.getObject().publicationEvidence(id,tenant,actor);
                sqlSnapshot=sqlAuthors.getObject().publicationSnapshot(id,tenant,actor);
                var existing=sqlAuthors.getObject().existingPublicationId(id,tenant,actor);
                if(existing.isPresent()) {
                    var current=releases.findById(existing.get()).filter(r->KIND.equals(r.getKind())&&tenant.equals(r.getTenantId())&&actor.equals(r.getActorId())).orElseThrow(()->new SecurityException("SQL publication is outside author scope"));
                    if(!"RUNNING".equals(current.getState())||!template.revision().equals(definition(current).path("revision").asText()))
                        throw new IllegalArgumentException("Use SQL Studio to retest and publish or restore this SQL revision");
                    refreshAfterCommit();return view(current);
                }
            }
            String logicalId = UUID.nameUUIDFromBytes((tenant + "\n" + actor + "\n" + key).getBytes(StandardCharsets.UTF_8)).toString();
            lock(logicalId);
            var history = releases.lockLogical(logicalId);
            var active = history.stream().filter(row -> "RUNNING".equals(row.getState())).findFirst();
            if (active.isPresent() && template.revision().equals(definition(active.get()).path("revision").asText())) {
                refreshAfterCommit(); return view(active.get());
            }
            var row = new ToolRelease();
            row.setId(UUID.randomUUID().toString()); row.setLogicalId(logicalId); row.setTenantId(tenant);
            row.setActorId(actor); row.setKind(KIND); row.setState("RUNNING");
            row.setReleaseNumber(history.stream().mapToInt(ToolRelease::getReleaseNumber).max().orElse(0) + 1);
            row.setTitle(template.title()); row.setDescription(template.description());
            row.setCreatedAt(Instant.now()); row.setPublishedAt(row.getCreatedAt());
            var schema = json.valueToTree(template.inputSchema()); ToolReleaseSchemas.compile(schema);
            if (schema.path("properties").has(TemplateToolNames.EXPECTED_RELEASE))
                throw new IllegalArgumentException("Template parameter name is reserved");
            var definition=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(template);
            if(sqlSnapshot!=null) {
                definition.set("sqlSnapshot",json.valueToTree(sqlSnapshot));
                definition.set("sqlTest",json.valueToTree(sqlEvidence));
            }
            row.setDefinitionJson(write(definition)); row.setInputSchemaJson(schema.toString());
            row.setOutputSchemaJson(sqlSnapshot==null ? "{\"type\":\"object\",\"properties\":{}}" : write(sqlOutputSchema()));
            row.setTestEvidenceJson(write(Map.of("type", "TEMPLATE_CONTRACT_VALIDATION", "revision", template.revision(),
                "validatedAt", Instant.now().toString(), "executor", template.executor())));
            if(sqlEvidence!=null)row.setTestEvidenceJson(write(sqlEvidence));
            active.ifPresent(previous -> { previous.setState("OFFLINE"); releases.save(previous); });
            releases.saveAndFlush(row); refreshAfterCommit(); return view(row);
        }
    }

    @Transactional
    public Map<String, Object> offline(String tenant, String actor, String id) {
        var row = releases.findById(id).filter(item -> KIND.equals(item.getKind()) && tenant.equals(item.getTenantId())
            && actor.equals(item.getActorId())).orElseThrow(() -> new SecurityException("Publication is outside current user scope"));
        var revision=definition(row).path("binding").path("sqlRevisionId");
        if(revision.isTextual())sqlAuthors.getObject().offlinePublication(revision.asText(),tenant,actor,id);
        lock(row.getLogicalId());
        row = releases.lockLogical(row.getLogicalId()).stream().filter(item -> id.equals(item.getId())).findFirst().orElseThrow();
        row.setState("OFFLINE"); releases.saveAndFlush(row); refreshAfterCommit(); return view(row);
    }

    /** Discovery and execution call this same fresh policy. Missing Agent identity never means all Agents. */
    public boolean available(ToolRelease row, Map<String, Object> proof) {
        if (!McpCallerSignature.verify(credentials.resolvedSecret(), proof, System.currentTimeMillis())) return false;
        String tenant = text(proof, "tenantId"), actor = text(proof, "userId"), agent = text(proof, "agentId");
        return availableForCaller(row, tenant, actor, agent);
    }

    public boolean canReuseSnapshots(String tenant, String actor, String agent, Map<String,String> releaseIds) {
        if (releaseIds == null || releaseIds.isEmpty() || releaseIds.size() > 64) return false;
        var active = running().stream().filter(row -> tenant.equals(row.getTenantId()))
            .collect(java.util.stream.Collectors.toMap(ToolRelease::getId, row -> row));
        return releaseIds.entrySet().stream().allMatch(source -> {
            var row = active.get(source.getValue());
            return row != null && source.getKey().equals(toolName(row)) && reviewedRelease(row, definition(row))
                && availableForCaller(row, tenant, actor, agent);
        });
    }

    private boolean availableForCaller(ToolRelease row, String tenant, String actor, String agent) {
        if (license != null && (license.runtimeDenialReason() != null || license.toolDenialReason(toolName(row)) != null)) return false;
        if (agent.isBlank() || !tenant.equals(row.getTenantId()) || !"RUNNING".equals(row.getState())) return false;
        String name = toolName(row);
        if (!permissions.allowedIdsForAgent(AGENT_TOOL, tenant, actor, Set.of(), Set.of(name), agent).contains(name)) return false;
        try (var ignored = callers.open(tenant, actor)) {
            var snapshot = definition(row);
            return catalog.businessTemplates(false).stream().anyMatch(template -> template.key().equals(snapshot.path("key").asText())
                && template.matchesRevision(snapshot.path("revision").asText()));
        }
    }

    public ToolOutput invoke(String name, Map<String, Object> input, Map<String, Object> meta) {
        var row = running().stream().filter(item -> toolName(item).equals(name)).findFirst()
            .orElseThrow(() -> new SecurityException("Template tool is offline"));
        if (input != null && input.containsKey(TemplateToolNames.EXPECTED_RELEASE)
                && (!row.getId().equals(input.get(TemplateToolNames.EXPECTED_RELEASE))
                    || !reviewedRelease(row, definition(row))))
            throw new SecurityException("Reviewed template release changed or is unavailable");
        Map<String, Object> proof = map(meta == null ? null : meta.get(McpCallerSignature.KEY));
        if (!available(row, proof)) {
            if (audit != null) audit.recordTemplateCapability(row.getId(), name, Map.of(), false, 0, "Authorization denied");
            throw new SecurityException("Template, asset or Agent authorization is no longer effective");
        }
        long started = System.currentTimeMillis();
        boolean successful = false;
        var invocation=com.chatchat.mcpserver.mcp.McpInvocationContext.current();
        try (var ignored = callers.open(text(proof, "tenantId"), text(proof, "userId"))) {
            var snapshot = definition(row);
            var schema = json.readTree(row.getInputSchemaJson());
            Map<String, Object> parameters = new LinkedHashMap<>();
            for (var entry : (input == null ? Map.<String,Object>of() : input).entrySet()) {
                if (TemplateToolNames.EXPECTED_RELEASE.equals(entry.getKey()) && !schema.path("properties").has(entry.getKey()))
                    continue;
                if (schema.path("properties").has(entry.getKey()) || !ENVELOPE.contains(entry.getKey())) parameters.put(entry.getKey(), entry.getValue());
            }
            var suppliedParameters = parameters;
            for (String identity : List.of("tenantId", "userId", "agentId")) {
                if (schema.path("properties").has(identity)) suppliedParameters.put(identity, text(proof, identity));
            }
            schema.path("properties").fields().forEachRemaining(property -> {
                if (!suppliedParameters.containsKey(property.getKey()) && property.getValue().has("default")) {
                    suppliedParameters.put(property.getKey(), json.convertValue(property.getValue().get("default"), Object.class));
                }
            });
            ToolReleaseSchemas.validate(schema, json.valueToTree(parameters));
            String executor = snapshot.path("executor").asText();
            boolean parameterContainer = Set.of("linux_command_execute", "sql_query_execute", "python_template_execute", "http_request_execute", "api_template_execute").contains(executor);
            Map<String, Object> arguments = new LinkedHashMap<>(parameterContainer ? Map.of() : parameters);
            if (parameterContainer) arguments.put("parameters", new LinkedHashMap<>(parameters));
            arguments.putAll(json.convertValue(snapshot.path("binding"), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>(){}));
            if ("linux_command_execute".equals(executor)) arguments.put(com.chatchat.mcpserver.routing.target.TemplateExecutionTarget.KEY,
                new com.chatchat.mcpserver.routing.target.TemplateExecutionTarget("ssh_host", arguments.get("hostId").toString()));
            if ("sql_query_execute".equals(executor)) arguments.put(com.chatchat.mcpserver.routing.target.TemplateExecutionTarget.KEY,
                new com.chatchat.mcpserver.routing.target.TemplateExecutionTarget("sql_datasource", arguments.get("datasourceId").toString()));
            if ("http_request_execute".equals(executor)) arguments.put(com.chatchat.mcpserver.routing.target.TemplateExecutionTarget.KEY,
                new com.chatchat.mcpserver.routing.target.TemplateExecutionTarget("http_endpoint", arguments.get("endpointId").toString()));
            arguments.put("tenantId", text(proof, "tenantId")); arguments.put("userId", text(proof, "userId"));
            if("sql_query_execute".equals(executor) && invocation!=null) {
                String trace=invocation.traceId()==null?invocation.requestId():invocation.traceId();
                if(trace!=null&&!trace.isBlank())arguments.put("sourceTaskId",trace);
            }
            Map<String,Object> trustedContext = new LinkedHashMap<>();
            trustedContext.put("tenantId", text(proof, "tenantId")); trustedContext.put("userId", text(proof, "userId"));
            trustedContext.put("agentId", text(proof, "agentId")); trustedContext.put("authorizationAgentId", text(proof, "agentId"));
            var caller = com.chatchat.mcpserver.mcp.McpInvocationContext.current();
            trustedContext.put("roles", caller == null ? "" : Objects.toString(caller.roles(), ""));
            trustedContext.put("permissionLevel", Objects.toString(arguments.get("permissionLevel"), "read"));
            arguments.put("roles", trustedContext.get("roles"));
            ToolOutput output = tools.executeEnhancedTool(snapshot.path("executor").asText(), ToolInput.builder()
                .parameters(arguments).userId(text(proof, "userId")).context(trustedContext).build());
            if (output == null) throw new IllegalStateException("Template executor produced no result");
            output.setMetadata(new LinkedHashMap<>(output.getMetadata() == null ? Map.of() : output.getMetadata()));
            output.getMetadata().put("templatePublication", Map.of("releaseId", row.getId(), "toolName", name,
                "templateRevision", snapshot.path("revision").asText(), "userId", text(proof, "userId"), "agentId", text(proof, "agentId")));
            if(invocation!=null){
                if(invocation.requestId()!=null)output.getMetadata().put("requestId",invocation.requestId());
                if(invocation.traceId()!=null)output.getMetadata().put("traceId",invocation.traceId());
            }
            successful = output.isSuccess(); return output;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new IllegalStateException("Invalid stored template contract", invalid); }
        finally {
            if (audit != null) audit.recordTemplateCapability(row.getId(), name,
                Map.of("tenantId", text(proof, "tenantId"), "userId", text(proof, "userId"), "agentId", text(proof, "agentId")),
                successful, System.currentTimeMillis() - started, successful ? null : "Template execution failed");
        }
    }

    private static final Set<String> ENVELOPE = Set.of("tenantId", "userId", "username", "roles", "agentId", "mcpContext",
        "traceId", "requestId", "conversationId", "workspaceId", "env", "domain", "assetType", "permissionLevel", "scopeExpression");
    public List<ToolRelease> running() { return releases.findByState("RUNNING").stream().filter(row -> KIND.equals(row.getKind())).toList(); }
    public boolean reviewedRelease(ToolRelease row, com.fasterxml.jackson.databind.JsonNode snapshot) {
        if (!KIND.equals(row.getKind()) || !"RUNNING".equals(row.getState()) || row.getPublishedAt() == null
                || !snapshot.path("revision").asText().matches("[a-f0-9]{64}")
                || snapshot.path("inputSchema").path("properties").has(TemplateToolNames.EXPECTED_RELEASE)) return false;
        if (snapshot.path("binding").path("sqlRevisionId").isTextual()) {
            return "sql_query_execute".equals(snapshot.path("executor").asText())
                && snapshot.path("sqlTest").path("success").asBoolean(false);
        }
        if (row.getTestEvidenceJson() == null) return false;
        try {
            var receipt = json.readTree(row.getTestEvidenceJson());
            return "TEMPLATE_CONTRACT_VALIDATION".equals(receipt.path("type").asText())
                && snapshot.path("revision").equals(receipt.path("revision"))
                && snapshot.path("executor").equals(receipt.path("executor"));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return false;
        }
    }
    public static String toolName(ToolRelease row) { return "tpl_" + row.getLogicalId().replace("-", ""); }
    public Map<String, Object> view(ToolRelease row) {
        var definition = definition(row);
        return Map.ofEntries(Map.entry("id", row.getId()), Map.entry("logicalId", row.getLogicalId()), Map.entry("toolName", toolName(row)),
            Map.entry("title", row.getTitle()), Map.entry("state", row.getState()), Map.entry("version", row.getReleaseNumber()),
            Map.entry("key", definition.path("key").asText()), Map.entry("reviewed", reviewedRelease(row, definition)),
            Map.entry("templateKey", definition.path("templateKey").asText()), Map.entry("revision", definition.path("revision").asText()),
            Map.entry("assetName", definition.path("assetName").asText()),
            Map.entry("parameterSchema", definition.path("inputSchema")),
            Map.entry("verifiedReadOnlySql", "sql_query_execute".equals(definition.path("executor").asText())
                && definition.path("binding").path("sqlRevisionId").isTextual()
                && definition.path("sqlTest").path("success").asBoolean(false)),
            Map.entry("category", definition.path("category").asText()),
            Map.entry("description", Objects.toString(row.getDescription(), "")),
            Map.entry("publishedAt", row.getPublishedAt().toString()));
    }
    public com.fasterxml.jackson.databind.JsonNode definition(ToolRelease row) {
        try { return json.readTree(row.getDefinitionJson()); } catch (Exception ex) { throw new IllegalStateException("Invalid stored template publication", ex); }
    }
    private void lock(String identity) {
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            if ("PostgreSQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) {
                try (var statement = connection.prepareStatement("select pg_advisory_xact_lock(?)")) {
                    statement.setLong(1, identity.hashCode()); statement.execute();
                }
            }
            return null;
        });
    }
    private void refreshAfterCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { publisher.getObject().refreshPublication(); }
        });
    }
    private String write(Object value) { try { return json.writeValueAsString(value); } catch (Exception ex) { throw new IllegalArgumentException(ex); } }
    /** Actual ToolOutput -> sql_result.v1 -> result-set envelope, without invented SQL columns. */
    private Map<String,Object> sqlOutputSchema() {
        var resultSet=Map.of("type","object","properties",Map.of(
            "rows",Map.of("type","array","items",Map.of("type","object")),
            "columns",Map.of("type","array","items",Map.of("type","string")),
            "rowCount",Map.of("type","integer")));
        return Map.of("type","object","required",List.of("success"),"properties",Map.of(
            "success",Map.of("type","boolean"),
            "errorMessage",Map.of("type",List.of("string","null")),
            "data",Map.of("type",List.of("object","null"),"properties",Map.of(
                "success",Map.of("type","boolean"),"data",resultSet))),
            "description","ToolOutput envelope. SQL rows are at $.data.data.rows, not top-level SQL column fields. Preserve the envelope when passing results to later steps.");
    }
    @SuppressWarnings("unchecked") private Map<String,Object> map(Object value) { return value instanceof Map<?,?> m ? (Map<String,Object>)m : Map.of(); }
    private String text(Map<String,Object> values, String key) { return Objects.toString(values.get(key), ""); }
}
