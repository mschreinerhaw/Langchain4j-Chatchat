package com.chatchat.mcpserver.search.engine;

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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
@RequiredArgsConstructor
class McpEmbeddingClient {

    private final LuceneSearchProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder().build();
    private final Set<String> dimensionParameterUnsupported = ConcurrentHashMap.newKeySet();

    boolean enabled() { return enabled(snapshot()); }

    boolean enabled(LuceneSearchProperties.OpenSearch.Embedding config) {
        return properties != null
            && properties.isOpenSearchEngine()
            && config.isEnabled()
            && EmbeddingSpace.acceptsEndpoint(config.getEndpoint())
            && hasText(config.getApiKey())
            && hasText(config.getModel())
            && config.getDimension() > 0;
    }

    boolean configured() { return configured(snapshot()); }

    boolean configured(LuceneSearchProperties.OpenSearch.Embedding config) {
        return config.isEnabled()
            && hasText(config.getVectorField())
            && config.getDimension() > 0;
    }

    List<Float> embed(String input) {
        return embed(input, snapshot());
    }

    List<Float> embed(String input, LuceneSearchProperties.OpenSearch.Embedding config) {
        List<List<Float>> vectors = embedAll(List.of(input), config);
        return vectors.isEmpty() ? List.of() : vectors.get(0);
    }

    List<List<Float>> embedAll(List<String> inputs) {
        return embedAll(inputs, snapshot());
    }

    List<List<Float>> embedAll(List<String> inputs, LuceneSearchProperties.OpenSearch.Embedding config) {
        if (!enabled(config)) return emptyVectors(inputs == null ? 0 : inputs.size());
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<List<Float>> result = new ArrayList<>(Collections.nCopies(inputs.size(), List.of()));
        List<String> requestInputs = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            String input = inputs.get(i);
            if (!hasText(input)) {
                continue;
            }
            requestInputs.add(truncate(input.trim(), Math.max(1, config.getMaxInputChars())));
            positions.add(i);
        }
        if (requestInputs.isEmpty()) {
            return result;
        }
        Object payloadInput = requestInputs.size() == 1 ? requestInputs.get(0) : requestInputs;
        try {
            String capabilityKey = config.getEndpoint().trim() + "|" + config.getModel().trim();
            boolean includeDimension = shouldSendDimension(config, capabilityKey);
            HttpResponse<String> response = send(config, payloadInput, includeDimension);
            if (includeDimension && shouldRetryWithoutDimension(config, response)) {
                log.warn("MCP embedding endpoint rejected the dimensions parameter; retrying without it "
                    + "model={}", config.getModel());
                response = send(config, payloadInput, false);
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    dimensionParameterUnsupported.add(capabilityKey);
                }
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("MCP embedding request failed status={}", response.statusCode());
                return result;
            }
            var vectors = EmbeddingResponse.decode(objectMapper.readValue(response.body(), Object.class),
                positions.size(), config.getDimension());
            if (vectors.isEmpty()) {
                log.warn("Invalid MCP embedding batch model={} count={}", config.getModel(), positions.size());
                return result;
            }
            for (int i = 0; i < positions.size(); i++) result.set(positions.get(i), vectors.get(i));
            return result;
        } catch (IOException ex) {
            log.warn("MCP embedding request failed errorType={}", ex.getClass().getSimpleName());
            return result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("MCP embedding request interrupted");
            return result;
        }
    }

    private HttpResponse<String> send(LuceneSearchProperties.OpenSearch.Embedding config,
                                      Object input,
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

    private boolean shouldSendDimension(LuceneSearchProperties.OpenSearch.Embedding config,
                                        String capabilityKey) {
        LuceneSearchProperties.OpenSearch.Embedding.DimensionRequestMode mode = config.getDimensionRequestMode();
        return switch (mode == null
            ? LuceneSearchProperties.OpenSearch.Embedding.DimensionRequestMode.AUTO : mode) {
            case ALWAYS -> true;
            case NEVER -> false;
            case AUTO -> !dimensionParameterUnsupported.contains(capabilityKey);
        };
    }

    private boolean shouldRetryWithoutDimension(LuceneSearchProperties.OpenSearch.Embedding config,
                                                HttpResponse<String> response) {
        return (config.getDimensionRequestMode() == null
            ? LuceneSearchProperties.OpenSearch.Embedding.DimensionRequestMode.AUTO
            : config.getDimensionRequestMode())
            == LuceneSearchProperties.OpenSearch.Embedding.DimensionRequestMode.AUTO
            && (response.statusCode() == 400 || response.statusCode() == 422);
    }

    private List<List<Float>> emptyVectors(int size) {
        return size <= 0 ? List.of() : new ArrayList<>(Collections.nCopies(size, List.of()));
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize MCP embedding payload", ex);
        }
    }

    LuceneSearchProperties.OpenSearch.Embedding snapshot() {
        LuceneSearchProperties.OpenSearch openSearch = openSearchConfig();
        return openSearch.getEmbedding() == null
            ? new LuceneSearchProperties.OpenSearch.Embedding()
            : openSearch.getEmbedding();
    }

    private LuceneSearchProperties.OpenSearch openSearchConfig() {
        return properties == null || properties.getOpenSearch() == null
            ? new LuceneSearchProperties.OpenSearch()
            : properties.getOpenSearch();
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String truncate(String value, int maxChars) {
        return value.length() <= maxChars ? value : value.substring(0, maxChars);
    }
}
