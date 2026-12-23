package com.chatchat.mcpserver.search.index;

import com.chatchat.mcpserver.api.registry.ApiServiceConfig;
import com.chatchat.mcpserver.api.registry.ApiServiceConfigService;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.chatchat.mcpserver.ops.http.HttpEndpointTechnicalType;
import com.chatchat.mcpserver.ops.ssh.SshHostConfig;
import com.chatchat.mcpserver.ops.ssh.SshHostConfigService;
import com.chatchat.mcpserver.routing.asset.AssetMetadataFactory;
import com.chatchat.mcpserver.search.engine.LuceneMcpSearchService;
import com.chatchat.mcpserver.search.query.BusinessTermNormalizer;
import com.chatchat.mcpserver.sql.metadata.MetadataIndex;
import com.chatchat.mcpserver.sql.metadata.MetadataIndexService;
import com.chatchat.mcpserver.sql.metadata.MetadataColumn;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig;
import com.chatchat.mcpserver.sql.resolution.TableLocation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class McpAssetLuceneIndexService {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.mcpserver.sql.metadata.SqlMetadataDiscoveryService discovery;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.chatchat.mcpserver.sql.metadata.DatasourceMetadataSearchService metadataSearch;
    @org.springframework.context.event.EventListener
    public void onMetadataRefreshed(MetadataIndexService.MetadataRefreshed event) {
        upsertSqlDatasource(event.datasource());
    }

    public static final String HTTP_ASSET_INDEX_TYPE = "http_endpoint_http";
    public static final String MICROSERVICE_ASSET_INDEX_TYPE = "http_endpoint_microservice";
    private static final List<String> KNOWN_ASSET_TYPES = List.of(
        "ssh_host", "sql_datasource", HTTP_ASSET_INDEX_TYPE, MICROSERVICE_ASSET_INDEX_TYPE, "api_service");

    private final LuceneMcpSearchService luceneSearchService;
    private final SshHostConfigService hostConfigService;
    private final SqlDatasourceConfigService datasourceConfigService;
    private final HttpEndpointConfigService httpEndpointConfigService;
    private final ApiServiceConfigService apiServiceConfigService;
    private final AssetMetadataFactory assetMetadataFactory;
    private final MetadataIndexService metadataIndexService;
    private final BusinessTermNormalizer businessTermNormalizer;

    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        initializeMissingIndexes();
    }

    public synchronized Map<String, Object> initializeMissingIndexes() {
        if (luceneSearchService == null || !luceneSearchService.enabled()) {
            log.info("MCP asset index startup check skipped because search index is disabled");
            return Map.of("enabled", false, "indexed", 0, "startupSkipped", true);
        }
        List<String> missing = KNOWN_ASSET_TYPES.stream()
            .filter(assetType -> !luceneSearchService.assetIndexExists(assetType))
            .toList();
        if (missing.isEmpty()) {
            log.info("MCP asset index startup check skipped rebuild because all typed asset indexes already exist");
            return Map.of("enabled", true, "indexed", 0, "startupSkipped", true, "missingIndexes", List.of());
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        int indexed = 0;
        boolean httpEndpointIndexesRefreshed = false;
        for (String assetType : missing) {
            if ((HTTP_ASSET_INDEX_TYPE.equals(assetType) || MICROSERVICE_ASSET_INDEX_TYPE.equals(assetType))
                && httpEndpointIndexesRefreshed) {
                continue;
            }
            Map<String, Object> item = refresh(assetType);
            summary.put(assetType, item);
            indexed += intValue(item.get("indexed"));
            if (HTTP_ASSET_INDEX_TYPE.equals(assetType) || MICROSERVICE_ASSET_INDEX_TYPE.equals(assetType)) {
                // Both physical indexes are rebuilt together from the same endpoint catalog.
                httpEndpointIndexesRefreshed = true;
            }
        }
        log.info("MCP asset index startup initialized missing indexes={} indexed={}", missing, indexed);
        return Map.of("enabled", true, "indexed", indexed, "startupSkipped", false, "missingIndexes", missing, "indexes", summary);
    }

    public synchronized Map<String, Object> refreshAll() {
        if (luceneSearchService == null || !luceneSearchService.enabled()) {
            log.info("MCP Lucene asset index refresh skipped because Lucene is disabled");
            return Map.of("enabled", false, "indexed", 0);
        }
        List<SqlDatasourceConfig> datasources = safe(datasourceConfigService.listEnabled());
        List<LuceneMcpSearchService.AssetDoc> sshDocs = sshAssetDocs();
        List<LuceneMcpSearchService.AssetDoc> sqlDocs = sqlAssetDocs(datasources);
        List<LuceneMcpSearchService.AssetDoc> httpDocs = httpEndpointAssetDocs(HttpEndpointTechnicalType.HTTP);
        List<LuceneMcpSearchService.AssetDoc> microserviceDocs = httpEndpointAssetDocs(HttpEndpointTechnicalType.MICROSERVICE);
        List<LuceneMcpSearchService.AssetDoc> apiServiceDocs = apiServiceAssetDocs();
        luceneSearchService.indexAssets("ssh_host", sshDocs);
        luceneSearchService.indexAssets("sql_datasource", sqlDocs);
        luceneSearchService.indexAssets(HTTP_ASSET_INDEX_TYPE, httpDocs);
        luceneSearchService.indexAssets(MICROSERVICE_ASSET_INDEX_TYPE, microserviceDocs);
        luceneSearchService.indexAssets("api_service", apiServiceDocs);
        long tableDocCount = sqlDocs.stream().filter(doc -> "metadata_table".equals(doc.source())).count();
        int indexed = sshDocs.size() + sqlDocs.size() + httpDocs.size() + microserviceDocs.size() + apiServiceDocs.size();
        Map<String, Object> summary = Map.of(
            "enabled", true,
            "indexed", indexed,
            "sshHostCount", sshDocs.size(),
            "sqlDatasourceCount", datasources.size(),
            "sqlTableCount", tableDocCount,
            "httpEndpointCount", httpDocs.size() + microserviceDocs.size(),
            "ordinaryHttpCount", httpDocs.size(),
            "microserviceCount", microserviceDocs.size(),
            "apiServiceCount", apiServiceDocs.size(),
            "indexes", Map.of(
                "service", Map.of("assetType", "ssh_host", "physicalIndex", luceneSearchService.assetIndexName("ssh_host"), "indexed", sshDocs.size()),
                "apiService", Map.of("assetType", "api_service", "physicalIndex", luceneSearchService.assetIndexName("api_service"), "indexed", apiServiceDocs.size()),
                "database", Map.of("assetType", "sql_datasource", "physicalIndex", luceneSearchService.assetIndexName("sql_datasource"), "indexed", sqlDocs.size()),
                "http", Map.of("assetType", HTTP_ASSET_INDEX_TYPE, "physicalIndex", luceneSearchService.assetIndexName(HTTP_ASSET_INDEX_TYPE), "indexed", httpDocs.size()),
                "microservice", Map.of("assetType", MICROSERVICE_ASSET_INDEX_TYPE, "physicalIndex", luceneSearchService.assetIndexName(MICROSERVICE_ASSET_INDEX_TYPE), "indexed", microserviceDocs.size())
            )
        );
        log.info("MCP Lucene asset index refreshed, indexed {} docs ssh={} apiService={} sql={} sqlTables={} http={}",
            indexed, summary.get("sshHostCount"), summary.get("apiServiceCount"), summary.get("sqlDatasourceCount"),
            summary.get("sqlTableCount"), summary.get("httpEndpointCount"));
        return summary;
    }

    public synchronized Map<String, Object> refresh(String assetType) {
        if (luceneSearchService == null || !luceneSearchService.enabled()) {
            log.info("MCP Lucene asset index refresh skipped assetType={} because Lucene is disabled", assetType);
            return Map.of("enabled", false, "indexed", 0);
        }
        String normalizedAssetType = normalizeAssetType(assetType);
        return switch (normalizedAssetType) {
            case "ssh_host" -> {
                List<LuceneMcpSearchService.AssetDoc> docs = sshAssetDocs();
                luceneSearchService.indexAssets("ssh_host", docs);
                yield singleIndexSummary("service", "ssh_host", docs.size());
            }
            case "sql_datasource" -> {
                List<SqlDatasourceConfig> datasources = safe(datasourceConfigService.listEnabled());
                List<LuceneMcpSearchService.AssetDoc> docs = sqlAssetDocs(datasources);
                luceneSearchService.indexAssets("sql_datasource", docs);
                long tableDocCount = docs.stream().filter(doc -> "metadata_table".equals(doc.source())).count();
                Map<String, Object> summary = new LinkedHashMap<>(singleIndexSummary("database", "sql_datasource", docs.size()));
                summary.put("sqlDatasourceCount", datasources.size());
                summary.put("sqlTableCount", tableDocCount);
                yield summary;
            }
            case "http_endpoint", HTTP_ASSET_INDEX_TYPE, MICROSERVICE_ASSET_INDEX_TYPE -> {
                yield refreshHttpEndpointIndexes();
            }
            case "api_service" -> {
                List<LuceneMcpSearchService.AssetDoc> docs = apiServiceAssetDocs();
                luceneSearchService.indexAssets("api_service", docs);
                yield singleIndexSummary("apiService", "api_service", docs.size());
            }
            default -> throw new IllegalArgumentException("Unsupported asset type: " + assetType);
        };
    }

    public synchronized Map<String, Object> upsertSshHost(SshHostConfig host) {
        if (host == null || !host.isEnabled()) {
            return refresh("ssh_host");
        }
        List<LuceneMcpSearchService.AssetDoc> docs = List.of(assetDoc(assetMetadataFactory.sshAsset(host)));
        luceneSearchService.upsertAssets("ssh_host", docs);
        return singleIndexSummary("service", "ssh_host", docs.size());
    }

    public synchronized void removeSqlDatasource(String id) {
        luceneSearchService.replaceSqlDatasourceAssets(id, List.of());
    }

    public synchronized Map<String, Object> upsertSqlDatasource(SqlDatasourceConfig datasource) {
        if (datasource == null) return refresh("sql_datasource");
        if (!datasource.isEnabled()) {
            removeSqlDatasource(datasource.getId());
            return singleIndexSummary("database", "sql_datasource", 0);
        }
        List<LuceneMcpSearchService.AssetDoc> docs = sqlAssetDocs(List.of(datasource));
        luceneSearchService.upsertAssets("sql_datasource", docs);
        long tableDocCount = docs.stream().filter(doc -> "metadata_table".equals(doc.source())).count();
        Map<String, Object> summary = new LinkedHashMap<>(singleIndexSummary("database", "sql_datasource", docs.size()));
        summary.put("sqlDatasourceCount", 1);
        summary.put("sqlTableCount", tableDocCount);
        return summary;
    }

    public synchronized Map<String, Object> rebuildSqlDatasources(List<String> datasourceIds) {
        List<String> ids = selectedIds(datasourceIds, "SQL datasource asset");
        int indexed = 0;
        int tableCount = 0;
        List<Map<String, Object>> assets = new ArrayList<>();
        for (String id : ids) {
            SqlDatasourceConfig datasource = datasourceConfigService.getEnabled(id);
            List<LuceneMcpSearchService.AssetDoc> docs = sqlAssetDocs(List.of(datasource));
            luceneSearchService.replaceSqlDatasourceAssets(datasource.getId(), docs);
            int datasourceTableCount = (int) docs.stream().filter(doc -> "metadata_table".equals(doc.source())).count();
            indexed += docs.size();
            tableCount += datasourceTableCount;
            assets.add(Map.of(
                "id", datasource.getId(),
                "name", firstText(datasource.getName(), datasource.getTitle(), datasource.getToolName(), datasource.getId()),
                "indexed", docs.size(),
                "tableCount", datasourceTableCount
            ));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("enabled", true);
        summary.put("assetType", "sql_datasource");
        summary.put("selectedCount", ids.size());
        summary.put("indexed", indexed);
        summary.put("sqlTableCount", tableCount);
        summary.put("assets", assets);
        return summary;
    }

    public synchronized Map<String, Object> rebuildSshHosts(List<String> hostIds) {
        List<String> ids = selectedIds(hostIds, "SSH host asset");
        List<LuceneMcpSearchService.AssetDoc> docs = ids.stream()
            .map(hostConfigService::getById)
            .peek(host -> requireEnabled(host.isEnabled(), "SSH host asset", host.getId()))
            .map(assetMetadataFactory::sshAsset)
            .map(this::assetDoc)
            .toList();
        luceneSearchService.upsertAssets("ssh_host", docs);
        return selectedIndexSummary("ssh_host", ids.size(), docs.size());
    }

    public synchronized Map<String, Object> rebuildHttpEndpoints(List<String> endpointIds) {
        List<String> ids = selectedIds(endpointIds, "HTTP endpoint asset");
        List<HttpEndpointConfig> endpoints = ids.stream().map(httpEndpointConfigService::getById).toList();
        endpoints.forEach(endpoint -> requireEnabled(endpoint.isEnabled(), "HTTP endpoint asset", endpoint.getId()));
        endpoints.forEach(endpoint -> luceneSearchService.replaceAssetAcrossIndexes(
            endpoint.getId(),
            List.of(HTTP_ASSET_INDEX_TYPE, MICROSERVICE_ASSET_INDEX_TYPE),
            httpEndpointAssetDoc(endpoint)));
        return selectedIndexSummary("http_endpoint", ids.size(), endpoints.size());
    }

    public synchronized Map<String, Object> upsertHttpEndpoint(HttpEndpointConfig endpoint) {
        if (endpoint == null || !endpoint.isEnabled()) return refreshHttpEndpointIndexes();
        luceneSearchService.replaceAssetAcrossIndexes(
            endpoint.getId(), List.of(HTTP_ASSET_INDEX_TYPE, MICROSERVICE_ASSET_INDEX_TYPE), httpEndpointAssetDoc(endpoint));
        return selectedIndexSummary("http_endpoint", 1, 1);
    }

    public synchronized Map<String, Object> upsertApiService(ApiServiceConfig config) {
        if (config == null || !config.isEnabled()) {
            return refresh("api_service");
        }
        List<LuceneMcpSearchService.AssetDoc> docs = List.of(apiServiceAssetDoc(config));
        luceneSearchService.upsertAssets("api_service", docs);
        return singleIndexSummary("apiService", "api_service", docs.size());
    }

    private Map<String, Object> singleIndexSummary(String key, String assetType, int indexed) {
        Map<String, Object> index = Map.of(
            "assetType", assetType,
            "physicalIndex", luceneSearchService.assetIndexName(assetType),
            "indexed", indexed
        );
        return Map.of(
            "enabled", true,
            "indexed", indexed,
            "assetType", assetType,
            "physicalIndex", luceneSearchService.assetIndexName(assetType),
            "indexes", Map.of(key, index)
        );
    }

    private List<String> selectedIds(List<String> values, String assetLabel) {
        List<String> ids = values == null ? List.of() : values.stream()
            .filter(id -> id != null && !id.isBlank())
            .map(String::trim)
            .distinct()
            .toList();
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("At least one " + assetLabel + " must be selected");
        }
        return ids;
    }

    private void requireEnabled(boolean enabled, String assetLabel, String id) {
        if (!enabled) {
            throw new IllegalArgumentException(assetLabel + " is disabled and cannot be indexed: " + id);
        }
    }

    private Map<String, Object> selectedIndexSummary(String assetType, int selectedCount, int indexed) {
        return Map.of(
            "enabled", true,
            "assetType", assetType,
            "selectedCount", selectedCount,
            "indexed", indexed
        );
    }

    private List<LuceneMcpSearchService.AssetDoc> sshAssetDocs() {
        List<LuceneMcpSearchService.AssetDoc> docs = new ArrayList<>();
        safe(hostConfigService.listEnabled()).stream()
            .map(assetMetadataFactory::sshAsset)
            .map(this::assetDoc)
            .forEach(docs::add);
        return docs;
    }

    private List<LuceneMcpSearchService.AssetDoc> sqlAssetDocs(List<SqlDatasourceConfig> datasources) {
        List<LuceneMcpSearchService.AssetDoc> docs = new ArrayList<>();
        safe(datasources).stream()
            .map(assetMetadataFactory::sqlDatasource)
            .map(this::assetDoc)
            .forEach(docs::add);
        safe(datasources).stream()
            .flatMap(datasource -> tableAssetDocs(datasource).stream())
            .forEach(docs::add);
        return docs;
    }

    private List<LuceneMcpSearchService.AssetDoc> httpEndpointAssetDocs(HttpEndpointTechnicalType technicalType) {
        return safe(httpEndpointConfigService.listEnabled()).stream()
            .filter(endpoint -> HttpEndpointTechnicalType.from(endpoint.getTechnicalType()) == technicalType)
            .map(this::httpEndpointAssetDoc)
            .toList();
    }

    private LuceneMcpSearchService.AssetDoc httpEndpointAssetDoc(HttpEndpointConfig endpoint) {
        HttpEndpointTechnicalType technicalType = HttpEndpointTechnicalType.from(endpoint.getTechnicalType());
        LuceneMcpSearchService.AssetDoc doc = assetDoc(assetMetadataFactory.httpEndpoint(endpoint));
        return withAssetType(doc, technicalType == HttpEndpointTechnicalType.HTTP
            ? HTTP_ASSET_INDEX_TYPE : MICROSERVICE_ASSET_INDEX_TYPE);
    }

    private Map<String, Object> refreshHttpEndpointIndexes() {
        List<LuceneMcpSearchService.AssetDoc> httpDocs = httpEndpointAssetDocs(HttpEndpointTechnicalType.HTTP);
        List<LuceneMcpSearchService.AssetDoc> microserviceDocs = httpEndpointAssetDocs(HttpEndpointTechnicalType.MICROSERVICE);
        luceneSearchService.indexAssets(HTTP_ASSET_INDEX_TYPE, httpDocs);
        luceneSearchService.indexAssets(MICROSERVICE_ASSET_INDEX_TYPE, microserviceDocs);
        return Map.of(
            "enabled", true,
            "assetType", "http_endpoint",
            "indexed", httpDocs.size() + microserviceDocs.size(),
            "ordinaryHttpCount", httpDocs.size(),
            "microserviceCount", microserviceDocs.size(),
            "indexes", Map.of(
                "http", Map.of("physicalIndex", luceneSearchService.assetIndexName(HTTP_ASSET_INDEX_TYPE), "indexed", httpDocs.size()),
                "microservice", Map.of("physicalIndex", luceneSearchService.assetIndexName(MICROSERVICE_ASSET_INDEX_TYPE), "indexed", microserviceDocs.size())
            )
        );
    }

    private LuceneMcpSearchService.AssetDoc withAssetType(LuceneMcpSearchService.AssetDoc doc, String assetType) {
        return new LuceneMcpSearchService.AssetDoc(
            doc.id(), assetType, doc.name(), doc.displayName(), doc.toolName(), doc.env(), doc.dbType(),
            doc.labels(), doc.source(), doc.resultId(), doc.databaseName(), doc.tableName(), doc.fullPath(),
            doc.extraText(), doc.tableComment(), doc.databaseComment(), doc.semanticProfileText());
    }

    private List<LuceneMcpSearchService.AssetDoc> apiServiceAssetDocs() {
        List<LuceneMcpSearchService.AssetDoc> docs = new ArrayList<>();
        safe(apiServiceConfigService.listEnabled()).stream()
            .map(this::apiServiceAssetDoc)
            .forEach(docs::add);
        return docs;
    }

    private LuceneMcpSearchService.AssetDoc apiServiceAssetDoc(ApiServiceConfig config) {
        String semanticProfile = semanticProfileText(AssetSemanticProfile.api(
            config.getDescription(), config.getBusinessGroup(), config.getBusinessGroupName(),
            config.getBusinessGroupDescription(), config.getMethod(), config.getInputSchemaJson(),
            config.getOutputSchemaJson(), config.getCapabilitySpecJson()));
        return new LuceneMcpSearchService.AssetDoc(
            config.getId(),
            "api_service",
            config.getToolName(),
            firstText(config.getTitle(), config.getToolName()),
            config.getToolName(),
            null,
            null,
            apiServiceLabels(config.getToolName(), config.getTitle(), config.getDescription(),
                config.getBusinessGroup(), config.getBusinessGroupName(), config.getBusinessGroupDescription(), config.getMethod()),
            "api_service_asset_registry",
            null,
            null,
            null,
            null,
            joinPath(config.getDescription(), config.getBusinessGroup(), config.getBusinessGroupName(),
                config.getBusinessGroupDescription(), config.getMethod()),
            null,
            null,
            semanticProfile
        );
    }

    private String normalizeAssetType(String assetType) {
        if (assetType == null || assetType.isBlank()) {
            return null;
        }
        String normalized = assetType.trim().toLowerCase(Locale.ROOT)
            .replace('-', '_')
            .replace(':', '_');
        return switch (normalized) {
            case "ssh_host", "ssh_host_assets", "ssh_assets", "server_assets", "service_assets", "asset_ssh_host", "assets_ssh_host" -> "ssh_host";
            case "sql_datasource", "sql_datasource_assets", "database_assets", "db_assets", "asset_sql_datasource", "assets_sql_datasource" -> "sql_datasource";
            case "http_endpoint", "http_endpoint_assets", "http_assets", "asset_http_endpoint", "assets_http_endpoint" -> "http_endpoint";
            case HTTP_ASSET_INDEX_TYPE -> HTTP_ASSET_INDEX_TYPE;
            case MICROSERVICE_ASSET_INDEX_TYPE -> MICROSERVICE_ASSET_INDEX_TYPE;
            case "api_service", "api_service_assets", "api_assets", "asset_api_service", "assets_api_service" -> "api_service";
            default -> null;
        };
    }

    @SuppressWarnings("unchecked")
    private LuceneMcpSearchService.AssetDoc assetDoc(Map<String, Object> metadata) {
        Map<String, Object> asset = metadata == null || !(metadata.get("asset") instanceof Map<?, ?> map)
            ? Map.of()
            : new LinkedHashMap<>((Map<String, Object>) map);
        Map<String, Object> routingHints = metadata == null || !(metadata.get("routingHints") instanceof Map<?, ?> map)
            ? Map.of()
            : new LinkedHashMap<>((Map<String, Object>) map);
        Map<String, Object> capabilities = metadata == null || !(metadata.get("capabilities") instanceof Map<?, ?> map)
            ? Map.of()
            : new LinkedHashMap<>((Map<String, Object>) map);
        return new LuceneMcpSearchService.AssetDoc(
            text(asset.get("id")),
            text(metadata == null ? null : metadata.get("assetType")),
            text(asset.get("name")),
            text(asset.get("displayName")),
            text(asset.get("toolName")),
            text(asset.get("environment")),
            text(capabilities.get("databaseType")),
            labels(routingHints.get("labels")),
            "asset_registry"
        );
    }

    private List<LuceneMcpSearchService.AssetDoc> tableAssetDocs(SqlDatasourceConfig datasource) {
        if (datasource == null || datasource.getId() == null || metadataIndexService == null) {
            return List.of();
        }
        MetadataIndex index = metadataIndexService.indexFor(datasource);
        if (index == null || index.error() != null) {
            return List.of();
        }
        if (com.chatchat.mcpserver.sql.metadata.MetadataScopes.adapted(index.databaseType())) {
            var objects = metadataSearch == null ? index.objects() : metadataSearch.visibleObjects(datasource, index);
            return objects.stream().map(object -> com.chatchat.mcpserver.sql.metadata.DatasourceMetadataSearchService.assetDoc(datasource, object)).toList();
        }
        var evidence=discovery==null?List.<Map<String,Object>>of():discovery.indexEvidence(datasource,index);
        return index.tables().stream()
            .map(table -> {
                var doc=tableAssetDoc(datasource,table,index);
                var payload=evidence.stream().filter(row->java.util.Objects.equals(row.get("database"),table.database())
                    &&java.util.Objects.equals(row.get("schema"),table.schema())&&java.util.Objects.equals(row.get("tableName"),table.table())).findFirst().orElse(Map.of());
                return new LuceneMcpSearchService.AssetDoc(doc.id(),doc.assetType(),doc.name(),doc.displayName(),doc.toolName(),doc.env(),doc.dbType(),doc.labels(),
                    doc.source(),doc.resultId(),doc.databaseName(),doc.tableName(),doc.fullPath(),doc.extraText(),doc.tableComment(),doc.databaseComment(),doc.semanticProfileText(),payload);
            }).filter(doc->discovery==null||!doc.metadataEvidence().isEmpty())
            .toList();
    }

    private LuceneMcpSearchService.AssetDoc tableAssetDoc(SqlDatasourceConfig datasource,
                                                          TableLocation table,
                                                          MetadataIndex index) {
        String database = text(table.database());
        String tableName = text(table.table());
        String assetName = firstText(datasource.getTitle(), datasource.getName(), datasource.getToolName(), datasource.getId());
        String fullPath = joinPath(assetName, database, tableName);
        String tableComment = text(table.tableComment());
        String databaseComment = firstText(table.databaseComment(), datasource.getDescription(), datasource.getTitle(), datasource.getName());
        List<MetadataColumn> columns = tableColumns(index, table);
        String semanticProfile = semanticProfileText(AssetSemanticProfile.table(
            table, columns, datasource.getDescription(), datasource.getTitle()));
        return new LuceneMcpSearchService.AssetDoc(
            tableDocId(datasource.getId(), database, tableName),
            "sql_datasource",
            fullPath,
            tableName,
            datasource.getToolName(),
            datasource.getEnvironment(),
            firstText(index.databaseType(), datasource.getDatabaseType()),
            tableLabels(datasource, database, tableName, fullPath),
            "metadata_table",
            datasource.getId(),
            database,
            tableName,
            fullPath,
            joinPath(tableComment, databaseComment),
            tableComment,
            databaseComment,
            semanticProfile
        );
    }

    private List<MetadataColumn> tableColumns(MetadataIndex index, TableLocation table) {
        if (index == null || index.tableColumns() == null) return List.of();
        String tableName = table == null ? null : table.table();
        String primaryScope = table == null ? null : firstText(table.database(), table.schema());
        List<MetadataColumn> columns = index.tableColumns().get(identifierKey(primaryScope, tableName));
        if ((columns == null || columns.isEmpty()) && table != null
            && !equalsIdentifier(primaryScope, table.schema())) {
            columns = index.tableColumns().get(identifierKey(table.schema(), tableName));
        }
        return columns == null ? List.of() : columns.stream()
            .filter(java.util.Objects::nonNull)
            .limit(AssetSemanticProfile.MAX_PROFILE_FIELDS).toList();
    }

    private String identifierKey(String scope, String table) {
        return normalizeIdentifier(scope) + "." + normalizeIdentifier(table);
    }

    private String normalizeIdentifier(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }

    private boolean equalsIdentifier(String left, String right) {
        return left != null && right != null && left.trim().equalsIgnoreCase(right.trim());
    }

    private String semanticProfileText(AssetSemanticProfile profile) {
        String text = profile == null ? null : profile.indexText();
        return businessTermNormalizer == null ? text : businessTermNormalizer.enrichIndexText(text);
    }

    private List<String> tableLabels(SqlDatasourceConfig datasource, String database, String tableName, String fullPath) {
        List<String> labels = new ArrayList<>();
        labels.add("metadata_table");
        labels.add("table");
        addLabel(labels, datasource.getName());
        addLabel(labels, datasource.getTitle());
        addLabel(labels, datasource.getDescription());
        addLabel(labels, datasource.getToolName());
        addLabel(labels, datasource.getEnvironment());
        addLabel(labels, datasource.getDatabaseType());
        addLabel(labels, database);
        addLabel(labels, tableName);
        addLabel(labels, fullPath);
        addLabel(labels, "database:" + database);
        addLabel(labels, "schema:" + database);
        addLabel(labels, "table:" + tableName);
        return labels.stream()
            .map(this::normalize)
            .filter(item -> item != null && !item.isBlank())
            .distinct()
            .toList();
    }

    private String tableDocId(String datasourceId, String database, String tableName) {
        return "metadata_table:" + normalize(firstText(datasourceId, "unknown"))
            + ":" + normalize(firstText(database, "unknown"))
            + ":" + normalize(firstText(tableName, "unknown"));
    }

    private List<String> labels(Object value) {
        if (value instanceof List<?> list) {
            return list.stream()
                .map(String::valueOf)
                .map(this::normalize)
                .filter(item -> item != null && !item.isBlank())
                .toList();
        }
        return List.of();
    }

    private List<String> apiServiceLabels(String... values) {
        List<String> labels = new ArrayList<>();
        if (values != null) {
            for (String value : values) {
                addLabel(labels, value);
            }
        }
        return labels.stream()
            .map(this::normalize)
            .filter(item -> item != null && !item.isBlank())
            .distinct()
            .toList();
    }

    private String text(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }

    private String firstText(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private String joinPath(String... values) {
        List<String> parts = new ArrayList<>();
        if (values != null) {
            for (String value : values) {
                String text = text(value);
                if (text != null) {
                    parts.add(text);
                }
            }
        }
        return String.join(".", parts);
    }

    private void addLabel(List<String> labels, String value) {
        String text = text(value);
        if (text != null) {
            labels.add(text);
        }
    }

    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }

    private <T> List<T> safe(List<T> values) {
        return values == null ? List.of() : values;
    }

    private int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value == null ? 0 : Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }
}
