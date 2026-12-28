package com.chatchat.api.datascience.python;

import com.chatchat.common.mcp.python.McpPythonControlPlanePort;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class PythonTemplatePublicationLifecycleTest {
    @Mock PythonAssetRepository assetRepository;
    @Mock PythonScriptRepository scriptRepository;
    @Mock PythonScriptFolderRepository folderRepository;
    @Mock PythonScriptVersionRepository versionRepository;
    @Mock PythonTemplateRepository templateRepository;
    @Mock PythonExecutionRepository executionRepository;
    @Mock McpPythonControlPlanePort mcp;
    @Mock PythonTemplateIndexService indexService;
    @Mock PythonTemplateToolRegistry registry;
    @Mock PythonDataFileRepository dataFileRepository;
    @Mock PythonDataScienceProperties properties;
    @Mock PythonSystemExampleCatalog exampleCatalog;
    @Mock PythonRuntimeService runtime;

    private PythonDataScienceService service;

    @BeforeEach
    void setUp() {
        service = new PythonDataScienceService(assetRepository, scriptRepository, folderRepository,
                versionRepository, templateRepository, executionRepository, mcp, indexService, registry,
                new ObjectMapper(), dataFileRepository, properties, exampleCatalog, runtime);
    }

    @Test
    void codeToolRequiresOwnedAssetBeforeInvokingRuntime() {
        when(assetRepository.findByIdAndTenantIdAndOwnerId("asset-1", "tenant-1", "bob"))
                .thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.codeTool("tenant-1", "bob", "asset-1", "print(1)", true))
                .isInstanceOf(IllegalArgumentException.class);
        verify(runtime, never()).ruff(any(), any(), eq(true));
    }

    @Test
    void codeToolRunsOnlyForOwnedReadyAsset() {
        PythonAssetEntity asset = asset();
        when(mcp.environment("env-1")).thenReturn(environment(1));
        when(assetRepository.findByIdAndTenantIdAndOwnerId("asset-1", "tenant-1", "alice"))
                .thenReturn(Optional.of(asset));
        PythonRuntimeService.ExecResult output = new PythonRuntimeService.ExecResult(0, "print(1)\n", "", 1, false);
        when(runtime.ruff(asset, "print(1)", true)).thenReturn(output);
        assertThat(service.codeTool("tenant-1", "alice", "asset-1", "print(1)", true)).isSameAs(output);
        verify(runtime).ruff(asset, "print(1)", true);
    }

    @Test
    void unboundFilesArePrivateVersionedAndCannotRun() {
        String key = service.scriptNamespace("tenant-1", "alice", null);
        assertThat(key).isEqualTo(service.scriptNamespace("tenant-1", "alice", ""))
                .isNotEqualTo(service.scriptNamespace("tenant-1", "bob", ""))
                .isNotEqualTo(service.scriptNamespace("tenant-2", "alice", ""));
        when(scriptRepository.saveAndFlush(any())).thenAnswer(i -> {
            PythonScriptEntity script = i.getArgument(0);
            script.setId("new");
            return script;
        });
        var saved = service.saveScript("tenant-1", "alice",
                new PythonDataScienceService.ScriptRequest(null, "", null, "demo.py", null, "print(1)", 0));
        verify(scriptRepository).findByAssetIdAndFileName(key, "demo.py");
        verify(versionRepository).save(any());
        assertThat(saved.getAssetId()).isEmpty();
        assertThat(saved.getCurrentVersion()).isEqualTo(1);
        when(scriptRepository.findLockedByIdAndTenantIdAndOwnerId("new", "tenant-1", "alice"))
                .thenReturn(Optional.of(saved));
        assertThatThrownBy(() -> service.testScript("tenant-1", "alice", "new", java.util.Map.of(), "{}"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Python 环境");
        org.mockito.Mockito.verifyNoInteractions(mcp, runtime, assetRepository);
    }

    @Test
    void offlineAssetCanSaveButMustBelongToCaller() {
        when(assetRepository.findLockedByIdAndTenantIdAndOwnerId("asset-1", "tenant-1", "alice"))
                .thenReturn(Optional.of(asset()));
        when(scriptRepository.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        var request = new PythonDataScienceService.ScriptRequest(null, "asset-1", null, "demo.py", null, "print(1)", 0);
        assertThat(service.saveScript("tenant-1", "alice", request).getAssetId()).isEqualTo("asset-1");
        assertThatThrownBy(() -> service.saveScript("tenant-1", "bob", request))
                .isInstanceOf(IllegalArgumentException.class);
        org.mockito.Mockito.verifyNoInteractions(mcp, runtime);
    }

    @Test
    void scriptSaveRejectsStaleVersionBeforeWriting() {
        PythonAssetEntity asset = asset();
        PythonScriptEntity script = script("print('newer')", 3);
        when(assetRepository.findLockedByIdAndTenantIdAndOwnerId("asset-1", "tenant-1", "alice"))
                .thenReturn(Optional.of(asset));
        when(scriptRepository.findLockedByIdAndTenantIdAndOwnerId("script-1", "tenant-1", "alice"))
                .thenReturn(Optional.of(script));
        assertThatThrownBy(() -> service.saveScript("tenant-1", "alice",
                new PythonDataScienceService.ScriptRequest("script-1", "asset-1", null, "log_analysis.py", null, "print('stale')", 2)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("version conflict");
        verify(scriptRepository, never()).saveAndFlush(any());
    }

    @Test
    void republishesScriptByUpdatingStableTemplateIdentity() throws Exception {
        PythonScriptEntity script = script("print('version 2')", 2);
        PythonAssetEntity asset = asset();
        PythonTemplateEntity existing = publishedTemplate();
        when(assetRepository.findByIdAndTenantIdAndOwnerId("asset-1", "tenant-1", "alice"))
                .thenReturn(Optional.of(asset));
        verifyByTrial(script,"{}");
        when(templateRepository.findFirstByScriptIdOrderByPublishedAtDesc("script-1"))
                .thenReturn(Optional.of(existing));
        when(templateRepository.saveAndFlush(any(PythonTemplateEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(templateRepository.save(any(PythonTemplateEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        String sourceHash = sha256(script.getSourceCode());
        when(mcp.synchronizeTemplate(eq("template-1"), any()))
                .thenReturn(new McpPythonControlPlanePort.SyncResult(
                        "template-1", "PUBLISHED", "python_log_stable", "env-1", sourceHash));
        when(indexService.index(any(PythonTemplateEntity.class)))
                .thenReturn(new PythonTemplateIndexService.IndexResult(true, "LOCAL_ONLY", ""));

        PythonTemplateEntity result = service.publish("tenant-1", "alice", "script-1",
                new PythonDataScienceService.PublishRequest("Updated log analysis", "logs", "new description",
                        "log,error", "operations", "2.0.0", " { } ", "{}"));

        assertThat(result.getId()).isEqualTo("template-1");
        assertThat(result.getToolName()).isEqualTo("python_log_stable");
        assertThat(result.getScriptVersion()).isEqualTo(2);
        assertThat(result.getSourceSnapshot()).isEqualTo("print('version 2')");
        assertThat(result.getStatus()).isEqualTo("PUBLISHED");
        assertThat(result.getMcpSyncStatus()).isEqualTo("SYNCED");
        ArgumentCaptor<McpPythonControlPlanePort.TemplatePayload> payload =
                ArgumentCaptor.forClass(McpPythonControlPlanePort.TemplatePayload.class);
        verify(mcp).synchronizeTemplate(eq("template-1"), payload.capture());
        assertThat(payload.getValue().source()).isEqualTo("print('version 2')");
        assertThat(payload.getValue().toolName()).isEqualTo("python_log_stable");
        verify(registry).register(result);
    }

    @Test
    void disablesNewRemoteTemplateWhenInitialPublicationFails() {
        PythonScriptEntity script = script("print('first version')", 1);
        PythonAssetEntity asset = asset();
        when(assetRepository.findByIdAndTenantIdAndOwnerId("asset-1", "tenant-1", "alice"))
                .thenReturn(Optional.of(asset));
        verifyByTrial(script,"{}");
        when(templateRepository.findFirstByScriptIdOrderByPublishedAtDesc("script-1"))
                .thenReturn(Optional.empty());
        when(templateRepository.saveAndFlush(any(PythonTemplateEntity.class))).thenAnswer(invocation -> {
            PythonTemplateEntity template = invocation.getArgument(0);
            template.setId("new-template");
            return template;
        });
        when(mcp.synchronizeTemplate(eq("new-template"), any()))
                .thenThrow(new IllegalStateException("connection lost after request"));

        assertThatThrownBy(() -> service.publish("tenant-1", "alice", "script-1",
                new PythonDataScienceService.PublishRequest("Log analysis", "logs", "description",
                        "log", "operations", "1.0.0", "{}", "{}")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connection lost after request");

        verify(mcp).setTemplateEnabled("new-template", false);
    }

    @Test
    void returnsExistingTemplateForOwnedScriptSoUiCanPrefillUpdateDialog() {
        PythonScriptEntity script = script("print('version 2')", 2);
        PythonTemplateEntity template = publishedTemplate();
        when(scriptRepository.findByIdAndTenantIdAndOwnerId("script-1", "tenant-1", "alice"))
                .thenReturn(Optional.of(script));
        when(templateRepository.findFirstByScriptIdOrderByPublishedAtDesc("script-1"))
                .thenReturn(Optional.of(template));

        PythonTemplateEntity result = service.templateForScript("tenant-1", "alice", "script-1");

        assertThat(result).isSameAs(template);
        assertThat(result.getTemplateName()).isEqualTo("Log analysis");
        assertThat(result.getInputSchemaJson()).isEqualTo("{}");
    }

    private PythonScriptEntity script(String source, int version) {
        PythonScriptEntity script = new PythonScriptEntity();
        script.setId("script-1");
        script.setTenantId("tenant-1");
        script.setOwnerId("alice");
        script.setAssetId("asset-1");
        script.setFileName("log_analysis.py");
        script.setSourceCode(source);
        script.setCurrentVersion(version);
        script.setStatus("TESTED");
        script.setLastTestSucceeded(true);
        return script;
    }

    @Test void environmentMutationRequiresOwnershipAndPreservesDependencies() {
        var defaults = org.mockito.Mockito.mock(PythonDefaultEnvironmentService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"defaultEnvironments",defaults);
        var asset = asset();
        when(assetRepository.findLockedByIdAndTenantIdAndOwnerId("asset-1","tenant-1","alice")).thenReturn(Optional.of(asset));
        when(assetRepository.findLockedByIdAndTenantIdAndOwnerId("asset-1","tenant-1","bob")).thenReturn(Optional.empty());
        var edit = new PythonDataScienceService.AssetRequest("renamed","desc","env-1");
        assertThatThrownBy(() -> service.updateAsset("tenant-1","bob","asset-1",edit)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.deleteAsset("tenant-1","bob","asset-1")).isInstanceOf(IllegalArgumentException.class);
        service.updateAsset("tenant-1","alice","asset-1",edit);
        assertThat(asset.getName()).isEqualTo("renamed");
        when(scriptRepository.existsByAssetId("asset-1")).thenReturn(true,false);
        assertThatThrownBy(() -> service.deleteAsset("tenant-1","alice","asset-1")).isInstanceOf(IllegalStateException.class);
        when(defaults.defaultAssetId("tenant-1","alice")).thenReturn("asset-1",null);
        assertThatThrownBy(() -> service.deleteAsset("tenant-1","alice","asset-1")).isInstanceOf(IllegalStateException.class);
        assertThat(service.deleteAsset("tenant-1","alice","asset-1")).isTrue();
        verify(assetRepository).delete(asset);
    }

    @Test void staleRunCannotExecuteAnotherEnvironmentOrScriptVersion() {
        var existing = script("print(1)",3);
        when(scriptRepository.findLockedByIdAndTenantIdAndOwnerId("script-1","tenant-1","alice")).thenReturn(Optional.of(existing));
        assertThatThrownBy(() -> service.testScript("tenant-1","alice","script-1",java.util.Map.of(),"{}","other",3))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.testScript("tenant-1","alice","script-1",java.util.Map.of(),"{}",existing.getAssetId(),2))
            .isInstanceOf(IllegalStateException.class);
        org.mockito.Mockito.verifyNoInteractions(mcp);
    }

    private PythonAssetEntity asset() {
        PythonAssetEntity asset = new PythonAssetEntity();
        asset.setId("asset-1");
        asset.setMcpEnvironmentId("env-1");
        asset.setTenantId("tenant-1");
        asset.setOwnerId("alice");
        asset.setName("Python environment");
        asset.setDescription("isolated runtime");
        asset.setMcpEnvironmentId("env-1");
        asset.setStatus("READY");
        return asset;
    }
    private McpPythonControlPlanePort.EnvironmentView environment(int version){
        return new McpPythonControlPlanePort.EnvironmentView("env-1","Test","", "python:test","3.11","1","512m","16m","16m","1000:1000","NONE","","[]",30,false,version,"PUBLISHED");
    }
    private void verifyByTrial(PythonScriptEntity script,String schema){
        when(scriptRepository.findLockedByIdAndTenantIdAndOwnerId("script-1","tenant-1","alice")).thenReturn(Optional.of(script));
        when(mcp.environment("env-1")).thenReturn(environment(1));
        when(mcp.preview(eq("env-1"),eq("tenant-1"),eq("alice"),eq("asset-1"),any(),any(),any(),any()))
            .thenReturn(new McpPythonControlPlanePort.ExecutionResult("execution-1","container-1","SUCCEEDED","{}","",0,10L));
        when(executionRepository.save(any())).thenAnswer(i->i.getArgument(0));
        service.testScript("tenant-1","alice","script-1",java.util.Map.of(),schema);
        assertThat(script.getLastTestEvidenceJson()).contains("execution-1");
    }
    @Test void rejectsSchemaCodeAndEnvironmentChangesAfterSuccessfulTrial(){
        var script=script("print(1)",1);var asset=asset();
        when(assetRepository.findByIdAndTenantIdAndOwnerId("asset-1","tenant-1","alice")).thenReturn(Optional.of(asset));
        verifyByTrial(script,"{}");
        var request=new PythonDataScienceService.PublishRequest("Test","Sales","Stats","","","1","{\"required\":[\"rows\"]}","{}");
        assertThatThrownBy(()->service.publish("tenant-1","alice","script-1",request)).hasMessageContaining("重新试运行");
        final var plain=new PythonDataScienceService.PublishRequest("Test","Sales","Stats","","","1","{}","{}");script.setSourceCode("print(2)");
        assertThatThrownBy(()->service.publish("tenant-1","alice","script-1",plain)).hasMessageContaining("重新试运行");
        script.setSourceCode("print(1)");when(mcp.environment("env-1")).thenReturn(environment(2));
        assertThatThrownBy(()->service.publish("tenant-1","alice","script-1",plain)).hasMessageContaining("重新试运行");
        verify(mcp,never()).synchronizeTemplate(any(),any());
    }
    @Test void sharesReadinessWithFingerprintButRechecksAfterTrial() {
        var script=script("print(1)",1);
        when(assetRepository.findByIdAndTenantIdAndOwnerId("asset-1","tenant-1","alice")).thenReturn(Optional.of(asset()));
        verifyByTrial(script,"{}");
        var order=org.mockito.Mockito.inOrder(mcp);
        order.verify(mcp).environment("env-1");
        order.verify(mcp).preview(eq("env-1"),eq("tenant-1"),eq("alice"),eq("asset-1"),any(),any(),any(),any());
        order.verify(mcp).environment("env-1");
        order.verifyNoMoreInteractions();
    }

    @Test void failedTrialClearsPriorSuccessfulEvidence(){
        var script=script("print(1)",1);when(assetRepository.findByIdAndTenantIdAndOwnerId("asset-1","tenant-1","alice")).thenReturn(Optional.of(asset()));
        verifyByTrial(script,"{}");
        when(mcp.preview(eq("env-1"),eq("tenant-1"),eq("alice"),eq("asset-1"),any(),any(),any(),any()))
            .thenReturn(new McpPythonControlPlanePort.ExecutionResult("execution-2","container-2","FAILED","","error",1,10L));
        service.testScript("tenant-1","alice","script-1",java.util.Map.of(),"{}");
        assertThat(script.isLastTestSucceeded()).isFalse();assertThat(script.getLastTestEvidenceJson()).isNull();
        assertThat(script.getStatus()).isEqualTo("DRAFT");
    }

    private PythonTemplateEntity publishedTemplate() {
        PythonTemplateEntity template = new PythonTemplateEntity();
        template.setId("template-1");
        template.setTenantId("tenant-1");
        template.setOwnerId("alice");
        template.setAssetId("asset-1");
        template.setScriptId("script-1");
        template.setScriptVersion(1);
        template.setTemplateName("Log analysis");
        template.setToolName("python_log_stable");
        template.setVersion("1.0.0");
        template.setScenario("logs");
        template.setDescription("old description");
        template.setKeywords("log");
        template.setDomain("operations");
        template.setInputSchemaJson("{}");
        template.setOutputSchemaJson("{}");
        template.setSourceSnapshot("print('version 1')");
        template.setSearchText("old");
        template.setStatus("PUBLISHED");
        template.setIndexStatus("LOCAL_ONLY");
        template.setRuntimeStatus("READY");
        template.setMcpSyncStatus("SYNCED");
        template.setPublishedAt(Instant.now().minusSeconds(60));
        template.setUpdatedAt(Instant.now().minusSeconds(60));
        return template;
    }

    private String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
