package com.chatchat.mcpserver.api.invocation;

import com.chatchat.mcpserver.api.registry.ApiServiceConfig;

import com.chatchat.mcpserver.audit.InvocationAuditService;
import com.chatchat.mcpserver.cache.api.ApiResponseCacheService;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.chatchat.mcpserver.template.TemplateParameterValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiInvokeServiceTest {

    @Test
    void unresolvedUrlTokenFailsBeforeAnyRemoteRequest() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/branches", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            ApiResponseCacheService cacheService = mock(ApiResponseCacheService.class);
            useDirectCacheLoader(cacheService);
            HttpEndpointConfigService gateways = mock(HttpEndpointConfigService.class);
            HttpEndpointConfig gateway = new HttpEndpointConfig();
            gateway.setId("gateway-unbound");
            gateway.setEnabled(true);
            gateway.setMethod("GET");
            gateway.setUrlTemplate("http://localhost:" + server.getAddress().getPort()
                + "/branches/{{branchId}}");
            when(gateways.getById("gateway-unbound")).thenReturn(gateway);
            ApiInvokeService service = new ApiInvokeService(objectMapper,
                mock(InvocationAuditService.class), cacheService,
                new TemplateParameterValidator(objectMapper), gateways);
            ApiServiceConfig config = new ApiServiceConfig();
            config.setId("api-unbound");
            config.setToolName("branch_query");
            config.setGatewayId("gateway-unbound");
            config.setInputSchemaJson("{\"type\":\"object\",\"properties\":{\"branchId\":{\"type\":\"string\"}}}");

            org.springframework.test.util.ReflectionTestUtils.setField(service, "sessions", new com.chatchat.mcpserver.ops.http.GatewaySessions());
            ApiInvokeResult result = service.invoke(config, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.statusCode()).isZero();
            assertThat(result.errorMessage()).contains("API_BINDING_INCOMPLETE", "branchId", "url");
            assertThat(requests.get()).isZero();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void twoServicesUseDistinctPathsOnOneSharedGateway() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        AtomicReference<String> path = new AtomicReference<>();
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var mapper = new ObjectMapper();
            var cache = mock(ApiResponseCacheService.class);
            useDirectCacheLoader(cache);
            var gateways = mock(HttpEndpointConfigService.class);
            var gateway = new HttpEndpointConfig();
            gateway.setId("shared");
            gateway.setEnabled(true);
            gateway.setSharedGateway(true);
            gateway.setUrlTemplate("http://localhost:" + server.getAddress().getPort());
            when(gateways.getById("shared")).thenReturn(gateway);
            var service = new ApiInvokeService(mapper, mock(InvocationAuditService.class), cache,
                new TemplateParameterValidator(mapper), gateways);
            for (String route : java.util.List.of("/one", "/two")) {
                var config = new ApiServiceConfig();
                config.setGatewayId("shared");
                config.setId(route);
                config.setToolName("query");
                config.setMethod("GET");
                config.setUrlTemplate(route);
                assertThat(service.invoke(config, Map.of()).success()).isTrue();
                assertThat(path.get()).isEqualTo(route);
            }
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> com.chatchat.mcpserver.ops.http.GatewayServiceRoute.resolve(gateway.getUrlTemplate(), "//other.test/path"));
        } finally { server.stop(0); }
    }

    @Test
    void invokeUsesBoundApiGatewayAssetForHttpTransport() throws Exception {
        AtomicReference<String> requestedPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/customers/C001", exchange -> {
            requestedPath.set(exchange.getRequestURI().toString());
            byte[] body = "{\"ok\":true,\"customerId\":\"C001\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            ApiResponseCacheService cacheService = mock(ApiResponseCacheService.class);
            useDirectCacheLoader(cacheService);
            HttpEndpointConfigService gatewayConfigService = mock(HttpEndpointConfigService.class);
            HttpEndpointConfig gateway = new HttpEndpointConfig();
            gateway.setId("gateway-1");
            gateway.setName("Customer Gateway");
            gateway.setEnabled(true);
            gateway.setMethod("GET");
            gateway.setUrlTemplate("http://localhost:" + server.getAddress().getPort() + "/customers/{{customerId}}");
            gateway.setTimeoutMs(5000);
            when(gatewayConfigService.getById("gateway-1")).thenReturn(gateway);

            ApiInvokeService service = new ApiInvokeService(
                objectMapper,
                mock(InvocationAuditService.class),
                cacheService,
                new TemplateParameterValidator(objectMapper),
                gatewayConfigService
            );
            ApiServiceConfig config = new ApiServiceConfig();
            config.setId("api-1");
            config.setToolName("customer_query");
            config.setGatewayId("gateway-1");
            config.setInputSchemaJson("""
                {
                  "type": "object",
                  "properties": {
                    "customerId": { "type": "string" }
                  },
                  "required": ["customerId"],
                  "additionalProperties": false
                }
                """);

            ApiInvokeResult result = service.invoke(config, Map.of("customerId", "C001"));

            assertThat(result.success()).isTrue();
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.rawBody()).contains("\"customerId\":\"C001\"");
            assertThat(requestedPath.get()).isEqualTo("/customers/C001");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void http200UnauthenticatedBusinessResponseIsReportedAsFailure() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/livedata", exchange -> {
            byte[] body = "{\"note\":\"未知异常:UNAUTHENTICATED: 无权限\",\"code\":-10014}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            ApiResponseCacheService cacheService = mock(ApiResponseCacheService.class);
            useDirectCacheLoader(cacheService);
            HttpEndpointConfigService gatewayConfigService = mock(HttpEndpointConfigService.class);
            HttpEndpointConfig gateway = new HttpEndpointConfig();
            gateway.setId("gateway-1");
            gateway.setEnabled(true);
            gateway.setMethod("POST");
            gateway.setUrlTemplate("http://localhost:" + server.getAddress().getPort() + "/livedata");
            gateway.setBodyTemplate("{}");
            gateway.setTimeoutMs(5000);
            when(gatewayConfigService.getById("gateway-1")).thenReturn(gateway);
            ApiInvokeService service = new ApiInvokeService(
                objectMapper,
                mock(InvocationAuditService.class),
                cacheService,
                new TemplateParameterValidator(objectMapper),
                gatewayConfigService
            );
            ApiServiceConfig config = new ApiServiceConfig();
            config.setId("api-1");
            config.setToolName("livedata_test");
            config.setGatewayId("gateway-1");
            config.setInputSchemaJson("{\"type\":\"object\",\"properties\":{}}");

            org.springframework.test.util.ReflectionTestUtils.setField(service, "sessions", new com.chatchat.mcpserver.ops.http.GatewaySessions());
            ApiInvokeResult result = service.invoke(config, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.errorMessage()).contains("UNAUTHENTICATED");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void configuredGatewayRefreshesSessionAfterInvalidSessionResponse() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> retriedBody = new AtomicReference<>();
        AtomicReference<String> retriedSessionHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/livedata", exchange -> {
            int call = calls.incrementAndGet();
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String responseBody;
            if (call == 1) {
                responseBody = "{\"code\":-10002,\"note\":\"sessionId无效\"}";
            } else {
                retriedBody.set(requestBody);
                retriedSessionHeader.set(exchange.getRequestHeaders().getFirst("sessionId"));
                responseBody = "{\"code\":0,\"data\":[]}";
            }
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            ApiResponseCacheService cacheService = mock(ApiResponseCacheService.class);
            useDirectCacheLoader(cacheService);
            HttpEndpointConfigService gatewayConfigService = mock(HttpEndpointConfigService.class);
            HttpEndpointConfig gateway = new HttpEndpointConfig();
            gateway.setId("gateway-1");
            gateway.setEnabled(true);
            gateway.setMethod("POST");
            gateway.setUrlTemplate("http://localhost:" + server.getAddress().getPort() + "/livedata");
            gateway.setHeadersJson("{\"sessionId\":\"expired-session\",\"x-ams-token\":\"token\"}");
            gateway.setBodyTemplate("{\"sessionId\":\"expired-session\",\"namespace\":\"livedata\",\"head\":{\"x-ams-token\":\"token\"},\"data\":{}}");
            gateway.setTimeoutMs(5000);
            when(gatewayConfigService.getById("gateway-1")).thenReturn(gateway);
            configureFlow(server, gateway);
            ApiInvokeService service = new ApiInvokeService(
                objectMapper,
                mock(InvocationAuditService.class),
                cacheService,
                new TemplateParameterValidator(objectMapper),
                gatewayConfigService
            );
            ApiServiceConfig config = new ApiServiceConfig();
            config.setId("api-1");
            config.setToolName("livedata_test");
            config.setGatewayId("gateway-1");
            config.setInputSchemaJson("{\"type\":\"object\",\"properties\":{}}");

            org.springframework.test.util.ReflectionTestUtils.setField(service, "sessions", new com.chatchat.mcpserver.ops.http.GatewaySessions());
            ApiInvokeResult result = service.invoke(config, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(calls.get()).isEqualTo(2);
            assertThat(retriedBody.get()).contains("\"sessionId\":\"refreshed-session\"");
            assertThat(retriedSessionHeader.get()).isEqualTo("refreshed-session");

        } finally {
            server.stop(0);
        }
    }


    @Test
    void invokeUsesDeclaredSchemaDefaultWhenOptionalArgumentIsMissing() throws Exception {
        AtomicReference<String> requestedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/livedata", exchange -> {
            requestedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"retu_code\":0,\"records\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            ApiResponseCacheService cacheService = mock(ApiResponseCacheService.class);
            useDirectCacheLoader(cacheService);
            HttpEndpointConfigService gatewayConfigService = mock(HttpEndpointConfigService.class);
            HttpEndpointConfig gateway = new HttpEndpointConfig();
            gateway.setId("gateway-1");
            gateway.setEnabled(true);
            gateway.setMethod("POST");
            gateway.setUrlTemplate("http://localhost:" + server.getAddress().getPort() + "/livedata");
            gateway.setBodyTemplate("{\"data\":{\"tab_name\":\"{{tab_name}}\"}}");
            gateway.setTimeoutMs(5000);
            when(gatewayConfigService.getById("gateway-1")).thenReturn(gateway);
            ApiInvokeService service = new ApiInvokeService(
                objectMapper,
                mock(InvocationAuditService.class),
                cacheService,
                new TemplateParameterValidator(objectMapper),
                gatewayConfigService
            );
            ApiServiceConfig config = new ApiServiceConfig();
            config.setId("api-1");
            config.setToolName("livedata_test");
            config.setGatewayId("gateway-1");
            config.setInputSchemaJson("""
                {
                  "type":"object",
                  "properties":{
                    "tab_name":{"type":"string","default":"TJGMXLS"}
                  }
                }
                """);

            org.springframework.test.util.ReflectionTestUtils.setField(service, "sessions", new com.chatchat.mcpserver.ops.http.GatewaySessions());
            ApiInvokeResult result = service.invoke(config, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(requestedBody.get()).contains("\"tab_name\":\"TJGMXLS\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void configuredGatewayRefreshesSessionAfterGenericBusinessFailure() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> retriedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/livedata", exchange -> {
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String responseBody;
            if (calls.incrementAndGet() == 1) {
                responseBody = "{\"retu_code\":-1,\"memo\":\"调用服务失败！\",\"records\":[]}";
            } else {
                retriedBody.set(requestBody);
                responseBody = "{\"retu_code\":0,\"memo\":\"成功\",\"records\":[{\"id\":\"1\"}]}";
            }
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            ApiResponseCacheService cacheService = mock(ApiResponseCacheService.class);
            useDirectCacheLoader(cacheService);
            HttpEndpointConfigService gatewayConfigService = mock(HttpEndpointConfigService.class);
            HttpEndpointConfig gateway = new HttpEndpointConfig();
            gateway.setId("gateway-1");
            gateway.setEnabled(true);
            gateway.setMethod("POST");
            gateway.setUrlTemplate("http://localhost:" + server.getAddress().getPort() + "/livedata");
            gateway.setHeadersJson("{\"sessionId\":\"expired-session\",\"x-ams-token\":\"token\"}");
            gateway.setBodyTemplate("{\"sessionId\":\"expired-session\",\"namespace\":\"livedata\",\"head\":{\"x-ams-token\":\"token\"},\"data\":{}}");
            gateway.setTimeoutMs(5000);
            when(gatewayConfigService.getById("gateway-1")).thenReturn(gateway);
            configureFlow(server, gateway);
            ApiInvokeService service = new ApiInvokeService(
                objectMapper,
                mock(InvocationAuditService.class),
                cacheService,
                new TemplateParameterValidator(objectMapper),
                gatewayConfigService
            );
            ApiServiceConfig config = new ApiServiceConfig();
            config.setId("api-1");
            config.setToolName("livedata_test");
            config.setGatewayId("gateway-1");
            config.setInputSchemaJson("{\"type\":\"object\",\"properties\":{}}");

            org.springframework.test.util.ReflectionTestUtils.setField(service, "sessions", new com.chatchat.mcpserver.ops.http.GatewaySessions());
            ApiInvokeResult result = service.invoke(config, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(calls.get()).isEqualTo(2);
            assertThat(retriedBody.get()).contains("\"sessionId\":\"refreshed-session\"");

        } finally {
            server.stop(0);
        }
    }

    @Test
    void http200LivedataBusinessFailureIsReportedAsFailure() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/livedata", exchange -> {
            byte[] body = "{\"retu_code\":-1,\"memo\":\"调用服务失败！\",\"records\":[]}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            ApiResponseCacheService cacheService = mock(ApiResponseCacheService.class);
            useDirectCacheLoader(cacheService);
            HttpEndpointConfigService gatewayConfigService = mock(HttpEndpointConfigService.class);
            HttpEndpointConfig gateway = new HttpEndpointConfig();
            gateway.setId("gateway-1");
            gateway.setEnabled(true);
            gateway.setMethod("POST");
            gateway.setUrlTemplate("http://localhost:" + server.getAddress().getPort() + "/livedata");
            gateway.setBodyTemplate("{}");
            gateway.setTimeoutMs(5000);
            when(gatewayConfigService.getById("gateway-1")).thenReturn(gateway);
            ApiInvokeService service = new ApiInvokeService(
                objectMapper,
                mock(InvocationAuditService.class),
                cacheService,
                new TemplateParameterValidator(objectMapper),
                gatewayConfigService
            );
            ApiServiceConfig config = new ApiServiceConfig();
            config.setId("api-1");
            config.setToolName("livedata_test");
            config.setGatewayId("gateway-1");
            config.setInputSchemaJson("{\"type\":\"object\",\"properties\":{}}");

            org.springframework.test.util.ReflectionTestUtils.setField(service, "sessions", new com.chatchat.mcpserver.ops.http.GatewaySessions());
            ApiInvokeResult result = service.invoke(config, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.errorMessage()).isEqualTo("调用服务失败！ (retu_code=-1)");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void http200GenericBusinessFailureIsReportedAsFailure() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/business-api", exchange -> {
            byte[] body = "{\"success\":false,\"code\":500,\"message\":\"参数校验失败\"}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            ApiResponseCacheService cacheService = mock(ApiResponseCacheService.class);
            useDirectCacheLoader(cacheService);
            HttpEndpointConfigService gatewayConfigService = mock(HttpEndpointConfigService.class);
            HttpEndpointConfig gateway = new HttpEndpointConfig();
            gateway.setId("gateway-1");
            gateway.setEnabled(true);
            gateway.setMethod("POST");
            gateway.setUrlTemplate("http://localhost:" + server.getAddress().getPort() + "/business-api");
            gateway.setBodyTemplate("{}");
            gateway.setTimeoutMs(5000);
            when(gatewayConfigService.getById("gateway-1")).thenReturn(gateway);
            ApiInvokeService service = new ApiInvokeService(
                objectMapper,
                mock(InvocationAuditService.class),
                cacheService,
                new TemplateParameterValidator(objectMapper),
                gatewayConfigService
            );
            ApiServiceConfig config = new ApiServiceConfig();
            config.setId("api-1");
            config.setToolName("generic_business_api");
            config.setGatewayId("gateway-1");
            config.setInputSchemaJson("{\"type\":\"object\",\"properties\":{}}");

            org.springframework.test.util.ReflectionTestUtils.setField(service, "sessions", new com.chatchat.mcpserver.ops.http.GatewaySessions());
            ApiInvokeResult result = service.invoke(config, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.errorMessage()).isEqualTo("参数校验失败");
        } finally {
            server.stop(0);
        }
    }

    private void configureFlow(HttpServer server, HttpEndpointConfig gateway) {
        server.createContext("/auth", exchange -> {
            byte[] body = "{\"session\":\"refreshed-session\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        gateway.setSessionConfigJson("""
            {"ttlSeconds":60,"retry":true,"flow":{"steps":[{"path":"/auth","method":"GET","outputs":[{"name":"id","source":"json","field":"session"}]}],
            "bindings":[{"target":"header","name":"sessionId","value":"{{id}}"},{"target":"body","name":"sessionId","value":"{{id}}"}],
            "invalidResponses":[{"field":"code","values":["-10002"]},{"field":"retu_code","values":["-1"]}]}}
            """);
    }

    private void useDirectCacheLoader(ApiResponseCacheService cacheService) {
        when(cacheService.getOrLoad(any(), anyMap(), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Supplier<ApiInvokeResult> loader = invocation.getArgument(2);
            return loader.get();
        });
    }
}
