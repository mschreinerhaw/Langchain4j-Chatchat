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
    @Test void testDraftDoesNotSendBusinessPayloadOrFallbackToHead() throws Exception {
        var service = new HttpRequestToolService(json, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "sessions", sessions);
        var draft = new HttpRequestToolService.AuthenticationDraft(url, "POST", "{}", policy(60,false,null), 3000);
        assertTrue(service.testAuthentication(draft).success());
        assertEquals(1, logins.get());
        assertThrows(IllegalArgumentException.class, () -> service.testAuthentication(
            new HttpRequestToolService.AuthenticationDraft(url, "POST", "{}", "", null)));
        assertEquals(0, calls.get());
    }

    @Test void authenticationDiagnosticsHideSensitiveValues() throws Exception {
        assertTrue(GatewayAuthFlow.failureReason(new java.net.http.HttpConnectTimeoutException("secret")).startsWith("连接超时"));
        assertTrue(GatewayAuthFlow.failureReason(new java.net.ConnectException("secret")).startsWith("无法连接"));
        assertTrue(GatewayAuthFlow.failureReason(new java.net.NoRouteToHostException("secret")).contains("路由"));
        server.createContext("/invalid-json", exchange -> {
            byte[] body = "secret-login-response".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (var stream = exchange.getResponseBody()) { stream.write(body); }
        });
        var step = new GatewayAuthFlow.Step("/invalid-json","GET","{}","","json",
            java.util.List.of(new GatewayAuthFlow.Output("access","json","data.id")));
        var flow = new GatewayAuthFlow.Flow(java.util.List.of(step),null,java.util.List.of(
            new GatewayAuthFlow.Binding("header","Authorization","Bearer {{access}}")));
        var auth = json.writeValueAsString(new GatewaySessions.Policy(null,null,300,false,null,null,null,flow));
        var result = sessions.probe(url,"POST",auth,java.util.Map.of(),java.time.Duration.ofSeconds(3));
        assertFalse(result.success());
        assertTrue(result.message().contains("JSON"), result.message());
        assertFalse(result.message().contains("secret"));
    }

    @Test void probeUsesFreshLoginAndNeverCallsService() throws Exception {
        var timeout = java.time.Duration.ofSeconds(3);
        var config = policy(3600,false,null);
        for (int i=0;i<2;i++) {
            var result = sessions.probe(url,"POST",config,java.util.Map.of(),timeout);
            assertTrue(result.success(),result.message());
            assertFalse(result.message().contains("token-"));
        }
        assertEquals(2,logins.get());
        var step = new GatewayAuthFlow.Step("/login","GET","{}","","json",
            java.util.List.of(new GatewayAuthFlow.Output("access","json","data.id")));
        var flow = new GatewayAuthFlow.Flow(java.util.List.of(step),null,java.util.List.of(
            new GatewayAuthFlow.Binding("header","Authorization","Bearer {{access}}"),
            new GatewayAuthFlow.Binding("body","session","{{access}}")),null,null);
        var auth = json.writeValueAsString(new GatewaySessions.Policy(null,null,300,false,null,null,null,flow));
        var ok = sessions.probe(url,"POST",auth,java.util.Map.of(),timeout);
        assertTrue(ok.success(),ok.message());
        var failure = sessions.probe(url,"POST",auth.replace("data.id","data.missing"),java.util.Map.of(),timeout);
        assertFalse(failure.success());
        assertTrue(failure.message().contains("步骤 1"));
        assertFalse(failure.message().contains("token-"));
        assertEquals(0,calls.get());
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
        var direct = new HttpRequestToolService(json, audit, validator);
        org.springframework.test.util.ReflectionTestUtils.setField(direct, "sessions", sessions);
        assertTrue(direct.execute(gateway, java.util.Map.of()).success());
        var gateways = org.mockito.Mockito.mock(HttpEndpointConfigService.class);
        org.mockito.Mockito.when(gateways.getById("gateway")).thenReturn(gateway);
        var api = new com.chatchat.mcpserver.api.invocation.ApiInvokeService(json, audit,
            org.mockito.Mockito.mock(com.chatchat.mcpserver.cache.api.ApiResponseCacheService.class),
            validator,gateways);
        org.springframework.test.util.ReflectionTestUtils.setField(api, "sessions", sessions);
        var config = new com.chatchat.mcpserver.api.registry.ApiServiceConfig();
        config.setGatewayId("gateway");
        config.setId("service");
        config.setToolName("test_api");
        assertTrue(api.invoke(config, java.util.Map.of()).success());
        assertEquals(2, logins.get());
        assertEquals(3, calls.get());
    }
    @Test void executesMultipleStepsAndRefreshesBothCredentials() throws Exception {
        AtomicInteger tokenCalls = new AtomicInteger(), loginCalls = new AtomicInteger(), refreshCalls = new AtomicInteger();
        server.createContext("/token", exchange -> {
            assertEquals("grant_type=client_credentials", new String(exchange.getRequestBody().readAllBytes()));
            tokenCalls.incrementAndGet();
            reply(exchange, "{\"access_token\":\"access-1\"}");
        });
        server.createContext("/gateway-login", exchange -> {
            assertEquals("Bearer access-1", exchange.getRequestHeaders().getFirst("Authorization"));
            assertEquals("client=access-1", exchange.getRequestURI().getRawQuery());
            loginCalls.incrementAndGet();
            exchange.getResponseHeaders().add("X-Session", "session-1");
            reply(exchange, "{\"refresh_token\":\"refresh-1\"}");
        });
        server.createContext("/gateway-refresh", exchange -> {
            assertEquals("refresh-1", json.readTree(exchange.getRequestBody()).path("refresh").asText());
            refreshCalls.incrementAndGet();
            reply(exchange, "{\"access\":\"access-2\",\"session\":\"session-2\"}");
        });
        server.createContext("/protected", exchange -> {
            String token = exchange.getRequestHeaders().getFirst("Authorization");
            String session = json.readTree(exchange.getRequestBody()).path("session").asText();
            assertEquals(token.endsWith("1") ? "session-1" : "session-2", session);
            reply(exchange, json.writeValueAsString(java.util.Map.of("token", token, "session", session)));
        });
        String endpoint = url.replace("/data", "/protected");
        var steps = java.util.List.of(
            new GatewayAuthFlow.Step("/token","POST","{}","{\"grant_type\":\"client_credentials\"}","form",
                java.util.List.of(new GatewayAuthFlow.Output("access","json","access_token"))),
            new GatewayAuthFlow.Step("/gateway-login","POST","{\"Authorization\":\"Bearer {{access}}\"}","{}","json",
                java.util.List.of(new GatewayAuthFlow.Output("session","header","X-Session"),new GatewayAuthFlow.Output("refresh","json","refresh_token")), "{\"client\":\"{{access}}\"}"));
        var refresh = new GatewayAuthFlow.Step("/gateway-refresh","POST","{}","{\"refresh\":\"{{refresh}}\"}","json",
            java.util.List.of(new GatewayAuthFlow.Output("access","json","access"),new GatewayAuthFlow.Output("session","json","session")));
        var flow = new GatewayAuthFlow.Flow(steps, java.util.List.of(refresh), java.util.List.of(
            new GatewayAuthFlow.Binding("header","Authorization","Bearer {{access}}"),
            new GatewayAuthFlow.Binding("body","session","{{session}}")), null, "shared-test");
        String config = json.writeValueAsString(new GatewaySessions.Policy(null,null,1,false,null,null,null,flow));
        var request = HttpRequest.newBuilder(URI.create(endpoint)).POST(HttpRequest.BodyPublishers.noBody()).build();
        var first = sessions.send("flow", endpoint, config, request, "{}");
        assertEquals(200,first.status());
        assertFalse(first.body().contains("access-1"));
        assertFalse(first.body().contains("session-1"));
        assertEquals(200,sessions.send("second-gateway", endpoint, config,request,"{}").status());
        assertEquals(1,tokenCalls.get());
        Thread.sleep(1050);
        var renewed = sessions.send("flow",endpoint,config,request,"{}");
        assertEquals(200,renewed.status());
        assertFalse(renewed.body().contains("access-2"));
        assertFalse(renewed.body().contains("session-2"));
        assertEquals(1,refreshCalls.get());
        assertEquals(1,loginCalls.get());
        assertThrows(IllegalArgumentException.class, () -> GatewaySessions.validate(
            config.replace("{{access}}","{{unknown}}"),endpoint,"POST"));
    }

    private void reply(com.sun.net.httpserver.HttpExchange exchange, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200,bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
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
