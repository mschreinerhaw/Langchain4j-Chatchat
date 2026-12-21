package com.chatchat.api.runtime.coding;

import com.chatchat.api.runtime.coding.nativecline.*;
import com.chatchat.api.runtime.coding.knowledge.CodingInternetAccess;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.retrieval.SkillExecutionScopePort;
import com.chatchat.chat.skills.release.AgentReleaseService;
import com.chatchat.chat.skills.runtime.SkillAnalysisContextService;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class NativeTaskCapabilitiesTest {
    @Test void inputOnlyDoesNotResolveExternalCapabilitiesEvenWithAnAgent() {
        var business = mock(NativeBusinessResources.class);
        var documents = mock(com.chatchat.api.runtime.coding.knowledge.CodingDocumentSearchAccess.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "business", business);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "documents", documents);
        var value = service.capture(scope, "model", Map.of("authorizationAgentId", "agent",
                "plannerEnhancementInputOnly", true), Map.of());
        assertThat(value).containsKeys("model", "skills")
                .doesNotContainKeys("businessResources", "internetSearch", "internetAvailability");
        verifyNoInteractions(business, documents, internet);
    }

    @org.junit.jupiter.api.Test void documentCapabilityUsesTheSelectedAgentIndependentlyOfInternet(){
        var documents=org.mockito.Mockito.mock(com.chatchat.api.runtime.coding.knowledge.CodingDocumentSearchAccess.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"documents",documents);
        var profile=Map.<String,Object>of("schemaVersion","runtime_os.document_search.v1","agentId","agent","toolName","mcp_chatchat_mcp_server_document_search","explicitlyRequested",false);
        org.mockito.Mockito.when(documents.snapshot(scope,"agent",false)).thenReturn(profile);
        org.mockito.Mockito.when(internet.snapshot(scope,"agent","model",false)).thenReturn(Map.of());
        org.mockito.Mockito.when(internet.availability(scope,"agent","model",false,false)).thenReturn(CodingInternetAccess.availabilityStatus("UNAVAILABLE","MODEL_INTERNET_DISABLED"));
        var value=service.capture(scope,"model",Map.of("authorizationAgentId","agent"),Map.of());
        assertThat(value).containsEntry("documentSearch",profile).doesNotContainKey("internetSearch");
    }
    final CodingInternetAccess internet=mock(CodingInternetAccess.class);
    final SkillExecutionScopePort scopes=mock(SkillExecutionScopePort.class);
    final AgentReleaseService releases=mock(AgentReleaseService.class);
    final SkillAnalysisContextService catalogs=mock(SkillAnalysisContextService.class);
    final KernelDataScope scope=new KernelDataScope("tenant","user",null,null,"run",null,Map.of());
    final NativeTaskCapabilities service=new NativeTaskCapabilities(internet,mock(NativeS3Settings.class),releases,scopes,catalogs);
    @Test void genericTasksDoNotGainUnrequestedAgentCapabilities(){
        assertThat(service.forAgent(scope,null,"model",true,"objective")).isEmpty();verifyNoInteractions(scopes,releases,catalogs,internet);
    }
    @Test void agentIdentityWithoutLiveGrantCannotExposeAnyCatalog(){
        when(scopes.resolve("tenant","user","other",List.of(),List.of())).thenReturn(SkillExecutionScopePort.EffectiveScope.denied(List.of()));
        assertThatThrownBy(()->service.forAgent(scope,"other","model",true,"objective")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoInteractions(releases,catalogs,internet);
    }
    @Test void aHistoricalReleaseDoesNotKeepARecalledAgentAvailable() {
        when(scopes.resolve("tenant","user","agent",List.of(),List.of()))
            .thenReturn(new SkillExecutionScopePort.EffectiveScope(List.of(),List.of(),List.of(),true,true));
        when(releases.resolvePublished("agent")).thenReturn(Optional.of(mock(com.chatchat.chat.skills.model.SkillDefinition.class)));
        var business=mock(NativeBusinessResources.class);
        var catalog=mock(com.chatchat.chat.skills.catalog.SkillCatalogService.class);
        when(business.catalog()).thenReturn(catalog);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"business",business);
        assertThatThrownBy(()->service.forAgent(scope,"agent","model",false,"question"))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class).hasMessageContaining("no longer published");
        verify(catalog).isPublished("agent");
        verifyNoInteractions(catalogs,internet);
    }

    @Test void unpublishedAgentIsDeniedEvenWhenTheAccountCanSeeItsDraft(){
        when(scopes.resolve("tenant","user","agent",List.of(),List.of())).thenReturn(new SkillExecutionScopePort.EffectiveScope(List.of(),List.of(),List.of(),true,true));
        when(releases.resolvePublished("agent")).thenReturn(Optional.empty());
        assertThatThrownBy(()->service.forAgent(scope,"agent","model",true,"objective")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);verifyNoInteractions(catalogs,internet);
    }
    @Test void snapshotUsesExistingInternetPolicyAndDoesNotInventAProvider(){
        when(internet.snapshot(scope,"agent","model",false)).thenReturn(Map.of());
        when(internet.availability(scope,"agent","model",false,false)).thenReturn(CodingInternetAccess.availabilityStatus("UNAVAILABLE","MODEL_INTERNET_DISABLED"));
        var value=service.capture(scope,"model",Map.of("authorizationAgentId","agent"),Map.of());
        assertThat(value).containsKeys("model","skills").doesNotContainKey("internetSearch");verify(internet).snapshot(scope,"agent","model",false);verifyNoInteractions(scopes,releases,catalogs);
    }
    @Test void visualPreferenceSurvivesNativeCaptureEvenForQaAndDoesNotGrantTools(){
        when(internet.snapshot(scope,"agent","model",false)).thenReturn(Map.of());
        when(internet.availability(scope,"agent","model",false,false)).thenReturn(CodingInternetAccess.availabilityStatus("UNAVAILABLE","MODEL_INTERNET_DISABLED"));
        var value=service.capture(scope,"model",Map.of("authorizationAgentId","agent","taskType","QA","reportMode","visual","reportPresentation",Map.of("density","compact","autoCharts",false)),Map.of());
        assertThat(value).containsEntry("reportMode","visual").doesNotContainKey("internetSearch");
        assertThat((Map<String,Object>)value.get("reportPresentation")).containsEntry("density","compact").containsEntry("autoCharts",false);
    }

}
