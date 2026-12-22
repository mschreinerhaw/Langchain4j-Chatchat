package com.chatchat.mcpserver.search.index;

import com.chatchat.mcpserver.api.registry.ApiServiceConfig;
import com.chatchat.mcpserver.api.registry.ApiServiceConfigService;
import com.chatchat.mcpserver.database.definition.DatabaseQueryConfig;
import com.chatchat.mcpserver.database.definition.DatabaseQueryConfigService;
import com.chatchat.mcpserver.database.definition.DatabaseQuerySqlStep;
import com.chatchat.mcpserver.external.ExternalMcpRegistryService;
import com.chatchat.mcpserver.external.ExternalMcpService;
import com.chatchat.mcpserver.external.ExternalMcpToolPublisher;
import com.chatchat.mcpserver.ops.command.CommandTemplateConfig;
import com.chatchat.mcpserver.ops.command.CommandTemplateService;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.chatchat.mcpserver.ops.jmx.JmxTemplateConfig;
import com.chatchat.mcpserver.ops.jmx.JmxTemplateService;
import com.chatchat.mcpserver.python.PythonTemplateSearchService;
import com.chatchat.mcpserver.search.engine.LuceneMcpSearchService;
import com.chatchat.mcpserver.search.query.FeatureHashVectorizer;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig;
import com.chatchat.mcpserver.sql.template.SqlTemplateConfig;
import com.chatchat.mcpserver.sql.template.SqlTemplateService;
import com.chatchat.mcpserver.template.AgentRuntimeTemplateDsl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class McpTemplateLuceneIndexService {

    private static final Set<String> RETIRED_SQL_METADATA_TEMPLATE_CODES = Set.of(
        "MYSQL_SCHEMA_TABLE_OVERVIEW",
        "MYSQL_TABLE_LOCATION",
        "MYSQL_TABLE_METADATA",
        "ORACLE_TABLE_METADATA",
        "POSTGRES_TABLE_METADATA",
        "SQLSERVER_TABLE_METADATA"
    );

    private final LuceneMcpSearchService luceneSearchService;
    private final CommandTemplateService commandTemplateService;
    private final SqlTemplateService sqlTemplateService;
    private final JmxTemplateService jmxTemplateService;
    private final HttpEndpointConfigService httpEndpointConfigService;
    private final ApiServiceConfigService apiServiceConfigService;
    private final DatabaseQueryConfigService databaseQueryConfigService;
    private final SqlDatasourceConfigService datasourceConfigService;
    private final ObjectMapper objectMapper;
    @Autowired(required = false)
    private PythonTemplateSearchService pythonTemplateSearchService;
    @Autowired(required = false)
    private ExternalMcpRegistryService externalMcpRegistryService;

    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        initializeMissingIndexes();
    }

    public synchronized void initializeMissingIndexes() {
        if (luceneSearchService == null || !luceneSearchService.enabled()) {
            log.info("MCP template index startup check skipped because search index is disabled");
            return;
        }
        boolean refreshed = false;
        if (!luceneSearchService.templateIndexExists()) {
            refreshTemplateIndex();
            refreshed = true;
        }
        if (!luceneSearchService.databaseQueryTemplateIndexExists()) {
            refreshDatabaseQueryTemplateIndex();
            refreshed = true;
        }
        if (!luceneSearchService.apiServiceTemplateIndexExists()) {
            refreshApiServiceTemplateIndex();
            refreshed = true;
        }
        if (!refreshed) {
            log.info("MCP template index startup check skipped rebuild because all template indexes already exist");
            upsertExternalTemplateIndexes();
        }
    }

    public synchronized void refreshAll() {
        refreshTemplateIndex();
        refreshDatabaseQueryTemplateIndex();
        refreshApiServiceTemplateIndex();
    }

    private void upsertExternalTemplateIndexes() {
        List<LuceneMcpSearchService.TemplateDoc> all = externalTemplateDocs(null);
        if (all.isEmpty()) return;
        luceneSearchService.upsertTemplates(all);
        List<LuceneMcpSearchService.TemplateDoc> databaseQueries = externalTemplateDocs("database_query");
        if (!databaseQueries.isEmpty()) luceneSearchService.upsertDatabaseQueryTemplates(databaseQueries);
        List<LuceneMcpSearchService.TemplateDoc> apiServices = externalTemplateDocs("api_service");
        if (!apiServices.isEmpty()) luceneSearchService.upsertApiServiceTemplates(apiServices);
        log.info("MCP external template indexes synchronized, indexed {} read-only tools", all.size());
    }

    public synchronized void refreshTemplateIndex() {
        if (luceneSearchService == null || !luceneSearchService.enabled()) {
            return;
        }
        List<LuceneMcpSearchService.TemplateDoc> docs = new ArrayList<>();
        safe(commandTemplateService.listEnabled()).stream()
            .map(this::commandTemplateDoc)
            .forEach(docs::add);
        safe(sqlTemplateService.listEnabled()).stream()
            .filter(template -> !isRetiredSqlMetadataTemplate(template))
            .map(this::sqlTemplateDoc)
            .forEach(docs::add);
        safe(jmxTemplateService == null ? List.of() : jmxTemplateService.listEnabled()).stream()
            .map(this::jmxTemplateDoc)
            .forEach(docs::add);
        safe(httpEndpointConfigService.listEnabled()).stream()
            .filter(endpoint -> !endpoint.isSharedGateway())
            .map(this::httpTemplateDoc)
            .forEach(docs::add);
        if (pythonTemplateSearchService != null) {
            docs.addAll(pythonTemplateSearchService.publishedDocuments());
        }
        docs.addAll(externalTemplateDocs(null));
        luceneSearchService.indexTemplates(docs);
        log.info("MCP Lucene template index refreshed, indexed {} templates", docs.size());
    }

    public synchronized void refreshDatabaseQueryTemplateIndex() {
        if (luceneSearchService == null || !luceneSearchService.enabled()) {
            return;
        }
        List<LuceneMcpSearchService.TemplateDoc> docs = new ArrayList<>(safe(databaseQueryConfigService.listAll()).stream()
            .map(this::databaseQueryTemplateDoc)
            .toList());
        docs.addAll(externalTemplateDocs("database_query"));
        luceneSearchService.indexDatabaseQueryTemplates(docs);
        log.info("MCP database query template identity index refreshed, indexed {} templateId documents", docs.size());
    }

    public synchronized void refreshApiServiceTemplateIndex() {
        if (luceneSearchService == null || !luceneSearchService.enabled()) {
            return;
        }
        List<LuceneMcpSearchService.TemplateDoc> docs = new ArrayList<>(safe(apiServiceConfigService.listAll()).stream()
            .filter(ApiServiceConfig::isEnabled)
            .map(this::apiServiceTemplateDoc)
            .toList());
        docs.addAll(externalTemplateDocs("api_service"));
        luceneSearchService.indexApiServiceTemplates(docs);
        log.info("MCP Lucene API service template index refreshed, indexed {} templates", docs.size());
    }

    public void upsertCommandTemplates(List<CommandTemplateConfig> templates) {
        luceneSearchService.upsertTemplates(safe(templates).stream().map(this::commandTemplateDoc).toList());
    }

    public void upsertSqlTemplates(List<SqlTemplateConfig> templates) {
        luceneSearchService.upsertTemplates(safe(templates).stream()
            .filter(template -> !isRetiredSqlMetadataTemplate(template))
            .map(this::sqlTemplateDoc)
            .toList());
    }

    public void upsertJmxTemplates(List<JmxTemplateConfig> templates) {
        luceneSearchService.upsertTemplates(safe(templates).stream().map(this::jmxTemplateDoc).toList());
    }

    public synchronized Map<String, Object> rebuildCommandTemplates(List<String> templateIds) {
        List<String> ids = selectedIds(templateIds, "SSH command template");
        List<CommandTemplateConfig> templates = ids.stream()
            .map(commandTemplateService::getById)
            .peek(template -> requireEnabled(template.isEnabled(), "SSH command template", template.getId()))
            .toList();
        upsertCommandTemplates(templates);
        return selectedTemplateSummary("ssh_command", ids.size(), templates.size());
    }

    public synchronized Map<String, Object> rebuildSqlTemplates(List<String> templateIds) {
        List<String> ids = selectedIds(templateIds, "SQL template");
        List<SqlTemplateConfig> templates = ids.stream()
            .map(sqlTemplateService::getById)
            .peek(template -> requireEnabled(template.isEnabled(), "SQL template", template.getId()))
            .filter(template -> !isRetiredSqlMetadataTemplate(template))
            .toList();
        upsertSqlTemplates(templates);
        return selectedTemplateSummary("sql", ids.size(), templates.size());
    }

    public synchronized Map<String, Object> rebuildJmxTemplates(List<String> templateIds) {
        List<String> ids = selectedIds(templateIds, "JMX template");
        List<JmxTemplateConfig> templates = ids.stream()
            .map(jmxTemplateService::getById)
            .peek(template -> requireEnabled(template.isEnabled(), "JMX template", template.getId()))
            .toList();
        upsertJmxTemplates(templates);
        return selectedTemplateSummary("jmx", ids.size(), templates.size());
    }

    private List<String> selectedIds(List<String> values, String templateLabel) {
        List<String> ids = values == null ? List.of() : values.stream()
            .filter(id -> id != null && !id.isBlank())
            .map(String::trim)
            .distinct()
            .toList();
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("At least one " + templateLabel + " must be selected");
        }
        return ids;
    }

    private void requireEnabled(boolean enabled, String templateLabel, String id) {
        if (!enabled) {
            throw new IllegalArgumentException(templateLabel + " is disabled and cannot be indexed: " + id);
        }
    }

    private Map<String, Object> selectedTemplateSummary(String templateType, int selectedCount, int indexed) {
        return Map.of(
            "enabled", true,
            "templateType", templateType,
            "selectedCount", selectedCount,
            "indexed", indexed
        );
    }

    public void upsertDatabaseQueryTemplates(List<DatabaseQueryConfig> templates) {
        if (luceneSearchService == null || !luceneSearchService.enabled()) {
            return;
        }
        List<LuceneMcpSearchService.TemplateDoc> docs = safe(templates).stream()
            .filter(template -> template != null)
            .map(this::databaseQueryTemplateDoc)
            .toList();
        luceneSearchService.upsertDatabaseQueryTemplates(docs);
        log.info("MCP database query template identity index upserted {} templateId documents", docs.size());
    }

    private LuceneMcpSearchService.TemplateDoc databaseQueryTemplateDoc(DatabaseQueryConfig config) {
        List<String> signals = new ArrayList<>();
        addTerms(signals,
            config.getId(),
            config.getToolName(),
            config.getTitle(),
            config.getDescription(),
            config.getImplementationSteps(),
            config.getTemplateIntent(),
            config.getBusinessGroup(),
            config.getBusinessGroupName(),
            config.getBusinessGroupDescription(),
            config.getDatabaseType(),
            config.getRiskLevel(),
            config.getOwner()
        );
        signals.addAll(readStringArray(config.getRoutingLabelsJson()));
        signals.addAll(readStringArray(config.getCapabilitiesJson()));
        signals.addAll(readStringArray(config.getTagsJson()));
        signals.addAll(readStringArray(config.getIndexTagsJson()));
        signals.addAll(governanceTerms(config.getGovernanceJson()));
        List<DatabaseQuerySqlStep> workflowSteps = readDatabaseQuerySteps(config.getSqlStepsJson());
        List<String> stepNames = workflowSteps.stream()
            .map(DatabaseQuerySqlStep::getSqlName)
            .filter(value -> value != null && !value.isBlank())
            .toList();
        List<String> stepDescriptions = workflowSteps.stream()
            .map(DatabaseQuerySqlStep::getSqlDescription)
            .filter(value -> value != null && !value.isBlank())
            .toList();
        addTerms(signals, config.getCapabilityCategory(), config.getDomain(), config.getBusinessScope());
        stepNames.forEach(value -> addTerms(signals, value));
        stepDescriptions.forEach(value -> addTerms(signals, value));
        databaseQueryDatasource(config).ifPresent(datasource -> addTerms(signals,
            datasource.getId(), datasource.getName(), datasource.getTitle(), datasource.getToolName(),
            datasource.getDescription(), datasource.getEnvironment(), datasource.getDatabaseType()));
        String semanticText = java.util.stream.Stream.of(
            firstText(config.getTitle(), config.getToolName()),
            firstText(config.getDescription(), ""),
            firstText(config.getImplementationSteps(), ""),
            firstText(config.getCapabilityCategory(), ""),
            firstText(config.getDomain(), ""),
            firstText(config.getBusinessScope(), ""),
            String.join(" ", readStringArray(config.getIndexTagsJson())),
            String.join(" ", stepNames),
            String.join(" ", stepDescriptions)
        ).filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.joining("\n"));
        return new LuceneMcpSearchService.TemplateDoc(
            config.getId(),
            "database_query",
            firstText(config.getTitle(), config.getToolName()),
            firstText(config.getDescription(), "") + " "
                + firstText(config.getImplementationSteps(), "") + " "
                + firstText(config.getBusinessGroupName(), "") + " "
                + firstText(config.getBusinessGroupDescription(), ""),
            firstText(config.getCapabilityCategory(), firstText(config.getBusinessGroup(), "data_asset_exploration")),
            SqlDatasourceConfigService.normalizeDatabaseTypeToken(config.getDatabaseType()),
            String.join(" ", distinct(signals)),
            firstText(config.getRiskLevel(), "read_only"),
            distinct(signals),
            "database_query_template_registry",
            config.getToolName(),
            config.getDescription(),
            config.getImplementationSteps(),
            config.getDomain(),
            config.getBusinessScope(),
            readStringArray(config.getIndexTagsJson()),
            stepNames,
            stepDescriptions,
            FeatureHashVectorizer.vectorize(semanticText, 256)
        );
    }

    private List<DatabaseQuerySqlStep> readDatabaseQuerySteps(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<List<DatabaseQuerySqlStep>>() {});
        } catch (Exception ignored) {
            return List.of();
        }
    }

    public void upsertApiServiceTemplates(List<ApiServiceConfig> templates) {
        luceneSearchService.upsertApiServiceTemplates(safe(templates).stream()
            .filter(ApiServiceConfig::isEnabled)
            .map(this::apiServiceTemplateDoc)
            .toList());
        log.info("MCP Lucene API service template index upserted {} templates", safe(templates).size());
    }

    private List<LuceneMcpSearchService.TemplateDoc> externalTemplateDocs(String requiredAssetType) {
        if (externalMcpRegistryService == null) return List.of();
        try {
            List<LuceneMcpSearchService.TemplateDoc> docs = new ArrayList<>();
            for (ExternalMcpService service : safe(externalMcpRegistryService.list())) {
                if (service == null || !service.isEnabled()) continue;
                String assetType = externalMcpRegistryService.parentAssetType(service);
                if (requiredAssetType != null && !requiredAssetType.equals(assetType)) continue;
                for (ExternalMcpRegistryService.ToolTemplate template
                        : safe(externalMcpRegistryService.templates(service))) {
                    if (template == null || !template.readOnly()) continue;
                    String templateId = ExternalMcpToolPublisher.publishedName(service.getId(), template.name());
                    List<String> signals = new ArrayList<>();
                    addTerms(signals, service.getName(), service.getEndpoint(), template.name(), template.title(),
                        template.description(), assetType, "external_mcp");
                    docs.add(new LuceneMcpSearchService.TemplateDoc(
                        templateId,
                        assetType,
                        firstText(template.title(), template.name()),
                        firstText(template.description(), "External MCP read-only tool"),
                        "external_mcp",
                        "generic",
                        String.join(" ", signals),
                        "read_only",
                        distinct(signals),
                        "external_mcp_template_registry"
                    ));
                }
            }
            return List.copyOf(docs);
        } catch (RuntimeException exception) {
            log.warn("External MCP template registry is unavailable; continuing without external template indexes: {}",
                exception.getMessage());
            return List.of();
        }
    }

    private LuceneMcpSearchService.TemplateDoc commandTemplateDoc(CommandTemplateConfig template) {
        List<String> signals = new ArrayList<>(readStringArray(template.getIntentSignalsJson()));
        addTerms(signals, template.getCode(), template.getTitle(), template.getDescription(), template.getCategory());
        signals.addAll(dslSearchTerms(template.getCommandTemplate(), template.getCode(), "LINUX_CMD", "SHELL"));
        return new LuceneMcpSearchService.TemplateDoc(
            template.getCode(),
            "ssh_host",
            firstText(template.getTitle(), template.getCode()),
            firstText(template.getDescription(), ""),
            firstText(template.getCategory(), "system_diagnostic"),
            "generic",
            String.join(" ", signals),
            firstText(template.getRiskLevel(), "LOW"),
            distinct(signals),
            "command_template"
        );
    }

    private LuceneMcpSearchService.TemplateDoc sqlTemplateDoc(SqlTemplateConfig template) {
        List<String> signals = new ArrayList<>(readStringArray(template.getIntentSignalsJson()));
        signals.addAll(readStringArray(template.getRoutingLabelsJson()));
        addTerms(signals, template.getCode(), template.getTitle(), template.getDescription(), template.getCategory(),
            template.getDatabaseType(), template.getSqlTemplate());
        signals.addAll(dslSearchTerms(template.getSqlTemplate(), template.getCode(), "DB_SQL", "SQL"));
        return new LuceneMcpSearchService.TemplateDoc(
            template.getCode(),
            "sql_datasource",
            firstText(template.getTitle(), template.getCode()),
            firstText(template.getDescription(), ""),
            firstText(template.getCategory(), "sql_diagnostic"),
            SqlDatasourceConfigService.normalizeDatabaseTypeToken(template.getDatabaseType()),
            String.join(" ", signals),
            firstText(template.getRiskLevel(), "MEDIUM"),
            distinct(signals),
            "sql_template"
        );
    }

    private LuceneMcpSearchService.TemplateDoc jmxTemplateDoc(JmxTemplateConfig template) {
        List<String> signals = new ArrayList<>(readStringArray(template.getIntentSignalsJson()));
        addTerms(signals, template.getCode(), template.getTitle(), template.getDescription(), template.getCategory(),
            template.getQueriesJson());
        return new LuceneMcpSearchService.TemplateDoc(
            template.getCode(),
            "jmx_endpoint",
            template.getTitle(),
            template.getDescription(),
            template.getCategory(),
            "java",
            String.join(" ", signals),
            template.getRiskLevel(),
            signals,
            "jmx_template"
        );
    }

    private LuceneMcpSearchService.TemplateDoc httpTemplateDoc(HttpEndpointConfig endpoint) {
        String templateId = firstText(endpoint.getToolName(), endpoint.getName());
        List<String> signals = new ArrayList<>(readStringArray(endpoint.getRoutingLabelsJson()));
        signals.addAll(readStringArray(endpoint.getCapabilitiesJson()));
        addDelimited(signals, endpoint.getTags());
        addTerms(signals, templateId, endpoint.getName(), endpoint.getTitle(), endpoint.getDescription(), endpoint.getCategory(),
            endpoint.getCapabilitySpecJson(), endpoint.getOutputSchemaJson(), endpoint.getDependencySpecJson());
        return new LuceneMcpSearchService.TemplateDoc(
            templateId,
            "http_endpoint",
            firstText(endpoint.getTitle(), templateId),
            firstText(endpoint.getDescription(), "") + " "
                + firstText(endpoint.getCapabilitySpecJson(), "") + " "
                + firstText(endpoint.getOutputSchemaJson(), "") + " "
                + firstText(endpoint.getDependencySpecJson(), ""),
            firstText(endpoint.getCategory(), "http_request"),
            "generic",
            String.join(" ", signals),
            "GET".equalsIgnoreCase(firstText(endpoint.getMethod(), "")) ? "LOW" : "MEDIUM",
            distinct(signals),
            "http_endpoint"
        );
    }

    private LuceneMcpSearchService.TemplateDoc apiServiceTemplateDoc(ApiServiceConfig config) {
        List<String> signals = new ArrayList<>(governanceTerms(config.getGovernanceJson()));
        addTerms(signals, config.getToolName(), config.getTitle(), config.getDescription(), config.getBusinessGroup(),
            config.getBusinessGroupName(), config.getBusinessGroupDescription(), config.getMethod(),
            config.getCapabilitySpecJson(), config.getOutputSchemaJson(), config.getDependencySpecJson());
        return new LuceneMcpSearchService.TemplateDoc(
            config.getToolName(),
            "api_service",
            firstText(config.getTitle(), config.getToolName()),
            firstText(config.getDescription(), "") + " "
                + firstText(config.getBusinessGroupName(), "") + " "
                + firstText(config.getBusinessGroupDescription(), "") + " "
                + firstText(config.getCapabilitySpecJson(), "") + " "
                + firstText(config.getOutputSchemaJson(), "") + " "
                + firstText(config.getDependencySpecJson(), ""),
            firstText(config.getBusinessGroup(), "api_service"),
            "generic",
            String.join(" ", signals),
            apiRiskLevel(config.getGovernanceJson()),
            distinct(signals),
            "api_service_registry"
        );
    }

    private List<LuceneMcpSearchService.TemplateDoc> databaseQueryAssetDocs() {
        Map<String, DatabaseQueryAssetTemplates> grouped = new LinkedHashMap<>();
        List<DatabaseQueryConfig> configs = databaseQueryConfigService == null
            ? List.of()
            : databaseQueryConfigService.listAll();
        for (DatabaseQueryConfig config : safe(configs)) {
            if (config == null || !config.isEnabled()) {
                continue;
            }
            databaseQueryDatasource(config).ifPresent(datasource -> {
                String key = firstText(datasource.getId(), firstText(datasource.getName(), datasource.getToolName()));
                if (key == null) {
                    return;
                }
                grouped.computeIfAbsent(key, ignored -> new DatabaseQueryAssetTemplates(datasource, new ArrayList<>()))
                    .templates()
                    .add(config);
            });
        }
        return grouped.values().stream()
            .map(this::databaseQueryAssetDoc)
            .toList();
    }

    private List<LuceneMcpSearchService.TemplateDoc> databaseQueryAssetDocsForChangedTemplates(List<DatabaseQueryConfig> templates) {
        Set<String> datasourceIds = new LinkedHashSet<>();
        for (DatabaseQueryConfig template : safe(templates)) {
            if (template == null || template.getDatasourceId() == null || template.getDatasourceId().isBlank()) {
                continue;
            }
            datasourceIds.add(template.getDatasourceId());
        }
        if (datasourceIds.isEmpty()) {
            return List.of();
        }
        Map<String, SqlDatasourceConfig> datasources = new LinkedHashMap<>();
        for (String datasourceId : datasourceIds) {
            try {
                SqlDatasourceConfig datasource = datasourceConfigService.getEnabled(datasourceId);
                if (datasource != null) {
                    datasources.put(datasourceId, datasource);
                }
            } catch (Exception ignored) {
                // Disabled or deleted datasources are cleared by explicit rebuild paths.
            }
        }
        if (datasources.isEmpty()) {
            return List.of();
        }
        Map<String, DatabaseQueryAssetTemplates> grouped = new LinkedHashMap<>();
        for (DatabaseQueryConfig config : safe(databaseQueryConfigService.listAll())) {
            if (config == null || !config.isEnabled() || config.getDatasourceId() == null) {
                continue;
            }
            SqlDatasourceConfig datasource = datasources.get(config.getDatasourceId());
            if (datasource == null) {
                continue;
            }
            String key = firstText(datasource.getId(), firstText(datasource.getName(), datasource.getToolName()));
            if (key == null) {
                continue;
            }
            grouped.computeIfAbsent(key, ignored -> new DatabaseQueryAssetTemplates(datasource, new ArrayList<>()))
                .templates()
                .add(config);
        }
        return grouped.values().stream()
            .map(this::databaseQueryAssetDoc)
            .toList();
    }

    private LuceneMcpSearchService.TemplateDoc databaseQueryAssetDoc(DatabaseQueryAssetTemplates asset) {
        SqlDatasourceConfig datasource = asset.datasource();
        List<DatabaseQueryConfig> templates = asset.templates();
        List<String> signals = new ArrayList<>();
        addTerms(signals,
            datasource.getName(),
            datasource.getTitle(),
            datasource.getToolName(),
            datasource.getDescription(),
            datasource.getEnvironment(),
            datasource.getDatabaseType(),
            datasource.getMetadataScopeValue(),
            "assetName",
            "env",
            "environment",
            "databaseType",
            "dbType",
            "executionContext"
        );
        signals.addAll(readStringArray(datasource.getRoutingLabelsJson()));
        signals.addAll(readStringArray(datasource.getCapabilitiesJson()));
        signals.addAll(governanceTerms(datasource.getGovernanceJson()));
        for (DatabaseQueryConfig config : templates) {
            signals.addAll(readStringArray(config.getRoutingLabelsJson()));
            signals.addAll(readStringArray(config.getCapabilitiesJson()));
            signals.addAll(readStringArray(config.getTagsJson()));
            signals.addAll(governanceTerms(config.getGovernanceJson()));
            addTerms(signals, config.getToolName(), config.getTitle(), config.getDescription(), config.getSqlTemplate(),
                config.getTemplateIntent(), config.getBusinessGroup(), config.getBusinessGroupName(),
                config.getBusinessGroupDescription(), config.getDatabaseType(), config.getRiskLevel(), config.getOwner());
            signals.addAll(dslSearchTerms(config.getSqlTemplate(), config.getToolName(), "DATABASE_QUERY", "SQL"));
        }
        return new LuceneMcpSearchService.TemplateDoc(
            firstText(datasource.getId(), firstText(datasource.getName(), datasource.getToolName())),
            "database_query",
            firstText(datasource.getTitle(), firstText(datasource.getName(), datasource.getToolName())),
            databaseQueryAssetDescription(datasource, templates),
            "sql_template_registry",
            SqlDatasourceConfigService.normalizeDatabaseTypeToken(datasource.getDatabaseType()),
            String.join(" ", signals),
            "read_only",
            distinct(signals),
            "database_query_asset_registry"
        );
    }

    private String databaseQueryAssetDescription(SqlDatasourceConfig datasource, List<DatabaseQueryConfig> templates) {
        List<String> values = new ArrayList<>();
        addTerms(values, datasource.getDescription(), datasource.getName(), datasource.getTitle(), datasource.getToolName(),
            datasource.getEnvironment(), datasource.getDatabaseType());
        for (DatabaseQueryConfig config : templates) {
            addTerms(values, config.getTitle(), config.getDescription(), config.getTemplateIntent(),
                config.getBusinessGroup(), config.getBusinessGroupName(), config.getBusinessGroupDescription());
        }
        return String.join(" ", distinct(values));
    }

    private record DatabaseQueryAssetTemplates(SqlDatasourceConfig datasource, List<DatabaseQueryConfig> templates) {
    }

    private java.util.Optional<SqlDatasourceConfig> databaseQueryDatasource(DatabaseQueryConfig config) {
        if (config == null || config.getDatasourceId() == null || config.getDatasourceId().isBlank()) {
            return java.util.Optional.empty();
        }
        try {
            return java.util.Optional.ofNullable(datasourceConfigService.getEnabled(config.getDatasourceId()));
        } catch (Exception ignored) {
            return java.util.Optional.empty();
        }
    }

    private List<String> governanceTerms(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            Map<String, Object> map = objectMapper.readValue(json, new TypeReference<>() {});
            List<String> terms = new ArrayList<>();
            flattenValues(terms, map);
            return terms;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private List<String> dslSearchTerms(String templateBody,
                                        String templateCode,
                                        String fallbackTemplateType,
                                        String fallbackStepType) {
        if (!AgentRuntimeTemplateDsl.looksLikeDsl(templateBody)) {
            return List.of();
        }
        try {
            AgentRuntimeTemplateDsl.TemplatePlan plan = AgentRuntimeTemplateDsl.parse(
                templateBody,
                templateCode,
                fallbackTemplateType,
                fallbackStepType
            );
            List<String> terms = new ArrayList<>();
            addTerms(terms,
                AgentRuntimeTemplateDsl.SCHEMA_VERSION,
                "agent_runtime_template_dsl",
                "templateDsl",
                plan.templateCode(),
                plan.templateName(),
                plan.templateType(),
                plan.targetType(),
                plan.executionMode(),
                plan.riskLevel()
            );
            flattenValues(terms, plan.analysisPolicy());
            for (AgentRuntimeTemplateDsl.TemplateStep step : plan.steps()) {
                addTerms(terms,
                    step.stepCode(),
                    step.stepName(),
                    step.stepType(),
                    step.analysisHint(),
                    step.command()
                );
            }
            return distinct(terms);
        } catch (IllegalArgumentException ignored) {
            return List.of("agent_runtime_template_dsl", "invalid_dsl_template", templateCode);
        }
    }

    private void flattenValues(List<String> terms, Object value) {
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> {
                addTerms(terms, key == null ? null : String.valueOf(key));
                flattenValues(terms, item);
            });
            return;
        }
        if (value instanceof List<?> list) {
            list.forEach(item -> flattenValues(terms, item));
            return;
        }
        addTerms(terms, value == null ? null : String.valueOf(value));
    }

    private String apiRiskLevel(String json) {
        if (json == null || json.isBlank()) {
            return "read_only";
        }
        try {
            Map<String, Object> map = objectMapper.readValue(json, new TypeReference<>() {});
            Object risk = map.get("riskLevel");
            if (risk == null) {
                risk = map.get("risk_level");
            }
            return firstText(risk == null ? null : String.valueOf(risk), "read_only");
        } catch (Exception ignored) {
            return "read_only";
        }
    }

    private List<String> readStringArray(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private void addDelimited(List<String> terms, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        for (String item : value.split("[,;\\s]+")) {
            addTerms(terms, item);
        }
    }

    private void addTerms(List<String> terms, String... values) {
        if (values == null) {
            return;
        }
        for (String value : values) {
            String normalized = normalize(value);
            if (normalized != null) {
                terms.add(normalized);
            }
        }
    }

    private List<String> distinct(List<String> values) {
        Set<String> distinct = new LinkedHashSet<>();
        safe(values).stream()
            .map(this::normalize)
            .filter(value -> value != null)
            .forEach(distinct::add);
        return new ArrayList<>(distinct);
    }

    private boolean isRetiredSqlMetadataTemplate(SqlTemplateConfig template) {
        String code = template == null ? null : normalize(template.getCode());
        return code != null && RETIRED_SQL_METADATA_TEMPLATE_CODES.contains(code.toUpperCase(Locale.ROOT));
    }

    private <T> List<T> safe(List<T> values) {
        return values == null ? List.of() : values;
    }

    private String firstText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }
}
