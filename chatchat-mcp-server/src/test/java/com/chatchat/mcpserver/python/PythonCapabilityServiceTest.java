package com.chatchat.mcpserver.python;

import com.chatchat.common.security.InternalCredentialProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class PythonCapabilityServiceTest {
    @Mock private PythonEnvironmentRepository environments;
    @Mock private PythonTemplateAssetRepository templates;
    @Mock private PythonRuntimeExecutionRepository executions;
    @Mock private PythonDockerRuntime runtime;
    @Mock private InternalCredentialProperties credentials;
    @Mock private PythonMcpToolPublisher publisher;
    @Mock private PythonTemplateArgumentResolver argumentResolver;
    @Mock private PythonTemplateSearchService templateSearch;
    @Mock private PythonDataFileService dataFiles;

    private PythonCapabilityService service;

    @BeforeEach
    void setUp() {
        service = new PythonCapabilityService(environments, templates, executions, runtime, credentials,
            publisher, new ObjectMapper(), argumentResolver, templateSearch, dataFiles);
    }

    @Test
    void environmentDeletionRejectsReferencesAndRequiresUnpublishedRow() {
        when(templates.existsByEnvironmentId("e")).thenReturn(true, false);
        assertThrows(IllegalArgumentException.class, () -> service.deleteEnvironment("e"));
        verify(environments, never()).deleteUnpublished("e");
        assertThrows(IllegalArgumentException.class, () -> service.deleteEnvironment("e"));
        when(environments.deleteUnpublished("e")).thenReturn(1);
        service.deleteEnvironment("e");
    }

    @Test
    void templateEditAndPublicationUseSavedEnvironmentAndKeepSource() {
        PythonTemplate template = new PythonTemplate();
        template.setStatus("DISABLED");
        template.setSourceCiphertext("opaque");
        template.setEnvironmentId("env-1");
        when(templates.findById("t")).thenReturn(Optional.of(template));
        when(templates.saveAndFlush(template)).thenReturn(template);
        when(templates.save(template)).thenReturn(template);
        when(environments.findById("env-1")).thenReturn(Optional.of(environment("DISABLED", 1)),
            Optional.of(environment("PUBLISHED", 1)));
        service.updateTemplateMetadata("t", new PythonCapabilityService.TemplateMetadataRequest(
            "edited", "scenario", "description", "", "", "", "{}", "{}"));
        assertEquals("edited", template.getTemplateName());
        assertEquals("opaque", template.getSourceCiphertext());
        assertThrows(IllegalArgumentException.class, () -> service.setTemplateEnabled("t", true));
        assertEquals("PUBLISHED", service.setTemplateEnabled("t", true).getStatus());
        assertEquals("DISABLED", service.setTemplateEnabled("t", false).getStatus());
    }

    @Test
    void deletingTemplateRequiresIdleUnpublishedRowAndRefreshesTools() {
        when(executions.existsByTemplateIdAndStatus("t", "RUNNING")).thenReturn(true, false);
        assertThrows(IllegalArgumentException.class, () -> service.deleteTemplate("t"));
        verify(templates, never()).deleteUnpublished("t");
        assertThrows(IllegalArgumentException.class, () -> service.deleteTemplate("t"));
        verify(publisher, never()).refresh();
        when(templates.deleteUnpublished("t")).thenReturn(1);
        service.deleteTemplate("t");
        verify(publisher).refresh();
    }

    @Test
    void disabledEnvironmentCanBeEditedAsNextDraftVersion() {
        PythonEnvironment environment = environment("DISABLED", 2);
        when(environments.findById("env-1")).thenReturn(Optional.of(environment));
        when(environments.save(any(PythonEnvironment.class))).thenAnswer(invocation -> invocation.getArgument(0));

        PythonEnvironment saved = service.saveEnvironment(request());

        assertEquals("DRAFT", saved.getStatus());
        assertEquals(3, saved.getVersionNumber());
        assertEquals("chatchat-python-runtime:3.11-v2", saved.getDockerImage());
    }

    @Test
    void publishedEnvironmentMustBeUnpublishedBeforeEditing() {
        when(environments.findById("env-1")).thenReturn(Optional.of(environment("PUBLISHED", 2)));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
            () -> service.saveEnvironment(request()));

        assertEquals("请先取消发布环境再进行修改", error.getMessage());
    }

    @Test
    void unavailablePublicationStaysVisibleAndRecoversWithoutRepublishing() throws Exception {
        var env = environment("PUBLISHED", 1);
        when(environments.findByStatusOrderByNameAsc("PUBLISHED")).thenReturn(List.of(env));
        when(environments.findById("env-1")).thenReturn(Optional.of(env));
        when(runtime.resolveImageId(env)).thenThrow(new PythonDockerRuntime.ImageFailure("missing"));
        assertEquals(0, service.environments(true).size());
        var row = service.environments(true, true).get(0);
        assertEquals("PUBLISHED", row.getStatus());
        assertEquals("UNAVAILABLE", row.getAvailability());
        assertEquals("missing", row.getAvailabilityMessage());
        assertEquals("UNAVAILABLE", service.environmentState("env-1").getStatus());
        assertEquals("PUBLISHED", env.getStatus());
        org.mockito.Mockito.doReturn("sha256:test").when(runtime).resolveImageId(env);
        assertEquals("READY", service.environments(true, true).get(0).getAvailability());
    }

    @Test
    void rejectBadPublicationWithoutDisclosingDaemonOutput() throws Exception {
        var env = environment("DRAFT", 1);
        when(environments.findById("env-1")).thenReturn(Optional.of(env));
        var failure = PythonDockerRuntime.imageFailure(new PythonDockerRuntime.ExecResult(
                "", 1, "", "permission denied /private/path", 2, false));
        when(runtime.resolveImageId(env)).thenThrow(failure);
        var error = assertThrows(IllegalArgumentException.class, () -> service.publishEnvironment("env-1", true));
        assertEquals("无法发布环境：MCP 无权连接容器服务，请检查节点授权", error.getMessage());
        assertEquals("DRAFT", env.getStatus());
    }

    private PythonEnvironment environment(String status, int version) {
        PythonEnvironment environment = new PythonEnvironment();
        environment.setId("env-1");
        environment.setStatus(status);
        environment.setVersionNumber(version);
        return environment;
    }

    private PythonCapabilityService.EnvironmentRequest request() {
        return new PythonCapabilityService.EnvironmentRequest("env-1", "数据科学环境", "二次编辑",
            "chatchat-python-runtime:3.11-v2", "3.11", "2", "4g", "2g", "512m",
            "10001:10001", "NONE", "", List.of("pandas==2.2.2"), 300);
    }
}
