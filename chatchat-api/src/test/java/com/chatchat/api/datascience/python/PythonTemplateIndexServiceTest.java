package com.chatchat.api.datascience.python;

import com.chatchat.common.retrieval.embedding.EmbeddingSpace;
import com.chatchat.knowledgebase.search.config.SearchProperties;
import com.chatchat.knowledgebase.search.index.infrastructure.opensearch.OpenSearchEmbeddingClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PythonTemplateIndexServiceTest {
    @Test
    void hybridRecallFiltersTenantBeforeKnnAndUsesCurrentPublishedRows() throws Exception {
        var mapper = new ObjectMapper();
        var properties = new PythonDataScienceProperties();
        var search = new SearchProperties();
        search.setEngine("opensearch");
        search.getOpenSearch().setEnabled(true);
        var config = search.getOpenSearch().getEmbedding();
        config.setEnabled(true);
        config.setEndpoint("https://model.example/v1/embeddings");
        config.setModel("test-embedding");
        config.setDimension(2);
        String space = EmbeddingSpace.identity(config.getEndpoint(), config.getModel(), config.getDimension());
        var mapping = Map.of(properties.getIndexName(), Map.of("mappings", Map.of(
            "_meta", Map.of(EmbeddingSpace.MAPPING_KEY, space),
            "properties", Map.of("embedding", Map.of("type", "knn_vector", "dimension", 2)))));
        var indexHits = Map.of("hits", Map.of("hits", List.of(
            Map.of("_id", "foreign-tenant", "_source", Map.of("templateName", "foreign data")),
            Map.of("_id", "revoked", "_source", Map.of("templateName", "revoked data")),
            Map.of("_id", "visible", "_source", Map.of("templateName", "stale index name")))));
        var vectorFilter = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                boolean isMapping = exchange.getRequestURI().getPath().endsWith("/_mapping");
                if (!isMapping) {
                    var query = mapper.readTree(exchange.getRequestBody()).path("query");
                    if (query.has("knn")) vectorFilter.set(query.path("knn").path("embedding").path("filter"));
                }
                byte[] body = mapper.writeValueAsBytes(isMapping ? mapping : indexHits);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            search.getOpenSearch().setUrl("http://localhost:" + server.getAddress().getPort());
            var embedding = mock(OpenSearchEmbeddingClient.class);
            when(embedding.snapshot()).thenReturn(config);
            when(embedding.embed(anyString(), same(config))).thenReturn(List.of(1F, 2F));
            var repository = mock(PythonTemplateRepository.class);
            var visible = new PythonTemplateEntity();
            visible.setId("visible");
            visible.setTemplateName("current name");
            visible.setScenario("current scenario");
            when(repository.findByTenantIdAndStatusAndIdIn("tenant-a", "PUBLISHED",
                Set.of("foreign-tenant", "revoked", "visible"))).thenReturn(List.of(visible));
            var service = new PythonTemplateIndexService(properties, search, embedding, repository, mapper);

            var hits = service.search("tenant-a", "example phrase", 3);

            assertThat(hits).singleElement().satisfies(hit -> {
                assertThat(hit.templateId()).isEqualTo("visible");
                assertThat(hit.templateName()).isEqualTo("current name");
                assertThat(hit.channel()).isEqualTo("BM25+KNN");
            });
            assertThat(vectorFilter.get().path("bool").path("filter").toString())
                .contains("tenant-a", "PUBLISHED");
        } finally {
            server.stop(0);
        }
    }
}
