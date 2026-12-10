package com.chatchat.api.controller.system;

import com.chatchat.api.enterprise.OpenPageService;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.chat.uiartifact.UiArtifactEntity;
import com.chatchat.chat.uiartifact.UiArtifactRepository;
import com.chatchat.chat.uiartifact.UiArtifactService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class UiArtifactControllerTest {

    private UiArtifactService artifactService;
    private UiArtifactRepository artifacts;
    private ObjectAccessService access;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        artifactService = mock(UiArtifactService.class);
        artifacts = mock(UiArtifactRepository.class);
        access = mock(ObjectAccessService.class);
        mockMvc = standaloneSetup(new UiArtifactController(artifactService, artifacts, access)).build();
    }

    @Test
    void bindsArtifactIdWithoutCompilerParameterMetadata() throws Exception {
        when(artifactService.manifest("tenant-a", "ui-1"))
            .thenReturn(Optional.of(Map.of("artifactId", "ui-1")));

        mockMvc.perform(get("/api/v1/ui-artifacts/ui-1")
                .accept(org.springframework.http.MediaType.APPLICATION_JSON)
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.artifactId").value("ui-1"));
    }

    @Test
    void openSessionCannotReadAnArtifactFromAnotherTaskOwner() {
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a");
        request.setAttribute(OpenPageService.REQUEST_SCOPE, new OpenPageService.Access("portal", null, null, null));
        var artifact = new UiArtifactEntity();
        artifact.setTaskId("other-task");
        when(artifacts.findByArtifactIdAndTenantId("ui-1", "tenant-a")).thenReturn(Optional.of(artifact));
        doThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND))
            .when(access).requireTask(request, "other-task");
        var controller = new UiArtifactController(artifactService, artifacts, access);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.resource("ui-1", "visual-report", request))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoInteractions(artifactService);
    }

    @Test
    void bindsArtifactAndResourceIdsWithoutCompilerParameterMetadata() throws Exception {
        when(artifactService.resource("tenant-a", "ui-1", "answer"))
            .thenReturn(Optional.of("report"));

        mockMvc.perform(get("/api/v1/ui-artifacts/ui-1/resources/answer")
                .accept(org.springframework.http.MediaType.APPLICATION_JSON)
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data").value("report"));
    }
}
