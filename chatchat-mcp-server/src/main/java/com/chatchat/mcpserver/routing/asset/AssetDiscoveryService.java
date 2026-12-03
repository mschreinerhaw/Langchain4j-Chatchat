package com.chatchat.mcpserver.routing.asset;

import com.chatchat.common.retrieval.query.SearchQueryOptimizer;

import com.chatchat.mcpserver.routing.target.TargetKindRegistry;

import com.chatchat.mcpserver.ops.http.HttpEndpointConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.chatchat.mcpserver.ops.http.HttpEndpointTechnicalType;
import com.chatchat.mcpserver.ops.ssh.SshHostConfigService;
import com.chatchat.mcpserver.search.engine.LuceneMcpSearchService;
import com.chatchat.mcpserver.search.query.AssetRelevanceRanker;
import com.chatchat.mcpserver.search.query.BusinessTermNormalizer;
import com.chatchat.mcpserver.search.query.DiscoveryQueryPlan;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@Slf4j
public class AssetDiscoveryService {
    private SearchQueryOptimizer queryOptimizer = new SearchQueryOptimizer();
    @org.springframework.beans.factory.annotation.Autowired
    public void setQueryOptimizer(SearchQueryOptimizer optimizer) { queryOptimizer.close(); queryOptimizer = optimizer; }


    public static final String QUERY_SCHEMA_VERSION = "asset_query.v1";
    public static final String RESULT_SCHEMA_VERSION = "asset_query_result.v1";
    public static final int DEFAULT_LIMIT = -1;
    public static final int MAX_LIMIT = Integer.MAX_VALUE;
    private static final double FUZZY_NAME_MIN_SCORE = 0.46D;
    private static final double FUZZY_NAME_NEAR_TIE_DELTA = 0.08D;

    private static final List<String> CONTEXT_FILTER_KEYS = List.of(
        "env",
        "environment",
        "cluster",
        "namespace",
        "target",
        "targetType",
        "target_type",
        "assetName",
        "asset_name",
        "name",
        "database",
        "databaseType",
        "dbType",
        "dialect",
        "databaseRole",
        "database_role",
        "service",
        "labels"
    );

    private static final List<String> RETRIEVAL_FILTER_KEYS = List.of(
        "intent",
        "goal",
        "query",
        "q",
        "bilingualIntent",
        "bilingualQuery",
        "intentZh",
        "intentEn",
        "intentAliases",
        "keywords",
        "keyword",
        "queryTerms",
        "searchTerms",
        "retrievalSignals",
        "intentCandidates",
        "intent_candidates"
    );

    private static final List<String> CONCRETE_TARGET_FIELDS = List.of(
        "hostId",
        "host",
        "hostname",
        "ip",
        "ipAddress",
        "address",
        "datasourceId",
        "jdbcUrl",
        "url",
        "connectionString",
        "endpointId",
        "uri"
    );

    private final SshHostConfigService hostConfigService;
    private final SqlDatasourceConfigService datasourceConfigService;
    private final HttpEndpointConfigService httpEndpointConfigService;
    private final AssetMetadataFactory assetMetadataFactory;
    private final LuceneMcpSearchService luceneSearchService;
    private final TargetKindRegistry targetKindRegistry;
    private final BusinessTermNormalizer businessTermNormalizer;

    public AssetDiscoveryService(SshHostConfigService hostConfigService,
                                 SqlDatasourceConfigService datasourceConfigService,
                                 HttpEndpointConfigService httpEndpointConfigService,
                                 AssetMetadataFactory assetMetadataFactory) {
        this(hostConfigService, datasourceConfigService, httpEndpointConfigService, assetMetadataFactory,
            null, new TargetKindRegistry(), null);
    }

    public AssetDiscoveryService(SshHostConfigService hostConfigService,
                                 SqlDatasourceConfigService datasourceConfigService,
                                 HttpEndpointConfigService httpEndpointConfigService,
                                 AssetMetadataFactory assetMetadataFactory,
                                 LuceneMcpSearchService luceneSearchService,
                                 TargetKindRegistry targetKindRegistry) {
        this(hostConfigService, datasourceConfigService, httpEndpointConfigService, assetMetadataFactory,
            luceneSearchService, targetKindRegistry, null);
    }

    @Autowired
    public AssetDiscoveryService(SshHostConfigService hostConfigService,
                                 SqlDatasourceConfigService datasourceConfigService,
                                 HttpEndpointConfigService httpEndpointConfigService,
                                 AssetMetadataFactory assetMetadataFactory,
                                 LuceneMcpSearchService luceneSearchService,
                                 TargetKindRegistry targetKindRegistry,
                                 BusinessTermNormalizer businessTermNormalizer) {
        this.hostConfigService = hostConfigService;
        this.datasourceConfigService = datasourceConfigService;
        this.httpEndpointConfigService = httpEndpointConfigService;
        this.assetMetadataFactory = assetMetadataFactory;
        this.luceneSearchService = luceneSearchService;
        this.targetKindRegistry = targetKindRegistry == null ? new TargetKindRegistry() : targetKindRegistry;
        this.businessTermNormalizer = businessTermNormalizer;
    }

    public Map<String, Object> catalog(String assetType, String executionTool, Map<String, Object> arguments,
                                       java.util.function.Predicate<String> allowed) {
        if (com.chatchat.mcpserver.mcp.McpInvocationContext.current() == null)
            throw new SecurityException("Asset catalog requires caller identity");
        var scoped = scopedCatalog(assetType, arguments, allowed);
        Object terms = filters(arguments).get("queryTerms");
        if (scoped.size() < 2 || !(terms instanceof List<?> keywords) || keywords.isEmpty())
            return catalogPage(assetType, executionTool, arguments, scoped);
        Map<String, Object> searchFilters = Map.of("queryTerms", keywords);
        var search = retrievalPlan(searchFilters);
        if (search.queries().isEmpty()) return catalogPage(assetType, executionTool, arguments, scoped);
        var hits = matchingAssetsFromLucene(scoped, assetType, null, searchFilters, search, Math.min(64, scoped.size()));
        var preferred = hits.stream().map(this::assetId)
            .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        var ordered = scoped.stream().sorted(java.util.Comparator.comparing(asset -> !preferred.contains(assetId(asset)))).toList();
        return catalogPage(assetType, executionTool, arguments, ordered);
    }

    public static Map<String, Object> catalogPage(String assetType, String executionTool,
            Map<String, Object> arguments, List<Map<String, Object>> scoped) {
        var scope = com.chatchat.mcpserver.mcp.McpInvocationContext.current();
        if (scope == null) throw new SecurityException("Asset catalog requires caller identity");
        String version = catalogVersion(scope, executionTool, scoped);
        final int pageSize = 64;
        int offset = 0;
        String token = arguments.get("pageToken") instanceof String value && !value.isBlank() ? value : null;
        if (token != null) {
            var parts = token.split(":", -1);
            if (parts.length != 2 || !version.equals(parts[0]) || !parts[1].matches("[0-9]{1,9}"))
                throw new IllegalArgumentException("ASSET_CATALOG_CHANGED_OR_INVALID_CURSOR");
            offset = Integer.parseInt(parts[1]);
            if (offset <= 0 || offset >= scoped.size() || offset % pageSize != 0)
                throw new IllegalArgumentException("ASSET_CATALOG_INVALID_CURSOR");
        }
        int end = Math.min(scoped.size(), offset + pageSize);
        var rows = scoped.subList(offset, end);
        boolean more = end < scoped.size();
        var pagination = new LinkedHashMap<String, Object>();
        pagination.put("hasMore", more);
        pagination.put("pageSize", pageSize);
        pagination.put("returnedCount", rows.size());
        if (more) pagination.put("nextPageToken", version + ":" + end);
        return Map.ofEntries(Map.entry("schemaVersion", RESULT_SCHEMA_VERSION), Map.entry("success", true),
            Map.entry("assetType", assetType), Map.entry("resultKind", "RAW_RECORDS"), Map.entry("resultEntityKind", "asset"),
            Map.entry("resultSchemaRef", RESULT_SCHEMA_VERSION), Map.entry("catalogVersion", version),
            Map.entry("catalogMode", "AUTHORIZED_CATALOG"), Map.entry("authorizedAssetCount", scoped.size()),
            Map.entry("returnedCount", rows.size()), Map.entry("assets", rows), Map.entry("pagination", pagination),
            Map.entry("provenance", Map.of("sourceRef", "mcp:asset-catalog:" + executionTool, "dataVersion", version,
                "rowRange", Map.of("offset", offset, "count", rows.size(), "totalRows", scoped.size()))));
    }

    public void requireCatalogSelection(String assetType, Map<String, Object> arguments,
                                        java.util.Collection<?> selectedIds, java.util.function.Predicate<String> allowed) {
        var available = scopedCatalog(assetType, arguments, allowed).stream().map(this::assetId)
            .collect(java.util.stream.Collectors.toSet());
        if (selectedIds.stream().anyMatch(id -> !(id instanceof String value) || !available.contains(value)))
            throw new SecurityException("Selected asset is outside the current authorized catalog");
    }

    private List<Map<String, Object>> scopedCatalog(String assetType, Map<String, Object> arguments,
                                                   java.util.function.Predicate<String> allowed) {
        var available = allAssets(assetType, null).stream()
            .filter(asset -> assetId(asset) != null && allowed.test(assetId(asset)))
            .sorted(java.util.Comparator.comparing(this::assetId))
            .toList();
        return applyBoundAssetSelection(arguments, available, available, assetType).assets();
    }

    private static String catalogVersion(com.chatchat.mcpserver.mcp.McpInvocationContext.Context scope,
                                  String executionTool, List<Map<String, Object>> assets) {
        try {
            var json = new com.fasterxml.jackson.databind.ObjectMapper()
                .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
            byte[] data = json.writeValueAsBytes(java.util.Arrays.asList(
                scope.tenantId(), scope.userId(), scope.roles(), scope.workspaceId(), executionTool, assets));
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException invalid) {
            throw new IllegalStateException("Cannot fingerprint authorized asset catalog", invalid);
        }
    }

    public Map<String, Object> query(Map<String, Object> arguments) {
        return queryOptimizer.withAudit(() -> queryWithinQueryBudget(arguments));
    }

    private Map<String, Object> queryWithinQueryBudget(Map<String, Object> arguments) {
        long startedAt = System.nanoTime();
        Map<String, Object> filters = filters(arguments);
        rejectConcreteTargetFields(filters);

        TargetKindRegistry.Resolution target = targetKindRegistry.resolveForTool(
            "asset_query",
            firstValue(arguments, "assetType", "type"),
            arguments,
            filters
        );
        String assetType = target.definition().assetType();
        String technicalType = technicalType(arguments, assetType);
        enforceBoundAssetFilter(arguments, filters, assetType);
        boolean broadDiscovery = !hasContextFilter(filters) && !hasRetrievalFilter(filters);
        filters.putIfAbsent("filtersSchemaVersion", target.filtersSchemaVersion());
        int limit = limit(arguments);
        if (target.reviewRequired()) {
            return reviewResult(target, filters, limit, startedAt);
        }
        DiscoveryQueryPlan retrievalPlan = retrievalPlan(filters);
        List<Map<String, Object>> allAssets = allAssets(assetType, technicalType);
        List<Map<String, Object>> matchedAll = matchingAssetsFromLucene(
            allAssets, assetType, technicalType, filters, retrievalPlan,
            searchLimit(limit, allAssets.size()));
        List<Map<String, Object>> matched = applyLimit(matchedAll, limit);
        List<Map<String, Object>> unavailableMatched = unavailableAssets(assetType, technicalType, filters, limit);
        AssetSelection selection = applyBoundAssetSelection(arguments, allAssets, matched, assetType);
        matched = selection.assets();
        Map<String, Object> compactFilters = compactFilters(filters);

        Map<String, Object> result = mapOf(
            "schemaVersion", RESULT_SCHEMA_VERSION,
            "querySchemaVersion", QUERY_SCHEMA_VERSION,
            "success", true,
            "view", view(arguments),
            "routingPolicyVersion", AssetMetadataFactory.ROUTING_POLICY_VERSION,
            "targetKind", target.definition().targetKind(),
            "technicalType", technicalType,
            "filtersSchemaVersion", target.filtersSchemaVersion(),
            "retrievalPlan", retrievalPlan.metadata(),
            "businessTermNormalization", businessTermNormalizer == null
                ? Map.of("enabled", false, "embeddedBusinessTerms", false)
                : businessTermNormalizer.metadata(),
            "discoveryPolicy", mapOf(
                "readOnly", true,
                "requiresContextFilter", false,
                "broadDiscovery", "allowed_redacted_candidates_only",
                "maxResults", limitValue(DEFAULT_LIMIT),
                "retrievalVariants", retrievalPlan.queries(),
                "variantPolicy", "independent_recall_then_union_deduplicate_preserving_per_unit_evidence",
                "redaction", "concrete target fields are never returned"
            ),
            "filters", compactFilters,
            "assetType", assetType,
            "limit", limitValue(limit),
            "returnedCount", matched.size(),
            "unavailableCount", unavailableMatched.size(),
            "possiblyTruncated", !unlimited(limit) && matchedAll.size() > limit,
            "broadDiscovery", broadDiscovery,
            "broadDiscoveryAdvice", broadDiscovery ? broadDiscoveryAdvice(matched.size()) : null,
            "emptyResultAdvice", matched.isEmpty() ? emptyResultAdvice(compactFilters, unavailableMatched) : null,
            "assetSelectionAudit", selection.audit(),
            "routingDecision", routingDecision(target, startedAt),
            "assets", matched,
            "unavailableAssets", unavailableMatched
        );
        if (technicalType == null) {
            result.remove("technicalType");
        }
        return result;
    }

    private void enforceBoundAssetFilter(Map<String, Object> arguments,
                                         Map<String, Object> filters,
                                         String requestedAssetType) {
        Map<String, Object> bound = defaultDataAsset(arguments);
        if (filters == null || bound.isEmpty() || !booleanValue(bound.get("enabled"), true)) {
            return;
        }
        String boundType = normalizeDefaultAssetType(text(bound.get("assetType")));
        if (boundType != null && requestedAssetType != null && !equalsNormalized(boundType, requestedAssetType)) {
            return;
        }
        String assetName = text(firstValue(bound, "assetName", "name"));
        if (assetName == null) {
            return;
        }
        Object previous = firstValue(filters, "assetName", "asset_name", "name");
        filters.remove("asset_name");
        filters.remove("name");
        filters.put("assetName", assetName);
        if (previous != null && !assetName.equals(String.valueOf(previous))) {
            log.info("asset_query target corrected by bound asset: requestedAsset={} boundAsset={}", previous, assetName);
        }
    }

    private Map<String, Object> reviewResult(TargetKindRegistry.Resolution target,
                                             Map<String, Object> filters,
                                             int limit,
                                             long startedAt) {
        return mapOf(
            "schemaVersion", RESULT_SCHEMA_VERSION,
            "querySchemaVersion", QUERY_SCHEMA_VERSION,
            "success", false,
            "status", TargetKindRegistry.DECISION_REVIEW_REQUIRED,
            "reason", "LOW_CONFIDENCE_TARGET_KIND",
            "targetKind", target.definition().targetKind(),
            "assetType", target.definition().assetType(),
            "filtersSchemaVersion", target.filtersSchemaVersion(),
            "filters", compactFilters(filters),
            "limit", limitValue(limit),
            "returnedCount", 0,
            "assets", List.of(),
            "unavailableAssets", List.of(),
            "routingDecision", routingDecision(target, startedAt),
            "review", mapOf(
                "required", true,
                "reason", "confidence below routing threshold",
                "threshold", TargetKindRegistry.MIN_CONFIDENCE,
                "confidence", target.confidence()
            )
        );
    }

    private Map<String, Object> routingDecision(TargetKindRegistry.Resolution target, long startedAt) {
        return mapOf(
            "routingDecision", target.definition().targetKind() + " -> " + target.definition().assetType(),
            "targetKind", target.definition().targetKind(),
            "finalDecision", target.finalDecision(),
            "assetType", target.definition().assetType(),
            "confidence", target.confidence(),
            "threshold", TargetKindRegistry.MIN_CONFIDENCE,
            "latencyMs", elapsedMs(startedAt),
            "decision", target.decision(),
            "candidateSet", mapOf(
                "finalDecision", target.finalDecision(),
                "candidates", routingCandidates(target)
            ),
            "trace", target.trace()
        );
    }

    private List<Map<String, Object>> routingCandidates(TargetKindRegistry.Resolution target) {
        return target.candidates().stream()
            .map(candidate -> mapOf(
                "targetKind", candidate.targetKind(),
                "assetType", candidate.assetType(),
                "confidence", candidate.confidence(),
                "feasible", candidate.feasible(),
                "feasibilityReasons", candidate.feasibilityReasons(),
                "latencyEstimateMs", candidate.latencyEstimateMs(),
                "historicalSuccessRate", candidate.historicalSuccessRate(),
                "score", candidate.score()
            ))
            .toList();
    }

    private long elapsedMs(long startedAt) {
        return Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
    }

    private List<Map<String, Object>> matchingAssetsFromLucene(List<Map<String, Object>> assets,
                                                               String assetType,
                                                               String technicalType,
                                                               Map<String, Object> filters,
                                                               DiscoveryQueryPlan retrievalPlan,
                                                               int limit) {
        try (var budgetScope = queryOptimizer.openScope()) {
            // The registry is the source of truth for an explicitly named logical asset. Searching the
            // shared asset/metadata index first can let a high-volume table document from another
            // datasource occupy the result window before the named asset document is considered.
            if (hasExplicitAssetName(filters)) {
                AssetFallback named = registryFallbackAssets(assets, filters, limit);
                if (!named.assets().isEmpty()) {
                    log.info("asset_query registry identity match assetType={} filters={} registryCandidates={} returned={} fuzzyFallbackUsed={}",
                        assetType, compactFilters(filters), assets.size(), named.assets().size(), named.fuzzyUsed());
                    return named.assets();
                }
            }
            if (luceneSearchService == null || !luceneSearchService.enabled()) {
                AssetFallback fallback = registryFallbackAssets(assets, filters, limit);
                log.info("asset_query registry search assetType={} filters={} registryCandidates={} returned={} reason=lucene_disabled fuzzyFallbackUsed={}",
                    assetType, compactFilters(filters), assets.size(), fallback.assets().size(), fallback.fuzzyUsed());
                return fallback.assets();
            }
            Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
            assets.forEach(asset -> {
                String id = assetId(asset);
                if (id != null) {
                    byId.put(id, asset);
                }
            });
            List<String> retrievalVariants = retrievalPlan == null ? List.of() : retrievalPlan.queriesForExecution(queryOptimizer.budget().getLongTextThreshold());
            List<String> searchQueries = retrievalVariants.isEmpty() ? java.util.Collections.singletonList(null) : retrievalVariants;
            Map<String, RankedAssetHit> bestByAssetId = new LinkedHashMap<>();
            Map<String, List<Map<String,Object>>> batchEvidence = new LinkedHashMap<>();
            int hitCount = 0;
            List<List<LuceneMcpSearchService.SearchHit>> batches =
                assetSearchHits(assetType, technicalType, filters, searchQueries, limit, byId);
            for (int batchIndex = 0; batchIndex < searchQueries.size(); batchIndex++) {
                String semanticQuery = searchQueries.get(batchIndex);
                List<LuceneMcpSearchService.SearchHit> variantHits = batches.get(batchIndex);
                String queryUnit = "q" + (batchIndex + 1);
                for (var hit : variantHits) if (hit != null && hit.id() != null && byId.containsKey(hit.id()))
                    batchEvidence.computeIfAbsent(hit.id(), ignored -> new ArrayList<>()).add(Map.of(
                        "queryUnitId", queryUnit, "providerScore", hit.score(), "reasons", hit.reasons()));
                hitCount += variantHits.size();
                Map<String, LuceneMcpSearchService.SearchHit> bestVariantHitByAssetId = new LinkedHashMap<>();
                variantHits.stream()
                    .filter(hit -> hit != null && hit.id() != null && byId.containsKey(hit.id()))
                    .forEach(hit -> bestVariantHitByAssetId.merge(hit.id(), hit,
                        (current, candidate) -> candidate.score() > current.score() ? candidate : current));
                List<AssetRelevanceRanker.Candidate<AssetHitCandidate>> qualityCandidates = bestVariantHitByAssetId.values().stream()
                    .map(hit -> new AssetHitCandidate(byId.get(hit.id()), hit))
                    .map(candidate -> new AssetRelevanceRanker.Candidate<>(
                        candidate,
                        assetIdentityTexts(candidate.metadata()),
                        assetContentTexts(candidate.metadata(), candidate.hit()),
                        candidate.hit().score()
                    ))
                    .toList();
                // Scores are comparable within a query unit. Keep each unit's best candidates
                // so a broad phrase cannot discard a separate, explicit target.
                AssetRelevanceRanker.rankTop(semanticQuery, qualityCandidates).forEach(ranked -> {
                    String id = ranked.value().hit().id();
                    RankedAssetHit candidate = new RankedAssetHit(ranked, semanticQuery);
                    bestByAssetId.merge(id, candidate,
                        (current, replacement) -> replacement.ranked().score() > current.ranked().score()
                            ? replacement : current);
                });
            }
            List<RankedAssetHit> ranked = bestByAssetId.values().stream()
                .sorted(Comparator.comparingDouble((RankedAssetHit item) -> item.ranked().score()).reversed())
                .toList();
            List<Map<String, Object>> luceneMatchedAll = ranked.stream()
                .map(item -> {
                    Map<String,Object> result = new LinkedHashMap<>(annotateSearchHit(item.ranked().value().metadata(), item.ranked().value().hit(),
                        item.ranked(), item.retrievalVariant()));
                    result.put("retrievalBatches", batchEvidence.getOrDefault(item.ranked().value().hit().id(), List.of()));
                    return result;
                })
                .toList();
            List<Map<String, Object>> luceneMatched = applyLimit(luceneMatchedAll, limit);
            if (!luceneMatched.isEmpty()) {
                log.info("asset_query lucene search assetType={} filters={} registryCandidates={} luceneHits={} qualifiedAssetHits={} returned={} hitIds={}",
                    assetType, compactFilters(filters), assets.size(), hitCount, ranked.size(), luceneMatched.size(),
                    applyLimit(ranked.stream().map(item -> item.ranked().value().hit().id()).toList(), limit));
                return luceneMatched;
            }
            AssetFallback fallback = registryFallbackAssets(assets, filters, limit);
            log.info("asset_query lucene empty fallback assetType={} filters={} registryCandidates={} luceneHits={} qualifiedAssetHits=0 fallbackReturned={} fuzzyFallbackUsed={}",
                assetType, compactFilters(filters), assets.size(), hitCount, fallback.assets().size(), fallback.fuzzyUsed());
            return fallback.assets();

        }
    }

    private boolean hasExplicitAssetName(Map<String, Object> filters) {
        return text(firstValue(filters, "assetName", "asset_name", "name")) != null;
    }

    private AssetFallback registryFallbackAssets(List<Map<String, Object>> assets, Map<String, Object> filters, int limit) {
        List<Map<String, Object>> exact = hasContextFilter(filters)
            ? assets.stream()
                .filter(asset -> matches(asset, filters))
                .toList()
            : List.of();
        if (!exact.isEmpty()) {
            if (hasRetrievalFilter(filters) && !hasExplicitAssetName(filters)) {
                return new AssetFallback(rankRegistryAssets(exact, filters, limit), false);
            }
            return new AssetFallback(applyLimit(exact, limit), false);
        }
        List<Map<String, Object>> fuzzy = fuzzyAssetNameFallback(assets, filters, limit);
        if (!fuzzy.isEmpty()) {
            return new AssetFallback(fuzzy, !fuzzy.isEmpty());
        }
        if (hasRetrievalFilter(filters) && !hasExplicitAssetName(filters)) {
            return new AssetFallback(rankRegistryAssets(assets, filters, limit), false);
        }
        if (hasContextFilter(filters) || hasRetrievalFilter(filters)) {
            return new AssetFallback(List.of(), false);
        }
        return new AssetFallback(applyLimit(assets, limit), false);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> annotateSearchHit(Map<String, Object> metadata,
                                                  LuceneMcpSearchService.SearchHit hit,
                                                  AssetRelevanceRanker.Ranked<?> relevance,
                                                  String retrievalVariant) {
        if (metadata == null || hit == null) {
            return null;
        }
        Map<String, Object> annotated = new LinkedHashMap<>(metadata);
        Map<String, Object> routingHints = metadata.get("routingHints") instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        double rawScore = hit.score();
        routingHints.put("assetSelection", mapOf(
            "strategy", "asset_provider_score_v3",
            "source", hit.source() == null ? "asset_index" : hit.source(),
            "score", Math.round(rawScore * 1000.0D) / 1000.0D,
            "normalizedScore", round(relevance.normalizedBackendScore()),
            "finalScore", round(relevance.score()),
            "queryCoverage", round(relevance.coverage()),
            "matchedTerms", relevance.matchedTerms(),
            "queryTerms", relevance.queryTerms(),
            "retrievalVariant", retrievalVariant,
            "reasons", hit.reasons()
        ));
        annotated.put("routingHints", routingHints);
        return annotated;
    }

    private List<Map<String, Object>> rankRegistryAssets(List<Map<String, Object>> assets,
                                                         Map<String, Object> filters,
                                                         int limit) {
        List<AssetRelevanceRanker.Candidate<Map<String, Object>>> candidates = safeList(assets).stream()
            .map(asset -> new AssetRelevanceRanker.Candidate<>(
                asset, assetIdentityTexts(asset), assetContentTexts(asset, null), 0.0D))
            .toList();
        List<String> variants = retrievalPlan(filters).queries();
        List<String> queries = variants.isEmpty() ? java.util.Collections.singletonList(null) : variants;
        Map<String, RankedRegistryAsset> bestByAssetId = new LinkedHashMap<>();
        for (String query : queries) {
            AssetRelevanceRanker.rankTop(query, candidates).forEach(ranked -> {
                String id = assetId(ranked.value());
                if (id == null) return;
                RankedRegistryAsset candidate = new RankedRegistryAsset(ranked, query);
                bestByAssetId.merge(id, candidate,
                    (current, replacement) -> replacement.ranked().score() > current.ranked().score()
                        ? replacement : current);
            });
        }
        List<RankedRegistryAsset> ranked = bestByAssetId.values().stream()
            .sorted(Comparator.comparingDouble((RankedRegistryAsset item) -> item.ranked().score()).reversed())
            .toList();
        return applyLimit(ranked.stream()
            .map(item -> annotateRegistryQuality(item.ranked().value(), item.ranked(), item.retrievalVariant()))
            .toList(), limit);
    }

    private DiscoveryQueryPlan retrievalPlan(Map<String, Object> filters) {
        DiscoveryQueryPlan source = DiscoveryQueryPlan.from(filters);
        if (businessTermNormalizer == null) return source;
        return DiscoveryQueryPlan.from(filters, businessTermNormalizer.expandQueries(source.queries()));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> annotateRegistryQuality(Map<String, Object> metadata,
                                                        AssetRelevanceRanker.Ranked<?> relevance,
                                                        String retrievalVariant) {
        Map<String, Object> annotated = new LinkedHashMap<>(metadata);
        Map<String, Object> routingHints = metadata.get("routingHints") instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        routingHints.put("assetSelection", mapOf(
            "strategy", "asset_registry_score_v3",
            "source", "asset_registry",
            "finalScore", round(relevance.score()),
            "queryCoverage", round(relevance.coverage()),
            "matchedTerms", relevance.matchedTerms(),
            "queryTerms", relevance.queryTerms(),
            "retrievalVariant", retrievalVariant
        ));
        annotated.put("routingHints", routingHints);
        return annotated;
    }

    private List<String> assetIdentityTexts(Map<String, Object> metadata) {
        Map<?, ?> asset = assetNode(metadata);
        return List.of(
            safeText(asset.get("id")),
            safeText(asset.get("name")),
            safeText(asset.get("displayName")),
            safeText(asset.get("toolName"))
        );
    }

    private List<String> assetContentTexts(Map<String, Object> metadata,
                                           LuceneMcpSearchService.SearchHit hit) {
        List<String> texts = new ArrayList<>();
        Map<?, ?> asset = assetNode(metadata);
        texts.add(safeText(metadata == null ? null : metadata.get("assetType")));
        texts.add(safeText(asset.get("environment")));
        texts.add(safeText(metadata == null ? null : metadata.get("routingHints")));
        texts.add(safeText(metadata == null ? null : metadata.get("capabilities")));
        if (hit != null) {
            texts.addAll(List.of(
                safeText(hit.database()), safeText(hit.table()), safeText(hit.fullPath()),
                safeText(hit.tableComment()), safeText(hit.databaseComment()), safeText(hit.name()),
                safeText(hit.description()), safeText(hit.category()), safeText(hit.dbType())
            ));
        }
        return texts;
    }

    private String safeText(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private double round(double value) {
        return Math.round(value * 1000.0D) / 1000.0D;
    }

    private AssetSelection applyBoundAssetSelection(Map<String, Object> arguments,
                                                    List<Map<String, Object>> assets,
                                                    List<Map<String, Object>> matched,
                                                    String assetType) {
        Map<String, Object> defaultAsset = defaultDataAsset(arguments);
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("strategy", "BOUND_ASSET_ONLY");
        audit.put("assetSearchCalled", true);
        audit.put("searchReturnedCount", matched == null ? 0 : matched.size());
        audit.put("fallbackTriggered", false);
        audit.put("fallbackReason", null);

        if (defaultAsset.isEmpty() || !booleanValue(defaultAsset.get("enabled"), true)) {
            audit.put("finalSource", "search");
            return new AssetSelection(matched == null ? List.of() : matched, audit);
        }
        Map<String, Object> boundAsset = findDefaultAsset(assets, defaultAsset, assetType);
        if (boundAsset == null) {
            audit.put("finalSource", "none");
            audit.put("bindingApplied", false);
            audit.put("bindingError", "bound_asset_not_found_or_type_mismatch");
            audit.put("defaultDataAsset", defaultAsset);
            return new AssetSelection(List.of(), audit);
        }
        audit.put("finalSource", "boundDataAsset");
        audit.put("bindingApplied", true);
        audit.put("defaultDataAsset", defaultAsset);
        audit.put("selectedAsset", assetSummary(boundAsset));
        log.info("asset_query bound asset enforced assetType={} selected={} searchReturned={}",
            assetType, assetSummary(boundAsset), matched == null ? 0 : matched.size());
        return new AssetSelection(List.of(annotateBoundAsset(boundAsset)), audit);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> defaultDataAsset(Map<String, Object> arguments) {
        Object value = firstValue(arguments, "defaultDataAsset", "default_data_asset");
        if (value instanceof Map<?, ?> map) {
            return new LinkedHashMap<>((Map<String, Object>) map);
        }
        return Map.of();
    }

    private Map<String, Object> findDefaultAsset(List<Map<String, Object>> assets,
                                                 Map<String, Object> defaultAsset,
                                                 String requestedAssetType) {
        String defaultAssetType = normalizeDefaultAssetType(text(defaultAsset.get("assetType")));
        if (requestedAssetType != null && defaultAssetType != null && !equalsNormalized(requestedAssetType, defaultAssetType)) {
            return null;
        }
        String assetId = text(firstValue(defaultAsset, "assetId", "id"));
        String assetName = text(firstValue(defaultAsset, "assetName", "name"));
        for (Map<String, Object> asset : safeList(assets)) {
            if (defaultAssetType != null && !equalsNormalized(defaultAssetType, asset.get("assetType"))) {
                continue;
            }
            Map<?, ?> node = assetNode(asset);
            if (assetId != null && equalsNormalized(assetId, node.get("id"))) {
                return asset;
            }
            if (assetName != null && assetNameMatches(node, assetName)) {
                return asset;
            }
        }
        return null;
    }

    private String normalizeDefaultAssetType(String assetType) {
        String normalized = normalize(assetType);
        if (normalized == null) {
            return "sql_datasource";
        }
        return switch (normalized) {
            case "database", "db", "datasource", "sql", "sql_datasource" -> "sql_datasource";
            case "http", "http_endpoint", "api" -> "http_endpoint";
            case "ssh", "host", "ssh_host" -> "ssh_host";
            default -> normalized;
        };
    }

    @SuppressWarnings("unchecked")
    private Map<?, ?> assetNode(Map<String, Object> metadata) {
        return metadata != null && metadata.get("asset") instanceof Map<?, ?> map
            ? (Map<String, Object>) map
            : Map.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> annotateBoundAsset(Map<String, Object> metadata) {
        Map<String, Object> annotated = new LinkedHashMap<>(metadata);
        Map<String, Object> routingHints = metadata.get("routingHints") instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        routingHints.put("assetSelection", mapOf(
            "strategy", "BOUND_ASSET_ONLY",
            "source", "boundDataAsset",
            "bindingApplied", true,
            "fallbackTriggered", false
        ));
        annotated.put("routingHints", routingHints);
        return annotated;
    }

    private Map<String, Object> assetSummary(Map<String, Object> metadata) {
        Map<?, ?> asset = assetNode(metadata);
        return mapOf(
            "assetId", asset.get("id"),
            "assetName", firstText(text(asset.get("displayName")), text(asset.get("name"))),
            "assetType", metadata == null ? null : metadata.get("assetType"),
            "enabled", asset.get("enabled")
        );
    }

    private LuceneMcpSearchService.AssetSearchRequest assetSearchRequest(String assetType,
                                                                         String technicalType,
                                                                         Map<String, Object> filters,
                                                                         String semanticQuery,
                                                                         int limit) {
        return new LuceneMcpSearchService.AssetSearchRequest(
            assetIndexType(assetType, technicalType),
            firstText(text(firstValue(filters, "assetName", "asset_name", "name")), semanticQuery),
            text(firstValue(filters, "env", "environment")),
            text(firstValue(filters, "databaseType", "dbType", "dialect")),
            contextTokens(filters),
            limit
        );
    }

    private List<List<LuceneMcpSearchService.SearchHit>> assetSearchHits(
        String assetType, String technicalType, Map<String, Object> filters, List<String> queries, int limit,
        Map<String, Map<String, Object>> candidates) {
        if (!equalsNormalized(assetType, "http_endpoint") || technicalType != null) {
            return assetSearchHitsForType(assetType, technicalType, filters, queries, limit, candidates.keySet());
        }
        // The registry stores ordinary HTTP and microservice endpoints in separate physical indexes.
        Map<String, Set<String>> idsByType = new LinkedHashMap<>();
        candidates.forEach((id, metadata) -> {
            Map<?, ?> capabilities = metadata.get("capabilities") instanceof Map<?, ?> map ? map : Map.of();
            var type = HttpEndpointTechnicalType.from(text(capabilities.get("technicalType")));
            idsByType.computeIfAbsent(type.name(), key -> new LinkedHashSet<>()).add(id);
        });
        List<List<LuceneMcpSearchService.SearchHit>> merged = new ArrayList<>();
        for (int i = 0; i < queries.size(); i++) merged.add(new ArrayList<>());
        idsByType.forEach((type, ids) -> {
            var typedHits = assetSearchHitsForType(assetType, type, filters, queries, limit, ids);
            for (int i = 0; i < queries.size(); i++) merged.get(i).addAll(typedHits.get(i));
        });
        return merged;
    }

    private List<List<LuceneMcpSearchService.SearchHit>> assetSearchHitsForType(
        String assetType, String technicalType, Map<String, Object> filters, List<String> queries, int limit,
        Set<String> candidateIds) {
        var requests = queries.stream().map(query -> assetSearchRequest(assetType, technicalType, filters, query, limit)).toList();
        if (candidateIds.isEmpty()) return requests.stream().map(request -> List.<LuceneMcpSearchService.SearchHit>of()).toList();
        if (queries.size() > 1 && luceneSearchService.supportsIndependentBatches()) {
            return luceneSearchService.searchAssetBatches(requests, candidateIds);
        }
        return requests.stream().map(request -> luceneSearchService.searchAssets(request).stream()
            .filter(hit -> hit != null && candidateIds.contains(hit.id())).toList()).toList();
    }

    private String assetIndexType(String assetType, String technicalType) {
        if (!equalsNormalized(assetType, "http_endpoint") || technicalType == null) return normalize(assetType);
        return HttpEndpointTechnicalType.from(technicalType) == HttpEndpointTechnicalType.MICROSERVICE
            ? com.chatchat.mcpserver.search.index.McpAssetLuceneIndexService.MICROSERVICE_ASSET_INDEX_TYPE
            : com.chatchat.mcpserver.search.index.McpAssetLuceneIndexService.HTTP_ASSET_INDEX_TYPE;
    }

    @SuppressWarnings("unchecked")
    private LuceneMcpSearchService.AssetDoc assetDoc(Map<String, Object> metadata) {
        Map<String, Object> asset = metadata == null || !(metadata.get("asset") instanceof Map<?, ?> map)
            ? Map.of()
            : (Map<String, Object>) map;
        Map<String, Object> routingHints = metadata == null || !(metadata.get("routingHints") instanceof Map<?, ?> map)
            ? Map.of()
            : (Map<String, Object>) map;
        Map<String, Object> capabilities = metadata == null || !(metadata.get("capabilities") instanceof Map<?, ?> map)
            ? Map.of()
            : (Map<String, Object>) map;
        return new LuceneMcpSearchService.AssetDoc(
            text(asset.get("id")),
            text(metadata == null ? null : metadata.get("assetType")),
            text(asset.get("name")),
            text(asset.get("displayName")),
            text(asset.get("toolName")),
            text(asset.get("environment")),
            text(capabilities.get("databaseType")),
            labels(routingHints.get("labels")),
            "asset_query"
        );
    }

    @SuppressWarnings("unchecked")
    private String assetId(Map<String, Object> metadata) {
        if (metadata == null || !(metadata.get("asset") instanceof Map<?, ?> map)) {
            return null;
        }
        return text(((Map<String, Object>) map).get("id"));
    }

    private List<Map<String, Object>> allAssets(String assetType, String technicalType) {
        List<Map<String, Object>> assets = new ArrayList<>();
        if (assetType == null || equalsNormalized(assetType, "ssh_host")) {
            assets.addAll(safeList(hostConfigService.listEnabled()).stream().map(assetMetadataFactory::sshAsset).toList());
        }
        if (assetType == null || equalsNormalized(assetType, "sql_datasource")) {
            assets.addAll(safeList(datasourceConfigService.listEnabled()).stream().map(assetMetadataFactory::sqlDatasource).toList());
        }
        if (assetType == null || equalsNormalized(assetType, "http_endpoint")) {
            assets.addAll(safeList(httpEndpointConfigService.listEnabled()).stream()
                .filter(endpoint -> matchesTechnicalType(endpoint, technicalType))
                .map(assetMetadataFactory::httpEndpoint)
                .toList());
        }
        return assets;
    }

    private List<Map<String, Object>> allRegisteredAssets(String assetType, String technicalType) {
        List<Map<String, Object>> assets = new ArrayList<>();
        if (assetType == null || equalsNormalized(assetType, "ssh_host")) {
            assets.addAll(safeList(hostConfigService.listAll()).stream().map(assetMetadataFactory::sshAsset).toList());
        }
        if (assetType == null || equalsNormalized(assetType, "sql_datasource")) {
            assets.addAll(safeList(datasourceConfigService.listAll()).stream().map(assetMetadataFactory::sqlDatasource).toList());
        }
        if (assetType == null || equalsNormalized(assetType, "http_endpoint")) {
            assets.addAll(safeList(httpEndpointConfigService.listAll()).stream()
                .filter(endpoint -> matchesTechnicalType(endpoint, technicalType))
                .map(assetMetadataFactory::httpEndpoint)
                .toList());
        }
        return assets;
    }

    private List<Map<String, Object>> unavailableAssets(String assetType,
                                                        String technicalType,
                                                        Map<String, Object> filters,
                                                        int limit) {
        if (!hasContextFilter(filters)) {
            return List.of();
        }
        return allRegisteredAssets(assetType, technicalType).stream()
            .filter(asset -> matches(asset, filters))
            .filter(asset -> {
                Object assetNode = asset.get("asset");
                return assetNode instanceof Map<?, ?> map && !Boolean.TRUE.equals(map.get("enabled"));
            })
            .map(this::unavailableAssetSummary)
            .collect(java.util.stream.Collectors.collectingAndThen(
                java.util.stream.Collectors.toList(),
                values -> applyLimit(values, limit)
            ));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> unavailableAssetSummary(Map<String, Object> metadata) {
        Map<String, Object> asset = metadata == null || !(metadata.get("asset") instanceof Map<?, ?> map)
            ? Map.of()
            : new LinkedHashMap<>((Map<String, Object>) map);
        return mapOf(
            "schemaVersion", AssetMetadataFactory.SCHEMA_VERSION,
            "kind", "asset_unavailable",
            "assetType", metadata == null ? null : metadata.get("assetType"),
            "asset", asset,
            "availability", mapOf(
                "available", false,
                "reason", "registered_but_disabled_or_not_published",
                "nextAction", "Enable and publish this asset before executing tools against it."
            )
        );
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> filters(Map<String, Object> arguments) {
        Map<String, Object> filters = new LinkedHashMap<>();
        if (arguments == null || arguments.isEmpty()) {
            return filters;
        }
        Object rawFilters = arguments.get("filters");
        if (rawFilters instanceof Map<?, ?> map) {
            filters.putAll((Map<String, Object>) map);
        }
        Object context = firstValue(arguments, "executionContext", "mcpExecutionContext");
        if (context instanceof Map<?, ?> map) {
            filters.putAll((Map<String, Object>) map);
        }
        Object looseContext = arguments.get("context");
        if (looseContext instanceof Map<?, ?> map) {
            filters.putAll((Map<String, Object>) map);
        } else if (looseContext != null && !String.valueOf(looseContext).isBlank()) {
            filters.putIfAbsent("service", String.valueOf(looseContext).trim());
        }
        for (String key : CONTEXT_FILTER_KEYS) {
            if (arguments.get(key) != null) {
                filters.putIfAbsent(key, arguments.get(key));
            }
        }
        for (String key : RETRIEVAL_FILTER_KEYS) {
            if (arguments.get(key) != null) {
                filters.putIfAbsent(key, arguments.get(key));
            }
        }
        normalizeFilterAliases(filters);
        return filters;
    }

    private String technicalType(Map<String, Object> arguments, String assetType) {
        String value = text(firstValue(arguments, "technicalType", "technical_type"));
        if (!equalsNormalized(assetType, "http_endpoint")) {
            if (value != null) {
                throw new IllegalArgumentException("technicalType is only valid for http_endpoint asset queries");
            }
            return null;
        }
        return value == null ? null : HttpEndpointTechnicalType.from(value).name();
    }

    private boolean matchesTechnicalType(HttpEndpointConfig endpoint, String technicalType) {
        return technicalType == null
            || HttpEndpointTechnicalType.from(endpoint.getTechnicalType()).name().equals(technicalType);
    }

    /**
     * Normalize protocol field spellings before validation and matching. Model/runtime clients may
     * legally emit camelCase, snake_case, or canonical lowercase names from allowedFilterFields;
     * all of them must resolve to the same logical field.
     */
    private void normalizeFilterAliases(Map<String, Object> filters) {
        if (filters == null || filters.isEmpty()) {
            return;
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        filters.forEach((key, value) -> normalized.putIfAbsent(canonicalFilterKey(key), value));
        filters.clear();
        filters.putAll(normalized);
    }

    private String canonicalFilterKey(String key) {
        if (key == null || key.isBlank()) {
            return key;
        }
        String canonical = key.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return switch (canonical) {
            case "assetname" -> "assetName";
            case "environment" -> "env";
            case "targettype" -> "targetType";
            case "databasetype" -> "databaseType";
            case "dbtype" -> "dbType";
            case "databaserole" -> "databaseRole";
            case "retrievalsignals" -> "retrievalSignals";
            case "queryterms" -> "queryTerms";
            case "searchterms" -> "searchTerms";
            case "bilingualintent" -> "bilingualIntent";
            case "bilingualquery" -> "bilingualQuery";
            case "intentzh" -> "intentZh";
            case "intenten" -> "intentEn";
            case "intentaliases" -> "intentAliases";
            case "intentcandidates" -> "intentCandidates";
            case "datasourceid" -> "datasourceId";
            case "jdbcurl" -> "jdbcUrl";
            case "connectionstring" -> "connectionString";
            case "endpointid" -> "endpointId";
            case "ipaddress" -> "ipAddress";
            default -> key;
        };
    }

    private boolean matches(Map<String, Object> assetMetadata, Map<String, Object> filters) {
        Map<?, ?> asset = (Map<?, ?>) assetMetadata.get("asset");
        Map<?, ?> routingHints = (Map<?, ?>) assetMetadata.get("routingHints");
        List<String> labels = labels(routingHints == null ? null : routingHints.get("labels"));
        String env = text(firstValue(filters, "env", "environment"));
        if (env != null && !equalsNormalized(env, asset == null ? null : asset.get("environment"))) {
            return false;
        }
        String assetName = text(firstValue(filters, "assetName", "asset_name", "name"));
        if (assetName != null && !assetNameMatches(asset, assetName)) {
            return false;
        }
        return contextTokens(filters).stream().allMatch(token -> labelMatches(labels, token));
    }

    private List<Map<String, Object>> fuzzyAssetNameFallback(List<Map<String, Object>> assets,
                                                            Map<String, Object> filters,
                                                            int limit) {
        String requestedAssetName = firstText(
            text(firstValue(filters, "assetName", "asset_name", "name")),
            retrievalText(filters)
        );
        if (requestedAssetName == null) {
            return List.of();
        }
        List<AssetNameCandidate> candidates = assets.stream()
            .filter(asset -> nonNameFiltersMatch(asset, filters))
            .map(asset -> assetNameCandidate(asset, requestedAssetName))
            .filter(candidate -> candidate.score() >= FUZZY_NAME_MIN_SCORE)
            .sorted(Comparator.comparingDouble(AssetNameCandidate::score).reversed())
            .toList();
        if (candidates.isEmpty()) {
            return List.of();
        }
        AssetNameCandidate best = candidates.get(0);
        if (candidates.size() > 1 && best.score() - candidates.get(1).score() < FUZZY_NAME_NEAR_TIE_DELTA) {
            log.info("asset_query fuzzy name fallback ambiguous requestedAssetName={} bestScore={} secondScore={} candidateCount={}",
                requestedAssetName, best.score(), candidates.get(1).score(), candidates.size());
            return List.of();
        }
        return candidates.stream()
            .limit(effectiveLimit(limit, candidates.size()))
            .map(candidate -> annotateFuzzyMatch(candidate.asset(), requestedAssetName, candidate.field(), candidate.score()))
            .toList();
    }

    private boolean nonNameFiltersMatch(Map<String, Object> assetMetadata, Map<String, Object> filters) {
        Map<?, ?> asset = (Map<?, ?>) assetMetadata.get("asset");
        Map<?, ?> routingHints = (Map<?, ?>) assetMetadata.get("routingHints");
        List<String> labels = labels(routingHints == null ? null : routingHints.get("labels"));
        String env = text(firstValue(filters, "env", "environment"));
        if (env != null && !equalsNormalized(env, asset == null ? null : asset.get("environment"))) {
            return false;
        }
        return contextTokens(filters).stream().allMatch(token -> labelMatches(labels, token));
    }

    private AssetNameCandidate assetNameCandidate(Map<String, Object> metadata, String requestedAssetName) {
        Map<?, ?> asset = metadata == null || !(metadata.get("asset") instanceof Map<?, ?> map) ? Map.of() : map;
        AssetNameCandidate best = new AssetNameCandidate(metadata, null, 0.0D);
        for (String field : List.of("name", "displayName", "toolName")) {
            Object value = asset.get(field);
            double score = nameSimilarity(requestedAssetName, value == null ? null : String.valueOf(value));
            if (score > best.score()) {
                best = new AssetNameCandidate(metadata, field, score);
            }
        }
        return best;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> annotateFuzzyMatch(Map<String, Object> metadata,
                                                   String requestedAssetName,
                                                   String matchedField,
                                                   double score) {
        Map<String, Object> annotated = new LinkedHashMap<>(metadata);
        Map<String, Object> routingHints = metadata.get("routingHints") instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
        routingHints.put("assetQueryMatch", mapOf(
            "strategy", "fuzzy_name_unique_candidate",
            "requestedAssetName", requestedAssetName,
            "matchedField", matchedField,
            "score", Math.round(score * 1000.0D) / 1000.0D,
            "confidence", "low",
            "reviewHint", "Matched only after exact assetName filtering returned no result; prefer canonical assets[].asset.name in downstream executionContext."
        ));
        annotated.put("routingHints", routingHints);
        return annotated;
    }

    private double nameSimilarity(String queryValue, String assetValue) {
        String query = normalizeForSimilarity(queryValue);
        String assetName = normalizeForSimilarity(assetValue);
        if (query == null || assetName == null) {
            return 0.0D;
        }
        if (query.equals(assetName)) {
            return 1.0D;
        }
        return Math.max(longestCommonSubstringScore(query, assetName), diceGramScore(query, assetName));
    }

    private double longestCommonSubstringScore(String left, String right) {
        int best = 0;
        int[] previous = new int[right.length() + 1];
        for (int i = 1; i <= left.length(); i++) {
            int[] current = new int[right.length() + 1];
            for (int j = 1; j <= right.length(); j++) {
                if (left.charAt(i - 1) == right.charAt(j - 1)) {
                    current[j] = previous[j - 1] + 1;
                    best = Math.max(best, current[j]);
                }
            }
            previous = current;
        }
        return best == 0 ? 0.0D : (2.0D * best) / (left.length() + right.length());
    }

    private double diceGramScore(String left, String right) {
        Set<String> leftGrams = grams(left);
        Set<String> rightGrams = grams(right);
        if (leftGrams.isEmpty() || rightGrams.isEmpty()) {
            return 0.0D;
        }
        long overlap = leftGrams.stream().filter(rightGrams::contains).count();
        return (2.0D * overlap) / (leftGrams.size() + rightGrams.size());
    }

    private Set<String> grams(String value) {
        Set<String> grams = new LinkedHashSet<>();
        if (value == null || value.isBlank()) {
            return grams;
        }
        if (value.length() == 1) {
            grams.add(value);
            return grams;
        }
        for (int index = 0; index < value.length() - 1; index++) {
            grams.add(value.substring(index, index + 2));
        }
        return grams;
    }

    private String normalizeForSimilarity(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        StringBuilder normalized = new StringBuilder();
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (Character.isLetterOrDigit(ch)) {
                normalized.append(Character.toLowerCase(ch));
            }
        }
        return normalized.isEmpty() ? null : normalized.toString();
    }

    private boolean hasContextFilter(Map<String, Object> filters) {
        return CONTEXT_FILTER_KEYS.stream()
            .map(filters::get)
            .anyMatch(value -> value != null && !String.valueOf(value).isBlank());
    }

    private boolean hasRetrievalFilter(Map<String, Object> filters) {
        return RETRIEVAL_FILTER_KEYS.stream()
            .map(filters::get)
            .anyMatch(value -> value != null && !String.valueOf(value).isBlank());
    }

    private List<String> contextTokens(Map<String, Object> filters) {
        List<String> tokens = new ArrayList<>();
        for (String key : List.of(
            "cluster",
            "namespace",
            "target",
            "targetType",
            "target_type",
            "database",
            "databaseType",
            "dbType",
            "dialect",
            "databaseRole",
            "database_role",
            "service",
            "labels"
        )) {
            Object value = filters.get(key);
            if (value instanceof List<?> list) {
                list.forEach(item -> addToken(tokens, item));
            } else {
                addToken(tokens, value);
            }
        }
        return tokens.stream().distinct().toList();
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

    private boolean labelMatches(List<String> labels, String token) {
        String normalized = normalize(token);
        if (normalized == null) {
            return false;
        }
        return labels.stream().anyMatch(label -> label.equals(normalized) || label.endsWith(":" + normalized));
    }

    private boolean assetNameMatches(Map<?, ?> asset, String assetName) {
        if (asset == null || assetName == null || assetName.isBlank()) {
            return false;
        }
        return equalsNormalized(assetName, asset.get("name"))
            || equalsNormalized(assetName, asset.get("displayName"))
            || equalsNormalized(assetName, asset.get("toolName"))
            || assetNameAppearsInQuery(assetName, asset.get("name"))
            || assetNameAppearsInQuery(assetName, asset.get("displayName"))
            || assetNameAppearsInQuery(assetName, asset.get("toolName"));
    }

    private boolean assetNameAppearsInQuery(String queryValue, Object assetValue) {
        String query = normalize(queryValue);
        String assetName = normalize(assetValue == null ? null : String.valueOf(assetValue));
        if (query == null || assetName == null || assetName.length() < 3 || query.equals(assetName)) {
            return false;
        }
        Pattern pattern = Pattern.compile("(^|[^a-z0-9_-])" + Pattern.quote(assetName) + "($|[^a-z0-9_-])");
        return pattern.matcher(query).find();
    }

    private String view(Map<String, Object> arguments) {
        String view = text(firstValue(arguments, "view"));
        return equalsNormalized(view, "system") ? "system" : "model";
    }

    private int limit(Map<String, Object> arguments) {
        Object value = firstValue(arguments, "limit", "maxResults");
        if (value == null) {
            return DEFAULT_LIMIT;
        }
        try {
            int parsed = Integer.parseInt(String.valueOf(value));
            return parsed > 0 ? parsed : DEFAULT_LIMIT;
        } catch (NumberFormatException ignored) {
            return DEFAULT_LIMIT;
        }
    }

    private boolean unlimited(int limit) {
        return limit <= 0;
    }

    private Object limitValue(int limit) {
        return unlimited(limit) ? "unlimited" : limit;
    }

    private int searchLimit(int limit, int fallbackSize) {
        return unlimited(limit)
            ? Math.max(1, fallbackSize)
            : AssetRelevanceRanker.expandedLimit(limit, Math.max(1, fallbackSize));
    }

    private int effectiveLimit(int limit, int size) {
        return unlimited(limit) ? Math.max(0, size) : Math.max(1, limit);
    }

    private <T> List<T> applyLimit(List<T> values, int limit) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        if (unlimited(limit)) {
            return values;
        }
        return values.stream().limit(limit).toList();
    }

    private void rejectConcreteTargetFields(Map<String, Object> filters) {
        for (String field : CONCRETE_TARGET_FIELDS) {
            Object value = filters.get(field);
            if (value != null && !String.valueOf(value).isBlank()) {
                throw new IllegalArgumentException("Concrete target field is not allowed in asset_query: " + field);
            }
        }
    }

    private Map<String, Object> compactFilters(Map<String, Object> filters) {
        Map<String, Object> compact = new LinkedHashMap<>();
        CONTEXT_FILTER_KEYS.forEach(key -> {
            Object value = filters.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                compact.put(key, value);
            }
        });
        RETRIEVAL_FILTER_KEYS.forEach(key -> {
            Object value = filters.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                compact.put(key, value);
            }
        });
        return compact;
    }

    private String retrievalText(Map<String, Object> filters) {
        if (filters == null || filters.isEmpty()) {
            return null;
        }
        List<String> terms = new ArrayList<>();
        for (String key : RETRIEVAL_FILTER_KEYS) {
            Object value = filters.get(key);
            if (value instanceof List<?> list) {
                list.forEach(item -> addRetrievalValue(terms, item));
            } else {
                addRetrievalValue(terms, value);
            }
        }
        return terms.isEmpty() ? null : String.join(" ", new LinkedHashSet<>(terms));
    }

    private void addRetrievalValue(List<String> terms, Object value) {
        if (value instanceof Map<?, ?> map) {
            addRawText(terms, firstValueMap(map, "intent", "query", "term", "text", "label", "name"));
            return;
        }
        addRawText(terms, value);
    }

    private Object firstValueMap(Map<?, ?> map, String... keys) {
        if (map == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return value;
            }
        }
        return null;
    }

    private void addRawText(List<String> terms, Object value) {
        if (value == null) {
            return;
        }
        String text = String.valueOf(value).trim();
        if (!text.isBlank()) {
            terms.add(text);
        }
    }

    private Map<String, Object> emptyResultAdvice(Map<String, Object> filters, List<Map<String, Object>> unavailableAssets) {
        boolean hasUnavailable = unavailableAssets != null && !unavailableAssets.isEmpty();
        return mapOf(
            "reason", hasUnavailable
                ? "A registered asset matched the filters, but it is disabled or not published."
                : "No enabled and published asset matched the exact logical filters.",
            "doNotConclude", "Do not conclude the requested system/service does not exist solely from this empty result; it may be registered but disabled or not published.",
            "doNotInvent", "Do not invent or transform service labels such as service:<topic> from the user's natural-language intent.",
            "nextAction", hasUnavailable
                ? "Tell the user the matching asset exists but must be enabled/published before query or command execution."
                : "Ask the user to confirm the exact assetName/env/cluster/service label and whether the asset is enabled/published, or retry only with values explicitly provided by the user or returned by prior tool observations.",
            "receivedFilters", filters == null ? Map.of() : filters
        );
    }

    private Map<String, Object> broadDiscoveryAdvice(int returnedCount) {
        return mapOf(
            "reason", "No exact logical context filter was supplied, so asset_query returned redacted candidate assets.",
            "selectionPolicy", "Select an asset only when its asset.name/environment/capabilities clearly match the user request; otherwise ask for assetName/env/cluster/service.",
            "templateHint", "For execution-template questions, prefer assets whose capabilities.allowedCommandTemplates[].templateId, allowedCommandTemplateIds[], authorizedSqlTemplates[], or authorizedHttpTemplates[] contains a matching registered template id.",
            "returnedCount", returnedCount
        );
    }

    private Object firstValue(Map<String, Object> map, String... keys) {
        if (map == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return value;
            }
        }
        return null;
    }

    private void addToken(List<String> tokens, Object value) {
        String token = normalize(value == null ? null : String.valueOf(value));
        if (token != null) {
            tokens.add(token);
        }
    }

    private String text(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }

    private boolean booleanValue(Object value, boolean fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        String text = String.valueOf(value).trim();
        if (text.isBlank()) {
            return fallback;
        }
        return "true".equalsIgnoreCase(text) || "1".equals(text) || "yes".equalsIgnoreCase(text);
    }

    private Double optionalNumber(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            double result = number.doubleValue();
            return Double.isFinite(result) ? result : null;
        }
        try {
            double result = Double.parseDouble(String.valueOf(value).trim());
            return Double.isFinite(result) ? result : null;
        } catch (NumberFormatException ex) {
            return null;
        }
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

    private boolean equalsNormalized(Object first, Object second) {
        String left = normalize(first == null ? null : String.valueOf(first));
        String right = normalize(second == null ? null : String.valueOf(second));
        return left != null && left.equals(right);
    }

    private String normalize(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private <T> List<T> safeList(List<T> values) {
        return values == null ? List.of() : values;
    }

    private Map<String, Object> mapOf(Object... values) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index + 1 < values.length; index += 2) {
            map.put(String.valueOf(values[index]), values[index + 1]);
        }
        return map;
    }

    private record AssetFallback(List<Map<String, Object>> assets, boolean fuzzyUsed) {
    }

    private record AssetSelection(List<Map<String, Object>> assets, Map<String, Object> audit) {
    }

    private record AssetNameCandidate(Map<String, Object> asset, String field, double score) {
    }

    private record AssetHitCandidate(Map<String, Object> metadata, LuceneMcpSearchService.SearchHit hit) {
    }

    private record RankedAssetHit(AssetRelevanceRanker.Ranked<AssetHitCandidate> ranked,
                                  String retrievalVariant) {
    }

    private record RankedRegistryAsset(AssetRelevanceRanker.Ranked<Map<String, Object>> ranked,
                                       String retrievalVariant) {
    }
}
