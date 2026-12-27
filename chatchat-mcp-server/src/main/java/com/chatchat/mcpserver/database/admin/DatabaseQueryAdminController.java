package com.chatchat.mcpserver.database.admin;

import com.chatchat.mcpserver.database.definition.DatabaseQueryConfig;
import com.chatchat.mcpserver.database.definition.DatabaseQueryConfigService;
import com.chatchat.mcpserver.database.execution.DatabaseQueryInvokeService;
import com.chatchat.mcpserver.database.execution.DatabaseQueryParameterSyntax;
import com.chatchat.mcpserver.database.publication.DatabaseQueryPublicationService;
import com.chatchat.mcpserver.database.definition.DatabaseQuerySqlStep;

import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.response.ApiResponse;
import com.chatchat.common.tool.ToolOutput;
import com.chatchat.mcpserver.sql.calendar.DynamicDateParamService;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import com.chatchat.runtime.market.analysis.FinancialAnalysisQuerySamples;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/database-query")
public class DatabaseQueryAdminController {

    private static final String TOOL_NAME = "database_query";

    private final ToolRegistry toolRegistry;
    private final DatabaseQueryConfigService configService;
    private final DatabaseQueryInvokeService invokeService;
    private final DatabaseQueryPublicationService publicationService;
    private final ObjectMapper objectMapper;
    private final SqlDatasourceConfigService datasourceConfigService;
    private final DynamicDateParamService dynamicDateParamService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.mcpserver.database.execution.DatabaseQuerySourceAdapterService sourceAdapters;
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.mcpserver.sql.metadata.QueryMetadataContextService metadataContext;

    @GetMapping("/{id}/metadata")
    public ApiResponse<Map<String, Object>> metadata(@PathVariable("id") String id) {
        return ApiResponse.success(metadataContext.context(configService.getById(id)));
    }

    @GetMapping("/datasources")
    public ApiResponse<List<com.chatchat.mcpserver.database.execution.DatabaseQuerySourceAdapterService.SourceView>> datasources() {
        return ApiResponse.success(sourceAdapters.list());
    }

    /**
     * Lists the list.
     *
     * @return the list list
     */
    @GetMapping
    public ApiResponse<List<DatabaseQueryView>> list() {
        return ApiResponse.success(configService.listAll().stream().map(this::toView).toList());
    }

    /**
     * Creates the create.
     *
     * @param request the request value
     * @return the created create
     */
    @PostMapping
    public ApiResponse<DatabaseQueryView> create(@RequestBody Map<String,Object> fields) {
        DatabaseQueryConfig draft = content(fields);
        if (draft.getTitle() == null || draft.getTitle().isBlank()) throw new IllegalArgumentException("title is required");
        draft.setEnabled(false);
        DatabaseQueryConfig saved = configService.create(draft);
        return ApiResponse.success(toView(saved), "Database query saved as disabled");
    }

    @PutMapping("/{id}")
    public ApiResponse<DatabaseQueryView> update(@PathVariable("id") String id,
                                                 @RequestBody Map<String,Object> fields) {
        DatabaseQueryConfig saved = configService.editContent(id, content(fields), fields.keySet());
        refreshPublishedTemplates(saved);
        return ApiResponse.success(toView(saved), "Database query updated");
    }

    private DatabaseQueryConfig content(Map<String,Object> fields) {
        var allowed = java.util.Set.of("toolName", "title", "description", "datasourceId",
            "sqlTemplate", "sqlSteps", "inputSchema", "dataDescription");
        if (fields.isEmpty() || !allowed.containsAll(fields.keySet()) || fields.values().stream().anyMatch(java.util.Objects::isNull))
            throw new IllegalArgumentException("Only query definition fields may be changed");
        var content = new java.util.LinkedHashMap<>(fields);
        Object note = content.remove("dataDescription");
        var draft = fromRequest(objectMapper.convertValue(content, DatabaseQueryUpsertRequest.class));
        if (note != null) {
            if (!(note instanceof String text) || text.length() > 4096)
                throw new IllegalArgumentException("Invalid data description");
            draft.setGovernanceJson(writeJson(Map.of("dataDescription", text.strip())));
        }
        return draft;
    }

    /**
     * Deletes the delete.
     *
     * @param id the id value
     * @return the operation result
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable("id") String id) {
        configService.delete(id);
        refreshPublishedTemplates();
        return ApiResponse.success(null, "Database query deleted");
    }

    /**
     * Performs the batch delete operation.
     *
     * @param request the request value
     * @return the operation result
     */
    @PostMapping("/batch-delete")
    public ApiResponse<Map<String, Object>> batchDelete(@RequestBody BatchDeleteRequest request) {
        int deleted = configService.deleteAll(request.ids());
        refreshPublishedTemplates();
        return ApiResponse.success(Map.of("deleted", deleted), "Database queries deleted");
    }

    /**
     * Sets the enabled.
     *
     * @param id the id value
     * @param enabled the enabled value
     * @return the operation result
     */
    @PostMapping("/{id}/enabled")
    public ApiResponse<DatabaseQueryView> setEnabled(@PathVariable("id") String id,
                                                     @RequestParam("enabled") boolean enabled) {
        DatabaseQueryConfig saved = configService.setEnabled(id, enabled);
        refreshPublishedTemplates(saved);
        return ApiResponse.success(toView(saved), "Database query status updated");
    }

    private void refreshPublishedTemplates() {
        publicationService.refreshAsync();
    }

    private void refreshPublishedTemplates(DatabaseQueryConfig saved) {
        publicationService.refreshAsync(saved);
    }

    /**
     * Performs the test saved operation.
     *
     * @param id the id value
     * @param arguments the arguments value
     * @return the operation result
     */
    @PostMapping("/{id}/test")
    public ApiResponse<ToolOutput> testSaved(@PathVariable("id") String id,
                                              @RequestBody(required = false) Map<String, Object> arguments) {
        return ApiResponse.success(invokeService.invokePreview(configService.getById(id), arguments));
    }

    /**
     * Performs the test operation.
     *
     * @param request the request value
     * @return the operation result
     */
    @PostMapping("/test")
    public ApiResponse<ToolOutput> test(@RequestBody DatabaseQueryTestRequest request) {
        // The application-owned read store is not a configurable JDBC asset.
        // Use the same governed executor as saved internal-financial templates.
        if (FinancialAnalysisQuerySamples.INTERNAL_DATASOURCE_ID.equals(request.datasourceId())) {
            return ApiResponse.success(invokeService.invokePreview(testDraft(request), request.params()));
        }
        boolean nativeQuery = sourceAdapters != null ? sourceAdapters.usesAdapter(request.datasourceId())
            : com.chatchat.mcpserver.database.execution.DatabaseQuerySourceAdapterService.isHttp(request.datasourceId());
        if (!nativeQuery
            && !toolRegistry.hasTool(TOOL_NAME)) {
            return ApiResponse.internalError("database_query tool is not registered");
        }
        if (request.sqlSteps() != null && !request.sqlSteps().isEmpty()) {
            if (sourceAdapters != null) sourceAdapters.validate(request.datasourceId(), request.sqlSteps(), request.sql());
            return ApiResponse.success(invokeService.invokePreview(testDraft(request), request.params()));
        }
        return ApiResponse.success(invokeService.invoke(toParameters(request)));
    }

    private DatabaseQueryConfig testDraft(DatabaseQueryTestRequest request) {
        DatabaseQueryConfig draft = new DatabaseQueryConfig();
        draft.setId("draft");
        draft.setToolName("draft_database_query");
        draft.setTitle("Draft database query");
        draft.setDatasourceId(request.datasourceId());
        draft.setSqlTemplate(request.sql());
        draft.setSqlStepsJson(writeSqlSteps(request.sqlSteps()));
        draft.setInputSchemaJson(writeJson(request.inputSchema()));
        draft.setMaxRows(request.maxRows() == null ? 50 : request.maxRows());
        draft.setTimeoutSeconds(request.timeoutSeconds() == null ? 30 : request.timeoutSeconds());
        draft.setCapabilitiesJson(ModelProtocolJson.compact(List.of(
            "database_query", "sql_query_execute", "jdbc")));
        return draft;
    }

    /**
     * Creates the value from request.
     *
     * @param request the request value
     * @return the operation result
     */
    private DatabaseQueryConfig fromRequest(DatabaseQueryUpsertRequest request) {
        DatabaseQueryConfig config = new DatabaseQueryConfig();
        config.setToolName(request.toolName());
        config.setTitle(request.title());
        config.setDatasourceId(request.datasourceId());
        config.setDescription(request.description());
        config.setImplementationSteps(request.implementationSteps());
        config.setCategoryId(request.categoryId());
        config.setCapabilityCategory(request.capabilityCategory());
        config.setDomain(request.domain());
        config.setBusinessScope(request.businessScope());
        config.setIndexTagsJson(writeJsonArray(request.indexTags()));
        config.setBusinessGroup(request.businessGroup());
        config.setBusinessGroupName(request.businessGroupName());
        config.setBusinessGroupDescription(request.businessGroupDescription());
        config.setSqlTemplate(request.sqlTemplate());
        config.setSqlStepsJson(writeSqlSteps(request.sqlSteps()));
        config.setInputSchemaJson(writeJson(request.inputSchema()));
        config.setGovernanceJson(writeJson(request.governance()));
        config.setRoutingLabelsJson(request.routingLabelsJson());
        config.setRoutingLabels(request.routingLabels());
        config.setCapabilitiesJson(request.capabilitiesJson());
        config.setCapabilities(request.capabilities());
        config.setTemplateIntent(request.intent());
        config.setDatabaseType(request.dbType());
        config.setTagsJson(writeJsonArray(request.tags()));
        config.setRiskLevel(request.riskLevel());
        config.setOwner(request.owner());
        config.setRating(request.rating() == null ? 0.0 : request.rating());
        config.setUsageCount(request.usageCount() == null ? 0L : request.usageCount());
        config.setMaxRows(request.maxRows() == null ? 50 : request.maxRows());
        config.setTimeoutSeconds(request.timeoutSeconds() == null ? 30 : request.timeoutSeconds());
        config.setCacheEnabled(request.cacheEnabled() != null && request.cacheEnabled());
        config.setCacheTtlSeconds(request.cacheTtlSeconds() == null ? 300 : request.cacheTtlSeconds());
        config.setCacheStorage(request.cacheStorage() == null ? "ROCKSDB" : request.cacheStorage());
        config.setJdbcUrl(null);
        config.setDriverClass(null);
        config.setUsername(null);
        config.setPassword(null);
        config.setReloadDrivers(false);
        config.setEnabled(request.enabled() == null || request.enabled());
        return config;
    }

    /**
     * Converts the value to view.
     *
     * @param config the config value
     * @return the converted view
     */
    private DatabaseQueryView toView(DatabaseQueryConfig config) {
        var readiness = configService.dataReadiness(config);
        return new DatabaseQueryView(
            config.getId(),
            config.getToolName(),
            config.getTitle(),
            config.getDatasourceId(),
            config.getDescription(),
            config.getImplementationSteps(),
            config.getCategoryId(),
            config.getCapabilityCategory(),
            config.getDomain(),
            config.getBusinessScope(),
            readJsonArray(config.getIndexTagsJson()),
            config.getBusinessGroup(),
            config.getBusinessGroupName(),
            config.getBusinessGroupDescription(),
            config.getSqlTemplate(),
            readSqlSteps(config.getSqlStepsJson()),
            readJsonMap(config.getInputSchemaJson()),
            readJsonMap(config.getGovernanceJson()),
            config.getRoutingLabelsJson(),
            readJsonArray(config.getRoutingLabelsJson()),
            config.getCapabilitiesJson(),
            readJsonArray(config.getCapabilitiesJson()),
            config.getTemplateIntent(),
            config.getDatabaseType(),
            readJsonArray(config.getTagsJson()),
            config.getRiskLevel(),
            config.getOwner(),
            config.getRating(),
            config.getUsageCount(),
            config.getMaxRows(),
            config.getTimeoutSeconds(),
            config.isCacheEnabled(),
            config.getCacheTtlSeconds(),
            config.getCacheStorage(),
            null,
            null,
            null,
            null,
            false,
            config.isEnabled(),
            readiness.ready(),
            readiness.status(),
            readiness.requiredTables().stream().sorted().toList(),
            readiness.missingTables().stream().sorted().toList(),
            readiness.lastCollectedAt() == null ? null : readiness.lastCollectedAt().toEpochMilli(),
            readiness.message(),
            config.getCreatedAt() == null ? null : config.getCreatedAt().toEpochMilli(),
            config.getUpdatedAt() == null ? null : config.getUpdatedAt().toEpochMilli()
        );
    }

    /**
     * Converts the value to parameters.
     *
     * @param request the request value
     * @return the converted parameters
     */
    private Map<String, Object> toParameters(DatabaseQueryTestRequest request) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("max_rows", request.maxRows());
        parameters.put("timeoutSeconds", request.timeoutSeconds());
        parameters.put("timeout_seconds", request.timeoutSeconds());
        if (request.datasourceId() == null || request.datasourceId().isBlank()) {
            throw new IllegalArgumentException("datasourceId is required");
        }
        SqlDatasourceConfig datasource = datasourceConfigService.getEnabled(request.datasourceId());
        parameters.put("sql", dynamicDateParamService.resolveSqlPlaceholders(
            DatabaseQueryParameterSyntax.toNamedParameters(request.sql()), datasource));
        parameters.put("params", dynamicDateParamService.enrichParameters(
            request.params() == null ? Map.of() : request.params(),
            datasource,
            request.sql()
        ));
        parameters.put("jdbc_url", datasource.getJdbcUrl());
        putIfPresent(parameters, "driver_class", datasource.getDriverClass());
        putIfPresent(parameters, "database_type", datasource.getDatabaseType());
        putIfPresent(parameters, "username", datasource.getUsername());
        putIfPresent(parameters, "password", datasource.getPassword());
        parameters.put("datasource_id", datasource.getId());
        parameters.put("datasource_name", datasource.getName());
        parameters.put("reload_drivers", false);
        return parameters;
    }

    /**
     * Writes the json.
     *
     * @param map the map value
     * @return the operation result
     */
    private String writeJson(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return null;
        }
        try {
            return ModelProtocolJson.compact(map);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("inputSchema is invalid");
        }
    }

    private String writeJsonArray(List<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        try {
            return ModelProtocolJson.compact(values.stream()
                .filter(item -> item != null && !item.isBlank())
                .map(String::trim)
                .distinct()
                .toList());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("tags is invalid");
        }
    }

    private String writeSqlSteps(List<DatabaseQuerySqlStep> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        try {
            return ModelProtocolJson.compact(values);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("sqlSteps is invalid");
        }
    }

    /**
     * Reads the json map.
     *
     * @param json the json value
     * @return the operation result
     */
    private Map<String, Object> readJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private List<String> readJsonArray(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {}).stream()
                .filter(item -> item != null && !item.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<DatabaseQuerySqlStep> readSqlSteps(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<DatabaseQuerySqlStep>>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    /**
     * Stores the if present.
     *
     * @param parameters the parameters value
     * @param key the key value
     * @param value the value value
     */
    private void putIfPresent(Map<String, Object> parameters, String key, String value) {
        if (value != null && !value.isBlank()) {
            parameters.put(key, value.trim());
        }
    }

    public record DatabaseQueryTestRequest(
        String sql,
        List<DatabaseQuerySqlStep> sqlSteps,
        Map<String, Object> inputSchema,
        Map<String, Object> params,
        Integer maxRows,
        Integer timeoutSeconds,
        String datasourceId,
        String jdbcUrl,
        String driverClass,
        String username,
        String password,
        Boolean reloadDrivers
    ) {
    }

    public record DatabaseQueryUpsertRequest(
        String toolName,
        String title,
        String datasourceId,
        String description,
        String implementationSteps,
        String categoryId,
        String capabilityCategory,
        String domain,
        String businessScope,
        List<String> indexTags,
        String businessGroup,
        String businessGroupName,
        String businessGroupDescription,
        String sqlTemplate,
        List<DatabaseQuerySqlStep> sqlSteps,
        Map<String, Object> inputSchema,
        Map<String, Object> governance,
        String routingLabelsJson,
        List<String> routingLabels,
        String capabilitiesJson,
        List<String> capabilities,
        String intent,
        String dbType,
        List<String> tags,
        String riskLevel,
        String owner,
        Double rating,
        Long usageCount,
        Integer maxRows,
        Integer timeoutSeconds,
        Boolean cacheEnabled,
        Integer cacheTtlSeconds,
        String cacheStorage,
        String jdbcUrl,
        String driverClass,
        String username,
        String password,
        Boolean reloadDrivers,
        Boolean enabled
    ) {
    }

    public record BatchDeleteRequest(List<String> ids) {
    }

    public record DatabaseQueryView(
        String id,
        String toolName,
        String title,
        String datasourceId,
        String description,
        String implementationSteps,
        String categoryId,
        String capabilityCategory,
        String domain,
        String businessScope,
        List<String> indexTags,
        String businessGroup,
        String businessGroupName,
        String businessGroupDescription,
        String sqlTemplate,
        List<DatabaseQuerySqlStep> sqlSteps,
        Map<String, Object> inputSchema,
        Map<String, Object> governance,
        String routingLabelsJson,
        List<String> routingLabels,
        String capabilitiesJson,
        List<String> capabilities,
        String intent,
        String dbType,
        List<String> tags,
        String riskLevel,
        String owner,
        double rating,
        long usageCount,
        int maxRows,
        int timeoutSeconds,
        boolean cacheEnabled,
        int cacheTtlSeconds,
        String cacheStorage,
        String jdbcUrl,
        String driverClass,
        String username,
        String password,
        boolean reloadDrivers,
        boolean enabled,
        boolean dataReady,
        String dataAvailabilityStatus,
        List<String> requiredDatasetTables,
        List<String> missingDatasetTables,
        Long lastDataCollectedAt,
        String dataAvailabilityMessage,
        Long createdAt,
        Long updatedAt
    ) {
    }
}
