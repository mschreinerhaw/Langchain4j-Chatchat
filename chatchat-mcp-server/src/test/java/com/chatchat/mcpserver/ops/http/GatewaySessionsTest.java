package com.chatchat.mcpserver.ops.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import java.net.*;
import java.net.http.HttpRequest;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class GatewaySessionsTest {
    HttpServer server;
    String url;
    GatewaySessions sessions = new GatewaySessions();
    AtomicInteger logins = new AtomicInteger(), refreshes = new AtomicInteger(), calls = new AtomicInteger();
    ObjectMapper json = new ObjectMapper();
    GatewaySessions.Endpoint login = new GatewaySessions.Endpoint("/login","GET","{}","","json","data.id");

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/data";
        server.createContext("/", exchange -> {
            int status = 200;
            String result = "{}";
            switch (exchange.getRequestURI().getPath()) {
                case "/login" -> result = "{\"data\":{\"id\":\"token-" + logins.incrementAndGet() + "\"}}";
                case "/renew" -> {
                    refreshes.incrementAndGet();
                    if ("token-1".equals(exchange.getRequestHeaders().getFirst("Previous")))
                        exchange.getResponseHeaders().add("New-Token","token-2");
                }
                case "/data" -> {
                    calls.incrementAndGet();
                    String auth = exchange.getRequestHeaders().getFirst("X-Session");
                    if (auth == null) {
                        var body = json.readTree(exchange.getRequestBody());
                        if (!body.path("id").asText().equals("token-1") || !body.path("keep").asBoolean()) status = 400;
                    } else if (!auth.equals("Bearer token-2")) status = 401;
                    else result = "{\"echo\":\"token-2\"}";
                }
            }
            exchange.sendResponseHeaders(status,result.length());
            exchange.getResponseBody().write(result.getBytes());
            exchange.close();
        });
        server.start();
    }
    @AfterEach void close() { server.stop(0); }
    String policy(int ttl, boolean retry, GatewaySessions.Endpoint refresh) throws Exception {
        return json.writeValueAsString(new GatewaySessions.Policy(login,refresh,ttl,retry,"header","X-Session","Bearer "));
    }
    GatewaySessions.Reply get(String config) {
        return sessions.send("g",url,config,HttpRequest.newBuilder(URI.create(url)).build(),"");
    }
    @Test void bothInvocationPathsUseTheSameSavedPolicy() throws Exception {
        var gateway = new HttpEndpointConfig();
        gateway.setEnabled(true);
        gateway.setId("gateway");
        gateway.setToolName("test_gateway");
        gateway.setMethod("GET");
        gateway.setUrlTemplate(url);
        gateway.setSessionConfigJson(policy(60,true,null));
        var validator = new com.chatchat.mcpserver.template.TemplateParameterValidator(json);
        var audit = org.mockito.Mockito.mock(com.chatchat.mcpserver.audit.InvocationAuditService.class);
        var provider = org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        var direct = new HttpRequestToolService(json, audit, validator, provider);
        org.springframework.test.util.ReflectionTestUtils.setField(direct, "sessions", sessions);
        assertTrue(direct.execute(gateway, java.util.Map.of()).success());
        var gateways = org.mockito.Mockito.mock(HttpEndpointConfigService.class);
        org.mockito.Mockito.when(gateways.getById("gateway")).thenReturn(gateway);
        var api = new com.chatchat.mcpserver.api.invocation.ApiInvokeService(json, audit,
            org.mockito.Mockito.mock(com.chatchat.mcpserver.cache.api.ApiResponseCacheService.class),
            provider,validator,gateways);
        org.springframework.test.util.ReflectionTestUtils.setField(api, "sessions", sessions);
        var config = new com.chatchat.mcpserver.api.registry.ApiServiceConfig();
        config.setGatewayId("gateway");
        config.setId("service");
        config.setToolName("test_api");
        assertTrue(api.invoke(config, java.util.Map.of()).success());
        assertEquals(2, logins.get());
        assertEquals(3, calls.get());
    }
    @Test void retryOnlyWhenEnabledAndMaskEcho() throws Exception {
        var result = get(policy(100,true,null));
        assertEquals(200,result.status());
        assertFalse(result.body().contains("token-2"));
        assertEquals(2,logins.get());
        assertEquals(2,calls.get());
        get(policy(100,true,null));
        assertEquals(2,logins.get());
    }
    @Test void rejectedSessionEvictedWithoutReplaying() throws Exception {
        String config = policy(100,false,null);
        assertEquals(401,get(config).status());
        assertEquals(1,calls.get());
        assertEquals(200,get(config).status());
    }
    @Test void expiryUsesRefreshEndpoint() throws Exception {
        var refresh = new GatewaySessions.Endpoint("/renew","POST","{\"Previous\":\"{{sessionId}}\"}","{}","header","New-Token");
        String config = json.writeValueAsString(new GatewaySessions.Policy(login,refresh,1,false,"body","id",""));
        var req = HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.noBody()).build();
        assertEquals(200,sessions.send("g",url,config,req,"{\"keep\":true}").status());
        Thread.sleep(1050);
        sessions.send("g",url,config,req,"{}");
        assertEquals(1,refreshes.get());
        assertEquals(1,logins.get());
    }
    @Test void concurrentBodyInjectionAndIsolation() throws Exception {
        String config = json.writeValueAsString(new GatewaySessions.Policy(login,null,60,false,"body","id",""));
        var req = HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.noBody()).build();
        var tasks = java.util.stream.IntStream.range(0,6).mapToObj(i -> CompletableFuture.supplyAsync(() ->
            sessions.send("g",url,config,req,"{\"keep\":true,\"id\":\"user\"}"))).toList();
        for (var task : tasks) assertEquals(200,task.join().status());
        assertEquals(1,logins.get());
        sessions.send("other",url,config,req,"{}");
        assertEquals(2,logins.get());
    }
    @Test void zeroTtlAndNoCrossOrigin() throws Exception {
        String config = policy(0,false,null);
        get(config);
        get(config);
        get(config);
        assertEquals(3,logins.get());
        assertThrows(IllegalArgumentException.class, () -> get(config.replace("/login","//other.test/login")));
        assertThrows(IllegalArgumentException.class, () -> sessions.send("g",url,config,
            HttpRequest.newBuilder(URI.create("https://other.test/data")).build(),""));
        assertEquals(3,logins.get());
    }
}
