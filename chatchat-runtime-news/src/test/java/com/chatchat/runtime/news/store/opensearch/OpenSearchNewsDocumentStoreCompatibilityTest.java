package com.chatchat.runtime.news.store.opensearch;

import com.chatchat.runtime.news.config.NewsRuntimeProperties;
import com.chatchat.runtime.news.model.NewsSearchQuery;
import com.chatchat.runtime.news.store.embedding.NewsEmbeddingClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenSearchNewsDocumentStoreCompatibilityTest {
    @Test void governedRecallFiltersRestrictedSourcesAndIndexedSecurityBeforeReturningHits() throws Exception {
        var captured=new AtomicReference<String>();server=HttpServer.create(new InetSocketAddress("localhost",0),0);
        server.createContext("/",exchange->{captured.set(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            byte[] data="{\"hits\":{\"hits\":[]}}".getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,data.length);exchange.getResponseBody().write(data);exchange.close();});server.start();
        var properties=new NewsRuntimeProperties();properties.getOpenSearch().setEndpoint("http://localhost:"+server.getAddress().getPort());
        var embeddings=mock(NewsEmbeddingClient.class);when(embeddings.enabled()).thenReturn(false);
        var mapper=new ObjectMapper();store=new OpenSearchNewsDocumentStore(properties,mapper,new NewsIndexNamingStrategy(properties),embeddings);
        var budget=new com.chatchat.common.retrieval.query.QueryOptimizationBudget();budget.setModelRefinementEnabled(true);budget.setLongTextThreshold(8);
        var refiner=mock(com.chatchat.common.retrieval.query.QueryRefiner.class);
        store.setQueryOptimizer(new com.chatchat.common.retrieval.query.SearchQueryOptimizer(budget,refiner));
        store.search(new NewsSearchQuery("banking policy outlook",List.of(),null,null,List.of(),5,"600001",true,"banking"));
        org.mockito.Mockito.verifyNoInteractions(refiner);
        var filters=mapper.readTree(captured.get()).path("query").path("bool").path("filter").toString();
        assertThat(filters).contains("must_not","metadata.legalRisk","metadata.securityCode.keyword","600001","metadata.stockList","banking");
        assertThat(captured.get()).contains("banking policy outlook","timeout");
    }
    private HttpServer server;
    private OpenSearchNewsDocumentStore store;

    @AfterEach
    void stop() throws Exception {
        if (store != null) store.close();
        if (server != null) server.stop(0);
    }

    @Test
    void leavesUnboundExistingIndexOpenForLexicalRetrieval() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            String request = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            requests.add(request);
            boolean createConflict = "PUT".equals(exchange.getRequestMethod())
                && !exchange.getRequestURI().getPath().contains("/_");
            byte[] body = (createConflict ? "{\"error\":\"resource_already_exists_exception\",\"status\":400}" : "{}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(createConflict ? 400 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        NewsRuntimeProperties runtime = new NewsRuntimeProperties();
        runtime.getOpenSearch().setEndpoint("http://localhost:" + server.getAddress().getPort());
        runtime.getOpenSearch().setIndexName("runtime-news");
        NewsEmbeddingClient embeddings = mock(NewsEmbeddingClient.class);
        when(embeddings.enabled()).thenReturn(true);
        store = new OpenSearchNewsDocumentStore(runtime, new ObjectMapper(),
            new NewsIndexNamingStrategy(runtime), embeddings);

        String index = store.ensureDailyIndex();

        assertThat(requests).containsExactly(
            "PUT /" + index,
            "GET /" + index + "/_mapping",
            "PUT /" + index
        );
    }

    @Test
    void skipsEmbeddingWhenExistingIndicesUseDifferentModelAtSameDimension() throws Exception {
        var properties = new NewsRuntimeProperties();
        var config = properties.getOpenSearch().getEmbedding();
        config.setModel("model-b");
        config.setDimension(2);
        config.setEndpoint("https://model.example/v1/embeddings");
        var foreignSpace = com.chatchat.common.retrieval.embedding.EmbeddingSpace.identity(config.getEndpoint(), "model-a", 2);
        var mapper = new ObjectMapper();
        var searches = new java.util.concurrent.atomic.AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body;
            if (path.endsWith("/_mapping")) {
                String index = path.split("/")[1];
                body = mapper.writeValueAsBytes(java.util.Map.of(index, java.util.Map.of("mappings",
                    java.util.Map.of("_meta", java.util.Map.of("embeddingSpace", foreignSpace),
                        "properties", java.util.Map.of(config.getVectorField(),
                            java.util.Map.of("type", "knn_vector", "dimension", 2))))));
            } else {
                searches.incrementAndGet();
                body = "{\"hits\":{\"hits\":[]}}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        properties.getOpenSearch().setEndpoint("http://localhost:" + server.getAddress().getPort());
        var embeddings = mock(NewsEmbeddingClient.class);
        when(embeddings.enabled()).thenReturn(true);
        store = new OpenSearchNewsDocumentStore(properties, mapper, new NewsIndexNamingStrategy(properties), embeddings);

        store.search(new NewsSearchQuery("search terms", List.of(), null, null, List.of(), 5));

        assertThat(searches.get()).isEqualTo(1);
        org.mockito.Mockito.verify(embeddings, org.mockito.Mockito.never()).embed(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void searchExpandsCandidatesUsesLayeredFieldsAndTurnsExplicitDateIntoRange() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"hits\":{\"hits\":[]}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        NewsRuntimeProperties runtime = new NewsRuntimeProperties();
        runtime.getOpenSearch().setEndpoint("http://localhost:" + server.getAddress().getPort());
        runtime.getOpenSearch().setIndexName("runtime-news");
        runtime.getOpenSearch().setZoneId("Asia/Shanghai");
        NewsEmbeddingClient embeddings = mock(NewsEmbeddingClient.class);
        when(embeddings.enabled()).thenReturn(false);
        ObjectMapper mapper = new ObjectMapper();
        store = new OpenSearchNewsDocumentStore(runtime, mapper,
            new NewsIndexNamingStrategy(runtime), embeddings);

        store.search(new NewsSearchQuery("A股指数 2026年8月14日 行情", List.of(),
            null, null, List.of(), 5));

        JsonNode body = mapper.readTree(requestBody.get());
        assertThat(body.path("size").asInt()).isEqualTo(25);
        JsonNode bool = body.path("query").path("bool");
        assertThat(bool.path("minimum_should_match").asInt()).isEqualTo(1);
        assertThat(bool.path("should").toString()).contains("title^8", "summary^4", "content", "0.6");
        assertThat(bool.path("should").toString()).doesNotContain("2026年8月14日");
        assertThat(bool.path("filter").toString())
            .contains("2026-08-13T16:00:00Z", "2026-08-14T16:00:00Z");
    }
}
