package com.chatchat.knowledgebase.search.index.infrastructure.opensearch;

import com.chatchat.knowledgebase.search.config.SearchProperties;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.chatchat.common.retrieval.embedding.EmbeddingResponse;
import com.chatchat.common.retrieval.embedding.EmbeddingSpace;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
@RequiredArgsConstructor
public class OpenSearchEmbeddingClient {

    private static final long INCOMPATIBLE_DIMENSION_BACKOFF_MS = Duration.ofMinutes(5).toMillis();
    private static final int MAX_CACHE_ENTRIES = 512;

    private final SearchProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder().build();
    private final Map<String, Long> incompatibleDimensionUntil = new ConcurrentHashMap<>();
    private final Set<String> dimensionParameterUnsupported = ConcurrentHashMap.newKeySet();
    private final Map<String, List<Float>> embeddingCache = java.util.Collections.synchronizedMap(
        new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, List<Float>> eldest) {
                return size() > MAX_CACHE_ENTRIES;
            }
        });

    public boolean enabled() { return enabled(snapshot()); }

    private boolean enabled(SearchProperties.OpenSearch.Embedding config) {
        return properties.isOpenSearchEngine() && endpointEnabled(config);
    }

    private boolean endpointEnabled(SearchProperties.OpenSearch.Embedding config) {
        return config.isEnabled()
            && EmbeddingSpace.acceptsEndpoint(config.getEndpoint())
            && hasText(config.getApiKey())
            && hasText(config.getModel())
            && config.getDimension() > 0;
    }

    public boolean configured() {
        SearchProperties.OpenSearch.Embedding config = snapshot();
        return config.isEnabled() && config.getDimension() > 0;
    }

    public List<Float> embed(String input) {
        return embed(input, snapshot());
    }

    public List<Float> embed(String input, SearchProperties.OpenSearch.Embedding config) {
        return enabled(config) ? embedForCatalog(input,config) : List.of();
    }

    /** Uses the published embedding endpoint independently of the search engine. */
    public List<Float> embedForCatalog(String input, SearchProperties.OpenSearch.Embedding config) {
        if (!endpointEnabled(config) || !hasText(input)) return List.of();
        String text = truncate(input.trim(), Math.max(1, config.getMaxInputChars()));
        String space = EmbeddingSpace.identity(
            config.getEndpoint(), config.getModel(), config.getDimension());
        String cacheKey = space + "|" + text;
        List<Float> cached = embeddingCache.get(cacheKey);
        if (cached != null) return cached;
        if (System.currentTimeMillis() < incompatibleDimensionUntil.getOrDefault(space, 0L)) {
            return List.of();
        }
        try {
            String capabilityKey = config.getEndpoint().trim() + "|" + config.getModel().trim();
            boolean includeDimension = shouldSendDimension(config, capabilityKey);
            HttpResponse<String> response = send(config, text, includeDimension);
            if (includeDimension && shouldRetryWithoutDimension(config, response)) {
                log.warn("Embedding endpoint rejected the dimensions parameter; retrying without it model={}", config.getModel());
                response = send(config, text, false);
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    dimensionParameterUnsupported.add(capabilityKey);
                }
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("Embedding request failed status={}", response.statusCode());
                return List.of();
            }
            var vectors = EmbeddingResponse.decode(objectMapper.readValue(response.body(), Object.class), 1, config.getDimension());
            if (vectors.isEmpty()) {
                incompatibleDimensionUntil.put(space, System.currentTimeMillis() + INCOMPATIBLE_DIMENSION_BACKOFF_MS);
                log.warn("Invalid embedding response model={}", config.getModel());
                return List.of();
            }
            List<Float> immutable = vectors.get(0);
            embeddingCache.put(cacheKey, immutable);
            return immutable;
        } catch (IOException ex) {
            log.warn("Embedding request failed errorType={}", ex.getClass().getSimpleName());
            return List.of();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Embedding request interrupted");
            return List.of();
        }
    }

    private HttpResponse<String> send(SearchProperties.OpenSearch.Embedding config,
                                      String input,
                                      boolean includeDimension) throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.getModel());
        body.put("input", input);
        if (includeDimension) {
            body.put("dimensions", config.getDimension());
        }
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(config.getEndpoint().trim()))
            .timeout(Duration.ofMillis(Math.max(1, config.getRequestTimeoutMs())))
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + config.getApiKey().trim())
            .POST(HttpRequest.BodyPublishers.ofString(json(body)))
            .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private boolean shouldSendDimension(SearchProperties.OpenSearch.Embedding config, String capabilityKey) {
        SearchProperties.OpenSearch.Embedding.DimensionRequestMode mode = config.getDimensionRequestMode();
        return switch (mode == null
            ? SearchProperties.OpenSearch.Embedding.DimensionRequestMode.AUTO : mode) {
            case ALWAYS -> true;
            case NEVER -> false;
            case AUTO -> !dimensionParameterUnsupported.contains(capabilityKey);
        };
    }

    private boolean shouldRetryWithoutDimension(SearchProperties.OpenSearch.Embedding config,
                                                HttpResponse<String> response) {
        return (config.getDimensionRequestMode() == null
            ? SearchProperties.OpenSearch.Embedding.DimensionRequestMode.AUTO : config.getDimensionRequestMode())
            == SearchProperties.OpenSearch.Embedding.DimensionRequestMode.AUTO
            && (response.statusCode() == 400 || response.statusCode() == 422);
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize embedding payload", ex);
        }
    }

    public SearchProperties.OpenSearch.Embedding snapshot() {
        SearchProperties.OpenSearch openSearch = openSearchConfig();
        return openSearch.getEmbedding() == null ? new SearchProperties.OpenSearch.Embedding() : openSearch.getEmbedding();
    }

    private SearchProperties.OpenSearch openSearchConfig() {
        return properties.getOpenSearch() == null ? new SearchProperties.OpenSearch() : properties.getOpenSearch();
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String truncate(String value, int maxChars) {
        return value.length() <= maxChars ? value : value.substring(0, maxChars);
    }
}
