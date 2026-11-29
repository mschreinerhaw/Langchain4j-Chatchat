package com.chatchat.mcpserver.search.engine;

import com.chatchat.common.retrieval.embedding.EmbeddingSpace;

import com.chatchat.common.retrieval.query.SearchQueryOptimizer;

import com.chatchat.common.retrieval.query.QueryOptimizationException;

import com.chatchat.mcpserver.search.query.FeatureHashVectorizer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpEntity;
import org.apache.http.HttpHost;
import org.apache.http.StatusLine;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.ssl.SSLContexts;
import org.apache.http.util.EntityUtils;
import org.opensearch.client.Request;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.Response;
import org.opensearch.client.ResponseException;
import org.opensearch.client.ResponseListener;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestClientBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;

@Service
@Slf4j
public class OpenSearchMcpSearchService {
    private SearchQueryOptimizer queryOptimizer = new SearchQueryOptimizer();
    @org.springframework.beans.factory.annotation.Autowired
    public void setQueryOptimizer(SearchQueryOptimizer optimizer) { queryOptimizer.close(); queryOptimizer = optimizer; }


    private static final String TEMPLATE_INDEX = "templates";
    private static final String ASSET_INDEX_PREFIX = "assets-";
    private static final String DATABASE_QUERY_TEMPLATE_INDEX = "database-query-templates";
    private static final String API_SERVICE_TEMPLATE_INDEX = "api-service-templates";
    private static final List<String> KNOWN_ASSET_TYPES = List.of(
        "ssh_host", "sql_datasource", "http_endpoint_http", "http_endpoint_microservice", "api_service");

    private static final String FIELD_ID = "id";
    private static final String FIELD_KIND = "kind";
    private static final String FIELD_ASSET_TYPE = "assetType";
    private static final String FIELD_ENV = "env";
    private static final String FIELD_DB_TYPE = "dbType";
    private static final String FIELD_LABEL = "label";
    private static final String FIELD_TEXT = "text";
    private static final String FIELD_NAME_TEXT = "nameText";
    private static final String FIELD_INTENT_TEXT = "intentText";
    private static final String FIELD_KEYWORD_ALIASES = "keywordAliases";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_DESCRIPTION = "description";
    private static final String FIELD_CATEGORY = "category";
    private static final String FIELD_RISK_LEVEL = "riskLevel";
    private static final String FIELD_RESULT_ID = "resultId";
    private static final String FIELD_DATABASE = "database";
    private static final String FIELD_TABLE = "table";
    private static final String FIELD_FULL_PATH = "fullPath";
    private static final String FIELD_TABLE_COMMENT = "tableComment";
    private static final String FIELD_DATABASE_COMMENT = "databaseComment";
    private static final String MCP_NGRAM_ANALYZER = "chatchat_mcp_ngram";
    private static final String MCP_IK_INDEX_ANALYZER = "chatchat_mcp_ik_index";
    private static final String MCP_IK_SEARCH_ANALYZER = "chatchat_mcp_ik_search";
    private static final String MCP_PINYIN_ANALYZER = "chatchat_mcp_pinyin";
    private static final String CAPABILITY_VECTOR = "capabilityVector";
    private static final int BULK_BATCH_SIZE = 10;

    private final LuceneSearchProperties properties;
    private final McpEmbeddingClient embeddingClient;
    private final ObjectMapper objectMapper;
    private final OpenSearchSearchBulkhead lexicalSearchBulkhead;
    private final OpenSearchSearchBulkhead vectorSearchBulkhead;
    private final Set<String> vectorCompatibilityWarnings = ConcurrentHashMap.newKeySet();
    private volatile RestClient restClient;

    @Autowired
    public OpenSearchMcpSearchService(LuceneSearchProperties properties,
                                      McpEmbeddingClient embeddingClient,
                                      ObjectMapper objectMapper) {
        this.properties = properties;
        this.embeddingClient = embeddingClient;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        LuceneSearchProperties.OpenSearch.SearchConcurrency concurrency = searchConcurrencyConfig();
        this.lexicalSearchBulkhead = new OpenSearchSearchBulkhead(
            "lexical", concurrency.isEnabled(), concurrency.getLexical());
        this.vectorSearchBulkhead = new OpenSearchSearchBulkhead(
            "vector", concurrency.isEnabled(), concurrency.getVector());
    }

    public OpenSearchMcpSearchService(LuceneSearchProperties properties, McpEmbeddingClient embeddingClient) {
        this(properties, embeddingClient, new ObjectMapper());
    }

    public boolean enabled() {
        return properties != null
            && properties.isEnabled()
            && properties.isOpenSearchEngine()
            && properties.getOpenSearch() != null
            && properties.getOpenSearch().isEnabled();
    }

    /** Existing discovery query units are independent; keep each unit's original filters and ranking. */
    public List<List<LuceneMcpSearchService.SearchHit>> searchAssetBatches(
        List<LuceneMcpSearchService.AssetSearchRequest> requests, java.util.Collection<String> allowedAssetIds) {
        if (requests.isEmpty()) return List.of();
        if (allowedAssetIds == null || allowedAssetIds.isEmpty())
            throw new QueryOptimizationException("QUERY_AUTHORIZATION_SCOPE_REQUIRED", "Independent discovery requires an authorized registry snapshot");
        try (var scope = queryOptimizer.openScope()) {
            String type = normalizeAssetType(requests.get(0).assetType());
            if (type == null || requests.stream().anyMatch(r -> !type.equals(normalizeAssetType(r.assetType()))))
                throw new QueryOptimizationException("QUERY_BATCH_SCOPE_MISMATCH", "Batch requests must use one asset index");
            String index = openSearchIndexName(assetIndexName(type));
            var bodies = requests.stream().map(r -> Map.<String,Object>of("size", Math.max(1, Math.min(maxResults(), r.limit())),
                "query", withAssetScope(assetQueryBody(r), allowedAssetIds), "_source", sourceWithoutVectors())).toList();
            var result = queryOptimizer.searchIndependent(bodies,
                SearchQueryOptimizer.Mode.TEXT, (prepared, timeout, concurrency) -> {
                    var ndjson = new StringBuilder();
                    for (var body : prepared) ndjson.append(json(Map.of("index", index))).append('\n').append(json(body)).append('\n');
                    return lexicalSearchBulkhead.execute(() -> {
                        try {
                            return com.chatchat.knowledgebase.search.index.infrastructure.opensearch.BudgetedOpenSearchRequests.request(
                                queryOptimizer, restClient(), objectMapper, "/_msearch?max_concurrent_searches=" + concurrency,
                                ndjson.toString(), "application/x-ndjson", timeout);
                        } catch (QueryOptimizationException diagnosed) { throw diagnosed; }
                        catch (Exception failed) {
            if (failed instanceof QueryOptimizationException diagnosed) throw diagnosed; throw new IllegalStateException("MCP multi-search failed", failed); }
                    });
                });
            if (result.status() != SearchQueryOptimizer.Status.SUCCEEDED)
                throw new QueryOptimizationException("QUERY_PARTIAL_BATCHES", "Some independent discovery queries failed",
                    Map.of("status", result.status().name(), "batches", result.batches(), "partialHitCount", result.hits().size()));
            var batches = new ArrayList<List<LuceneMcpSearchService.SearchHit>>();
            for (int i=0; i<requests.size(); i++) {
                String batchId = "q" + (i+1); var rows = new ArrayList<Map<String,Object>>();
                for (var hit : result.hits()) if (hit.get("batchEvidence") instanceof List<?> evidence)
                    for (Object item : evidence) if (item instanceof Map<?,?> receipt && batchId.equals(receipt.get("batchId"))) {
                        var copy = new LinkedHashMap<>(hit); copy.put("_score", receipt.get("rawScore")); copy.put("batchRank", receipt.get("rank")); rows.add(copy);
                    }
                rows.sort(Comparator.comparingInt(row -> ((Number)row.get("batchRank")).intValue()));
                var lexical = parseHits(objectMapper.valueToTree(Map.of("hits", Map.of("hits", rows))), "opensearch_bm25:" + batchId)
                    .stream().filter(hit -> allowedAssetIds.contains(hit.id())).toList();
                var request = requests.get(i);
                var vector = searchVector(index, request.queryText(), request.limit(), withAssetScope(assetFilterBody(request), allowedAssetIds), generatedSearchRequestId())
                    .stream().filter(hit -> allowedAssetIds.contains(hit.id())).toList();
                batches.add(vector.isEmpty() ? lexical : mergeHits(lexical, vector, request.limit()));
            }
            return List.copyOf(batches);
        }
    }

    private Map<String,Object> withAssetScope(Map<String,Object> query, java.util.Collection<String> allowedAssetIds) {
        return Map.of("bool", Map.of("must", List.of(query), "filter", List.of(Map.of("bool", Map.of(
            "should", List.of(Map.of("terms", Map.of(FIELD_ID, allowedAssetIds)),
                Map.of("terms", Map.of(FIELD_RESULT_ID, allowedAssetIds))), "minimum_should_match", 1)))));
    }

    public void indexTemplates(List<LuceneMcpSearchService.TemplateDoc> docs) {
        rebuild(TEMPLATE_INDEX, safeTemplateDocs(docs).stream().map(this::templateSource).toList());
    }

    public void upsertTemplates(List<LuceneMcpSearchService.TemplateDoc> docs) {
        upsert(TEMPLATE_INDEX, safeTemplateDocs(docs).stream().map(this::templateSource).toList());
    }

    public List<LuceneMcpSearchService.SearchHit> searchTemplates(LuceneMcpSearchService.TemplateSearchRequest request) {
        return search(TEMPLATE_INDEX, templateQueryBody(request), request.limit(), request.intentText(), templateFilterBody(request),
            generatedSearchRequestId());
    }

    public void indexDatabaseQueryTemplates(List<LuceneMcpSearchService.TemplateDoc> docs) {
        rebuildDatabaseQueryTemplates(docs);
    }

    public void upsertDatabaseQueryTemplates(List<LuceneMcpSearchService.TemplateDoc> docs) {
        upsertDatabaseQueryCapabilityTemplates(docs);
    }

    public List<LuceneMcpSearchService.SearchHit> searchDatabaseQueryTemplates(LuceneMcpSearchService.TemplateSearchRequest request) {
        return searchDatabaseQueryCapabilities(request);
    }

    public void indexApiServiceTemplates(List<LuceneMcpSearchService.TemplateDoc> docs) {
        rebuild(API_SERVICE_TEMPLATE_INDEX, safeTemplateDocs(docs).stream().map(this::templateSource).toList());
    }

    public void upsertApiServiceTemplates(List<LuceneMcpSearchService.TemplateDoc> docs) {
        upsert(API_SERVICE_TEMPLATE_INDEX, safeTemplateDocs(docs).stream().map(this::templateSource).toList());
    }

    public List<LuceneMcpSearchService.SearchHit> searchApiServiceTemplates(LuceneMcpSearchService.TemplateSearchRequest request) {
        return search(API_SERVICE_TEMPLATE_INDEX, templateQueryBody(request), request.limit(), request.intentText(),
            templateFilterBody(request), generatedSearchRequestId());
    }

    public void indexAssets(List<LuceneMcpSearchService.AssetDoc> docs) {
        Map<String, List<LuceneMcpSearchService.AssetDoc>> docsByAssetType = safeAssetDocs(docs).stream()
            .filter(doc -> normalizeAssetType(doc.assetType()) != null)
            .collect(Collectors.groupingBy(
                doc -> normalizeAssetType(doc.assetType()),
                LinkedHashMap::new,
                Collectors.toList()
            ));
        for (Map.Entry<String, List<LuceneMcpSearchService.AssetDoc>> entry : docsByAssetType.entrySet()) {
            rebuild(assetIndexName(entry.getKey()), entry.getValue().stream().map(this::assetSource).toList());
        }
    }

    public void indexAssets(String assetType, List<LuceneMcpSearchService.AssetDoc> docs) {
        String normalizedAssetType = normalizeAssetType(assetType);
        if (normalizedAssetType == null) {
            log.warn("MCP OpenSearch typed asset index rebuild skipped because assetType is blank");
            return;
        }
        rebuild(assetIndexName(normalizedAssetType), safeAssetDocs(docs).stream()
            .filter(doc -> normalizedAssetType.equals(normalizeAssetType(doc.assetType())))
            .map(this::assetSource)
            .toList());
    }

    public void upsertAssets(List<LuceneMcpSearchService.AssetDoc> docs) {
        Map<String, List<LuceneMcpSearchService.AssetDoc>> docsByAssetType = safeAssetDocs(docs).stream()
            .filter(doc -> normalizeAssetType(doc.assetType()) != null)
            .collect(Collectors.groupingBy(
                doc -> normalizeAssetType(doc.assetType()),
                LinkedHashMap::new,
                Collectors.toList()
            ));
        for (Map.Entry<String, List<LuceneMcpSearchService.AssetDoc>> entry : docsByAssetType.entrySet()) {
            upsert(assetIndexName(entry.getKey()), entry.getValue().stream().map(this::assetSource).toList());
        }
    }

    public void upsertAssets(String assetType, List<LuceneMcpSearchService.AssetDoc> docs) {
        String normalizedAssetType = normalizeAssetType(assetType);
        if (normalizedAssetType == null) {
            log.warn("MCP OpenSearch typed asset upsert skipped because assetType is blank");
            return;
        }
        upsert(assetIndexName(normalizedAssetType), safeAssetDocs(docs).stream()
            .filter(doc -> normalizedAssetType.equals(normalizeAssetType(doc.assetType())))
            .map(this::assetSource)
            .toList());
    }

    public List<LuceneMcpSearchService.SearchHit> searchAssets(LuceneMcpSearchService.AssetSearchRequest request) {
        LuceneMcpSearchService.AssetSearchRequest effectiveRequest = effectiveAssetSearchRequest(request);
        String assetType = normalizeAssetType(effectiveRequest.assetType());
        String searchRequestId = firstText(effectiveRequest.searchRequestId(), generatedSearchRequestId());
        if (assetType != null) {
            return search(assetIndexName(assetType), assetQueryBody(effectiveRequest), effectiveRequest.limit(),
                effectiveRequest.queryText(), assetFilterBody(effectiveRequest), searchRequestId);
        }
        List<LuceneMcpSearchService.SearchHit> hits = new ArrayList<>();
        int limit = effectiveRequest.limit();
        Map<String, Object> query = assetQueryBody(effectiveRequest);
        Map<String, Object> vectorFilter = assetFilterBody(effectiveRequest);
        for (String knownAssetType : KNOWN_ASSET_TYPES) {
            hits.addAll(search(assetIndexName(knownAssetType), query, limit, effectiveRequest.queryText(), vectorFilter,
                searchRequestId));
        }
        return hits.stream()
            .sorted(Comparator.comparingDouble(LuceneMcpSearchService.SearchHit::score).reversed())
            .limit(Math.max(1, Math.min(maxResults(), limit)))
            .toList();
    }

    public boolean logicalIndexExists(String indexName) {
        if (!enabled() || indexName == null || indexName.isBlank()) {
            return false;
        }
        try {
            return physicalIndexExists(openSearchIndexName(indexName));
        } catch (Exception ex) {
            if (ex instanceof QueryOptimizationException diagnosed) throw diagnosed;
            log.warn("MCP OpenSearch index existence check failed index={} error={}", indexName, ex.getMessage());
            return false;
        }
    }

    @PreDestroy
    public void close() {
        RestClient current = restClient;
        if (current == null) {
            return;
        }
        try {
            current.close();
        } catch (IOException ex) {
            log.warn("Failed to close MCP OpenSearch client url={} error={}", baseUrl(), ex.getMessage());
        }
    }

    private synchronized void rebuild(String indexName, List<Map<String, Object>> docs) {
        String index = openSearchIndexName(indexName);
        long started = System.currentTimeMillis();
        int count = docs == null ? 0 : docs.size();
        log.info("MCP OpenSearch index rebuild start index={} docs={} vectorEnabled={}",
            index, count, embeddingClient.configured());
        ensureIndex(index);
        request("POST", "/" + index + "/_delete_by_query?conflicts=proceed&refresh=true",
            Map.of("query", Map.of("match_all", Map.of())), true);
        int written = bulk(index, docs);
        log.info("MCP OpenSearch index rebuild finished index={} docs={} written={} durationMs={}",
            index, count, written, System.currentTimeMillis() - started);
    }

    private synchronized void upsert(String indexName, List<Map<String, Object>> docs) {
        String index = openSearchIndexName(indexName);
        long started = System.currentTimeMillis();
        int count = docs == null ? 0 : docs.size();
        log.info("MCP OpenSearch index upsert start index={} docs={} vectorEnabled={}",
            index, count, embeddingClient.configured());
        ensureIndex(index);
        int written = bulk(index, docs);
        log.info("MCP OpenSearch index upsert finished index={} docs={} written={} durationMs={}",
            index, count, written, System.currentTimeMillis() - started);
    }

    private int bulk(String index, List<Map<String, Object>> docs) {
        if (docs == null || docs.isEmpty()) {
            return 0;
        }
        if(docs.stream().anyMatch(doc->doc.containsKey("metadataEvidence")))
            request("PUT","/"+index+"/_mapping",Map.of("properties",Map.of(
                "metadataEvidence",Map.of("type","object","enabled",false),
                "metadataTableRef",Map.of("type","keyword"),"metadataVersion",Map.of("type","keyword"))),false);
        BulkBuffer bulkBuffer = new BulkBuffer(index);
        var config = embeddingConfig();
        boolean vectorEnabled = embeddingClient.configured(config);
        boolean vectorWritable = vectorEnabled && vectorSearchAvailable(index, config);
        if (!vectorEnabled) {
            log.info("MCP OpenSearch vector indexing skipped index={} reason=embedding-disabled", index);
        } else if (!vectorWritable) {
            log.info("MCP OpenSearch vector indexing skipped index={} reason=index-vector-unavailable", index);
        }
        int written = 0;
        int vectorized = 0;
        int processed = 0;
        int total = docs.size();
        List<Map<String, Object>> batch = new ArrayList<>(BULK_BATCH_SIZE);
        for (Map<String, Object> source : docs) {
            processed++;
            String id = String.valueOf(source.getOrDefault(FIELD_ID, ""));
            if (id.isBlank()) {
                continue;
            }
            batch.add(new LinkedHashMap<>(source));
            if (batch.size() >= BULK_BATCH_SIZE) {
                int[] counts = appendBatch(bulkBuffer, batch, vectorWritable, config);
                written += counts[0];
                vectorized += counts[1];
                bulkBuffer.flush();
                if (vectorEnabled) {
                    log.info("MCP OpenSearch bulk progress index={} processed={}/{} written={} vectorized={} vectorWritable={}",
                        index, processed, total, written, vectorized, vectorWritable);
                } else {
                    log.info("MCP OpenSearch bulk progress index={} processed={}/{} written={}",
                        index, processed, total, written);
                }
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            int[] counts = appendBatch(bulkBuffer, batch, vectorWritable, config);
            written += counts[0];
            vectorized += counts[1];
        }
        bulkBuffer.flush();
        if (vectorEnabled) {
            log.info("MCP OpenSearch bulk vector status index={} vectorWritable={} vectorized={} docs={}",
                index, vectorWritable, vectorized, written);
        }
        return written;
    }

    private int[] appendBatch(BulkBuffer bulkBuffer, List<Map<String, Object>> sources, boolean vectorWritable,
                              LuceneSearchProperties.OpenSearch.Embedding config) {
        int vectorized = 0;
        if (vectorWritable) {
            List<List<Float>> vectors = embeddingClient.embedAll(sources.stream().map(this::embeddingInput).toList(), config);
            for (int i = 0; i < Math.min(sources.size(), vectors.size()); i++) {
                List<Float> vector = vectors.get(i);
                if (!vector.isEmpty()) {
                    sources.get(i).put(vectorField(config), vector);
                    vectorized++;
                }
            }
        }
        int written = 0;
        for (Map<String, Object> source : sources) {
            String id = String.valueOf(source.getOrDefault(FIELD_ID, ""));
            if (id.isBlank()) {
                continue;
            }
            bulkBuffer.append(id, source);
            written++;
        }
        return new int[] {written, vectorized};
    }

    private void flushBulk(String index, StringBuilder body) {
        if (body == null || body.length() == 0) {
            return;
        }
        JsonNode response = requestRaw("POST", "/_bulk?refresh=true", body.toString(), false, "application/x-ndjson");
        body.setLength(0);
        if (response != null && response.path("errors").asBoolean(false)) {
            JsonNode items = response.path("items");
            throw new IllegalStateException("MCP OpenSearch bulk contains failed items index=" + index
                + " firstError=" + firstBulkError(items));
        }
    }

    private JsonNode firstBulkError(JsonNode items) {
        if (items != null && items.isArray()) {
            for (JsonNode item : items) {
                JsonNode result = item.path("index");
                if (result.path("error").isObject()) {
                    return result.path("error");
                }
            }
        }
        return items;
    }

    private final class BulkBuffer {
        private final String index;
        private final StringBuilder body = new StringBuilder();
        private int payloadBytes;
        private int documents;

        private BulkBuffer(String index) {
            this.index = index;
        }

        private void append(String id, Map<String, Object> source) {
            String operation = json(Map.of("index", Map.of("_index", index, "_id", id))) + '\n'
                + json(source) + '\n';
            int operationBytes = operation.getBytes(StandardCharsets.UTF_8).length;
            int maxBytes = Math.max(1, openSearchConfig().getBulkMaxBytes());
            if (documents > 0 && (long) payloadBytes + operationBytes > maxBytes) {
                flush();
            }
            if (operationBytes > maxBytes) {
                log.warn("MCP OpenSearch single bulk operation exceeds byte budget index={} id={} bytes={} maxBytes={}",
                    index, id, operationBytes, maxBytes);
            }
            body.append(operation);
            payloadBytes += operationBytes;
            documents++;
        }

        private void flush() {
            if (body.length() == 0) {
                return;
            }
            int sentBytes = payloadBytes;
            int sentDocuments = documents;
            flushBulk(index, body);
            payloadBytes = 0;
            documents = 0;
            log.debug("MCP OpenSearch bulk batch completed index={} documents={} payloadBytes={}",
                index, sentDocuments, sentBytes);
        }
    }

    private List<LuceneMcpSearchService.SearchHit> search(String indexName, Map<String, Object> query, int limit,
                                                          String semanticText, Map<String, Object> vectorFilter,
                                                          String searchRequestId) {
        try (var budgetScope = queryOptimizer.openScope()) {
            String index = openSearchIndexName(indexName);
            if (!physicalIndexExists(index)) {
                return List.of();
            }
            int resultLimit = Math.max(1, Math.min(maxResults(), limit));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("size", resultLimit);
            body.put("query", query == null ? Map.of("match_all", Map.of()) : query);
            body.put("_source", sourceWithoutVectors());
            long startedAt = System.nanoTime();
            JsonNode lexicalRoot;
            try {
                lexicalRoot = lexicalSearchBulkhead.execute(
                    () -> searchRequest("POST", "/" + index + "/_search", body));
            } catch (OpenSearchSearchBulkhead.SearchRejectedException ex) {
                log.warn("MCP OpenSearch search busy searchRequestId={} phase={} index={} waiting={} reason={}",
                    searchRequestId, ex.bulkhead(), index, lexicalSearchBulkhead.waitingCount(), ex.getMessage());
                return List.of();
            }
            debugSearch(searchRequestId, "lexical", index, body, lexicalRoot, elapsedMs(startedAt));
            List<LuceneMcpSearchService.SearchHit> lexicalHits = parseHits(lexicalRoot, "opensearch_bm25");
            List<LuceneMcpSearchService.SearchHit> vectorHits = searchVector(index, semanticText, resultLimit, vectorFilter,
                searchRequestId);
            return vectorHits.isEmpty() ? lexicalHits : mergeHits(lexicalHits, vectorHits, resultLimit);

        }
    }

    private List<LuceneMcpSearchService.SearchHit> searchVector(String index, String semanticText, int limit,
                                                                Map<String, Object> vectorFilter,
                                                                String searchRequestId) {
        String text = queryOptimizer.semanticText(normalizeText(semanticText));
        var config = embeddingConfig();
        if (!embeddingClient.enabled(config) || text == null || !vectorSearchAvailable(index, config)) {
            return List.of();
        }
        try {
            return vectorSearchBulkhead.execute(() -> {
                List<Float> vector = queryOptimizer.withinBudget(() -> embeddingClient.embed(text, config));
                if (vector.isEmpty()) {
                    return List.of();
                }
                int vectorLimit = Math.max(limit, Math.max(1, config.getVectorCandidateLimit()));
                Map<String, Object> knnOptions = new LinkedHashMap<>();
                knnOptions.put("vector", vector);
                knnOptions.put("k", vectorLimit);
                if (vectorFilter != null && !vectorFilter.containsKey("match_all")) {
                    knnOptions.put("filter", vectorFilter);
                }
                Map<String, Object> body = Map.of(
                    "size", vectorLimit,
                    "_source", sourceWithoutVectors(),
                    "query", Map.of("knn", Map.of(vectorField(config), knnOptions))
                );
                long startedAt = System.nanoTime();
                JsonNode vectorRoot = searchRequest("POST", "/" + index + "/_search", body);
                debugSearch(searchRequestId, "vector", index, body, vectorRoot, elapsedMs(startedAt));
                return parseHits(vectorRoot, "opensearch_vector");
            });
        } catch (OpenSearchSearchBulkhead.SearchRejectedException ex) {
            log.info("MCP OpenSearch vector search degraded to BM25 searchRequestId={} index={} waiting={} reason={}",
                searchRequestId, index, vectorSearchBulkhead.waitingCount(), ex.getMessage());
            return List.of();
        } catch (Exception ex) {
            if (ex instanceof QueryOptimizationException diagnosed) throw diagnosed;
            log.warn("MCP OpenSearch vector search failed searchRequestId={} index={} error={}",
                searchRequestId, index, ex.getMessage());
            return List.of();
        }
    }

    private void debugSearch(String searchRequestId, String phase, String index, Map<String, Object> body,
                             JsonNode response, long durationMs) {
        var invocation = com.chatchat.mcpserver.mcp.McpInvocationContext.current();
        log.info("MCP_SEARCH_RECEIPT requestId={} traceId={} searchRequestId={} phase={} index={} durationMs={} status=SUCCEEDED",
            invocation == null ? null : invocation.requestId(), invocation == null ? null : invocation.traceId(),
            searchRequestId, phase, index, durationMs);
        if (!searchDebugEnabled() && !log.isDebugEnabled()) {
            return;
        }
        log.info("MCP OpenSearch search debug searchRequestId={} phase={} index={} durationMs={} dsl={}",
            searchRequestId, phase, index, durationMs, safeJson(body));
        JsonNode hits = response == null ? null : response.path("hits");
        String total = hits == null || hits.isMissingNode() ? "unknown" : hits.path("total").toString();
        log.info("MCP OpenSearch search debug searchRequestId={} phase={} index={} durationMs={} hitsTotal={} hitsSample={}",
            searchRequestId, phase, index, durationMs, total, hitsSample(hits));
    }

    private boolean searchDebugEnabled() {
        return openSearchConfig().isDebugSearch();
    }

    private String hitsSample(JsonNode hits) {
        if (hits == null || hits.isMissingNode()) {
            return "[]";
        }
        JsonNode nodes = hits.path("hits");
        if (!nodes.isArray()) {
            return "[]";
        }
        List<Map<String, Object>> sample = new ArrayList<>();
        int count = 0;
        for (JsonNode hitNode : nodes) {
            if (count++ >= 3) {
                break;
            }
            JsonNode source = hitNode.path("_source");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("_id", text(hitNode, "_id"));
            item.put("_index", text(hitNode, "_index"));
            item.put("_score", hitNode.path("_score").asDouble(0.0D));
            item.put("source", text(source, "source"));
            item.put("id", text(source, FIELD_ID));
            item.put("resultId", text(source, FIELD_RESULT_ID));
            item.put("assetType", text(source, FIELD_ASSET_TYPE));
            item.put("env", text(source, FIELD_ENV));
            item.put("dbType", text(source, FIELD_DB_TYPE));
            item.put("database", text(source, FIELD_DATABASE));
            item.put("table", text(source, FIELD_TABLE));
            item.put("tableComment", text(source, FIELD_TABLE_COMMENT));
            sample.add(compactMap(item));
        }
        return safeJson(sample);
    }

    private List<LuceneMcpSearchService.SearchHit> parseHits(JsonNode root, String scoreReason) {
        JsonNode nodes = root.path("hits").path("hits");
        if (!nodes.isArray()) {
            return List.of();
        }
        List<LuceneMcpSearchService.SearchHit> hits = new ArrayList<>();
        for (JsonNode hitNode : nodes) {
            JsonNode source = hitNode.path("_source");
            String sourceName = text(source, "source");
            float score = (float) hitNode.path("_score").asDouble(0.0D);
            hits.add(new LuceneMcpSearchService.SearchHit(
                firstText(text(source, FIELD_RESULT_ID), text(source, FIELD_ID)),
                text(source, FIELD_KIND),
                score,
                sourceName == null || sourceName.isBlank()
                    ? List.of(scoreReason + ":" + round(score))
                    : List.of(scoreReason + ":" + round(score), "source:" + sourceName),
                text(source, FIELD_ID),
                sourceName,
                text(source, FIELD_RESULT_ID),
                text(source, FIELD_DATABASE),
                text(source, FIELD_TABLE),
                text(source, FIELD_FULL_PATH),
                text(source, FIELD_TABLE_COMMENT),
                text(source, FIELD_DATABASE_COMMENT),
                text(source, FIELD_ASSET_TYPE),
                text(source, FIELD_NAME),
                text(source, FIELD_DESCRIPTION),
                text(source, FIELD_CATEGORY),
                text(source, FIELD_DB_TYPE),
                text(source, FIELD_RISK_LEVEL)
            ));
        }
        return hits;
    }

    private List<LuceneMcpSearchService.SearchHit> mergeHits(List<LuceneMcpSearchService.SearchHit> lexicalHits,
                                                             List<LuceneMcpSearchService.SearchHit> vectorHits,
                                                             int limit) {
        Map<String, MergedSearchHit> merged = new LinkedHashMap<>();
        float maxBm25 = maxScore(lexicalHits);
        float maxVector = maxScore(vectorHits);
        LuceneSearchProperties.OpenSearch.Embedding config = embeddingConfig();
        for (LuceneMcpSearchService.SearchHit hit : lexicalHits) {
            MergedSearchHit mergedHit = merged.computeIfAbsent(mergeKey(hit), ignored -> new MergedSearchHit(hit));
            mergedHit.bm25 = maxBm25 <= 0 ? 0.0F : hit.score() / maxBm25;
            mergedHit.reasons.addAll(hit.reasons());
        }
        for (LuceneMcpSearchService.SearchHit hit : vectorHits) {
            MergedSearchHit mergedHit = merged.computeIfAbsent(mergeKey(hit), ignored -> new MergedSearchHit(hit));
            mergedHit.vector = maxVector <= 0 ? 0.0F : hit.score() / maxVector;
            mergedHit.reasons.addAll(hit.reasons());
        }
        return merged.values().stream()
            .map(hit -> hit.toSearchHit(config.getBm25Weight(), config.getVectorWeight()))
            .sorted(Comparator.comparingDouble(LuceneMcpSearchService.SearchHit::score).reversed())
            .limit(limit)
            .toList();
    }

    private void ensureIndex(String index) {
        var config = embeddingConfig();
        if (physicalIndexExists(index)) {
            if (embeddingClient.configured(config)) {
                vectorSearchAvailable(index, config);
            }
            return;
        }
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("index.max_ngram_diff", 13);
        settings.put("analysis", analysisSettings());
        if (embeddingClient.configured(config)) {
            settings.put("index.knn", true);
        }
        Map<String, Object> mappings = new LinkedHashMap<>(Map.ofEntries(
            Map.entry(FIELD_ID, Map.of("type", "keyword")),
            Map.entry(FIELD_KIND, Map.of("type", "keyword")),
            Map.entry(FIELD_ASSET_TYPE, Map.of("type", "keyword")),
            Map.entry(FIELD_ENV, Map.of("type", "keyword")),
            Map.entry(FIELD_DB_TYPE, Map.of("type", "keyword")),
            Map.entry(FIELD_LABEL, Map.of("type", "keyword")),
            Map.entry(FIELD_RESULT_ID, Map.of("type", "keyword")),
            Map.entry(FIELD_DATABASE, Map.of("type", "keyword")),
            Map.entry(FIELD_TABLE, Map.of("type", "keyword")),
            Map.entry(FIELD_FULL_PATH, Map.of("type", "keyword")),
            Map.entry(FIELD_RISK_LEVEL, Map.of("type", "keyword")),
            Map.entry(FIELD_NAME, chineseTextMapping(false)),
            Map.entry(FIELD_DESCRIPTION, chineseTextMapping(false)),
            Map.entry(FIELD_CATEGORY, chineseTextMapping(false)),
            Map.entry(FIELD_TABLE_COMMENT, chineseTextMapping(false)),
            Map.entry(FIELD_DATABASE_COMMENT, chineseTextMapping(false)),
            Map.entry(FIELD_NAME_TEXT, textMapping()),
            Map.entry(FIELD_INTENT_TEXT, textMapping()),
            Map.entry(FIELD_KEYWORD_ALIASES, aliasTextMapping()),
            Map.entry(FIELD_TEXT, textMapping()),
            Map.entry("source", Map.of("type", "keyword"))
        ));
        if (embeddingClient.configured(config)) {
            mappings.put(vectorField(config), Map.of(
                "type", "knn_vector",
                "dimension", Math.max(1, config.getDimension())
            ));
        }
        try {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("properties", mappings);
            if (embeddingClient.configured(config)) schema.put("_meta", Map.of(EmbeddingSpace.MAPPING_KEY,
                EmbeddingSpace.identity(config.getEndpoint(), config.getModel(), config.getDimension())));
            request("PUT", "/" + index, Map.of("settings", settings, "mappings", schema), false);
            log.info("MCP OpenSearch index created index={} vectorEnabled={} vectorField={} dimension={}",
                index, embeddingClient.configured(config), vectorField(config), config.getDimension());
        } catch (Exception ex) {
            if (ex instanceof QueryOptimizationException diagnosed) throw diagnosed;
            if (!embeddingClient.configured(config)) {
                throw ex;
            }
            log.warn("MCP OpenSearch KNN index creation failed index={} error={}. Falling back to lexical index.",
                index, ex.getMessage());
            settings.remove("index.knn");
            mappings.remove(vectorField(config));
            request("PUT", "/" + index, Map.of("settings", settings, "mappings", Map.of("properties", mappings)), false);
            log.info("MCP OpenSearch index created index={} vectorEnabled=false", index);
        }
    }

    private Map<String, Object> assetQueryBody(LuceneMcpSearchService.AssetSearchRequest request) {
        LuceneMcpSearchService.AssetSearchRequest effectiveRequest = effectiveAssetSearchRequest(request);
        List<Object> must = new ArrayList<>();
        addExactFilter(must, FIELD_ASSET_TYPE, effectiveRequest.assetType());
        addExactFilter(must, FIELD_ENV, effectiveRequest.env());
        addExactFilter(must, FIELD_DB_TYPE, effectiveRequest.dbType());
        for (String label : effectiveRequest.labels()) {
            addExactFilter(must, FIELD_LABEL, label);
        }
        String queryText = normalizeText(effectiveRequest.queryText());
        if (queryText != null) {
            String exact = normalizeExact(queryText);
            List<Object> should = new ArrayList<>();
            should.add(Map.of("multi_match", Map.of(
                "query", queryText,
                "fields", List.of(
                    FIELD_NAME_TEXT + "^2.4",
                    FIELD_NAME_TEXT + ".ngram^1.6",
                    FIELD_NAME_TEXT + ".pinyin^1.8",
                    FIELD_KEYWORD_ALIASES + "^1.7",
                    FIELD_TEXT,
                    FIELD_TEXT + ".ngram^1.1",
                    FIELD_TEXT + ".pinyin^1.2",
                    FIELD_TABLE + "^3.0",
                    FIELD_FULL_PATH + "^4.0"
                ),
                "operator", "or"
            )));
            should.add(Map.of("term", Map.of(FIELD_ID, Map.of("value", exact, "boost", 3.0))));
            should.add(Map.of("term", Map.of(FIELD_RESULT_ID, Map.of("value", exact, "boost", 3.0))));
            should.add(Map.of("term", Map.of(FIELD_FULL_PATH, Map.of("value", exact, "boost", 4.0))));
            should.add(Map.of("term", Map.of(FIELD_TABLE, Map.of("value", exact, "boost", 3.0))));
            must.add(Map.of("bool", Map.of("should", should, "minimum_should_match", 1)));
        }
        return must.isEmpty() ? Map.of("match_all", Map.of()) : Map.of("bool", Map.of("must", must));
    }

    private Map<String, Object> assetFilterBody(LuceneMcpSearchService.AssetSearchRequest request) {
        LuceneMcpSearchService.AssetSearchRequest effectiveRequest = effectiveAssetSearchRequest(request);
        List<Object> filter = new ArrayList<>();
        addExactFilter(filter, FIELD_ASSET_TYPE, effectiveRequest.assetType());
        addExactFilter(filter, FIELD_ENV, effectiveRequest.env());
        addExactFilter(filter, FIELD_DB_TYPE, effectiveRequest.dbType());
        for (String label : effectiveRequest.labels()) {
            addExactFilter(filter, FIELD_LABEL, label);
        }
        return filter.isEmpty() ? Map.of("match_all", Map.of()) : Map.of("bool", Map.of("filter", filter));
    }

    private Map<String, Object> templateQueryBody(LuceneMcpSearchService.TemplateSearchRequest request) {
        List<Object> must = new ArrayList<>();
        addExactFilter(must, FIELD_ASSET_TYPE, request.assetType());
        if (request.dbType() != null && !request.dbType().isBlank()) {
            must.add(Map.of("bool", Map.of(
                "should", List.of(
                    Map.of("term", Map.of(FIELD_DB_TYPE, normalizeExact(request.dbType()))),
                    Map.of("term", Map.of(FIELD_DB_TYPE, "generic"))
                ),
                "minimum_should_match", 1
            )));
        }
        addExactFilter(must, FIELD_CATEGORY, request.category());
        String queryText = boundedTemplateQueryText(request.intentText());
        if (queryText != null) {
            List<String> fields = new ArrayList<>(List.of(
                "toolName^5.0",
                FIELD_NAME + "^5.0",
                "toolDescription^4.5",
                "implementationSteps^4.0",
                "businessScope^3.5",
                "stepNames^4.0",
                "stepDescriptions^4.0",
                "indexTags^4.5",
                "domain^2.5",
                FIELD_KEYWORD_ALIASES + "^2.0",
                FIELD_INTENT_TEXT + "^2.4",
                FIELD_INTENT_TEXT + ".ngram^1.5",
                FIELD_TEXT,
                FIELD_TEXT + ".ngram^1.1"
            ));
            // The pinyin analyzer expands Chinese text aggressively. Applying it to a long,
            // mixed-language planner intent can exceed OpenSearch's maxClauseCount. Pinyin
            // fields are useful only when the user actually supplied a compact pinyin query.
            if (isCompactPinyinQuery(queryText)) {
                fields.add(FIELD_INTENT_TEXT + ".pinyin^1.6");
                fields.add(FIELD_TEXT + ".pinyin^1.2");
            }
            must.add(Map.of("multi_match", Map.of(
                "query", queryText,
                "fields", fields,
                "operator", "or"
            )));
        }
        return must.isEmpty() ? Map.of("match_all", Map.of()) : Map.of("bool", Map.of("must", must));
    }

    private String boundedTemplateQueryText(String value) {
        return normalizeText(value);
    }

    private boolean isCompactPinyinQuery(String value) {
        return value != null
            && value.length() <= 96
            && value.matches("[A-Za-z0-9_\\-\\s]+");
    }

    private Map<String, Object> templateFilterBody(LuceneMcpSearchService.TemplateSearchRequest request) {
        List<Object> filter = new ArrayList<>();
        addExactFilter(filter, FIELD_ASSET_TYPE, request.assetType());
        if (request.dbType() != null && !request.dbType().isBlank()) {
            filter.add(Map.of("bool", Map.of(
                "should", List.of(
                    Map.of("term", Map.of(FIELD_DB_TYPE, normalizeExact(request.dbType()))),
                    Map.of("term", Map.of(FIELD_DB_TYPE, "generic"))
                ),
                "minimum_should_match", 1
            )));
        }
        addExactFilter(filter, FIELD_CATEGORY, request.category());
        return filter.isEmpty() ? Map.of("match_all", Map.of()) : Map.of("bool", Map.of("filter", filter));
    }

    private void addExactFilter(List<Object> filters, String field, String value) {
        if (FIELD_ENV.equals(field)) {
            List<String> variants = exactFilterVariants(value, true);
            if (variants.isEmpty()) {
                return;
            }
            if (variants.size() == 1) {
                filters.add(Map.of("term", Map.of(field, variants.get(0))));
                return;
            }
            filters.add(Map.of("bool", Map.of(
                "should", variants.stream()
                    .map(item -> Map.of("term", Map.of(field, item)))
                    .toList(),
                "minimum_should_match", 1
            )));
            return;
        }
        String normalized = normalizeExact(value);
        if (normalized != null) {
            filters.add(Map.of("term", Map.of(field, normalized)));
        }
    }

    private List<String> exactFilterVariants(String value, boolean includeUppercase) {
        String text = value == null || value.isBlank() ? null : value.trim();
        if (text == null) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        addVariant(values, text);
        addVariant(values, normalizeExact(text));
        if (includeUppercase) {
            addVariant(values, text.toUpperCase(Locale.ROOT));
        }
        return values;
    }

    private void addVariant(List<String> values, String value) {
        if (value == null || value.isBlank() || values.contains(value)) {
            return;
        }
        values.add(value);
    }

    private Map<String, Object> assetSource(LuceneMcpSearchService.AssetDoc doc) {
        Map<String, Object> source = baseSource("asset", doc.id());
        put(source, FIELD_ASSET_TYPE, doc.assetType());
        put(source, FIELD_ENV, doc.env());
        put(source, FIELD_DB_TYPE, doc.dbType());
        put(source, FIELD_RESULT_ID, doc.resultId());
        put(source, FIELD_DATABASE, doc.databaseName());
        put(source, FIELD_TABLE, doc.tableName());
        put(source, FIELD_FULL_PATH, doc.fullPath());
        put(source, FIELD_NAME, firstText(doc.displayName(), doc.name(), doc.toolName()));
        put(source, FIELD_DESCRIPTION, firstText(doc.extraText(), doc.fullPath(), doc.databaseComment(), doc.tableComment()));
        put(source, FIELD_TABLE_COMMENT, doc.tableComment());
        put(source, FIELD_DATABASE_COMMENT, doc.databaseComment());
        put(source, FIELD_NAME_TEXT, join(doc.name(), doc.displayName(), doc.toolName(), doc.databaseName(), doc.tableName(),
            doc.fullPath(), doc.extraText(), doc.tableComment(), doc.databaseComment()));
        put(source, FIELD_TEXT, join(doc.name(), doc.displayName(), doc.toolName(), doc.databaseName(), doc.tableName(),
            doc.fullPath(), doc.extraText(), doc.tableComment(), doc.databaseComment(), doc.semanticProfileText(),
            String.join(" ", doc.labels())));
        List<String> keywordAliases = SearchKeywordAliasGenerator.aliases(
            doc.name(), doc.displayName(), doc.toolName(), doc.databaseName(), doc.tableName());
        if (!keywordAliases.isEmpty()) source.put(FIELD_KEYWORD_ALIASES, keywordAliases);
        put(source, "source", doc.source());
        if (!doc.metadataEvidence().isEmpty()) {
            source.put("metadataEvidence",doc.metadataEvidence());
            source.put("metadataTableRef",doc.metadataEvidence().get("tableRef"));
            source.put("metadataVersion",doc.metadataEvidence().get("snapshotId"));
            source.put(FIELD_TEXT, metadataSearchText(Objects.toString(source.get(FIELD_TEXT), ""), doc.metadataEvidence()));
        }
        for (String label : doc.labels()) {
            append(source, FIELD_LABEL, normalizeExact(label));
        }
        return source;
    }

    // text.pinyin can emit a single term for one input value. Bound each value,
    // rather than serializing the full schema into one potentially immense term.
    // Arrays are indexed as multiple values of the existing text field; the full
    // versioned structure remains untouched in metadataEvidence (_source only).
    static List<String> metadataSearchText(String base, Map<String, Object> evidence) {
        var values = new ArrayList<String>();
        values.add(base);
        if (evidence.get("columns") instanceof List<?> columns) {
            for (Object column : columns) if (column instanceof Map<?, ?> fields) {
                for (String key : List.of("name", "comment", "dataType", "columnType")) {
                    if (fields.get(key) instanceof String text && !text.isBlank()) values.add(text);
                }
            }
        }
        var chunks = new ArrayList<String>();
        for (String value : values) {
            for (int start = 0; start < value.length();) {
                int end = value.offsetByCodePoints(start, Math.min(1024, value.codePointCount(start, value.length())));
                chunks.add(value.substring(start, end)); start = end;
            }
        }
        return chunks;
    }

    /** No datasource discovery, JDBC access, or new embedding is performed by this read. */
    public List<Map<String,Object>> searchMetadataEvidence(String asset,List<String> tableRefs,String query,String exactTable) {
        if(tableRefs.isEmpty())return List.of();
        String index=openSearchIndexName(assetIndexName("sql_datasource"));
        var filters=new ArrayList<Object>();
        filters.add(Map.of("term",Map.of(FIELD_RESULT_ID,asset)));
        filters.add(Map.of("term",Map.of("source","metadata_table")));
        filters.add(Map.of("terms",Map.of("metadataTableRef",tableRefs)));
        if(exactTable!=null)filters.add(Map.of("term",Map.of(FIELD_TABLE,exactTable)));
        var request=new LuceneMcpSearchService.AssetSearchRequest("sql_datasource",query,null,null,List.of(),100);
        var body=new LinkedHashMap<String,Object>();
        body.put("query",Map.of("bool",Map.of("filter",filters,"must",List.of(assetQueryBody(request)))));
        body.put("size",Math.min(10000,tableRefs.size()));body.put("track_total_hits",true);
        body.put("_source",List.of("metadataEvidence","metadataTableRef","metadataVersion"));
        var response=request("POST","/"+index+"/_search",body,false);
        var result=new ArrayList<Map<String,Object>>();
        for(var hit:response.path("hits").path("hits")){
            var payload=hit.path("_source").path("metadataEvidence");
            if(!payload.isObject())continue;
            Map<String,Object> row=objectMapper.convertValue(payload,new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String,Object>>(){});
            row.put("searchScore",hit.path("_score").asDouble());row.put("searchIndex",index);row.put("evidenceSource","OPENSEARCH");result.add(row);
        }
        return result;
    }

    private Map<String, Object> templateSource(LuceneMcpSearchService.TemplateDoc doc) {
        Map<String, Object> source = baseSource("template", doc.id());
        put(source, FIELD_ASSET_TYPE, doc.assetType());
        put(source, FIELD_DB_TYPE, doc.dbType());
        put(source, FIELD_RISK_LEVEL, doc.riskLevel());
        put(source, FIELD_NAME, doc.name());
        put(source, FIELD_DESCRIPTION, doc.description());
        put(source, FIELD_CATEGORY, doc.category());
        put(source, "toolName", doc.toolName());
        put(source, "toolDescription", doc.toolDescription());
        put(source, "implementationSteps", doc.implementationSteps());
        put(source, "domain", doc.domain());
        put(source, "businessScope", doc.businessScope());
        if (!doc.indexTags().isEmpty()) source.put("indexTags", doc.indexTags());
        if (!doc.stepNames().isEmpty()) source.put("stepNames", doc.stepNames());
        if (!doc.stepDescriptions().isEmpty()) source.put("stepDescriptions", doc.stepDescriptions());
        if (!doc.capabilityVector().isEmpty()) source.put(CAPABILITY_VECTOR, doc.capabilityVector());
        put(source, FIELD_INTENT_TEXT, join(doc.intent(), doc.category(), String.join(" ", doc.intentSignals())));
        put(source, FIELD_TEXT, join(doc.id(), doc.name(), doc.description(), doc.category(), doc.intent(),
            doc.dbType(), doc.toolName(), doc.toolDescription(), doc.implementationSteps(), doc.domain(),
            doc.businessScope(), String.join(" ", doc.indexTags()), String.join(" ", doc.stepNames()),
            String.join(" ", doc.stepDescriptions()), String.join(" ", doc.intentSignals())));
        List<String> keywordAliases = SearchKeywordAliasGenerator.aliases(
            doc.id(), doc.name(), doc.toolName(), doc.category());
        if (!keywordAliases.isEmpty()) source.put(FIELD_KEYWORD_ALIASES, keywordAliases);
        put(source, "source", doc.source());
        return source;
    }

    private synchronized void rebuildDatabaseQueryTemplates(List<LuceneMcpSearchService.TemplateDoc> docs) {
        String index = openSearchIndexName(DATABASE_QUERY_TEMPLATE_INDEX);
        List<Map<String, Object>> sources = safeTemplateDocs(docs).stream().map(this::templateSource).toList();
        int dimension = sources.stream()
            .map(source -> source.get(CAPABILITY_VECTOR))
            .filter(List.class::isInstance)
            .map(List.class::cast)
            .mapToInt(List::size)
            .filter(value -> value > 0)
            .findFirst()
            .orElse(256);
        ensureDatabaseQueryCapabilityIndex(index, dimension);
        request("POST", "/" + index + "/_delete_by_query?conflicts=proceed&refresh=true",
            Map.of("query", Map.of("match_all", Map.of())), true);
        int written = bulkCapabilityDocuments(index, sources);
        log.info("Database query capability index rebuilt index={} docs={} vectorDimension={}",
            index, written, dimension);
    }

    private synchronized void upsertDatabaseQueryCapabilityTemplates(List<LuceneMcpSearchService.TemplateDoc> docs) {
        String index = openSearchIndexName(DATABASE_QUERY_TEMPLATE_INDEX);
        List<Map<String, Object>> sources = safeTemplateDocs(docs).stream().map(this::templateSource).toList();
        int dimension = sources.stream()
            .map(source -> source.get(CAPABILITY_VECTOR))
            .filter(List.class::isInstance)
            .map(List.class::cast)
            .mapToInt(List::size)
            .filter(value -> value > 0)
            .findFirst()
            .orElse(256);
        ensureDatabaseQueryCapabilityIndex(index, dimension);
        bulkCapabilityDocuments(index, sources);
    }

    private List<LuceneMcpSearchService.SearchHit> searchDatabaseQueryCapabilities(
        LuceneMcpSearchService.TemplateSearchRequest request) {
        try (var budgetScope = queryOptimizer.openScope()) {
            String index = openSearchIndexName(DATABASE_QUERY_TEMPLATE_INDEX);
            if (!physicalIndexExists(index)) return List.of();
            int limit = Math.max(1, Math.min(maxResults(), request.limit()));
            Map<String, Object> lexicalBody = Map.of(
                "size", Math.max(limit, 50),
                "_source", sourceWithoutVectors(),
                "query", templateQueryBody(request)
            );
            JsonNode lexical = searchRequest("POST", "/" + index + "/_search", lexicalBody);
            List<LuceneMcpSearchService.SearchHit> lexicalHits = parseHits(lexical, "opensearch_bm25");
            String query = normalizeText(request.intentText());
            if (query == null) return lexicalHits.stream().limit(limit).toList();
            int dimension = databaseQueryVectorDimension(index);
            List<Float> vector = FeatureHashVectorizer.vectorize(query, dimension);
            if (vector.isEmpty()) return lexicalHits.stream().limit(limit).toList();
            try {
                Map<String, Object> options = new LinkedHashMap<>();
                options.put("vector", vector);
                options.put("k", Math.max(limit, 100));
                Map<String, Object> filter = templateFilterBody(request);
                if (!filter.containsKey("match_all")) options.put("filter", filter);
                JsonNode knn = searchRequest("POST", "/" + index + "/_search", Map.of(
                    "size", Math.max(limit, 100),
                    "_source", sourceWithoutVectors(),
                    "query", Map.of("knn", Map.of(CAPABILITY_VECTOR, options))
                ));
                List<LuceneMcpSearchService.SearchHit> vectorHits = parseHits(knn, "opensearch_vector");
                return mergeHits(lexicalHits, vectorHits, limit);
            } catch (Exception ex) {
            if (ex instanceof QueryOptimizationException diagnosed) throw diagnosed;
                log.warn("Database query capability KNN search degraded to BM25 index={} error={}",
                    index, ex.getMessage());
                return lexicalHits.stream().limit(limit).toList();
            }

        }
    }

    private void ensureDatabaseQueryCapabilityIndex(String index, int dimension) {
        if (physicalIndexExists(index) && !databaseQueryKnnCompatible(index, dimension)) {
            deleteEnterpriseMetadataIndexOrAlias(index);
        }
        if (physicalIndexExists(index)) return;
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("index.max_ngram_diff", 13);
        settings.put("analysis", analysisSettings());
        settings.put("index.knn", true);
        settings.put("index.knn.algo_param.ef_search", 100);
        Map<String, Object> mappings = new LinkedHashMap<>(Map.ofEntries(
            Map.entry(FIELD_ID, Map.of("type", "keyword")),
            Map.entry(FIELD_KIND, Map.of("type", "keyword")),
            Map.entry(FIELD_ASSET_TYPE, Map.of("type", "keyword")),
            Map.entry(FIELD_DB_TYPE, Map.of("type", "keyword")),
            Map.entry(FIELD_RISK_LEVEL, Map.of("type", "keyword")),
            Map.entry(FIELD_CATEGORY, Map.of("type", "keyword")),
            Map.entry("domain", Map.of("type", "keyword")),
            Map.entry("indexTags", Map.of("type", "keyword")),
            Map.entry("toolName", textMapping()),
            Map.entry(FIELD_NAME, chineseTextMapping(false)),
            Map.entry(FIELD_DESCRIPTION, chineseTextMapping(false)),
            Map.entry("toolDescription", chineseTextMapping(false)),
            Map.entry("implementationSteps", chineseTextMapping(false)),
            Map.entry("businessScope", chineseTextMapping(false)),
            Map.entry("stepNames", chineseTextMapping(false)),
            Map.entry("stepDescriptions", chineseTextMapping(false)),
            Map.entry(FIELD_INTENT_TEXT, textMapping()),
            Map.entry(FIELD_KEYWORD_ALIASES, aliasTextMapping()),
            Map.entry(FIELD_TEXT, textMapping()),
            Map.entry("source", Map.of("type", "keyword")),
            Map.entry(CAPABILITY_VECTOR, Map.of(
                "type", "knn_vector",
                "dimension", Math.max(8, dimension),
                "method", Map.of(
                    "name", "hnsw",
                    "space_type", "cosinesimil",
                    "engine", "lucene",
                    "parameters", Map.of("ef_construction", 128, "m", 16)
                )
            ))
        ));
        request("PUT", "/" + index, Map.of(
            "settings", settings,
            "mappings", Map.of("properties", mappings)
        ), false);
    }

    private boolean databaseQueryKnnCompatible(String index, int dimension) {
        try {
            JsonNode settings = request("GET", "/" + index + "/_settings", null, false);
            JsonNode mappings = request("GET", "/" + index + "/_mapping", null, false);
            JsonNode indexSettings = settings.path(index).path("settings").path("index");
            if (indexSettings.isMissingNode() && settings.fields().hasNext()) {
                indexSettings = settings.fields().next().getValue().path("settings").path("index");
            }
            JsonNode properties = mappings.path(index).path("mappings").path("properties");
            if (properties.isMissingNode() && mappings.fields().hasNext()) {
                properties = mappings.fields().next().getValue().path("mappings").path("properties");
            }
            JsonNode vector = properties.path(CAPABILITY_VECTOR);
            return "true".equalsIgnoreCase(indexSettings.path("knn").asText())
                && "knn_vector".equalsIgnoreCase(vector.path("type").asText())
                && vector.path("dimension").asInt() == Math.max(8, dimension);
        } catch (Exception ex) {
            if (ex instanceof QueryOptimizationException diagnosed) throw diagnosed;
            return false;
        }
    }

    private int databaseQueryVectorDimension(String index) {
        try {
            JsonNode mappings = request("GET", "/" + index + "/_mapping", null, false);
            JsonNode properties = mappings.path(index).path("mappings").path("properties");
            if (properties.isMissingNode() && mappings.fields().hasNext()) {
                properties = mappings.fields().next().getValue().path("mappings").path("properties");
            }
            return Math.max(8, properties.path(CAPABILITY_VECTOR).path("dimension").asInt(256));
        } catch (Exception ignored) {
            if (ignored instanceof QueryOptimizationException diagnosed) throw diagnosed;
            return 256;
        }
    }

    private int bulkCapabilityDocuments(String index, List<Map<String, Object>> documents) {
        if (documents == null || documents.isEmpty()) return 0;
        BulkBuffer bulkBuffer = new BulkBuffer(index);
        int written = 0;
        for (Map<String, Object> source : documents) {
            String id = textValue(source.get(FIELD_ID));
            if (id.isBlank()) continue;
            bulkBuffer.append(id, source);
            written++;
        }
        bulkBuffer.flush();
        return written;
    }

    private Map<String, Object> baseSource(String kind, String id) {
        Map<String, Object> source = new LinkedHashMap<>();
        put(source, FIELD_ID, normalizeExact(id));
        put(source, FIELD_KIND, normalizeExact(kind));
        return source;
    }

    private void put(Map<String, Object> source, String field, String value) {
        if (value != null && !value.isBlank()) {
            source.put(field, value);
        }
    }

    private void append(Map<String, Object> source, String field, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        Object existing = source.get(field);
        if (existing == null) {
            source.put(field, value);
        } else if (existing instanceof List<?> list) {
            if (!list.contains(value)) {
                List<Object> values = new ArrayList<>(list);
                values.add(value);
                source.put(field, values);
            }
        } else if (!existing.equals(value)) {
            source.put(field, new ArrayList<>(List.of(existing, value)));
        }
    }

    private Map<String, Object> textMapping() {
        return chineseTextMapping(true);
    }

    private Map<String, Object> aliasTextMapping() {
        return Map.of("type", "text", "analyzer", "standard", "search_analyzer", "standard");
    }

    private Map<String, Object> analysisSettings() {
        return Map.of(
            "filter", Map.of(
                "chatchat_mcp_ngram_filter", Map.of("type", "ngram", "min_gram", 3, "max_gram", 16),
                "chatchat_mcp_pinyin_filter", Map.of(
                    "type", "pinyin",
                    "keep_full_pinyin", true,
                    "keep_joined_full_pinyin", true,
                    "keep_original", true,
                    "limit_first_letter_length", 16,
                    "lowercase", true,
                    "remove_duplicated_term", true
                )
            ),
            "analyzer", Map.of(
                MCP_NGRAM_ANALYZER, Map.of("type", "custom", "tokenizer", "standard",
                    "filter", List.of("lowercase", "asciifolding", "chatchat_mcp_ngram_filter")),
                MCP_IK_INDEX_ANALYZER, Map.of("type", "custom", "tokenizer", "ik_max_word",
                    "filter", List.of("lowercase", "icu_normalizer")),
                MCP_IK_SEARCH_ANALYZER, Map.of("type", "custom", "tokenizer", "ik_smart",
                    "filter", List.of("lowercase", "icu_normalizer")),
                MCP_PINYIN_ANALYZER, Map.of("type", "custom", "tokenizer", "keyword",
                    "filter", List.of("chatchat_mcp_pinyin_filter"))
            )
        );
    }

    private Map<String, Object> chineseTextMapping(boolean pinyinSubField) {
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("type", "text");
        mapping.put("analyzer", MCP_IK_INDEX_ANALYZER);
        mapping.put("search_analyzer", MCP_IK_SEARCH_ANALYZER);
        if (pinyinSubField) {
            mapping.put("fields", Map.of(
                "ngram", Map.of("type", "text", "analyzer", MCP_NGRAM_ANALYZER, "search_analyzer", "standard"),
                "pinyin", Map.of("type", "text", "analyzer", MCP_PINYIN_ANALYZER, "search_analyzer", MCP_PINYIN_ANALYZER)
            ));
        }
        return mapping;
    }

    private boolean physicalIndexExists(String index) {
        return request("HEAD", "/" + index, null, true) != null;
    }

    private boolean vectorSearchAvailable(String index, LuceneSearchProperties.OpenSearch.Embedding config) {
        if (!embeddingClient.configured(config)) {
            return false;
        }
        try {
            JsonNode settings = request("GET", "/" + index + "/_settings", null, false);
            boolean knnEnabled = settings.path(index).path("settings").path("index").path("knn").asBoolean(false);
            JsonNode mapping = request("GET", "/" + index + "/_mapping", null, false);
            JsonNode schema = mapping.path(index).path("mappings");
            String space = EmbeddingSpace.identity(config.getEndpoint(), config.getModel(), config.getDimension());
            JsonNode vectorMapping = schema.path("properties").path(vectorField(config));
            String type = vectorMapping.path("type").asText("");
            int dimension = vectorMapping.path("dimension").asInt(0);
            boolean available = knnEnabled && "knn_vector".equalsIgnoreCase(type)
                && dimension == config.getDimension()
                && space.equals(schema.path("_meta").path(EmbeddingSpace.MAPPING_KEY).asText());
            if (!available && vectorCompatibilityWarnings.add(index)) {
                log.warn("MCP OpenSearch vector search disabled for index={} because index.knn={} vectorField={} type={} "
                        + "indexDimension={} modelDimension={}. "
                        + "A compatible bound index is required for KNN.",
                    index, knnEnabled, vectorField(config), type == null || type.isBlank() ? "<missing>" : type,
                    dimension, config.getDimension());
            }
            return available;
        } catch (Exception ex) {
            if (ex instanceof QueryOptimizationException diagnosed) throw diagnosed;
            if (vectorCompatibilityWarnings.add(index)) {
                log.warn("MCP OpenSearch vector compatibility check failed index={} error={}", index, ex.getMessage());
            }
            return false;
        }
    }

    private JsonNode request(String method, String path, Object body, boolean allowNotFound) {
        return requestRaw(method, path, body == null ? "" : json(body), allowNotFound, "application/json");
    }

    /** Raw MCP-governed index used by internal capability modules without separate connection settings. */
    public synchronized void ensureMarketCatalogIndex(String rawIndexName) {
        if (!enabled()) return;
        String index = rawIndexName(rawIndexName);
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String field : List.of("title", "description", "business_description",
            "business_tags_json", "search_text")) {
            fields.put(field, Map.of("type", "text"));
        }
        for (String field : List.of("dataset_code", "table_name", "archive_table_name", "storage_location",
            "archive_storage_location", "history_granularity", "read_tool")) {
            fields.put(field, Map.of("type", "keyword"));
        }
        if (requestRaw("HEAD", "/" + index, "", true, "application/json") == null) {
            requestRaw("PUT", "/" + index, json(Map.of("mappings", Map.of("properties", fields))),
                false, "application/json");
        } else {
            requestRaw("PUT", "/" + index + "/_mapping", json(Map.of("properties", fields)),
                false, "application/json");
        }
    }

    public void indexMarketCatalog(String rawIndexName, String datasetCode, Map<String, Object> catalog) {
        if (!enabled()) return;
        String index = rawIndexName(rawIndexName);
        Map<String, Object> document = new LinkedHashMap<>(catalog == null ? Map.of() : catalog);
        document.put("title", firstText(textValue(document.get("asset_name")), datasetCode));
        document.put("description", firstText(textValue(document.get("business_description")), ""));
        document.put("search_text", marketCatalogSearchText(document, datasetCode));
        document.put("storage_location", firstText(textValue(document.get("database_name")), "") + "."
            + firstText(textValue(document.get("table_name")), ""));
        String archiveTable = firstText(textValue(document.get("archive_table_name")), "");
        document.put("archive_storage_location", archiveTable.isBlank() ? ""
            : firstText(textValue(document.get("database_name")), "") + "." + archiveTable);
        document.put("read_tool", "web_search");
        requestRaw("PUT", "/" + index + "/_doc/" + rawIndexName(datasetCode), json(document),
            false, "application/json");
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> searchMarketCatalog(String rawIndexName, String query, int limit) {
        return searchMarketCatalog(rawIndexName,query,limit,false);
    }
    @SuppressWarnings("unchecked")
    public List<Map<String,Object>> searchMarketCatalog(String rawIndexName,String query,int limit,boolean callerOwned) {
        try (var budgetScope = queryOptimizer.openScope()) {
            if (!enabled() || query == null || query.isBlank()) return List.of();
            String index = rawIndexName(rawIndexName);
            Map<String, Object> body = Map.of(
                "size", Math.max(1, Math.min(limit, 50)),
                "query", Map.of("bool", Map.of(
                    "should", List.of(
                        Map.of("multi_match", Map.of(
                            "query", query,
                            "type", "best_fields",
                            "fields", List.of("title^7", "business_tags_json^6", "description^4",
                                "business_description^4", "dataset_code^3", "table_name^2"))),
                        Map.of("multi_match", Map.of(
                            "query", query,
                            "type", "best_fields",
                            "fields", List.of("fields.business_description^2", "fields.field_name",
                                "fields.source_field"))),
                        Map.of("match", Map.of("search_text", Map.of("query", query, "boost", 0.25D)))
                    ),
                    "minimum_should_match", 1)));
            JsonNode response = searchRequest("POST", "/" + index + "/_search", body,
                callerOwned?SearchQueryOptimizer.Mode.DSL:SearchQueryOptimizer.Mode.TEXT);
            List<Map<String, Object>> result = new ArrayList<>();
            for (JsonNode hit : response.path("hits").path("hits")) {
                Map<String, Object> item = new LinkedHashMap<>(
                    objectMapper.convertValue(hit.path("_source"), Map.class));
                item.put("relevance_score", hit.path("_score").asDouble(0.0D));
                item.put("physical_index", hit.path("_index").asText(index));
                result.add(Map.copyOf(item));
            }
            return List.copyOf(result);

        }
    }

    /**
     * Replaces the data-driven enterprise metadata catalog used by the generic
     * enterprise_metadata_search capability.
     */
    public synchronized void replaceEnterpriseMetadata(String rawIndexName, List<Map<String, Object>> documents) {
        replaceEnterpriseMetadata(rawIndexName, documents, false, "scenarioVector", 256);
    }

    public synchronized void replaceEnterpriseMetadata(String rawIndexName,
                                                       List<Map<String, Object>> documents,
                                                       boolean knnEnabled,
                                                       String vectorField,
                                                       int vectorDimension) {
        if (!enabled()) return;
        String index = rawIndexName(rawIndexName);
        ensureEnterpriseMetadataIndex(index, knnEnabled, vectorField, vectorDimension);
        request("POST", "/" + index + "/_delete_by_query?conflicts=proceed&refresh=true",
            Map.of("query", Map.of("match_all", Map.of())), true);
        List<Map<String, Object>> sources = documents == null ? List.of() : documents.stream()
            .filter(java.util.Objects::nonNull)
            .map(document -> enterpriseMetadataSource(document, vectorField))
            .toList();
        bulkEnterpriseMetadata(index, sources);
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> searchEnterpriseMetadata(String rawIndexName,
                                                              String query,
                                                              List<String> metadataTypes,
                                                              List<String> statuses,
                                                              int limit) {
        return searchEnterpriseMetadata(rawIndexName, query, metadataTypes, statuses, List.of(), List.of(),
            "scenarioVector", Math.max(limit, 100), 1.0D, 0.0D, limit);
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> searchEnterpriseMetadata(String rawIndexName,
                                                              String query,
                                                              List<String> metadataTypes,
                                                              List<String> statuses,
                                                              List<String> scenarios,
                                                              List<Float> queryVector,
                                                              String vectorField,
                                                              int vectorCandidateLimit,
                                                              double bm25Weight,
                                                              double vectorWeight,
                                                              int limit) {
        try (var budgetScope = queryOptimizer.openScope()) {
            if (!enabled() || query == null || query.isBlank()) return List.of();
            String index = rawIndexName(rawIndexName);
            if (!physicalIndexExists(index)) return List.of();
            List<Map<String, Object>> filters = new ArrayList<>();
            if (metadataTypes != null && !metadataTypes.isEmpty()) {
                filters.add(Map.of("terms", Map.of("metadataType", metadataTypes)));
            }
            if (statuses != null && !statuses.isEmpty()) {
                filters.add(Map.of("terms", Map.of("status", statuses)));
            }
            if (scenarios != null && !scenarios.isEmpty()) {
                filters.add(Map.of("terms", Map.of("scenarioCodes", scenarios)));
            }
            Map<String, Object> lexical = Map.of("multi_match", Map.of(
                "query", query,
                "fields", List.of("name^6", "technicalName^5", "description^4", "searchText^3",
                    "scenarioNames^4", "scenarioDescription^3", "semanticText^2",
                    "attributes.englishName^3", "attributes.abbreviation^4",
                    "attributes.codeDescription^3", "attributes.fullPinyin^2")
            ));
            Map<String, Object> effectiveQuery = filters.isEmpty()
                ? lexical
                : Map.of("bool", Map.of("must", List.of(lexical), "filter", filters));
            if (limit < 1) {
                throw new IllegalArgumentException("limit must be greater than 0");
            }
            int resultLimit = limit;
            int candidateLimit = Math.max(resultLimit, Math.min(vectorCandidateLimit, 500));
            JsonNode lexicalResponse = searchRequest("POST", "/" + index + "/_search", Map.of(
                "size", candidateLimit,
                "_source", sourceWithoutVectors(),
                "query", effectiveQuery
            ));
            JsonNode vectorResponse = null;
            if (queryVector != null && !queryVector.isEmpty()) {
                try {
                    Map<String, Object> knnOptions = new LinkedHashMap<>();
                    knnOptions.put("vector", queryVector);
                    knnOptions.put("k", candidateLimit);
                    if (!filters.isEmpty()) {
                        knnOptions.put("filter", Map.of("bool", Map.of("filter", filters)));
                    }
                    vectorResponse = searchRequest("POST", "/" + index + "/_search", Map.of(
                        "size", candidateLimit,
                        "_source", sourceWithoutVectors(),
                        "query", Map.of("knn", Map.of(vectorField, knnOptions))
                    ));
                } catch (Exception ex) {
            if (ex instanceof QueryOptimizationException diagnosed) throw diagnosed;
                    log.warn("Enterprise metadata KNN search degraded to BM25 index={} error={}", index, ex.getMessage());
                }
            }
            return mergeEnterpriseMetadataHits(
                index, lexicalResponse, vectorResponse, bm25Weight, vectorWeight, resultLimit);

        }
    }

    private synchronized void ensureEnterpriseMetadataIndex(String index,
                                                            boolean knnEnabled,
                                                            String vectorField,
                                                            int vectorDimension) {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String field : List.of("name", "technicalName", "description", "searchText",
            "scenarioDescription", "semanticText")) {
            fields.put(field, Map.of("type", "text"));
        }
        for (String field : List.of("id", "metadataType", "logicalIndex", "status", "source")) {
            fields.put(field, Map.of("type", "keyword"));
        }
        fields.put("scenarioCodes", Map.of("type", "keyword"));
        fields.put("scenarioNames", Map.of("type", "text", "fields", Map.of(
            "keyword", Map.of("type", "keyword", "ignore_above", 256)
        )));
        fields.put("attributes", Map.of("type", "object", "dynamic", true));
        if (knnEnabled) {
            fields.put(vectorField, Map.of(
                "type", "knn_vector",
                "dimension", Math.max(8, vectorDimension),
                "method", Map.of(
                    "name", "hnsw",
                    "space_type", "cosinesimil",
                    "engine", "lucene",
                    "parameters", Map.of("ef_construction", 128, "m", 16)
                )
            ));
        }
        if (physicalIndexExists(index) && knnEnabled
            && !enterpriseKnnCompatible(index, vectorField, vectorDimension)) {
            log.info("Recreating enterprise metadata index for KNN mapping index={} field={} dimension={}",
                index, vectorField, vectorDimension);
            deleteEnterpriseMetadataIndexOrAlias(index);
        }
        if (!physicalIndexExists(index)) {
            Map<String, Object> definition = new LinkedHashMap<>();
            if (knnEnabled) {
                definition.put("settings", Map.of(
                    "index.knn", true,
                    "index.knn.algo_param.ef_search", 100
                ));
            }
            definition.put("mappings", Map.of("properties", fields));
            requestRaw("PUT", "/" + index, json(definition), false, "application/json");
        } else {
            requestRaw("PUT", "/" + index + "/_mapping", json(Map.of("properties", fields)),
                false, "application/json");
        }
    }

    private Map<String, Object> enterpriseMetadataSource(Map<String, Object> document, String vectorField) {
        Map<String, Object> source = new LinkedHashMap<>(document);
        Object attributes = source.entrySet().stream()
            .filter(entry -> !List.of("id", "metadataType", "logicalIndex", "name", "technicalName",
                "description", "status", "source", "scenarioCodes", "scenarioNames",
                "scenarioDescription", "semanticText", vectorField).contains(entry.getKey()))
            .collect(Collectors.toMap(
                Map.Entry::getKey,
                Map.Entry::getValue,
                (left, right) -> right,
                LinkedHashMap::new
        ));
        source.keySet().removeIf(key -> !List.of("id", "metadataType", "logicalIndex", "name",
            "technicalName", "description", "status", "source", "scenarioCodes", "scenarioNames",
            "scenarioDescription", "semanticText", vectorField).contains(key));
        source.put("attributes", attributes);
        Map<String, Object> searchable = new LinkedHashMap<>(document);
        searchable.remove(vectorField);
        source.put("searchText", String.join(" ", flattenMetadataValues(searchable)));
        return source;
    }

    private boolean enterpriseKnnCompatible(String index, String vectorField, int vectorDimension) {
        try {
            JsonNode settings = request("GET", "/" + index + "/_settings", null, false);
            JsonNode mappings = request("GET", "/" + index + "/_mapping", null, false);
            JsonNode indexSettings = settings.path(index).path("settings").path("index");
            if (indexSettings.isMissingNode() && settings.fields().hasNext()) {
                indexSettings = settings.fields().next().getValue().path("settings").path("index");
            }
            JsonNode properties = mappings.path(index).path("mappings").path("properties");
            if (properties.isMissingNode() && mappings.fields().hasNext()) {
                properties = mappings.fields().next().getValue().path("mappings").path("properties");
            }
            JsonNode vector = properties.path(vectorField);
            return "true".equalsIgnoreCase(indexSettings.path("knn").asText())
                && "knn_vector".equalsIgnoreCase(vector.path("type").asText())
                && vector.path("dimension").asInt() == Math.max(8, vectorDimension);
        } catch (Exception ex) {
            if (ex instanceof QueryOptimizationException diagnosed) throw diagnosed;
            return false;
        }
    }

    private void deleteEnterpriseMetadataIndexOrAlias(String index) {
        JsonNode aliases = request("GET", "/_alias/" + index, null, true);
        if (aliases == null || aliases.isEmpty()) {
            request("DELETE", "/" + index, null, false);
            return;
        }
        List<Map<String, Object>> actions = new ArrayList<>();
        List<String> backingIndices = new ArrayList<>();
        aliases.fieldNames().forEachRemaining(backingIndex -> {
            backingIndices.add(backingIndex);
            actions.add(Map.of("remove", Map.of("index", backingIndex, "alias", index)));
        });
        if (!actions.isEmpty()) {
            request("POST", "/_aliases", Map.of("actions", actions), false);
        }
        for (String backingIndex : backingIndices) {
            request("DELETE", "/" + backingIndex, null, false);
        }
    }

    private int bulkEnterpriseMetadata(String index, List<Map<String, Object>> documents) {
        if (documents == null || documents.isEmpty()) {
            return 0;
        }
        int written = 0;
        BulkBuffer bulkBuffer = new BulkBuffer(index);
        for (Map<String, Object> source : documents) {
            String id = textValue(source.get("metadataType")) + ":" + textValue(source.get(FIELD_ID));
            if (id.endsWith(":")) {
                continue;
            }
            bulkBuffer.append(id, source);
            written++;
        }
        bulkBuffer.flush();
        return written;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> mergeEnterpriseMetadataHits(String index,
                                                                  JsonNode lexicalResponse,
                                                                  JsonNode vectorResponse,
                                                                  double bm25Weight,
                                                                  double vectorWeight,
                                                                  int limit) {
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        double maxBm25 = maxJsonScore(lexicalResponse);
        double maxKnn = maxJsonScore(vectorResponse);
        addEnterpriseMetadataHits(merged, lexicalResponse, index, "bm25Score", maxBm25);
        addEnterpriseMetadataHits(merged, vectorResponse, index, "knnScore", maxKnn);
        return merged.values().stream()
            .peek(item -> {
                double bm25 = number(item.get("bm25Score"));
                double knn = number(item.get("knnScore"));
                item.put("relevanceScore", roundScore(bm25 * bm25Weight + knn * vectorWeight));
                item.put("retrievalMode", knn > 0.0D
                    ? (bm25 > 0.0D ? "hybrid_bm25_knn" : "knn")
                    : "bm25");
            })
            .sorted(Comparator.comparingDouble((Map<String, Object> item) ->
                number(item.get("relevanceScore"))).reversed())
            .limit(limit)
            .map(Map::copyOf)
            .toList();
    }

    @SuppressWarnings("unchecked")
    private void addEnterpriseMetadataHits(Map<String, Map<String, Object>> merged,
                                           JsonNode response,
                                           String index,
                                           String scoreField,
                                           double maxScore) {
        if (response == null) {
            return;
        }
        for (JsonNode hit : response.path("hits").path("hits")) {
            Map<String, Object> source = new LinkedHashMap<>(
                objectMapper.convertValue(hit.path("_source"), Map.class));
            String key = textValue(source.get("metadataType")) + ":" + textValue(source.get("id"));
            Map<String, Object> item = merged.computeIfAbsent(key, ignored -> {
                source.remove("searchText");
                source.remove("semanticText");
                source.keySet().removeIf(field -> field.toLowerCase(Locale.ROOT).contains("vector"));
                source.put("physicalIndex", hit.path("_index").asText(index));
                return source;
            });
            double normalized = maxScore <= 0.0D ? 0.0D : hit.path("_score").asDouble() / maxScore;
            item.put(scoreField, roundScore(normalized));
        }
    }

    private double maxJsonScore(JsonNode response) {
        double max = 0.0D;
        if (response != null) {
            for (JsonNode hit : response.path("hits").path("hits")) {
                max = Math.max(max, hit.path("_score").asDouble(0.0D));
            }
        }
        return max;
    }

    private double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0.0D;
    }

    private double roundScore(double value) {
        return Math.round(value * 1_000_000D) / 1_000_000D;
    }

    private List<String> flattenMetadataValues(Map<String, Object> document) {
        List<String> values = new ArrayList<>();
        if (document == null) return values;
        for (Object value : document.values()) {
            if (value instanceof Iterable<?> iterable) {
                iterable.forEach(item -> addMetadataValue(values, item));
            } else {
                addMetadataValue(values, value);
            }
        }
        return values;
    }

    private void addMetadataValue(List<String> target, Object value) {
        String text = textValue(value).trim();
        if (!text.isBlank()) target.add(text);
    }

    private String marketCatalogSearchText(Map<String, Object> document, String datasetCode) {
        List<String> values = new ArrayList<>();
        values.add(datasetCode);
        for (String key : List.of("asset_name", "title", "business_description", "description",
            "business_tags_json", "update_frequency", "history_granularity")) {
            String value = textValue(document.get(key)).trim();
            if (!value.isBlank()) values.add(value);
        }
        Object fields = document.get("fields");
        if (fields instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (!(item instanceof Map<?, ?> field)) continue;
                for (String key : List.of("field_name", "source_field", "business_description")) {
                    String value = textValue(field.get(key)).trim();
                    if (!value.isBlank()) values.add(value);
                }
            }
        }
        return String.join(" ", values);
    }

    private String rawIndexName(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9_-]+", "-");
        if (normalized.isBlank()) throw new IllegalArgumentException("OpenSearch index name is blank");
        return normalized;
    }

    private String textValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    public synchronized void replaceSqlDatasourceAssets(String datasourceId, List<LuceneMcpSearchService.AssetDoc> docs) {
        if (!enabled() || datasourceId == null || datasourceId.isBlank()) return;
        String index = openSearchIndexName(assetIndexName("sql_datasource"));
        ensureIndex(index);
        request("POST", "/" + index + "/_delete_by_query?conflicts=proceed&refresh=true", Map.of(
            "query", Map.of("bool", Map.of(
                "should", List.of(
                    Map.of("term", Map.of(FIELD_ID, datasourceId)),
                    Map.of("term", Map.of(FIELD_RESULT_ID, datasourceId))
                ),
                "minimum_should_match", 1
            ))
        ), true);
        bulk(index, safeAssetDocs(docs).stream().map(this::assetSource).toList());
    }

    public synchronized void replaceAssetAcrossIndexes(String assetId,
                                                        List<String> assetTypes,
                                                        LuceneMcpSearchService.AssetDoc doc) {
        if (!enabled() || assetId == null || assetId.isBlank() || assetTypes == null) return;
        for (String requestedType : assetTypes) {
            String assetType = normalizeAssetType(requestedType);
            if (assetType == null) continue;
            String index = openSearchIndexName(assetIndexName(assetType));
            ensureIndex(index);
            request("POST", "/" + index + "/_delete_by_query?conflicts=proceed&refresh=true",
                Map.of("query", Map.of("term", Map.of(FIELD_ID, assetId))), true);
            if (doc != null && assetType.equals(normalizeAssetType(doc.assetType()))) {
                bulk(index, List.of(assetSource(doc)));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private JsonNode searchRequest(String method, String path, Object body) {
        return searchRequest(method,path,body,SearchQueryOptimizer.Mode.TEXT);
    }
    @SuppressWarnings("unchecked")
    private JsonNode searchRequest(String method,String path,Object body,SearchQueryOptimizer.Mode mode) {
        return objectMapper.valueToTree(queryOptimizer.search((Map<String,Object>) body,
            mode, (prepared, timeout) -> {
                JsonNode result = searchRequestWithinBudget(method, path, prepared, timeout);
                return objectMapper.convertValue(result, Map.class);
            }));
    }

    private JsonNode searchRequestWithinBudget(String method, String path, Object body, int remainingMillis) {
        LuceneSearchProperties.OpenSearch.SearchConcurrency concurrency = searchConcurrencyConfig();
        int retryAttempts = Math.max(0, concurrency.getRetry429Attempts());
        for (int attempt = 0; ; attempt++) {
            try {
                return requestRaw(method, path, body == null ? "" : json(body), false, "application/json",
                    Math.max(1, Math.min(remainingMillis, concurrency.getRequestTimeoutMs())));
            } catch (IllegalStateException ex) {
                if (attempt >= retryAttempts || !isTooManyRequests(ex)) {
                    throw ex;
                }
                log.info("MCP OpenSearch search throttled path={} retryAttempt={}/{}", path, attempt + 1, retryAttempts);
                sleepBeforeRetry(concurrency);
            }
        }
    }

    private JsonNode requestRaw(String method, String path, String body, boolean allowNotFound, String contentType) {
        return requestRaw(method, path, body, allowNotFound, contentType, 0);
    }

    private JsonNode requestRaw(String method, String path, String body, boolean allowNotFound, String contentType,
                                int requestTimeoutMs) {
        try {
            Request request = new Request(method.toUpperCase(Locale.ROOT), endpointPath(path));
            applyQueryParameters(request, path);
            if (requestTimeoutMs > 0) {
                request.setOptions(RequestOptions.DEFAULT.toBuilder().setRequestConfig(RequestConfig.custom()
                    .setConnectTimeout(Math.min(requestTimeoutMs, Math.max(1, openSearchConfig().getRequestTimeoutMs())))
                    .setConnectionRequestTimeout(requestTimeoutMs)
                    .setSocketTimeout(requestTimeoutMs)
                    .build()));
            }
            if (!body.isBlank() || !"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                request.setEntity(new StringEntity(body, ContentType.create(contentType, StandardCharsets.UTF_8)));
            }
            Response response = requestTimeoutMs > 0
                ? performRequestWithDeadline(request, requestTimeoutMs)
                : restClient().performRequest(request);
            StatusLine status = response.getStatusLine();
            String responseBody = entityString(response.getEntity());
            if (allowNotFound && status.getStatusCode() == 404) {
                return null;
            }
            if (status.getStatusCode() < 200 || status.getStatusCode() >= 300) {
                throw new IllegalStateException("OpenSearch request failed status=" + status.getStatusCode()
                    + " path=" + path + " body=" + responseBody);
            }
            if (responseBody == null || responseBody.isBlank() || "HEAD".equalsIgnoreCase(method)) {
                return objectMapper.createObjectNode();
            }
            return objectMapper.readTree(responseBody);
        } catch (ResponseException ex) {
            Response response = ex.getResponse();
            int status = response == null ? 0 : response.getStatusLine().getStatusCode();
            if (allowNotFound && status == 404) {
                return null;
            }
            String responseBody = response == null ? "" : entityStringQuietly(response.getEntity());
            throw new IllegalStateException("OpenSearch request failed status=" + status
                + " path=" + path + " body=" + responseBody, ex);
        } catch (IOException ex) {
            throw new IllegalStateException("OpenSearch request failed path=" + path + ": " + ex.getMessage(), ex);
        }
    }

    /**
     * The low-level client's synchronous API waits on an unbounded Future. Socket timeouts normally
     * finish that Future, but a stalled async reactor or half-open connection can leave it waiting
     * forever. Search requests are latency-sensitive and have an in-memory fallback, so enforce the
     * configured timeout at the Future boundary as well and cancel the underlying HTTP request.
     */
    private Response performRequestWithDeadline(Request request, int requestTimeoutMs) throws IOException {
        CompletableFuture<Response> responseFuture = new CompletableFuture<>();
        org.opensearch.client.Cancellable cancellable = restClient().performRequestAsync(request, new ResponseListener() {
            @Override
            public void onSuccess(Response response) {
                responseFuture.complete(response);
            }

            @Override
            public void onFailure(Exception exception) {
                responseFuture.completeExceptionally(exception);
            }
        });
        try {
            return responseFuture.get(Math.max(1, requestTimeoutMs), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            cancellable.cancel();
            throw new SocketTimeoutException("OpenSearch request exceeded " + requestTimeoutMs + " ms");
        } catch (InterruptedException ex) {
            cancellable.cancel();
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted = new InterruptedIOException("Interrupted while waiting for OpenSearch");
            interrupted.initCause(ex);
            throw interrupted;
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof IOException ioException) {
                throw ioException;
            }
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IOException("OpenSearch request failed", cause);
        }
    }

    private boolean isTooManyRequests(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.contains("status=429")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private void sleepBeforeRetry(LuceneSearchProperties.OpenSearch.SearchConcurrency concurrency) {
        int minimum = Math.max(0, concurrency.getRetryBackoffMinMs());
        int maximum = Math.max(minimum, concurrency.getRetryBackoffMaxMs());
        int delay = minimum == maximum ? minimum : ThreadLocalRandom.current().nextInt(minimum, maximum + 1);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while retrying OpenSearch request", ex);
        }
    }

    private RestClient restClient() {
        RestClient current = restClient;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (restClient == null) {
                restClient = buildRestClient();
            }
            return restClient;
        }
    }

    private RestClient buildRestClient() {
        URI uri = URI.create(baseUrl());
        LuceneSearchProperties.OpenSearch config = openSearchConfig();
        RestClientBuilder builder = RestClient.builder(new HttpHost(uri.getHost(), port(uri), scheme(uri)))
            .setRequestConfigCallback(requestConfig -> requestConfig
                .setConnectTimeout(Math.max(1, config.getRequestTimeoutMs()))
                .setSocketTimeout(Math.max(1, config.getRequestTimeoutMs())));
        String pathPrefix = pathPrefix(uri);
        if (!pathPrefix.isBlank()) {
            builder.setPathPrefix(pathPrefix);
        }
        CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
        if (!blank(config.getUsername()) || !blank(config.getPassword())) {
            credentialsProvider.setCredentials(AuthScope.ANY,
                new UsernamePasswordCredentials(nullToEmpty(config.getUsername()), nullToEmpty(config.getPassword())));
        }
        builder.setHttpClientConfigCallback(httpClient -> {
            httpClient.setDefaultCredentialsProvider(credentialsProvider);
            if (config.isInsecureSsl()) {
                httpClient.setSSLContext(insecureSslContext());
                httpClient.setSSLHostnameVerifier(NoopHostnameVerifier.INSTANCE);
            }
            return httpClient;
        });
        return builder.build();
    }

    private SSLContext insecureSslContext() {
        try {
            return SSLContexts.custom()
                .loadTrustMaterial(null, (chain, authType) -> true)
                .build();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to create insecure MCP OpenSearch SSL context", ex);
        }
    }

    private String entityString(HttpEntity entity) throws IOException {
        return entity == null ? "" : EntityUtils.toString(entity, StandardCharsets.UTF_8);
    }

    private String entityStringQuietly(HttpEntity entity) {
        try {
            return entityString(entity);
        } catch (IOException ex) {
            return "Failed to read OpenSearch response body: " + ex.getMessage();
        }
    }

    private String endpointPath(String path) {
        int queryIndex = path.indexOf('?');
        return queryIndex < 0 ? path : path.substring(0, queryIndex);
    }

    private void applyQueryParameters(Request request, String path) {
        int queryIndex = path.indexOf('?');
        if (queryIndex < 0 || queryIndex == path.length() - 1) {
            return;
        }
        for (String pair : path.substring(queryIndex + 1).split("&")) {
            if (pair.isBlank()) {
                continue;
            }
            int equalsIndex = pair.indexOf('=');
            String key = equalsIndex < 0 ? pair : pair.substring(0, equalsIndex);
            String value = equalsIndex < 0 ? "" : pair.substring(equalsIndex + 1);
            request.addParameter(urlDecode(key), urlDecode(value));
        }
    }

    private String urlDecode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize OpenSearch payload", ex);
        }
    }

    private String safeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return String.valueOf(value);
        }
    }

    private Map<String, Object> compactMap(Map<String, Object> value) {
        if (value == null || value.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : value.entrySet()) {
            Object item = entry.getValue();
            if (item != null && !String.valueOf(item).isBlank()) {
                result.put(entry.getKey(), item);
            }
        }
        return result;
    }

    private String generatedSearchRequestId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private long elapsedMs(long startedAtNanos) {
        return Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000);
    }

    private LuceneMcpSearchService.AssetSearchRequest effectiveAssetSearchRequest(LuceneMcpSearchService.AssetSearchRequest request) {
        return request == null ? new LuceneMcpSearchService.AssetSearchRequest(null, null, null, null, List.of(), maxResults()) : request;
    }

    private List<LuceneMcpSearchService.TemplateDoc> safeTemplateDocs(List<LuceneMcpSearchService.TemplateDoc> docs) {
        return docs == null ? List.of() : docs;
    }

    private List<LuceneMcpSearchService.AssetDoc> safeAssetDocs(List<LuceneMcpSearchService.AssetDoc> docs) {
        return docs == null ? List.of() : docs;
    }

    private int maxResults() {
        return properties == null ? 50 : Math.max(1, properties.getMaxResults());
    }

    private LuceneSearchProperties.OpenSearch openSearchConfig() {
        return properties == null || properties.getOpenSearch() == null
            ? new LuceneSearchProperties.OpenSearch()
            : properties.getOpenSearch();
    }

    private LuceneSearchProperties.OpenSearch.SearchConcurrency searchConcurrencyConfig() {
        LuceneSearchProperties.OpenSearch.SearchConcurrency concurrency = openSearchConfig().getSearchConcurrency();
        return concurrency == null ? new LuceneSearchProperties.OpenSearch.SearchConcurrency() : concurrency;
    }

    private LuceneSearchProperties.OpenSearch.Embedding embeddingConfig() {
        LuceneSearchProperties.OpenSearch openSearch = openSearchConfig();
        return openSearch.getEmbedding() == null ? new LuceneSearchProperties.OpenSearch.Embedding() : openSearch.getEmbedding();
    }

    private String vectorField() { return vectorField(embeddingConfig()); }

    private String vectorField(LuceneSearchProperties.OpenSearch.Embedding config) {
        String value = config.getVectorField();
        return value == null || value.isBlank() ? "mcpContentVector" : value.trim();
    }

    Map<String, Object> sourceWithoutVectors() {
        return Map.of("excludes", List.of(vectorField(), CAPABILITY_VECTOR, "*Vector", "*vector"));
    }

    private String embeddingInput(Map<String, Object> source) {
        return join(
            sourceValue(source, FIELD_NAME),
            sourceValue(source, FIELD_DESCRIPTION),
            sourceValue(source, FIELD_CATEGORY),
            sourceValue(source, FIELD_DATABASE),
            sourceValue(source, FIELD_TABLE),
            sourceValue(source, FIELD_FULL_PATH),
            sourceValue(source, FIELD_TABLE_COMMENT),
            sourceValue(source, FIELD_DATABASE_COMMENT),
            sourceValue(source, FIELD_NAME_TEXT),
            sourceValue(source, FIELD_INTENT_TEXT),
            sourceValue(source, FIELD_TEXT)
        );
    }

    private String sourceValue(Map<String, Object> source, String field) {
        Object value = source == null ? null : source.get(field);
        if (value instanceof List<?> values) {
            return values.stream().map(String::valueOf).filter(text -> !text.isBlank()).collect(Collectors.joining(" "));
        }
        return value == null ? null : String.valueOf(value);
    }

    private String assetIndexName(String assetType) {
        String normalizedAssetType = normalizeAssetType(assetType);
        return normalizedAssetType == null ? "assets-unknown" : ASSET_INDEX_PREFIX + normalizedAssetType.replace('_', '-');
    }

    private String openSearchIndexName(String name) {
        String prefix = openSearchConfig().getIndexPrefix() == null ? "" : openSearchConfig().getIndexPrefix();
        return (prefix + name).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_\\-]+", "-");
    }

    private String baseUrl() {
        String value = openSearchConfig().getUrl();
        String text = value == null || value.isBlank() ? "http://localhost:9200" : value.trim();
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    private int port(URI uri) {
        if (uri.getPort() > 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(scheme(uri)) ? 443 : 80;
    }

    private String scheme(URI uri) {
        return uri.getScheme() == null || uri.getScheme().isBlank() ? "http" : uri.getScheme();
    }

    private String pathPrefix(URI uri) {
        String path = uri.getRawPath();
        if (path == null || path.isBlank() || "/".equals(path)) {
            return "";
        }
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private float maxScore(List<LuceneMcpSearchService.SearchHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return 0.0F;
        }
        float max = 0.0F;
        for (LuceneMcpSearchService.SearchHit hit : hits) {
            max = Math.max(max, hit.score());
        }
        return max;
    }

    private String mergeKey(LuceneMcpSearchService.SearchHit hit) {
        return firstText(hit.documentId(), hit.resultId(), hit.id());
    }

    private String normalizeExact(String value) {
        return normalizeText(value);
    }

    private String normalizeAssetType(String value) {
        return normalizeText(value);
    }

    private String normalizeText(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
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

    private String join(String... values) {
        Set<String> parts = new LinkedHashSet<>();
        if (values != null) {
            for (String value : values) {
                String text = normalizeText(value);
                if (text != null) {
                    parts.add(text);
                }
            }
        }
        return String.join(" ", parts);
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.path(field);
        if (value == null || value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (value.isArray() && !value.isEmpty()) {
            return value.get(0).asText();
        }
        return value.asText();
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static class MergedSearchHit {
        private final LuceneMcpSearchService.SearchHit hit;
        private final List<String> reasons = new ArrayList<>();
        private float bm25;
        private float vector;

        private MergedSearchHit(LuceneMcpSearchService.SearchHit hit) {
            this.hit = hit;
        }

        private LuceneMcpSearchService.SearchHit toSearchHit(float bm25Weight, float vectorWeight) {
            float score = bm25 * bm25Weight + vector * vectorWeight;
            return new LuceneMcpSearchService.SearchHit(
                hit.id(),
                hit.kind(),
                score,
                reasons.stream().distinct().toList(),
                hit.documentId(),
                hit.source(),
                hit.resultId(),
                hit.database(),
                hit.table(),
                hit.fullPath(),
                hit.tableComment(),
                hit.databaseComment(),
                hit.assetType(),
                hit.name(),
                hit.description(),
                hit.category(),
                hit.dbType(),
                hit.riskLevel()
            );
        }
    }
}
