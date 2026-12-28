package com.chatchat.mcpserver.templatepublication.catalog;

import com.chatchat.mcpserver.api.registry.ApiServiceConfigService;
import com.chatchat.mcpserver.category.BusinessCategory;
import com.chatchat.mcpserver.category.BusinessCategoryService;
import com.chatchat.mcpserver.authorization.McpAuthorizationService;
import com.chatchat.common.security.McpScopeExpression;
import com.chatchat.mcpserver.database.definition.DatabaseQueryConfigService;
import com.chatchat.mcpserver.database.definition.DatabaseQueryConfig;
import com.chatchat.mcpserver.external.ExternalMcpRegistryService;
import com.chatchat.mcpserver.external.ExternalMcpService;
import com.chatchat.mcpserver.external.ExternalMcpToolPublisher;
import com.chatchat.mcpserver.ops.command.CommandTemplateService;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.chatchat.mcpserver.ops.ssh.SshHostConfigService;
import com.chatchat.mcpserver.ops.ssh.SshHostConfig;
import com.chatchat.mcpserver.python.PythonMcpToolPublisher;
import com.chatchat.mcpserver.python.PythonTemplateCatalog;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig;
import com.chatchat.mcpserver.sql.template.SqlTemplateService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class TemplateAssetCatalogService {

    public static final String BUSINESS = "business_system";
    @Autowired(required=false) private com.chatchat.mcpserver.business.BusinessStore browserStore;
    private List<com.fasterxml.jackson.databind.node.ObjectNode> browserTemplates(){
        return browserStore==null?List.of():browserStore.available();
    }
    public static final String SSH = "ssh_host";
    public static final String SQL = "sql_datasource";
    public static final String HTTP = "http_endpoint";
    public static final String DATABASE_QUERY = "database_query";
    public static final String API = "api_service";
    public static final String PYTHON = "python_runtime";

    private final CommandTemplateService commandTemplateService;
    private final SqlTemplateService sqlTemplateService;
    private final HttpEndpointConfigService httpEndpointConfigService;
    private final DatabaseQueryConfigService databaseQueryConfigService;
    private final ApiServiceConfigService apiServiceConfigService;
    @Autowired private com.chatchat.mcpserver.externalapi.ExternalApiReview reviews;
    private final PythonTemplateCatalog pythonTemplateCatalog;
    private final BusinessCategoryService businessCategoryService;
    private final SshHostConfigService sshHostConfigService;
    private final SqlDatasourceConfigService sqlDatasourceConfigService;
    private final McpAuthorizationService authorizationService;
    private final ObjectMapper objectMapper;
    @Autowired(required = false)
    private ExternalMcpRegistryService externalMcpRegistry;
    @Autowired(required = false)
    private com.chatchat.common.retrieval.ResourceAuthorizationPort templateAuthorization;

    /** Business catalog intersects template grants with the actual asset ACL; never returns secrets. */
    public List<BoundTemplate> businessTemplates(boolean management) {
        return businessTemplates(management,null);
    }

    /** Assignment may narrow the caller ACL, never replace it. An empty selection grants nothing. */
    public List<BoundTemplate> assignedTemplates(Set<String> keys) {
        return keys.isEmpty() ? List.of() : businessTemplates(false,Set.copyOf(keys));
    }

    private List<BoundTemplate> businessTemplates(boolean management,Set<String> keys) {
        var caller = authorizationService.currentCallerContext();
        if (caller == null || caller.userId() == null || caller.tenantId() == null) return List.of();
        var queries = keys == null ? databaseQueryConfigService.listEnabled() :
            databaseQueryConfigService.listAssigned(keys.stream().filter(k -> k.startsWith(DATABASE_QUERY + ":"))
                .map(k -> k.substring(DATABASE_QUERY.length()+1)).collect(Collectors.toSet()));
        var byName = queries.stream().collect(Collectors.groupingBy(DatabaseQueryConfig::getToolName));
        var datasources = sqlDatasourceConfigService.listEnabled();
        var bySource = datasources.stream().collect(Collectors.toMap(SqlDatasourceConfig::getId,
            Function.identity(), (first, other) -> first));
        var entries = entries(queries,datasources).stream().filter(e -> keys == null || keys.contains(e.asset().key()))
            .filter(entry -> entry.tenantId() == null
            || entry.tenantId().equals(caller.tenantId())).toList();
        Set<String> candidates = entries.stream().map(entry -> entry.asset().key()).collect(Collectors.toSet());
        Set<String> allowed = management ? candidates : templateAuthorization == null ? Set.of()
            : templateAuthorization.allowedIds(com.chatchat.common.retrieval.ResourceAuthorizationPort.TEMPLATE,
                caller.tenantId(), caller.userId(), Set.of(), candidates);
        List<BoundTemplate> result = new ArrayList<>();
        for (var entry : entries) {
            var asset = entry.asset();
            if (!allowed.contains(asset.key())) continue;
            if (externalMcpRegistry != null && asset.templateId().startsWith("external_")) {
                for (var service : externalMcpRegistry.list()) {
                    if (!service.isEnabled()) continue;
                    for (var template : externalMcpRegistry.templates(service)) {
                        String name = ExternalMcpToolPublisher.publishedName(service.getId(), template.name());
                        if (template.readOnly() && name.equals(asset.templateId())
                            && (management || authorizationService.callerAllows(name, null))) {
                            result.add(bound(asset, service.getId(), service.getName(), name, Map.of(), service, template));
                        }
                    }
                }
                continue;
            }
            switch (asset.assetType()) {
                case BUSINESS -> {
                    var t=browserStore.find(true,asset.templateId());
                    String id=t.get("assetId").asText();
                    if(!management&&!authorizationService.callerAllows("business_browser_execute",
                        McpScopeExpression.of(BUSINESS,"execute","query",caller.tenantId(),id,"read")))continue;
                    var a=browserStore.find(false,id);
                    var binding=new LinkedHashMap<String,Object>(Map.of("assetId",id,"template",asset.templateId(),"permissionLevel","read"));
                    if(!management && "EDIT".equals(a.path("operationMode").asText()) &&
                            authorizationService.callerAllowsOperation("business_browser_execute",BUSINESS,id,"write"))
                        binding.put("editRevision",a.path("revision").asText());
                    result.add(bound(asset,id,a.get("name").asText(),"business_browser_execute",binding,t,a.get("revision")));
                }
                case SSH -> {
                    var template = commandTemplateService.listEnabled().stream()
                        .filter(t -> t.getCode().equals(asset.templateId())).findFirst().orElse(null);
                    if (template == null) continue;
                    for (var host : sshHostConfigService.listEnabled()) {
                        if (!readIds(host.getAllowedCommandsJson()).contains(template.getCode())) continue;
                        String level = "HIGH".equalsIgnoreCase(template.getRiskLevel()) ? "manage" : "MEDIUM".equalsIgnoreCase(template.getRiskLevel()) ? "write" : "read";
                        if (!management && !authorizationService.callerAllows("linux_command_execute",
                            McpScopeExpression.of(SSH, "execute", "command", caller.tenantId(), host.getId(), level))) continue;
                        result.add(bound(asset, host.getId(), host.getName(), "linux_command_execute",
                            Map.of("hostId", host.getId(), "template", template.getCode(), "permissionLevel", level), template, host));
                    }
                }
                case SQL -> {
                    var template = sqlTemplateService.listEnabled().stream()
                        .filter(t -> t.getCode().equals(asset.templateId())).findFirst().orElse(null);
                    if (template == null) continue;
                    for (var datasource : datasources) {
                        var templateAllowlist = readIds(datasource.getAllowedTemplatesJson());
                        if (!templateAllowlist.isEmpty() && !templateAllowlist.contains(template.getCode())
                            || !sqlTemplateService.isCompatible(template, datasource)) continue;
                        if (!management && !authorizationService.callerAllows("sql_query_execute",
                            McpScopeExpression.of(SQL, "execute", "query", caller.tenantId(), datasource.getId(), "read"))) continue;
                        var binding=new LinkedHashMap<String,Object>(Map.of("datasourceId",datasource.getId(),"template",template.getCode(),"permissionLevel","read"));
                        if(template.getPublicationGroupId()!=null)binding.put("sqlRevisionId",template.getId());
                        result.add(bound(asset,datasource.getId(),datasource.getName(),"sql_query_execute",binding,template,datasource));
                    }
                }
                case HTTP -> httpEndpointConfigService.listEnabled().stream().filter(endpoint -> !endpoint.isSharedGateway())
                    .filter(t -> asset.templateId().equals(t.getToolName()))
                    .filter(t -> management || authorizationService.callerAllowsOperation("http_request_execute", HTTP, t.getId(), httpLevel(t.getMethod())))
                    .forEach(t -> result.add(bound(asset, t.getId(), t.getName(), "http_request_execute",
                        Map.of("endpointId", t.getId(), "template", t.getToolName(), "permissionLevel", httpLevel(t.getMethod())), t)));
                case DATABASE_QUERY -> {
                    for (var template : byName.getOrDefault(asset.templateId(),List.of())) {
                        var datasource = bySource.get(template.getDatasourceId());
                        if (datasource == null) {
                            String id=template.getDatasourceId();
                            if (id == null || id.isBlank() || !databaseQueryConfigService.hasManagedSource(template)) continue;
                            if (!management && !authorizationService.callerAllows("sql_query_execute",
                                McpScopeExpression.of(SQL,"execute","query",caller.tenantId(),id,"read"))) continue;
                            result.add(bound(asset,id,id,"sql_query_execute",
                                Map.of("datasourceId",id,"template",template.getToolName(),"permissionLevel","read"),template));
                            continue;
                        }
                        if (!management && !authorizationService.callerAllows("sql_query_execute",
                            McpScopeExpression.of(SQL, "execute", "query", caller.tenantId(), datasource.getId(), "read"))) continue;
                        result.add(bound(asset, datasource.getId(), datasource.getName(), "sql_query_execute",
                            Map.of("datasourceId", datasource.getId(), "template", template.getToolName(), "permissionLevel", "read"), template, datasource));
                    }
                }
                case API -> {
                    for (var template : apiServiceConfigService.listEnabled()) {
                        if (!asset.templateId().equals(template.getToolName())) continue;
                        var gateway = httpEndpointConfigService.listEnabled().stream().filter(item -> item.getId().equals(template.getGatewayId())).findFirst();
                        if (template.getGatewayId() != null && !template.getGatewayId().isBlank() && gateway.isEmpty()) continue;
                        String level;
                        try {
                            level=reviews!=null && reviews.reviewed(template,gateway.orElse(null)) ? "read" : httpLevel(template.getMethod());
                        } catch (SecurityException changed) { continue; }
                        if (!management && !authorizationService.callerAllowsOperation("api_template_execute", API, template.getId(), level)) continue;
                        result.add(bound(asset, template.getId(), template.getTitle(), "api_template_execute",
                            Map.of("templateId", template.getToolName(), "permissionLevel", level), template, gateway.orElse(null)));
                    }
                }
                case PYTHON -> {
                    for (var template : pythonTemplateCatalog.listPublished()) {
                        if (!caller.tenantId().equals(template.getTenantId()) || !asset.templateId().equals(template.getId())) continue;
                        var environment = pythonTemplateCatalog.publishedEnvironment(template);
                        if (environment == null || !management && !authorizationService.callerAllowsOperation(
                            PythonMcpToolPublisher.TEMPLATE_EXECUTE_TOOL, PYTHON, template.getAssetId(), "write")) continue;
                        result.add(bound(asset, template.getAssetId(), template.getAssetName(), PythonMcpToolPublisher.TEMPLATE_EXECUTE_TOOL,
                            Map.of("templateId", template.getId(), "permissionLevel", "write"), template, environment));
                    }
                }
                default -> { }
            }
        }
        return List.copyOf(result);
    }

    public Set<String> namedSshTarget(String assetName, String environment, String goal) {
        if ((assetName == null || assetName.isBlank()) && (goal == null || goal.isBlank())) return Set.of();
        String explicitName = normalizeHostIdentity(assetName);
        String request = normalizeHostIdentity(goal);
        var hosts = sshHostConfigService.listEnabled().stream()
            .filter(host -> environment == null || environment.isBlank()
                || environment.trim().equalsIgnoreCase(host.getEnvironment()))
            .filter(host -> java.util.stream.Stream.of(host.getName(), host.getTitle(), host.getToolName())
                .map(TemplateAssetCatalogService::normalizeHostIdentity)
                .filter(alias -> !alias.isEmpty())
                .anyMatch(alias -> explicitName.isEmpty()
                    ? alias.length() >= 4 && request.contains(alias)
                    : explicitName.equals(alias)))
            .map(SshHostConfig::getId)
            .distinct()
            .toList();
        return hosts.size() == 1 ? Set.of(hosts.get(0)) : Set.of();
    }

    private static String normalizeHostIdentity(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}_-]+", "");
    }

    /** Resolves only the confirmed identities against the published template's registry entry. */
    public List<Map<String, Object>> confirmedTemplateTargets(TemplateAsset asset, Set<String> confirmedIds) {
        return switch (asset.assetType()) {
            case BUSINESS -> browserTemplates().stream()
                .filter(t->asset.templateId().equals(t.path("id").asText()))
                .map(t->t.path("assetId").asText()).filter(confirmedIds::contains)
                .filter(id->authorizationService.callerAllowsOperation("business_browser_execute",BUSINESS,id,"read"))
                .map(id->targetContext(id,browserStore.find(false,id).path("name").asText(),"")).toList();
            case SSH -> {
                var template = commandTemplateService.listEnabled().stream()
                    .filter(item -> asset.templateId().equals(item.getCode())).findFirst().orElse(null);
                if (template == null) yield List.of();
                String level = "HIGH".equalsIgnoreCase(template.getRiskLevel()) ? "manage"
                    : "MEDIUM".equalsIgnoreCase(template.getRiskLevel()) ? "write" : "read";
                yield sshHostConfigService.listEnabled().stream()
                    .filter(host -> confirmedIds.contains(host.getId()))
                    .filter(host -> readIds(host.getAllowedCommandsJson()).contains(asset.templateId()))
                    .filter(host -> authorizationService.callerAllowsOperation("linux_command_execute", SSH, host.getId(), level))
                    .map(host -> targetContext(host.getId(), host.getName(), host.getEnvironment()))
                    .toList();
            }
            case SQL, DATABASE_QUERY -> {
                var sqlTemplate = SQL.equals(asset.assetType()) ? sqlTemplateService.listEnabled().stream()
                    .filter(template -> asset.templateId().equals(template.getCode())).findFirst().orElse(null) : null;
                var query = DATABASE_QUERY.equals(asset.assetType()) ? databaseQueryConfigService.listEnabled().stream()
                    .filter(template -> asset.templateId().equals(template.getToolName())).findFirst().orElse(null) : null;
                yield sqlDatasourceConfigService.listEnabled().stream()
                    .filter(source -> confirmedIds.contains(source.getId()))
                    .filter(source -> {
                        if (query != null) return source.getId().equals(query.getDatasourceId());
                        if (sqlTemplate == null || !sqlTemplateService.isCompatible(sqlTemplate, source)) return false;
                        var allowlist = readIds(source.getAllowedTemplatesJson());
                        return allowlist.isEmpty() || allowlist.contains(asset.templateId());
                    })
                    .filter(source -> authorizationService.callerAllowsOperation("sql_query_execute", SQL, source.getId(), "read"))
                    .map(source -> targetContext(source.getId(), source.getName(), source.getEnvironment()))
                    .toList();
            }
            case HTTP -> httpEndpointConfigService.listEnabled().stream().filter(endpoint -> !endpoint.isSharedGateway())
                .filter(endpoint -> asset.templateId().equals(endpoint.getToolName()))
                .filter(endpoint -> confirmedIds.contains(endpoint.getId()))
                .filter(endpoint -> authorizationService.callerAllowsOperation(
                    "http_request_execute", HTTP, endpoint.getId(), httpLevel(endpoint.getMethod())))
                .map(endpoint -> targetContext(endpoint.getId(), endpoint.getName(), endpoint.getEnvironment()))
                .toList();
            case API -> publishedApiTarget(asset).stream()
                .filter(target -> confirmedIds.contains(target.get("assetId"))).toList();
            default -> List.of();
        };
    }

    public List<Map<String, Object>> publishedHttpTargets(TemplateAsset asset) {
        if (!HTTP.equals(asset.assetType())) return List.of();
        return httpEndpointConfigService.listEnabled().stream().filter(endpoint -> !endpoint.isSharedGateway())
            .filter(endpoint -> asset.templateId().equals(firstText(endpoint.getToolName(),
                firstText(endpoint.getName(), endpoint.getId()))))
            .filter(endpoint -> authorizationService.callerAllowsOperation(
                "http_request_execute", HTTP, endpoint.getId(), httpLevel(endpoint.getMethod())))
            .map(endpoint -> targetContext(endpoint.getId(), endpoint.getName(), endpoint.getEnvironment())).toList();
    }

    /** API templates already identify one registered service; enforce its live ACL. */
    public Optional<Map<String, Object>> publishedApiTarget(TemplateAsset asset) {
        if (!API.equals(asset.assetType())) return Optional.empty();
        return apiServiceConfigService.findByToolName(asset.templateId())
            .filter(service -> {
                if (!service.isEnabled()) return false;
                try {
                    boolean read=reviews!=null && service.getGatewayId()!=null
                        && reviews.reviewed(service,httpEndpointConfigService.getById(service.getGatewayId()));
                    return authorizationService.callerAllowsOperation("api_template_execute",API,service.getId(),
                        read ? "read" : httpLevel(service.getMethod()));
                } catch (SecurityException changed) { return false; }
            })
            .map(service -> targetContext(service.getId(), service.getToolName(), null));
    }

    private Map<String, Object> targetContext(String id, String name, String environment) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("assetId", id);
        if (name != null && !name.isBlank()) context.put("assetName", name);
        if (environment != null && !environment.isBlank()) context.put("env", environment);
        return Map.copyOf(context);
    }

    private BoundTemplate bound(TemplateAsset template, String assetId, String assetName, String executor,
                                Map<String, Object> binding, Object... definitions) {
        try {
            var contract = new LinkedHashMap<>(template.parameterSchema());
            contract.put("type", "object"); contract.putIfAbsent("properties", Map.of());
            var dependencies = objectMapper.createArrayNode();
            for (var definition : definitions) {
                var dependency = objectMapper.valueToTree(definition);
                if (dependency.isObject()) ((com.fasterxml.jackson.databind.node.ObjectNode) dependency).remove(
                    List.of("usageCount", "rating", "lastUsedAt", "lastExecutionAt", "discoveredAt", "createdAt", "updatedAt",
                        "publicationLock","authoringSourceJson","sqlTestEvidenceJson","releasedCapabilityId","draftRequestDigest"));
                if(definition instanceof com.chatchat.mcpserver.sql.template.SqlTemplateConfig legacy && legacy.getPublicationGroupId()==null)
                    ((com.fasterxml.jackson.databind.node.ObjectNode)dependency).remove(List.of("publicationGroupId","publicationVersion","authorTenantId","authorId","publicationState"));
                dependencies.add(dependency);
            }
            boolean studioSql=definitions.length>0 && definitions[0] instanceof com.chatchat.mcpserver.sql.template.SqlTemplateConfig sql && sql.getPublicationGroupId()!=null;
            // Query family is discovery metadata, not an execution-contract revision.
            // Existing Studio releases were hashed with this field unset.
            var snapshot = objectMapper.valueToTree(List.of(studioSql ? template.withQueryFamily(null) : template, binding, dependencies));
            String legacyRevision = studioSql ? null : revisionDigest(snapshot);
            if (!studioSql) snapshot.path(2).forEach(this::normalizeStoredParameterSchema);
            String revision = revisionDigest(orderedSnapshot(snapshot));
            String stableKey=template.key();
            if(definitions.length>0 && definitions[0] instanceof com.chatchat.mcpserver.sql.template.SqlTemplateConfig sql && sql.getPublicationGroupId()!=null)
                stableKey=SQL+":"+sql.getPublicationGroupId();
            return new BoundTemplate(stableKey + "@" + assetId, template.key(), template.title(),
                template.description(), firstText(assetName, "关联资源"), template.businessCategoryName(),
                contract, revision, executor, binding, legacyRevision);
        } catch (Exception ex) { throw new IllegalStateException("Cannot snapshot template contract", ex); }
    }

    private String revisionDigest(com.fasterxml.jackson.databind.JsonNode value)
            throws java.security.NoSuchAlgorithmException, com.fasterxml.jackson.core.JsonProcessingException {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
            .digest(objectMapper.writeValueAsBytes(value)));
    }

    private void normalizeStoredParameterSchema(com.fasterxml.jackson.databind.JsonNode dependency) {
        if (!(dependency instanceof com.fasterxml.jackson.databind.node.ObjectNode object)
                || !object.path("parameterSchemaJson").isTextual()) return;
        try {
            var schema = objectMapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(object.path("parameterSchemaJson").asText());
            if (schema != null && schema.isObject()) object.set("parameterSchemaJson", schema);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            // Preserve the original bytes when the stored schema cannot be interpreted.
        }
    }

    /** JVM map iteration order is not part of a reviewed execution contract. */
    private com.fasterxml.jackson.databind.JsonNode orderedSnapshot(com.fasterxml.jackson.databind.JsonNode value) {
        if(value.isObject()) {
            var result=objectMapper.createObjectNode();var keys=new TreeSet<String>();value.fieldNames().forEachRemaining(keys::add);
            keys.forEach(key->result.set(key,orderedSnapshot(value.get(key))));return result;
        }
        if(value.isArray()) {var result=objectMapper.createArrayNode();value.forEach(item->result.add(orderedSnapshot(item)));return result;}
        return value;
    }

    private String httpLevel(String method) { return method != null && Set.of("GET", "HEAD", "OPTIONS").contains(method.toUpperCase(Locale.ROOT)) ? "read" : "write"; }

    public record BoundTemplate(String key, String templateKey, String title, String description,
                                String assetName, String category, Map<String, Object> inputSchema,
                                String revision, String executor, Map<String, Object> binding,
                                @com.fasterxml.jackson.annotation.JsonIgnore String legacyRevision) {
        public BoundTemplate(String key, String templateKey, String title, String description, String assetName,
                             String category, Map<String, Object> inputSchema, String revision, String executor,
                             Map<String, Object> binding) {
            this(key, templateKey, title, description, assetName, category, inputSchema, revision, executor,
                binding, null);
        }

        public boolean matchesRevision(String value) {
            return revision.equals(value) || (legacyRevision != null && legacyRevision.equals(value));
        }

        public Map<String, Object> publicView() {
            var view = new LinkedHashMap<String,Object>(Map.of("key", key, "templateKey", templateKey, "title", title, "description", description,
                "assetName", assetName, "category", category, "inputSchema", inputSchema, "revision", revision,
                "operationLevel", binding.getOrDefault("permissionLevel", "read")));
            if(binding.containsKey("editRevision"))view.put("editRevision",binding.get("editRevision"));
            return view;
        }
    }

    /** Business template bodies only; never return host, datasource or service connection settings. */
    public String readableContent(String key) {
        if (key.startsWith(SSH + ":")) return commandTemplateService.listEnabled().stream()
            .filter(item -> key.equals(SSH + ":" + item.getCode())).map(item -> java.util.Objects.toString(item.getCommandTemplate(), "")).findFirst().orElse("");
        if (key.startsWith(SQL + ":")) return sqlTemplateService.listEnabled().stream()
            .filter(item -> key.equals(SQL + ":" + item.getCode())).map(item -> java.util.Objects.toString(item.getSqlTemplate(), "")).findFirst().orElse("");
        if (key.startsWith(DATABASE_QUERY + ":")) return databaseQueryConfigService.listEnabled().stream()
            .filter(item -> key.equals(DATABASE_QUERY + ":" + item.getToolName())).map(item -> firstText(item.getSqlTemplate(), java.util.Objects.toString(item.getSqlStepsJson(), ""))).findFirst().orElse("");
        if (key.startsWith(HTTP + ":")) return httpEndpointConfigService.listEnabled().stream().filter(endpoint -> !endpoint.isSharedGateway()).filter(endpoint -> !endpoint.isSharedGateway())
            .filter(item -> key.equals(HTTP + ":" + firstText(item.getToolName(), firstText(item.getName(), item.getId()))))
            .map(item -> java.util.Objects.toString(item.getBodyTemplate(), "")).findFirst().orElse("");
        if (key.startsWith(API + ":")) return apiServiceConfigService.listEnabled().stream()
            .filter(item -> key.equals(API + ":" + item.getToolName())).map(item -> java.util.Objects.toString(item.getBodyTemplate(), "")).findFirst().orElse("");
        if (key.startsWith(PYTHON + ":")) return pythonTemplateCatalog.listPublished().stream()
            .filter(item -> key.equals(PYTHON + ":" + item.getId())).map(pythonTemplateCatalog::readableSource).findFirst().orElse("");
        return "";
    }

    public List<TemplateAsset> listEnabled() {
        return entries().stream().map(CatalogEntry::asset).toList();
    }

    /** Loads only the requested asset family when a bound child route already fixed it. */
    public List<TemplateAsset> listEnabledForType(String assetType) {
        if (API.equals(assetType)) {
            return java.util.stream.Stream.concat(apiEntries().stream(), externalMcpEntries().stream()
                .filter(entry -> API.equals(entry.asset().assetType())))
                .map(CatalogEntry::asset).toList();
        }
        return listEnabled().stream().filter(asset -> assetType.equals(asset.assetType())).toList();
    }

    public List<TemplateAsset> listAuthorizedForRole(String roleId) {
        McpAuthorizationService.RoleView role = authorizationService.roles(null).stream()
            .filter(item -> item.id().equals(roleId))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Role not found: " + roleId));
        return entries().stream()
            .filter(entry -> entry.tenantId() == null || entry.tenantId().equals(role.tenantId()))
            .filter(entry -> entry.authorizationRefs().stream().anyMatch(ref ->
                authorizationService.roleAllows(role.id(), role.tenantId(), ref.toolName(), ref.scope(role.tenantId()))))
            .map(CatalogEntry::asset)
            .toList();
    }

    /** Generic discovery consumes RBAC grants, independently of child-tool publication bindings. */
    public List<TemplateAsset> listAuthorizedForCallerAndType(String assetType) {
        var caller = authorizationService.currentCallerContext();
        if (caller == null || caller.tenantId() == null || caller.userId() == null) return List.of();
        return entries().stream()
            .filter(entry -> assetType.equals(entry.asset().assetType()))
            .filter(entry -> entry.tenantId() == null || caller.tenantId().equals(entry.tenantId()))
            .filter(entry -> entry.authorizationRefs().stream().anyMatch(ref ->
                authorizationService.callerAllows(ref.toolName(), ref.scope(caller.tenantId()))))
            .map(CatalogEntry::asset).toList();
    }

    public List<TemplateAsset> listAuthorizedForRoleAndType(String roleId, String assetType) {
        if (assetType == null || assetType.isBlank()) {
            throw new IllegalArgumentException("assetType is required");
        }
        if (!API.equals(assetType)) {
            return listAuthorizedForRole(roleId).stream()
                .filter(asset -> assetType.equals(asset.assetType()))
                .toList();
        }
        McpAuthorizationService.RoleView role = authorizationService.roles(null).stream()
            .filter(item -> item.id().equals(roleId))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Role not found: " + roleId));
        return java.util.stream.Stream.concat(apiEntries().stream(), externalMcpEntries().stream()
                .filter(entry -> API.equals(entry.asset().assetType())))
            .filter(entry -> entry.tenantId() == null || entry.tenantId().equals(role.tenantId()))
            .filter(entry -> entry.authorizationRefs().stream().anyMatch(ref ->
                authorizationService.roleAllows(role.id(), role.tenantId(), ref.toolName(), ref.scope(role.tenantId()))))
            .map(CatalogEntry::asset)
            .toList();
    }

    private List<CatalogEntry> apiEntries() {
        List<BusinessCategory> businessCategories = businessCategoryService.listEnabled();
        Map<String, BusinessCategory> categoriesById = businessCategories.stream()
            .collect(Collectors.toMap(BusinessCategory::getId, Function.identity()));
        Map<String, BusinessCategory> categoriesByCode = businessCategories.stream()
            .collect(Collectors.toMap(item -> normalize(item.getCode()), Function.identity(), (left, right) -> left));
        return apiServiceConfigService.listEnabled().stream()
            .map(item -> entry(asset(
                API, item.getToolName(), item.getTitle(), item.getDescription(), item.getBusinessGroup(),
                category(categoriesById, categoriesByCode, item.getCategoryId(),
                    item.getBusinessGroup(), item.getBusinessGroupName()), item.getInputSchemaJson()),
                List.of(new AuthorizationRef(item.getToolName(), null, null, null, null))))
            .sorted(Comparator.comparing(item -> item.asset().title()))
            .toList();
    }

    private List<CatalogEntry> entries() {
        return entries(databaseQueryConfigService.listEnabled(),sqlDatasourceConfigService.listEnabled());
    }

    private List<CatalogEntry> entries(List<DatabaseQueryConfig> queries,List<SqlDatasourceConfig> datasources) {
        List<BusinessCategory> businessCategories = businessCategoryService.listEnabled();
        Map<String, BusinessCategory> categoriesById = businessCategories.stream()
            .collect(Collectors.toMap(BusinessCategory::getId, Function.identity()));
        Map<String, BusinessCategory> categoriesByCode = businessCategories.stream()
            .collect(Collectors.toMap(item -> normalize(item.getCode()), Function.identity(), (left, right) -> left));
        var hosts = sshHostConfigService.listEnabled();
        List<CatalogEntry> result = new ArrayList<>();
        for(var t:browserTemplates()){
            String id=t.path("id").asText();
            result.add(entry(asset(BUSINESS,id,t.path("name").asText(),t.path("description").asText(),
                "business",new CategoryRef("business","业务系统"),null),
                List.of(new AuthorizationRef("business_browser_execute",BUSINESS,"execute","query",t.path("assetId").asText())),
                t.path("tenantId").asText()));
        }
        commandTemplateService.listEnabled().forEach(item -> result.add(entry(asset(
            SSH, item.getCode(), item.getTitle(), item.getDescription(), item.getCategory(),
            category(categoriesById, categoriesByCode, null, item.getCategory(), item.getCategory()),
            item.getParameterSchemaJson()),
            refsForCommand(item.getCode(), hosts))));
        sqlTemplateService.listEnabled().forEach(item -> {
            var template = asset(SQL, item.getCode(), item.getTitle(), item.getDescription(), item.getCategory(),
                category(categoriesById, categoriesByCode, null, item.getCategory(), item.getCategory()), item.getParameterSchemaJson());
            if (item.getPublicationGroupId() != null) {
                var source = datasources.stream().filter(ds -> ds.getId().equals(item.getDatasourceId()))
                    .filter(ds -> sqlTemplateService.isCompatible(item, ds)).findFirst().orElse(null);
                if (source == null || !"PUBLISHED".equals(item.getPublicationState())) return;
                template = template.withQueryFamily(com.chatchat.mcpserver.database.definition.DatabaseQueryFamily.fromDatabaseType(source.getDatabaseType()));
            }
            result.add(entry(template, refsForSqlTemplate(item.getCode(), datasources), item.getAuthorTenantId()));
        });
        httpEndpointConfigService.listEnabled().stream().filter(item -> !item.isSharedGateway()).forEach(item -> {
            String templateId = firstText(item.getToolName(), firstText(item.getName(), item.getId()));
            result.add(entry(asset(HTTP, templateId, firstText(item.getTitle(), item.getName()),
                item.getDescription(), item.getCategory(), category(categoriesById, categoriesByCode,
                    item.getCategoryId(), item.getCategory(), item.getCategory()), item.getInputSchemaJson()),
                List.of(new AuthorizationRef(templateId, HTTP, "execute", "request", item.getId()))));
        });
        queries.forEach(item -> result.add(entry(asset(
            DATABASE_QUERY, item.getToolName(), item.getTitle(), item.getDescription(), item.getCapabilityCategory(),
            category(categoriesById, categoriesByCode, item.getCategoryId(),
                firstText(item.getCapabilityCategory(), item.getBusinessGroup()), item.getBusinessGroupName()),
            item.getInputSchemaJson()).withQueryFamily(databaseQueryFamily(item, datasources)),
            List.of(new AuthorizationRef(item.getToolName(), null, null, null, null)))));
        apiServiceConfigService.listEnabled().forEach(item -> result.add(entry(asset(
            API, item.getToolName(), item.getTitle(), item.getDescription(), item.getBusinessGroup(),
            category(categoriesById, categoriesByCode, item.getCategoryId(),
                item.getBusinessGroup(), item.getBusinessGroupName()), item.getInputSchemaJson()),
            List.of(new AuthorizationRef(item.getToolName(), null, null, null, null)))));
        pythonTemplateCatalog.listPublished().forEach(item -> result.add(entry(asset(
            PYTHON, item.getId(), item.getTemplateName(), item.getDescription(), item.getDomain(),
            category(categoriesById, categoriesByCode, item.getCategoryId(), item.getDomain(), item.getDomain()),
            item.getInputSchemaJson()),
            List.of(new AuthorizationRef(PythonMcpToolPublisher.ANALYSIS_RUN_TOOL, null, null, null, null)),
            item.getTenantId())));
        result.addAll(externalMcpEntries());
        return result.stream()
            .sorted(Comparator.comparing((CatalogEntry item) -> item.asset().assetType())
                .thenComparing(item -> item.asset().title()))
            .toList();
    }

    public boolean contains(String key) {
        return listEnabled().stream().anyMatch(item -> item.key().equals(key));
    }

    private List<CatalogEntry> externalMcpEntries() {
        if (externalMcpRegistry == null) return List.of();
        List<CatalogEntry> entries = new ArrayList<>();
        for (ExternalMcpService service : externalMcpRegistry.list()) {
            if (!service.isEnabled()) continue;
            String type = externalMcpRegistry.parentAssetType(service);
            for (ExternalMcpRegistryService.ToolTemplate template : externalMcpRegistry.templates(service)) {
                if (!template.readOnly()) continue;
                String publishedName = ExternalMcpToolPublisher.publishedName(service.getId(), template.name());
                TemplateAsset asset = new TemplateAsset(type + ":" + publishedName,
                    type, publishedName, template.title(), template.description(), service.getName(),
                    "external_mcp", service.getName(), template.inputSchema());
                String queryFamily = com.chatchat.mcpserver.database.definition.DatabaseQueryFamily.forParent(service.getParentToolName());
                if (queryFamily != null) asset = asset.withQueryFamily(queryFamily);
                entries.add(entry(asset, List.of(new AuthorizationRef(publishedName, null, null, null, null))));
            }
        }
        return entries;
    }

    private List<AuthorizationRef> refsForCommand(String templateId,
                                                   List<com.chatchat.mcpserver.ops.ssh.SshHostConfig> hosts) {
        List<AuthorizationRef> refs = new ArrayList<>();
        refs.add(new AuthorizationRef(templateId, null, null, null, null));
        hosts.stream().filter(host -> readIds(host.getAllowedCommandsJson()).contains(templateId)).forEach(host ->
            refs.add(new AuthorizationRef(firstText(host.getToolName(), firstText(host.getName(), host.getId())),
                SSH, "execute", "command", host.getId())));
        return List.copyOf(refs);
    }

    private List<AuthorizationRef> refsForSqlTemplate(String templateId,
                                                       List<com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig> datasources) {
        List<AuthorizationRef> refs = new ArrayList<>();
        refs.add(new AuthorizationRef(templateId, null, null, null, null));
        datasources.stream().filter(item -> readIds(item.getAllowedTemplatesJson()).contains(templateId)).forEach(item ->
            refs.add(new AuthorizationRef(firstText(item.getToolName(), item.getId()),
                SQL, "execute", "query", item.getId())));
        return List.copyOf(refs);
    }

    private Set<String> readIds(String json) {
        if (json == null || json.isBlank()) {
            return Set.of();
        }
        try {
            return Set.copyOf(objectMapper.readValue(json, new TypeReference<List<String>>() { }));
        } catch (Exception ex) {
            return Set.of();
        }
    }

    private CatalogEntry entry(TemplateAsset asset, List<AuthorizationRef> refs) {
        return entry(asset, refs, null);
    }

    private CatalogEntry entry(TemplateAsset asset, List<AuthorizationRef> refs, String tenantId) {
        return new CatalogEntry(asset, refs, tenantId);
    }

    private TemplateAsset asset(String assetType, String templateId, String title,
                                String description, String category, CategoryRef businessCategory,
                                String parameterSchemaJson) {
        return new TemplateAsset(assetType + ":" + templateId, assetType, templateId,
            firstText(title, templateId), firstText(description, ""), firstText(category, ""),
            businessCategory.code(), businessCategory.name(), schema(parameterSchemaJson));
    }

    private Map<String, Object> schema(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> value = objectMapper.readValue(
                json, new TypeReference<Map<String, Object>>() { });
            return value == null ? Map.of()
                : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(value));
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private CategoryRef category(Map<String, BusinessCategory> categoriesById,
                                 Map<String, BusinessCategory> categoriesByCode,
                                 String categoryId, String fallbackCode, String fallbackName) {
        BusinessCategory category = categoryId == null ? null : categoriesById.get(categoryId);
        if (category == null && fallbackCode != null) {
            category = categoriesByCode.get(normalize(fallbackCode));
        }
        if (category != null) {
            return new CategoryRef(firstText(category.getCode(), ""), firstText(category.getName(), category.getCode()));
        }
        String code = firstText(fallbackCode, "");
        return new CategoryRef(code, firstText(fallbackName, code));
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private String firstText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    public record TemplateAsset(String key, String assetType, String templateId, String title,
                                String description, String category, String businessCategoryCode,
                                String businessCategoryName, Map<String, Object> parameterSchema, String queryFamily) {
        public TemplateAsset(String key, String assetType, String templateId, String title, String description,
                             String category, String businessCategoryCode, String businessCategoryName, Map<String, Object> parameterSchema) {
            this(key, assetType, templateId, title, description, category, businessCategoryCode, businessCategoryName, parameterSchema,
                DATABASE_QUERY.equals(assetType) ? "relational" : null);
        }
        public TemplateAsset withQueryFamily(String family) {
            return new TemplateAsset(key, assetType, templateId, title, description, category, businessCategoryCode, businessCategoryName, parameterSchema, family);
        }
    }

    private String databaseQueryFamily(com.chatchat.mcpserver.database.definition.DatabaseQueryConfig query,
                                     List<com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig> datasources) {
        String type = datasources.stream().filter(asset -> asset.getId().equals(query.getDatasourceId()))
            .map(asset -> com.chatchat.mcpserver.sql.datasource.NativeQueryDatasource.isNative(asset)
                ? com.chatchat.mcpserver.sql.datasource.NativeQueryDatasource.type(asset) : asset.getDatabaseType())
            .filter(java.util.Objects::nonNull).findFirst().orElse(query.getDatabaseType());
        return com.chatchat.mcpserver.database.definition.DatabaseQueryFamily.fromDatabaseType(type);
    }

    private record CategoryRef(String code, String name) { }

    private record CatalogEntry(TemplateAsset asset, List<AuthorizationRef> authorizationRefs,
                                String tenantId) { }

    private record AuthorizationRef(String toolName, String assetType, String capability,
                                    String action, String domain) {
        McpScopeExpression scope(String tenantId) {
            return assetType == null ? null : McpScopeExpression.of(
                assetType, capability, action, tenantId, domain, "read");
        }
    }
}
