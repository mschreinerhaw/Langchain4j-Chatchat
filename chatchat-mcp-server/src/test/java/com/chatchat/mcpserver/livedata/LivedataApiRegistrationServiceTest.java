package com.chatchat.mcpserver.livedata;

import com.chatchat.mcpserver.api.invocation.ApiInvokeResult;
import com.chatchat.mcpserver.api.invocation.ApiInvokeService;
import com.chatchat.mcpserver.api.publication.ApiMcpToolPublisher;
import com.chatchat.mcpserver.api.registry.ApiServiceConfig;
import com.chatchat.mcpserver.api.registry.ApiServiceConfigService;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.chatchat.mcpserver.search.index.McpAssetLuceneIndexService;
import com.chatchat.mcpserver.search.index.McpTemplateLuceneIndexService;
import com.chatchat.tools.livedata.LivedataApiDefinition;
import com.chatchat.tools.livedata.LivedataAutoRegistrationProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LivedataApiRegistrationServiceTest {

    private final LivedataConfigService configService = mock(LivedataConfigService.class);
    private final LivedataApiConfigMapper mapper = mock(LivedataApiConfigMapper.class);
    private final ApiServiceConfigService apiServiceConfigService = mock(ApiServiceConfigService.class);
    private final ApiInvokeService apiInvokeService = mock(ApiInvokeService.class);
    private final HttpEndpointConfigService gatewayConfigService = mock(HttpEndpointConfigService.class);
    private final ApiMcpToolPublisher publisher = mock(ApiMcpToolPublisher.class);
    private final McpTemplateLuceneIndexService templateIndexService = mock(McpTemplateLuceneIndexService.class);
    private final McpAssetLuceneIndexService assetIndexService = mock(McpAssetLuceneIndexService.class);
    private final LivedataApiDefinition definition = new LivedataApiDefinition(
        "source-1", "orders", "订单查询", "{}", "查询订单", "demo", "OrderService", "query", 0, "1", "1");
    private final LivedataApiRegistrationService service = new LivedataApiRegistrationService(
        configService, mapper, apiServiceConfigService, apiInvokeService, gatewayConfigService, publisher,
        templateIndexService, assetIndexService);

    @BeforeEach
    void enableLivedata() {
        LivedataAutoRegistrationProperties properties = new LivedataAutoRegistrationProperties();
        properties.setEnabled(true);
        when(configService.current()).thenReturn(properties);
        when(configService.findApis()).thenReturn(List.of(definition));
    }

    @Test
    void importNeverOverwritesExistingGatewayOrEnablesSourceAssets() {
        var settings = new LivedataConfig();
        settings.setGatewayId("source");
        var source = gateway("source","base");
        source.setEnabled(true);
        source.setSessionConfigJson("{}");
        source.setSharedGateway(true);
        source.setUrlTemplate("https://example.test");
        when(configService.getConfig()).thenReturn(settings);
        when(gatewayConfigService.getById("source")).thenReturn(source);
        var generated = gateway("generated","gateway");
        generated.setEnabled(true);
        generated.setUrlTemplate("https://example.test/orders");
        var api = apiService(null,"orders",null);
        when(mapper.toGatewayConfig(definition,source)).thenReturn(generated);
        when(mapper.toApiServiceConfig(definition)).thenReturn(api);
        when(apiServiceConfigService.existsByToolName("orders")).thenReturn(true,false);
        service.register(List.of("source-1"),false);
        verify(gatewayConfigService,never()).create(generated);
        service.register(List.of("source-1"),false);
        verify(apiServiceConfigService).create(api);
        assertThat(api.isEnabled()).isFalse();
        assertThat(source.isEnabled()).isTrue();
        assertThat(api.getGatewayId()).isEqualTo("source");
        assertThat(api.getUrlTemplate()).isEqualTo("/orders");
        verify(gatewayConfigService,never()).create(generated);
    }

    @Test
    void testsRegisteredApiWithProvidedArguments() {
        ApiServiceConfig mapped = apiService("", "livedata_orders", "");
        ApiServiceConfig registered = apiService("service-1", "livedata_orders", "gateway-1");
        ApiInvokeResult expected = new ApiInvokeResult(true, 200, Map.of(), Map.of("ok", true), "{}", null);
        Map<String, Object> arguments = Map.of("orderId", "A001");
        when(mapper.toApiServiceConfig(definition)).thenReturn(mapped);
        when(apiServiceConfigService.findByToolName("livedata_orders")).thenReturn(Optional.of(registered));
        when(apiInvokeService.invoke(registered, arguments)).thenReturn(expected);

        assertThat(service.test("source-1", arguments)).isSameAs(expected);
        verify(apiInvokeService).invoke(registered, arguments);
    }

    @Test
    void exposesRegisteredParameterSchemaForCandidateTestForm() {
        ApiServiceConfig mapped = apiService(null, "livedata_orders", null);
        mapped.setInputSchemaJson("""
            {"type":"object","properties":{"orderId":{"type":"string","default":"A001"}},"required":[]}
            """);
        when(mapper.toApiServiceConfig(definition)).thenReturn(mapped);
        when(apiServiceConfigService.findByToolName("livedata_orders")).thenReturn(Optional.empty());

        LivedataApiRegistrationService.LivedataApiCandidate candidate =
            service.listCandidates().get(0);

        assertThat(candidate.inputSchemaJson()).contains("\"orderId\"", "\"default\":\"A001\"");
    }

    @Test
    void testsCandidateBeforeRegistrationWithoutPersistingIt() {
        ApiServiceConfig mapped = apiService(null, "livedata_orders", null);
        HttpEndpointConfig selectedGateway = gateway("source-gateway", "livedata-base");
        selectedGateway.setEnabled(true);
        selectedGateway.setSessionConfigJson("{}");
        HttpEndpointConfig transientGateway = gateway(null, "http_livedata_orders");
        transientGateway.setMethod("POST");
        transientGateway.setUrlTemplate("http://livedata.local/service/OrderService/call");
        transientGateway.setHeadersJson("{\"x-ams-token\":\"token\"}");
        transientGateway.setBodyTemplate("{\"sessionId\":\"session\"}");
        transientGateway.setTimeoutMs(20000);
        LivedataConfig config = new LivedataConfig();
        config.setGatewayId("source-gateway");
        ApiInvokeResult expected = new ApiInvokeResult(true, 200, Map.of(), Map.of("rows", List.of()), "{}", null);
        Map<String, Object> arguments = Map.of("orderId", "A001");
        when(mapper.toApiServiceConfig(definition)).thenReturn(mapped);
        when(apiServiceConfigService.findByToolName("livedata_orders")).thenReturn(Optional.empty());
        when(configService.getConfig()).thenReturn(config);
        when(gatewayConfigService.getById("source-gateway")).thenReturn(selectedGateway);
        when(mapper.toGatewayConfig(definition, selectedGateway)).thenReturn(transientGateway);
        when(apiInvokeService.invoke(mapped, arguments, transientGateway)).thenReturn(expected);

        assertThat(service.test("source-1", arguments)).isSameAs(expected);
        verify(apiInvokeService).invoke(mapped, arguments, transientGateway);
        assertThat(mapped.getHeadersJson()).contains("x-ams-token");
        assertThat(mapped.getBodyTemplate()).contains("sessionId");
    }

    @Test
    void deletesRegisteredServiceAndItsDedicatedGateway() {
        ApiServiceConfig mapped = apiService("", "livedata_orders", "");
        ApiServiceConfig registered = apiService("service-1", "livedata_orders", "gateway-1");
        HttpEndpointConfig mappedGateway = gateway("", "http_livedata_orders");
        HttpEndpointConfig registeredGateway = gateway("gateway-1", "http_livedata_orders");
        when(mapper.toApiServiceConfig(definition)).thenReturn(mapped);
        when(mapper.toGatewayConfig(definition)).thenReturn(mappedGateway);
        when(apiServiceConfigService.findByToolName("livedata_orders")).thenReturn(Optional.of(registered));
        when(gatewayConfigService.findByToolName("http_livedata_orders")).thenReturn(Optional.of(registeredGateway));
        when(apiServiceConfigService.listAll()).thenReturn(List.of(registered));

        LivedataApiRegistrationService.LivedataDeletionResult result = service.deleteRegistration("source-1");

        assertThat(result.gatewayDeleted()).isTrue();
        verify(apiServiceConfigService).delete("service-1");
        verify(gatewayConfigService).delete("gateway-1");
        verify(publisher).refresh();
    }

    @Test
    void deletesManagedRegistrationByApiServiceIdFromMaintenancePage() {
        ApiServiceConfig registered = apiService("service-1", "livedata_orders", "gateway-1");
        HttpEndpointConfig registeredGateway = gateway("gateway-1", "http_livedata_orders");
        registeredGateway.setTags("livedata,api_gateway,http");
        when(apiServiceConfigService.getById("service-1")).thenReturn(registered);
        when(gatewayConfigService.getById("gateway-1")).thenReturn(registeredGateway);
        when(apiServiceConfigService.listAll()).thenReturn(List.of(registered));

        Optional<LivedataApiRegistrationService.LivedataDeletionResult> result =
            service.deleteRegisteredServiceIfManaged("service-1");

        assertThat(result).isPresent();
        assertThat(result.orElseThrow().gatewayDeleted()).isTrue();
        verify(apiServiceConfigService).delete("service-1");
        verify(gatewayConfigService).delete("gateway-1");
    }

    @Test
    void synchronizesSourceParamsIntoRegisteredServiceAndGeneratedGateway() {
        LivedataConfig livedataConfig = new LivedataConfig();
        livedataConfig.setGatewayId("source-gateway");
        HttpEndpointConfig sourceGateway = gateway("source-gateway", "http_livedata_source");
        sourceGateway.setEnabled(true);
        sourceGateway.setSessionConfigJson("{}");
        ApiServiceConfig mapped = apiService(null, "livedata_orders", null);
        mapped.setInputSchemaJson("""
            {"type":"object","properties":{"orderId":{"type":"string","default":"A001"}},"required":[]}
            """);
        mapped.setOutputSchemaJson("""
            {"type":"object","properties":{"amount":{"type":"number","description":"订单金额"}}}
            """);
        ApiServiceConfig registered = apiService("service-1", "livedata_orders", "gateway-1");
        registered.setInputSchemaJson("{\"type\":\"object\",\"properties\":{}}");
        registered.setOutputSchemaJson("{\"type\":\"object\",\"properties\":{}}");
        HttpEndpointConfig registeredGateway = gateway("gateway-1", "http_livedata_orders");
        registeredGateway.setTags("livedata,api_gateway");
        registeredGateway.setInputSchemaJson("{\"type\":\"object\",\"properties\":{}}");
        registeredGateway.setBodyTemplate("{\"data\":{}}");
        HttpEndpointConfig mappedGateway = gateway(null, "http_livedata_orders");
        mappedGateway.setInputSchemaJson(mapped.getInputSchemaJson());
        mappedGateway.setBodyTemplate("{\"data\":{\"orderId\":\"{{orderId}}\"}}");
        when(configService.getConfig()).thenReturn(livedataConfig);
        when(gatewayConfigService.getById("source-gateway")).thenReturn(sourceGateway);
        when(mapper.toApiServiceConfig(definition, null, properties())).thenReturn(mapped);
        when(apiServiceConfigService.listAll()).thenReturn(List.of(registered));
        when(gatewayConfigService.findAllById(java.util.Set.of("gateway-1"))).thenReturn(List.of(registeredGateway));
        when(mapper.toGatewayConfig(definition, sourceGateway, properties())).thenReturn(mappedGateway);
        when(apiServiceConfigService.updateDataContract(
            "service-1", mapped.getInputSchemaJson(), mapped.getOutputSchemaJson()))
            .thenReturn(registered);

        LivedataApiRegistrationService.LivedataParameterSyncResult result =
            service.synchronizeRegisteredParameterContracts();

        assertThat(result).extracting(
            LivedataApiRegistrationService.LivedataParameterSyncResult::inspected,
            LivedataApiRegistrationService.LivedataParameterSyncResult::matched,
            LivedataApiRegistrationService.LivedataParameterSyncResult::updated,
            LivedataApiRegistrationService.LivedataParameterSyncResult::skipped
        ).containsExactly(1, 1, 1, 0);
        verify(gatewayConfigService).updateParameterContract(
            "gateway-1", mapped.getInputSchemaJson(), mappedGateway.getBodyTemplate());
        verify(apiServiceConfigService).updateDataContract(
            "service-1", mapped.getInputSchemaJson(), mapped.getOutputSchemaJson());
        verify(publisher).refresh();
        verify(templateIndexService).upsertApiServiceTemplates(List.of(registered));
        verify(assetIndexService).refresh("api_service");
    }

    @Test
    void parameterSynchronizationDoesNotCreateUnregisteredApis() {
        LivedataConfig livedataConfig = new LivedataConfig();
        livedataConfig.setGatewayId("source-gateway");
        HttpEndpointConfig sourceGateway = gateway("source-gateway", "http_livedata_source");
        sourceGateway.setEnabled(true);
        sourceGateway.setSessionConfigJson("{}");
        ApiServiceConfig mapped = apiService(null, "livedata_orders", null);
        when(configService.getConfig()).thenReturn(livedataConfig);
        when(gatewayConfigService.getById("source-gateway")).thenReturn(sourceGateway);
        when(mapper.toApiServiceConfig(definition, null, properties())).thenReturn(mapped);
        when(apiServiceConfigService.listAll()).thenReturn(List.of());

        LivedataApiRegistrationService.LivedataParameterSyncResult result =
            service.synchronizeRegisteredParameterContracts();

        assertThat(result.matched()).isZero();
        assertThat(result.updated()).isZero();
        verifyNoInteractions(templateIndexService, assetIndexService);
    }

    private ApiServiceConfig apiService(String id, String toolName, String gatewayId) {
        ApiServiceConfig config = new ApiServiceConfig();
        config.setId(id);
        config.setToolName(toolName);
        config.setGatewayId(gatewayId);
        return config;
    }

    private LivedataAutoRegistrationProperties properties() {
        return configService.current();
    }

    private HttpEndpointConfig gateway(String id, String toolName) {
        HttpEndpointConfig config = new HttpEndpointConfig();
        config.setId(id);
        config.setToolName(toolName);
        return config;
    }
}
