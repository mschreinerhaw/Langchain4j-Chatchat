package com.chatchat.api.runtime.coding.knowledge;

import com.chatchat.api.model.PlatformInternetPolicy;
import com.chatchat.api.controller.mcp.McpControlPlaneClient;
import com.chatchat.common.retrieval.*;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class CodingInternetAccessTest {
    @Test void nativeDownloadsDoNotGetAdvertisedToLegacySandboxSdkProfiles(){
        assertThat(CodingInternetAccess.TOOLS).containsExactlyInAnyOrder("web_search","web_fetch");
        assertThat(CodingInternetAccess.NATIVE_TOOLS).contains("web_download");
    }
    @Test void disabledAndUnauthorizedCapabilitiesHaveExplicitReasonsWithoutSearching() {
        assertThat(internet.availability(contract.scope(),"agent","",true,false))
            .containsEntry("status","UNKNOWN").containsEntry("reasonCode","MODEL_BINDING_UNAVAILABLE");
        when(models.read("model-a")).thenReturn(new PlatformInternetPolicy.Policy(false,"provider",3));
        assertThat(internet.availability(contract.scope(),"agent","model-a",true,false))
            .containsEntry("reasonCode","MODEL_INTERNET_DISABLED").containsEntry("serviceChecked",false).containsEntry("toolsAvailable",false);
        when(models.read("model-a")).thenReturn(new PlatformInternetPolicy.Policy(true,"provider",3));
        when(agents.resolve(anyString(),anyString(),anyString(),anyBoolean())).thenReturn(Set.of());
        assertThat(internet.availability(contract.scope(),"agent","model-a",true,false)).containsEntry("reasonCode","INTERNET_NOT_AUTHORIZED");
        verifyNoInteractions(mcp);
    }
    @Test void configurationAvailabilityNeverPromotesAnUnadmittedCapabilityOrClaimsServiceHealth() {
        assertThat(internet.availability(contract.scope(),"agent","model-a",true,true))
            .containsEntry("reasonCode","CONFIGURED_NOT_PROBED").containsEntry("serviceChecked",false);
        assertThat(internet.availability(contract.scope(),"agent","model-a",true,false))
            .containsEntry("reasonCode","CAPABILITY_NOT_ADMITTED").containsEntry("toolsAvailable",false);
        when(models.providers()).thenThrow(new IllegalStateException("private endpoint or credential"));
        var failure=internet.availability(contract.scope(),"agent","model-a",true,false);
        assertThat(failure).containsEntry("status","UNKNOWN").containsEntry("reasonCode","CONFIGURATION_UNAVAILABLE");
        assertThat(failure.toString()).doesNotContain("private endpoint","credential");verifyNoInteractions(mcp);
    }
    @Test void controlledProbeUsesOnePublicQueryWithoutLanguageAndNeverEnablesConfiguration() throws Exception {
        var scope=mock(KernelDataScope.class);when(scope.tenantId()).thenReturn("tenant");when(scope.userId()).thenReturn("user");
        when(mcp.request(eq("POST"),eq("/api/v1/internet-search/read"),any())).thenAnswer(call->{
            var request=call.getArgument(2,com.fasterxml.jackson.databind.JsonNode.class);
            assertThat(request.path("arguments").path("count").asInt()).isEqualTo(1);
            assertThat(request.path("arguments").has("language")).isFalse();
            return json.valueToTree(Map.of("status","OK","count",1,"items",List.of(Map.of("url","https://example.test")),"retrieved_at","2026-11-06T00:00:00Z"));
        });
        assertThat(internet.probe(scope,"agent","model-a",null)).containsEntry("serviceChecked",true).containsEntry("queryHasResults",true);
        verify(mcp,times(1)).request(eq("POST"),eq("/api/v1/internet-search/read"),any());
        when(agents.resolve(anyString(),anyString(),anyString(),anyBoolean())).thenReturn(Set.of());
        assertThat(internet.probe(scope,"agent","model-a",null)).containsEntry("serviceChecked",false).containsEntry("errorCode","INTERNET_NOT_AUTHORIZED");
        verifyNoMoreInteractions(mcp);
    }
    final ObjectMapper json=new ObjectMapper();
    final PlatformInternetPolicy models=mock(PlatformInternetPolicy.class);
    final AgentResourceScopePort agents=mock(AgentResourceScopePort.class);
    final CodingTaskContract contract=mock(CodingTaskContract.class,RETURNS_DEEP_STUBS);
    final McpControlPlaneClient mcp=mock(McpControlPlaneClient.class);
    final CodingInternetAccess internet=new CodingInternetAccess(models,agents,mcp,json);
    @BeforeEach void configure()throws Exception{
        when(models.read("model-a")).thenReturn(new PlatformInternetPolicy.Policy(true,"provider",3));when(models.active("model-a")).thenReturn(true);
        when(models.providers()).thenReturn(json.readTree("[{\"id\":\"provider\",\"enabled\":true,\"configured\":true,\"revision\":7}]"));
        when(agents.resolve(anyString(),anyString(),anyString(),anyBoolean())).thenReturn(Set.of(AgentResourcePolicy.INTERNET));
        when(contract.scope().tenantId()).thenReturn("tenant");when(contract.scope().userId()).thenReturn("user");
        when(contract.authorization().allowedTools()).thenReturn(List.of("web_search","web_fetch"));
        when(contract.authorization().networkPolicy()).thenReturn(CodingTaskContract.NetworkPolicy.NONE);
        when(contract.runtimeContext()).thenReturn(Map.of("model",Map.of("selectedModel","model-a"),"internetSearch",Map.of("modelName","model-a","modelRevision",3L,"providerId","provider","providerRevision",7L,"agentId","agent","explicitlyRequested",false)));
    }
    @Test void allowsOnlyCurrentIntersectedAuthority(){assertThatCode(()->internet.require(contract,"web_search")).doesNotThrowAnyException();assertThatThrownBy(()->internet.require(contract,"shell")).isInstanceOf(SecurityException.class);}
    @Test void routesOnlySelectedProvidersAndRechecksAfterIo() throws Exception {
        var providers=List.of(Map.of("id","provider","name","One","revision",7),Map.of("id","second","name","Two","revision",2));
        when(models.read("model-a")).thenReturn(new PlatformInternetPolicy.Policy(true,"provider",3,List.of("provider","second")));
        when(models.providers()).thenReturn(json.valueToTree(List.of(Map.of("id","provider","enabled",true,"configured",true,"revision",7),Map.of("id","second","enabled",true,"configured",true,"revision",2))));
        var p=new HashMap<String,Object>((Map<String,Object>)contract.runtimeContext().get("internetSearch"));p.put("providers",providers);
        when(contract.runtimeContext()).thenReturn(Map.of("model",Map.of("selectedModel","model-a"),"internetSearch",p));
        when(contract.taskId()).thenReturn("task");
        when(mcp.request(eq("POST"),eq("/api/v1/internet-search/read"),any())).thenAnswer(call->{
            var request=call.getArgument(2,com.fasterxml.jackson.databind.JsonNode.class);
            assertThat(request.path("providerId").asText()).isEqualTo("second");
            assertThat(request.path("arguments").has("provider_id")).isFalse();
            return json.valueToTree(Map.of("status","OK","provider_id","second"));
        });
        assertThat(internet.read(contract,"web_search","call",json.readTree("{\"query\":\"public\",\"provider_id\":\"second\"}"))).containsEntry("provider_id","second");
        assertThatThrownBy(()->internet.read(contract,"web_search","bad",json.readTree("{\"query\":\"public\",\"provider_id\":\"other\"}"))).isInstanceOf(SecurityException.class);
        when(mcp.request(eq("POST"),eq("/api/v1/internet-search/read"),any())).thenAnswer(call->{
            when(models.read("model-a")).thenReturn(new PlatformInternetPolicy.Policy(false,"provider",4,List.of("provider","second")));
            return json.valueToTree(Map.of("status","OK","privateLateResult","withheld"));
        });
        assertThatThrownBy(()->internet.read(contract,"web_search","late",json.readTree("{\"query\":\"public\",\"provider_id\":\"second\"}"))).isInstanceOf(SecurityException.class);
    }
    @Test void offThenOnCannotReviveOldTasks(){
        when(models.read("model-a")).thenReturn(new PlatformInternetPolicy.Policy(false,"provider",4));
        assertThatThrownBy(()->internet.require(contract,"web_search")).isInstanceOf(SecurityException.class);
        when(models.read("model-a")).thenReturn(new PlatformInternetPolicy.Policy(true,"provider",5));
        assertThatThrownBy(()->internet.require(contract,"web_search")).isInstanceOf(SecurityException.class);
    }
    @Test void liveUserGrantRevocationBlocksPreviouslyGrantedTask(){
        when(agents.resolve(anyString(),anyString(),anyString(),anyBoolean())).thenReturn(Set.of());
        assertThatThrownBy(()->internet.require(contract,"web_fetch")).isInstanceOf(SecurityException.class);
    }
    @Test void providerRevisionAndModelPublicationAreLive()throws Exception{
        when(models.providers()).thenReturn(json.readTree("[{\"id\":\"provider\",\"enabled\":true,\"configured\":true,\"revision\":8}]"));
        assertThatThrownBy(()->internet.require(contract,"web_search")).isInstanceOf(SecurityException.class);
        when(models.active("model-a")).thenReturn(false);
        assertThatThrownBy(()->internet.require(contract,"web_search")).isInstanceOf(SecurityException.class);
    }
    @Test void networkPermissionCannotBeExpandedByContract(){
        when(contract.authorization().networkPolicy()).thenReturn(CodingTaskContract.NetworkPolicy.ALLOWLIST);
        assertThatThrownBy(()->internet.require(contract,"web_search")).isInstanceOf(SecurityException.class);
    }
    @Test void providerOutageDoesNotPreventIndependentInternalAnalysis(){
        var scope=mock(KernelDataScope.class);when(scope.tenantId()).thenReturn("tenant");when(scope.userId()).thenReturn("user");
        when(models.providers()).thenThrow(new IllegalStateException("Provider control plane offline"));
        assertThat(internet.snapshot(scope,"agent","model-a",false)).isEmpty();
    }
    @Test void quotaIsTaskScopedAcrossToolsAndDoesNotReplaceAuthorization() {
        when(contract.taskId()).thenReturn("first");
        when(mcp.request(eq("POST"),anyString(),any())).thenReturn(json.createObjectNode().put("errorCode","TASK_SEARCH_QUOTA"));
        assertThat(internet.read(contract,"web_search","1",json.createObjectNode())).containsEntry("mcpDispatched",true);
        assertThat(internet.read(contract,"web_fetch","2",json.createObjectNode())).containsEntry("mcpDispatched",false)
            .containsEntry("analysisItemStatus","BLOCKED").containsEntry("dataAvailable","UNKNOWN");
        when(models.active("model-a")).thenReturn(false);
        assertThatThrownBy(()->internet.read(contract,"web_search","3",json.createObjectNode())).isInstanceOf(SecurityException.class);
        when(models.active("model-a")).thenReturn(true);
        when(contract.taskId()).thenReturn("second");
        assertThat(internet.read(contract,"web_search","4",json.createObjectNode())).containsEntry("mcpDispatched",true);
        verify(mcp,times(2)).request(eq("POST"),anyString(),any());
    }
}
