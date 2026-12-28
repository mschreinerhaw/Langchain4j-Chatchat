package com.chatchat.api.datascience.python;

import com.chatchat.common.mcp.python.McpPythonControlPlanePort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

import org.springframework.web.multipart.MultipartFile;
import org.springframework.scheduling.annotation.Scheduled;

@Slf4j
@Service
@RequiredArgsConstructor
public class PythonDataScienceService {
    private final PythonAssetRepository assetRepository;
    private final PythonScriptRepository scriptRepository;
    private final PythonScriptFolderRepository folderRepository;
    private final PythonScriptVersionRepository versionRepository;
    private final PythonTemplateRepository templateRepository;
    private final PythonExecutionRepository executionRepository;
    private final McpPythonControlPlanePort mcp;
    private final PythonTemplateIndexService indexService;
    private final PythonTemplateToolRegistry registry;
    private final ObjectMapper objectMapper;
    private final PythonDataFileRepository dataFileRepository;
    private final PythonDataScienceProperties properties;
    private final PythonSystemExampleCatalog exampleCatalog;
    private final PythonRuntimeService runtime;
    @org.springframework.beans.factory.annotation.Autowired
    private PythonDefaultEnvironmentService defaultEnvironments;

    public PythonRuntimeService.ExecResult codeTool(String tenant, String owner, String assetId, String source, boolean format) {
        PythonAssetEntity asset = ownedReadyAsset(assetId, tenant, owner);
        return runtime.ruff(asset, source, format);
    }

    public Workbench workbench(String tenant, String owner) {
        return workbench(tenant, owner, true);
    }

    public List<PythonAssetEntity> runtimeAssets(String tenant, String owner) {
        var assets = assetRepository.findByTenantIdAndOwnerIdOrderByCreatedAtDesc(tenant, owner);
        assets.forEach(this::applyMcpEnvironmentStatus);
        return assets;
    }

    @Transactional(readOnly = true)
    public Workbench workbench(String tenant, String owner, boolean checkRuntime) {
        var assets = checkRuntime ? runtimeAssets(tenant, owner)
                : assetRepository.findByTenantIdAndOwnerIdOrderByCreatedAtDesc(tenant, owner);
        if (!checkRuntime) assets.forEach(asset -> asset.setStatus("CHECKING"));
        return new Workbench(assets, folderRepository.findByTenantIdAndOwnerIdOrderBySortOrderAscNameAsc(tenant, owner), scriptRepository.findByTenantIdAndOwnerIdOrderByUpdatedAtDesc(tenant, owner), executionRepository.findTop50ByTenantIdAndOwnerIdOrderByStartedAtDesc(tenant, owner), dataFileRepository.findByTenantIdAndOwnerIdOrderByCreatedAtDesc(tenant, owner), exampleCatalog.list(),
            defaultEnvironments == null ? null : defaultEnvironments.defaultAssetId(tenant, owner));
    }

    public List<McpPythonControlPlanePort.EnvironmentView> publishedEnvironments() {
        return mcp.environments();
    }

    @Transactional
    public PythonAssetEntity createAsset(String tenant, String owner, AssetRequest request) {
        return saveAsset(tenant, owner, new PythonAssetEntity(), request);
    }

    private PythonAssetEntity lockedAsset(String tenant, String owner, String id) {
        return assetRepository.findLockedByIdAndTenantIdAndOwnerId(id, tenant, owner)
            .orElseThrow(() -> new IllegalArgumentException("环境不存在或不属于当前用户"));
    }

    @Transactional
    public PythonAssetEntity updateAsset(String tenant, String owner, String id, AssetRequest request) {
        return saveAsset(tenant, owner, lockedAsset(tenant, owner, id), request);
    }

    @Transactional
    public boolean deleteAsset(String tenant, String owner, String id) {
        var asset = lockedAsset(tenant, owner, id);
        if (id.equals(defaultEnvironments.defaultAssetId(tenant, owner)))
            throw new IllegalStateException("请先将其他可用环境设为默认环境");
        if (scriptRepository.existsByAssetId(id) || templateRepository.existsByAssetId(id))
            throw new IllegalStateException("环境仍关联脚本或模板，请先处理关联内容");
        assetRepository.delete(asset);
        return true;
    }

    private PythonAssetEntity saveAsset(String tenant, String owner, PythonAssetEntity asset, AssetRequest request) {
        if (request == null) throw new IllegalArgumentException("环境配置不能为空");
        requireText(request.name(), "环境名称不能为空");
        requireText(request.environmentId(), "必须选择 MCP 已发布环境");
        if (request.name().trim().length() > 160 || (request.description()!=null && request.description().length()>2000))
            throw new IllegalArgumentException("环境名称或描述过长");
        asset.setName(request.name().trim());
        asset.setDescription(trim(request.description()));
        if (asset.getMcpEnvironmentId()!=null) {
            if (request.environmentId().equals(asset.getMcpEnvironmentId()))
                return assetRepository.save(asset);
            if (templateRepository.existsByAssetId(asset.getId()))
                throw new IllegalStateException("已有模板绑定此环境，请新建环境并重新发布模板");
        }
        var env = mcp.environment(request.environmentId());
        if (!"PUBLISHED".equalsIgnoreCase(or(env.status(), "")))
            throw new IllegalArgumentException("必须选择 MCP 已发布环境");
        asset.setTenantId(tenant);
        asset.setOwnerId(owner);
        asset.setMcpEnvironmentId(env.id());
        asset.setMcpEnvironmentVersion(env.versionNumber());
        asset.setDockerImage(env.dockerImage());
        asset.setPythonVersion(env.pythonVersion());
        asset.setCpuLimit(env.cpuLimit());
        asset.setMemoryLimit(env.memoryLimit());
        asset.setDiskLimit(env.diskLimit());
        asset.setTimeoutSeconds(env.timeoutSeconds());
        asset.setRuntimeUser(env.runtimeUser());
        asset.setNetworkPolicy(env.networkPolicy());
        asset.setNetworkEnabled(env.networkEnabled());
        asset.setDependenciesJson(or(env.requirementsJson(), "[]"));
        asset.setStatus("CREATING");
        asset = assetRepository.saveAndFlush(asset);
        var result = mcp.provision(env.id(), tenant, owner, asset.getId());
        if (!result.ready()) throw new IllegalStateException("MCP 环境初始化失败，请检查节点镜像及工作目录");
        asset.setContainerName(result.containerName());
        asset.setWorkspacePath(result.workspacePath());
        asset.setStatus("READY");
        asset.setStatusMessage("MCP 隔离环境已就绪");
        return assetRepository.save(asset);
    }

    String scriptNamespace(String tenant, String owner, String assetId) {
        if (assetId != null && !assetId.isBlank()) return lockedAsset(tenant, owner, assetId).getId();
        return PythonScriptEntity.DRAFT_PREFIX + sha256(tenant.length() + ":" + tenant + owner).substring(0, 56);
    }

    @Transactional
    public PythonScriptEntity saveScript(String tenant, String owner, ScriptRequest request) {
        String namespace = scriptNamespace(tenant, owner, request.assetId());
        requireText(request.fileName(), "脚本文件名不能为空");
        if(!"__init__.py".equals(request.fileName()) || request.sourceCode()==null)
            requireText(request.sourceCode(), "脚本代码不能为空");
        String file = request.fileName().trim();
        if (!file.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,170}\\.py"))
            throw new IllegalArgumentException("脚本文件名必须是安全的 .py 文件名");
        String folderId = trim(request.folderId());
        if (!folderId.isBlank()) ownedFolder(folderId, tenant, owner);
        PythonScriptEntity script = request.id() == null || request.id().isBlank() ? scriptRepository.findByAssetIdAndFileName(namespace, file).orElseGet(PythonScriptEntity::new) : scriptRepository.findLockedByIdAndTenantIdAndOwnerId(request.id(), tenant, owner)
                .orElseThrow(() -> new IllegalArgumentException("Python Script does not exist or is not owned by the current user"));
        if (script.getId() != null && (!tenant.equals(script.getTenantId()) || !owner.equals(script.getOwnerId())))
            throw new IllegalArgumentException("脚本不存在或不属于当前用户");
        if (request.expectedVersion() != null && request.expectedVersion() != script.getCurrentVersion())
            throw new IllegalStateException("Python Script version conflict; reload before saving");
        if (script.getId() != null) {
            String currentScriptId = script.getId();
            scriptRepository.findByAssetIdAndFileName(namespace, file).filter(existing -> !existing.getId().equals(currentScriptId)).ifPresent(existing -> {
                throw new IllegalArgumentException("当前工作区已存在同名脚本：" + file);
            });
        }
        if (script.getId() == null) {
            script.setTenantId(tenant);
            script.setOwnerId(owner);
            script.setCurrentVersion(0);
        }
        // The draft follows the selected, owner-checked environment. Published snapshots
        // retain their own binding until the script is tested and published again.
        script.setAssetId(namespace);
        script.setFolderId(folderId.isBlank() ? null : folderId);
        script.setFileName(file);
        script.setTitle(or(request.title(), file));
        script.setSourceCode(request.sourceCode());
        script.setStatus("DRAFT");
        script.setLastTestSucceeded(false);
        script.setLastTestEvidenceJson(null);
        script.setCurrentVersion(script.getCurrentVersion() + 1);
        script = scriptRepository.saveAndFlush(script);
        PythonScriptVersionEntity version = new PythonScriptVersionEntity();
        version.setScriptId(script.getId());
        version.setVersionNumber(script.getCurrentVersion());
        version.setSourceCode(script.getSourceCode());
        version.setSourceHash(sha256(script.getSourceCode()));
        versionRepository.save(version);
        return script;
    }

    @Transactional
    public PythonExecutionEntity testScript(String tenant, String owner, String scriptId, Map<String, Object> parameters, String inputSchema) {
        return testScript(tenant, owner, scriptId, parameters, inputSchema, null, null);
    }

    @Transactional
    public PythonExecutionEntity testScript(String tenant, String owner, String scriptId, Map<String,Object> parameters,
            String inputSchema, String expectedAssetId, Integer expectedVersion) {
        return testScript(tenant, owner, scriptId, parameters, inputSchema, expectedAssetId, expectedVersion, null);
    }

    public boolean stopPreview(String tenant, String owner, String runId) {
        return mcp.stopPreview(tenant, owner, runId);
    }

    @Transactional
    public PythonExecutionEntity testScript(String tenant, String owner, String scriptId, Map<String,Object> parameters,
            String inputSchema, String expectedAssetId, Integer expectedVersion, String runId) {
        PythonScriptEntity script = lockedScript(scriptId, tenant, owner);
        requireText(script.getAssetId(), "运行脚本前请选择可用的 Python 环境并保存");
        if ((expectedAssetId != null && !expectedAssetId.equals(script.getAssetId()))
                || (expectedVersion != null && expectedVersion != script.getCurrentVersion()))
            throw new IllegalStateException("脚本版本或运行环境已变更，请重新打开脚本确认后运行");
        PythonAssetEntity asset = ownedAsset(script.getAssetId(), tenant, owner);
        var environment = applyMcpEnvironmentStatus(asset);
        requireReady(asset);
        validateJsonObject(inputSchema, "输入 Schema");
        var fingerprint=testFingerprint(script,asset,inputSchema,environment);
        Instant started = Instant.now();
        var result = runId != null ? mcp.previewRun(asset.getMcpEnvironmentId(), tenant, owner, asset.getId(),
                script.getFileName(), script.getSourceCode(), parameters, inputSchema, runId) : mcp.preview(asset.getMcpEnvironmentId(), tenant, owner, asset.getId(), script.getFileName(), script.getSourceCode(), parameters, inputSchema);
        PythonExecutionEntity execution = recordExecution(asset, script.getId(), null, tenant, owner, parameters, started, result);
        script.setLastTestSucceeded(false);script.setStatus("DRAFT");script.setLastTestEvidenceJson(null);
        script.setLastTestedAt(Instant.now());
        if ("SUCCEEDED".equals(execution.getStatus()) && Integer.valueOf(0).equals(result.exitCode())
                && result.id()!=null && !result.id().isBlank() && fingerprint.equals(testFingerprint(script,asset,inputSchema))) {
            script.setStatus("TESTED");
            script.setLastTestSucceeded(true);
            var evidence=objectMapper.createObjectNode();evidence.put("schemaVersion","python_studio_test.v1");
            evidence.set("fingerprint",fingerprint);evidence.put("executionId",result.id());
            evidence.put("testedAt",script.getLastTestedAt().toString());evidence.put("exitCode",0);
            evidence.put("parametersSha256",sha256(json(parameters==null?Map.of():parameters)));
            evidence.put("stdoutSha256",sha256(Objects.toString(result.stdout(),"")));
            script.setLastTestEvidenceJson(evidence.toString());
        }
        scriptRepository.save(script);
        return execution;
    }

    @Transactional
    public PythonTemplateEntity publish(String tenant, String owner, String scriptId, PublishRequest request) {
        PythonScriptEntity script = lockedScript(scriptId, tenant, owner);
        PythonAssetEntity asset = ownedReadyAsset(script.getAssetId(), tenant, owner);
        if (!script.isLastTestSucceeded() || !"TESTED".equals(script.getStatus()))
            throw new IllegalArgumentException("脚本必须先在 MCP 环境成功测试后才能发布");
        requireText(request.templateName(), "模板名称不能为空");
        requireText(request.scenario(), "场景描述是发布和检索的必填依据");
        requireText(request.description(), "功能描述不能为空");
        validateJsonObject(request.inputSchema(), "输入 Schema");
        validateJsonObject(request.outputSchema(), "输出 Schema");
        try {
            var evidence=objectMapper.readTree(Objects.toString(script.getLastTestEvidenceJson(),"{}"));
            if(!"python_studio_test.v1".equals(evidence.path("schemaVersion").asText())
                || evidence.path("executionId").asText().isBlank()
                || !testFingerprint(script,asset,request.inputSchema()).equals(evidence.path("fingerprint")))
                throw new IllegalArgumentException("代码、输入 Schema 或环境已变化，请重新试运行后发布");
        } catch(com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalArgumentException("试运行证据无效，请重新试运行后发布",invalid);
        }
        Optional<PythonTemplateEntity> existing = templateRepository
                .findFirstByScriptIdOrderByPublishedAtDesc(script.getId());
        PythonTemplateEntity t = existing.orElseGet(PythonTemplateEntity::new);
        PythonTemplateEntity previous = existing.map(this::copyTemplate).orElse(null);
        if (existing.isEmpty()) {
            t.setTenantId(tenant);
            t.setOwnerId(owner);
            t.setAssetId(asset.getId());
            t.setScriptId(script.getId());
            t.setToolName(toolName(request.templateName()));
        }
        t.setAssetId(asset.getId());
        t.setScriptVersion(script.getCurrentVersion());
        t.setTemplateName(request.templateName().trim());
        t.setVersion(or(request.version(), "1.0.0"));
        t.setScenario(request.scenario().trim());
        t.setDescription(request.description().trim());
        t.setKeywords(trim(request.keywords()));
        t.setDomain(trim(request.domain()));
        t.setInputSchemaJson(or(request.inputSchema(), "{}"));
        t.setOutputSchemaJson(or(request.outputSchema(), "{}"));
        t.setSourceSnapshot(script.getSourceCode());
        t.setSearchText(searchText(t));
        t.setStatus("PUBLISHING");
        t.setIndexStatus("PENDING");
        t.setRuntimeStatus("PENDING");
        t.setMcpSyncStatus("PENDING");
        t = templateRepository.saveAndFlush(t);
        boolean mcpUpdated = false;
        try {
            String expectedSourceHash = sha256(script.getSourceCode());
            var synced = mcp.synchronizeTemplate(t.getId(), templatePayload(t, asset,
                    script.getFileName(), script.getSourceCode()));
            mcpUpdated = true;
            if (!expectedSourceHash.equalsIgnoreCase(or(synced.sourceHash(), "")))
                throw new IllegalStateException("MCP Python template source hash verification failed");
            t.setMcpSyncStatus("SYNCED");
            t.setMcpSyncMessage("MCP tool: " + synced.toolName());
            t.setRuntimeStatus("READY");
        } catch (RuntimeException ex) {
            if (previous != null) restorePublishedTemplate(previous, asset, script.getFileName(), ex);
            else disableTemplateAfterFailedPublication(t.getId(), ex);
            throw new IllegalStateException("MCP 模板同步失败：" + ex.getMessage(), ex);
        }
        PythonTemplateIndexService.IndexResult indexed = indexService.index(t);
        if (!indexed.success()) {
            if (previous != null) restorePublishedTemplate(previous, asset, script.getFileName(),
                    new IllegalStateException(indexed.message()));
            else if (mcpUpdated) disableTemplateAfterFailedPublication(t.getId(),
                    new IllegalStateException(indexed.message()));
            throw new IllegalStateException("模板索引失败：" + indexed.message());
        }
        t.setStatus("PUBLISHED");
        t.setIndexStatus(indexed.mode());
        t.setPublishedAt(Instant.now());
        t = templateRepository.save(t);
        registry.register(t);
        return t;
    }

    public Optional<PythonTemplateEntity> readyTemplate(String tenant, String id) {
        return templateRepository.findByIdAndTenantId(id, tenant).filter(t ->
            "PUBLISHED".equals(t.getStatus()) && "READY".equals(t.getRuntimeStatus())
                && "SYNCED".equals(t.getMcpSyncStatus()) && hasPublishedEnvironment(t));
    }

    private boolean hasPublishedEnvironment(PythonTemplateEntity t) {
        try {
            return assetRepository.findByIdAndTenantIdAndOwnerId(t.getAssetId(),t.getTenantId(),t.getOwnerId())
                .filter(asset -> {
                    var env=mcp.environment(asset.getMcpEnvironmentId());
                    return env!=null && "PUBLISHED".equals(env.status()) && env.id().equals(asset.getMcpEnvironmentId())
                        && Objects.equals(asset.getMcpEnvironmentVersion(),env.versionNumber());
                }).isPresent();
        } catch (RuntimeException unavailable) {
            log.warn("Cannot confirm Python runtime for template {}", t.getId());
            return false;
        }
    }

    public List<PythonTemplateEntity> templates(String tenant) {
        return templateRepository.findByTenantIdOrderByPublishedAtDesc(tenant);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void reconcilePublishedTemplatesWithMcp() {
        for (PythonTemplateEntity template : templateRepository.findByStatus("PUBLISHED")) {
            try {
                PythonScriptEntity script = scriptRepository.findById(template.getScriptId()).orElseThrow(() -> new IllegalStateException("脚本不存在"));
                PythonAssetEntity asset = assetRepository.findById(template.getAssetId()).orElseThrow(() -> new IllegalStateException("运行环境不存在"));
                mcp.synchronizeTemplate(template.getId(), new McpPythonControlPlanePort.TemplatePayload(template.getTenantId(), template.getOwnerId(), asset.getId(), asset.getName(), asset.getDescription(), asset.getMcpEnvironmentId(), script.getFileName(), template.getTemplateName(), template.getToolName(), template.getVersion(), template.getScenario(), template.getDescription(), template.getKeywords(), template.getDomain(), template.getInputSchemaJson(), template.getOutputSchemaJson(), template.getSourceSnapshot()));
            } catch (RuntimeException ex) {
                log.warn("Unable to reconcile published Python template {} with MCP: {}", template.getId(), ex.getMessage());
            }
        }
    }

    public List<PythonScriptVersionEntity> versions(String tenant, String owner, String scriptId) {
        ownedScript(scriptId, tenant, owner);
        return versionRepository.findByScriptIdOrderByVersionNumberDesc(scriptId);
    }

    public PythonTemplateEntity templateForScript(String tenant, String owner, String scriptId) {
        ownedScript(scriptId, tenant, owner);
        return templateRepository.findFirstByScriptIdOrderByPublishedAtDesc(scriptId)
                .filter(template -> !"DELETED".equals(template.getStatus()))
                .orElse(null);
    }

    @Transactional
    public void deleteScript(String tenant, String owner, String scriptId) {
        PythonScriptEntity script = ownedScript(scriptId, tenant, owner);
        offlineTemplatesBeforeScriptDeletion(scriptId);
        versionRepository.deleteByScriptId(scriptId);
        scriptRepository.delete(script);
    }

    public List<PythonTemplateIndexService.SearchHit> search(String tenant, String query, int limit) {
        return indexService.search(tenant, query, Math.max(1, Math.min(limit, 50)));
    }

    public PythonDataFileEntity uploadDataFile(String tenant, String owner, MultipartFile file, String purpose, String retention) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("请选择需要上传的数据文件");
        String name = safeDataFileName(file.getOriginalFilename());
        String type = fileType(name);
        if (file.getSize() > properties.getMaxDataFileBytes())
            throw new IllegalArgumentException("数据文件不能超过 " + (properties.getMaxDataFileBytes() / 1024 / 1024) + " MB");
        try {
            return storeDataFile(tenant, owner, name, type, file.getBytes(), purpose, retention);
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取上传的数据文件", ex);
        }
    }

    public PythonDataFileEntity importExampleData(String tenant, String owner, String exampleId) {
        var example = exampleCatalog.get(exampleId);
        byte[] content = exampleCatalog.data(exampleId);
        return storeDataFile(tenant, owner, example.dataFileName(), example.format(), content, "系统示例数据：" + example.name(), "PERMANENT");
    }

    /** User-space originals remain authoritative; MCP receives a scoped execution copy on explicit selection. */
    public PythonDataFileEntity prepareUserSpaceData(String tenant,String owner,String assetId,String name,byte[] content){
        if(assetId==null || !assetId.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Invalid user space file");
        name=safeDataFileName(name);String type=fileType(name),hash=sha256(content),source="user-space:"+assetId;
        for(var file:dataFileRepository.findByTenantIdAndOwnerIdOrderByCreatedAtDesc(tenant,owner))
            if(source.equals(file.getPurpose()) && "AVAILABLE".equals(file.getStatus()) && hash.equals(file.getFileHash()))return file;
        return storeDataFile(tenant,owner,name,type,content,source,"PERMANENT");
    }
    public void removeUserSpaceData(String tenant,String owner,String assetId){
        for(var file:dataFileRepository.findByTenantIdAndOwnerIdOrderByCreatedAtDesc(tenant,owner))
            if(("user-space:"+assetId).equals(file.getPurpose()))deleteDataFile(tenant,owner,file.getId());
    }

    private PythonDataFileEntity storeDataFile(String tenant, String owner, String name, String type, byte[] content, String purpose, String retention) {
        if (content.length > properties.getMaxDataFileBytes())
            throw new IllegalArgumentException("数据文件不能超过 " + (properties.getMaxDataFileBytes() / 1024 / 1024) + " MB");
        PythonDataFileEntity data = new PythonDataFileEntity();
        data.setTenantId(tenant);
        data.setOwnerId(owner);
        data.setFileName(name);
        data.setFileType(type);
        data.setFileSize(content.length);
        data.setPurpose(trim(purpose));
        data.setStatus("TRANSFERRING");
        data.setExpireAt(expireAt(retention));
        data.setFileHash("pending");
        data.setPythonPath("pending");
        data = dataFileRepository.saveAndFlush(data);
        try {
            String hash = sha256(content);
            data.setFileHash(hash);
            var stored = mcp.uploadDataFile(tenant, owner, data.getId(), name, hash, content);
            if (!hash.equalsIgnoreCase(stored.fileHash()) || stored.fileSize() != content.length)
                throw new IllegalStateException("MCP 文件回执校验失败");
            data.setStoragePath(stored.storagePath());
            data.setPythonPath(stored.pythonPath());
            data.setStatus("AVAILABLE");
            data.setStatusMessage("已加密传输并通过完整性校验");
            return dataFileRepository.save(data);
        } catch (Exception ex) {
            data.setStatus("TRANSFER_FAILED");
            data.setStatusMessage(ex.getMessage());
            dataFileRepository.save(data);
            throw new IllegalStateException("数据文件传输到 MCP 失败：" + ex.getMessage(), ex);
        }
    }

    @Transactional
    public PythonScriptFolderEntity saveFolder(String tenant, String owner, FolderRequest request) {
        if (request == null) throw new IllegalArgumentException("文件夹信息不能为空");
        String name = trim(request.name());
        if (name.isBlank() || name.length() > 120 || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals(".."))
            throw new IllegalArgumentException("文件夹名称不合法");
        String parentId = trim(request.parentId());
        if (!parentId.isBlank()) ownedFolder(parentId, tenant, owner);
        PythonScriptFolderEntity folder = trim(request.id()).isBlank() ? new PythonScriptFolderEntity() : ownedFolder(request.id(), tenant, owner);
        String currentId = folder.getId();
        var visitedParents = new java.util.HashSet<String>();
        for (String ancestor = parentId; !ancestor.isBlank();) {
            if (ancestor.equals(currentId) || !visitedParents.add(ancestor)) throw new IllegalArgumentException("文件夹不能移动到自身或子文件夹中");
            ancestor = trim(ownedFolder(ancestor, tenant, owner).getParentId());
        }
        folderRepository.findByTenantIdAndOwnerIdAndParentIdAndNameIgnoreCase(tenant, owner, parentId.isBlank() ? null : parentId, name).filter(existing -> !existing.getId().equals(currentId)).ifPresent(existing -> {
            throw new IllegalArgumentException("当前目录已存在同名文件夹");
        });
        folder.setTenantId(tenant);
        folder.setOwnerId(owner);
        folder.setParentId(parentId.isBlank() ? null : parentId);
        folder.setName(name);
        folder.setSortOrder(request.sortOrder() == null ? 0 : request.sortOrder());
        return folderRepository.save(folder);
    }

    @Transactional
    public void deleteFolder(String tenant, String owner, String id) {
        PythonScriptFolderEntity folder = ownedFolder(id, tenant, owner);
        String parent = folder.getParentId();
        if (parent != null) ownedFolder(parent, tenant, owner);
        var folders = folderRepository.findByTenantIdAndOwnerIdOrderBySortOrderAscNameAsc(tenant, owner);
        var children = folders.stream().filter(item -> id.equals(item.getParentId())).toList();
        for (var child : children) {
            if (folders.stream().anyMatch(item -> !item.getId().equals(id) && Objects.equals(parent,item.getParentId()) && item.getName().equalsIgnoreCase(child.getName())))
                throw new IllegalArgumentException("上级目录存在同名文件夹，请先重命名后再删除");
        }
        for (var child : children) { child.setParentId(parent); folderRepository.save(child); }
        for (var script : scriptRepository.findByTenantIdAndOwnerIdOrderByUpdatedAtDesc(tenant, owner)) {
            if (id.equals(script.getFolderId())) { script.setFolderId(parent); scriptRepository.save(script); }
        }
        folderRepository.delete(folder);
    }

    public DataDownload downloadDataFile(String tenant, String owner, String id) {
        PythonDataFileEntity data = ownedDataFile(id, tenant, owner);
        if (!"AVAILABLE".equals(data.getStatus())) throw new IllegalArgumentException("数据文件当前不可下载");
        byte[] content = mcp.downloadDataFile(tenant, owner, id);
        if (!sha256(content).equalsIgnoreCase(data.getFileHash()))
            throw new IllegalStateException("MCP 下载文件完整性校验失败");
        return new DataDownload(data.getFileName(), content);
    }

    public void deleteDataFile(String tenant, String owner, String id) {
        PythonDataFileEntity data = ownedDataFile(id, tenant, owner);
        mcp.deleteDataFile(tenant, owner, id);
        dataFileRepository.delete(data);
    }

    @Scheduled(fixedDelayString = "${chatchat.data-science.data-cleanup-interval-ms:3600000}")
    public void cleanupExpiredDataFiles() {
        for (PythonDataFileEntity data : dataFileRepository.findByStatusAndExpireAtBefore("AVAILABLE", Instant.now())) {
            try {
                mcp.deleteDataFile(data.getTenantId(), data.getOwnerId(), data.getId());
                dataFileRepository.delete(data);
            } catch (RuntimeException ignored) {/* retain metadata and retry next cycle */}
        }
    }

    /** A caller must still authorize the current template and own the task receipt. */
    @Transactional(readOnly = true)
    public Optional<PythonExecutionEntity> completedTemplateRun(String tenant, String owner, String template,
                                                               String asset, String executionId) {
        return executionRepository.findById(executionId).filter(row ->
            tenant.equals(row.getTenantId()) && owner.equals(row.getOwnerId())
            && template.equals(row.getTemplateId()) && asset.equals(row.getAssetId())
            && "SUCCEEDED".equals(row.getStatus()) && Integer.valueOf(0).equals(row.getExitCode())
            && row.getFinishedAt() != null);
    }

    @Transactional
    public PythonExecutionEntity executeTemplate(String tenant, String owner, String templateId, Map<String, Object> parameters) {
        PythonTemplateEntity t = templateRepository.findByIdAndTenantId(templateId, tenant).orElseThrow(() -> new IllegalArgumentException("Python 模板不存在"));
        if (!"PUBLISHED".equals(t.getStatus()) || !"READY".equals(t.getRuntimeStatus()) || !"SYNCED".equals(t.getMcpSyncStatus()) || !hasPublishedEnvironment(t))
            throw new IllegalArgumentException("Python 模板当前不可执行");
        PythonAssetEntity asset = assetRepository.findById(t.getAssetId()).orElseThrow(() -> new IllegalArgumentException("模板运行环境不存在"));
        return recordExecution(asset, null, t.getId(), tenant, owner, parameters, Instant.now(), mcp.executeTemplate(t.getId(), tenant, owner, parameters));
    }

    @Transactional
    public PythonTemplateEntity setTemplateEnabled(String tenant, String templateId, boolean enabled) {
        PythonTemplateEntity t = templateRepository.findByIdAndTenantId(templateId, tenant).orElseThrow(() -> new IllegalArgumentException("Python 模板不存在"));
        if ("DELETED".equals(t.getStatus()))
            throw new IllegalArgumentException("已删除的 Python 模板不能重新启用");
        if (enabled && !hasPublishedEnvironment(t))
            throw new IllegalStateException("运行环境已变更或不可用，请重新测试后发布");
        mcp.setTemplateEnabled(t.getId(), enabled);
        if (enabled) {
            PythonTemplateIndexService.IndexResult result = indexService.index(t);
            if (!result.success()) {
                mcp.setTemplateEnabled(t.getId(), false);
                throw new IllegalStateException("重新索引失败：" + result.message());
            }
            t.setStatus("PUBLISHED");
            t.setIndexStatus(result.mode());
            t.setRuntimeStatus("READY");
            t.setMcpSyncStatus("SYNCED");
            templateRepository.save(t);
            registry.register(t);
        } else {
            t.setStatus("DISABLED");
            t.setRuntimeStatus("DISABLED");
            t.setIndexStatus("REMOVED");
            templateRepository.save(t);
            indexService.remove(t.getId());
            registry.unregister(t);
        }
        return t;
    }

    private PythonExecutionEntity recordExecution(PythonAssetEntity asset, String scriptId, String templateId, String tenant, String owner, Map<String, Object> params, Instant started, McpPythonControlPlanePort.ExecutionResult r) {
        PythonExecutionEntity e = new PythonExecutionEntity();
        e.setTenantId(tenant);
        e.setOwnerId(owner);
        e.setAssetId(asset.getId());
        e.setScriptId(scriptId);
        e.setTemplateId(templateId);
        e.setContainerId(r.containerId());
        e.setParametersJson(json(params == null ? Map.of() : params));
        e.setStatus(r.status());
        e.setExitCode(r.exitCode());
        e.setStdout(r.stdout());
        e.setStderr(r.stderr());
        e.setDurationMs(r.durationMs());
        e.setStartedAt(started);
        e.setFinishedAt(Instant.now());
        e.setResultJson(r.stdout());
        return executionRepository.save(e);
    }

    private PythonAssetEntity ownedReadyAsset(String id, String tenant, String owner) {
        PythonAssetEntity asset = ownedAsset(id, tenant, owner);
        applyMcpEnvironmentStatus(asset);
        requireReady(asset);
        return asset;
    }

    private PythonAssetEntity ownedAsset(String id, String tenant, String owner) {
        return assetRepository.findByIdAndTenantIdAndOwnerId(id, tenant, owner)
                .orElseThrow(() -> new IllegalArgumentException("Python Asset 不存在或不属于当前用户"));
    }

    private void requireReady(PythonAssetEntity asset) {
        if (!"READY".equals(asset.getStatus()))
            throw new IllegalArgumentException("脚本绑定的环境“" + asset.getName() + "”不可用，请选择可用环境并保存后重试");
    }

    /**
     * Unknown availability must not authorize execution or appear as a successful check.
     */
    private McpPythonControlPlanePort.EnvironmentView applyMcpEnvironmentStatus(PythonAssetEntity asset) {
        try {
            var environment = mcp.environment(asset.getMcpEnvironmentId());
            asset.setMcpEnvironmentVersion(environment.versionNumber());
            asset.setDockerImage(environment.dockerImage());
            asset.setPythonVersion(environment.pythonVersion());
            asset.setDependenciesJson(environment.requirementsJson());
            String status = effectiveAssetStatus(environment.status());
            asset.setStatus(status);
            asset.setStatusMessage("READY".equals(status)
                    ? "MCP 环境状态正常"
                    : "UNAVAILABLE".equals(environment.status()) ? "MCP 节点无法使用此镜像，请更换环境或联系管理员"
                    : "MCP 环境报告状态：" + environment.status());
            return environment;
        } catch (RuntimeException ex) {
            asset.setStatus("FAILED");
            asset.setStatusMessage("暂时无法确认运行环境状态，请稍后重试");
            log.debug("MCP environment unavailable for asset {}: {}",
                    asset.getId(), ex.getMessage());
            return null;
        }
    }

    static String effectiveAssetStatus(String mcpStatus) {
        String normalized = mcpStatus == null ? "" : mcpStatus.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "DISABLED" -> "DISABLED";
            case "FAILED", "ERROR", "UNAVAILABLE" -> "FAILED";
            case "DRAFT", "CREATING", "PROVISIONING" -> "PROVISIONING";
            case "PUBLISHED", "READY" -> "READY";
            default -> "FAILED";
        };
    }

    private PythonScriptEntity ownedScript(String id, String tenant, String owner) {
        return scriptRepository.findByIdAndTenantIdAndOwnerId(id, tenant, owner).orElseThrow(() -> new IllegalArgumentException("Python 脚本不存在或不属于当前用户"));
    }
    private PythonScriptEntity lockedScript(String id,String tenant,String owner) {
        return scriptRepository.findLockedByIdAndTenantIdAndOwnerId(id,tenant,owner)
            .orElseThrow(()->new IllegalArgumentException("Python 脚本不存在或不属于当前用户"));
    }
    /** JSON equality ignores object key order and formatting, preserving schema meaning. */
    private com.fasterxml.jackson.databind.JsonNode testFingerprint(PythonScriptEntity script,PythonAssetEntity asset,String schema) {
        return testFingerprint(script,asset,schema,mcp.environment(asset.getMcpEnvironmentId()));
    }
    private JsonNode testFingerprint(PythonScriptEntity script, PythonAssetEntity asset, String schema,
                                     McpPythonControlPlanePort.EnvironmentView environment) {
        try {
            if(environment==null||!"PUBLISHED".equals(environment.status()))throw new IllegalStateException("MCP 环境不可用，请重新选择已发布环境");
            var result=objectMapper.createObjectNode();result.put("scriptId",script.getId());
            result.put("scriptVersion",script.getCurrentVersion());result.put("sourceSha256",sha256(script.getSourceCode()));
            result.put("assetId",asset.getId());result.set("inputSchema",objectMapper.readTree(or(schema,"{}")));
            result.set("environment",objectMapper.valueToTree(environment));return result;
        } catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw new IllegalArgumentException("输入 Schema 无效",invalid);}
    }

    private PythonScriptFolderEntity ownedFolder(String id, String tenant, String owner) {
        return folderRepository.findByIdAndTenantIdAndOwnerId(id, tenant, owner).orElseThrow(() -> new IllegalArgumentException("脚本文件夹不存在或不属于当前用户"));
    }

    private PythonDataFileEntity ownedDataFile(String id, String tenant, String owner) {
        return dataFileRepository.findByIdAndTenantIdAndOwnerId(id, tenant, owner).orElseThrow(() -> new IllegalArgumentException("数据文件不存在或不属于当前用户"));
    }

    private void offlineTemplatesBeforeScriptDeletion(String scriptId) {
        List<PythonTemplateEntity> templates = templateRepository.findByScriptIdOrderByPublishedAtDesc(scriptId);
        List<PythonTemplateEntity> disabled = new ArrayList<>();
        try {
            for (PythonTemplateEntity template : templates) {
                if ("DELETED".equals(template.getStatus())) continue;
                mcp.setTemplateEnabled(template.getId(), false);
                disabled.add(template);
            }
        } catch (RuntimeException ex) {
            for (PythonTemplateEntity template : disabled) {
                if (!"PUBLISHED".equals(template.getStatus())) continue;
                try {
                    mcp.setTemplateEnabled(template.getId(), true);
                } catch (RuntimeException rollbackFailure) {
                    log.error("Unable to restore Python template {} after script deletion failed: {}",
                            template.getId(), rollbackFailure.getMessage());
                }
            }
            throw new IllegalStateException("MCP 模板下线失败，Python 脚本未删除："
                    + ex.getMessage(), ex);
        }
        for (PythonTemplateEntity template : templates) {
            if ("DELETED".equals(template.getStatus())) continue;
            indexService.remove(template.getId());
            registry.unregister(template);
            template.setStatus("DELETED");
            template.setRuntimeStatus("DISABLED");
            template.setIndexStatus("REMOVED");
            template.setMcpSyncStatus("SYNCED");
            template.setMcpSyncMessage("源脚本删除时已自动停用 MCP 模板");
            templateRepository.save(template);
        }
    }

    private McpPythonControlPlanePort.TemplatePayload templatePayload(PythonTemplateEntity template,
                                                                         PythonAssetEntity asset,
                                                                         String scriptFileName,
                                                                         String source) {
        return new McpPythonControlPlanePort.TemplatePayload(template.getTenantId(), template.getOwnerId(),
                asset.getId(), asset.getName(), asset.getDescription(), asset.getMcpEnvironmentId(),
                scriptFileName, template.getTemplateName(), template.getToolName(), template.getVersion(),
                template.getScenario(), template.getDescription(), template.getKeywords(), template.getDomain(),
                template.getInputSchemaJson(), template.getOutputSchemaJson(), source);
    }

    private void disableTemplateAfterFailedPublication(String templateId, RuntimeException cause) {
        try {
            mcp.setTemplateEnabled(templateId, false);
        } catch (RuntimeException cleanupFailure) {
            cause.addSuppressed(cleanupFailure);
            log.error("Unable to disable Python template {} after publication failed: {}",
                    templateId, cleanupFailure.getMessage());
        }
    }

    private void restorePublishedTemplate(PythonTemplateEntity previous, PythonAssetEntity asset,
                                          String scriptFileName, RuntimeException cause) {
        if (previous == null) return;
        try {
            mcp.synchronizeTemplate(previous.getId(), templatePayload(previous, asset,
                    scriptFileName, previous.getSourceSnapshot()));
            if (!"PUBLISHED".equals(previous.getStatus()))
                mcp.setTemplateEnabled(previous.getId(), false);
            else {
                PythonTemplateIndexService.IndexResult restored = indexService.index(previous);
                if (!restored.success())
                    log.error("Unable to restore Python template index {}: {}", previous.getId(), restored.message());
                registry.register(previous);
            }
        } catch (RuntimeException rollbackFailure) {
            cause.addSuppressed(rollbackFailure);
            log.error("Unable to restore Python template {} after publication failed: {}",
                    previous.getId(), rollbackFailure.getMessage());
        }
    }

    private PythonTemplateEntity copyTemplate(PythonTemplateEntity source) {
        PythonTemplateEntity copy = new PythonTemplateEntity();
        copy.setId(source.getId());
        copy.setTenantId(source.getTenantId());
        copy.setOwnerId(source.getOwnerId());
        copy.setAssetId(source.getAssetId());
        copy.setScriptId(source.getScriptId());
        copy.setScriptVersion(source.getScriptVersion());
        copy.setTemplateName(source.getTemplateName());
        copy.setVersion(source.getVersion());
        copy.setScenario(source.getScenario());
        copy.setDescription(source.getDescription());
        copy.setKeywords(source.getKeywords());
        copy.setDomain(source.getDomain());
        copy.setInputSchemaJson(source.getInputSchemaJson());
        copy.setOutputSchemaJson(source.getOutputSchemaJson());
        copy.setSourceSnapshot(source.getSourceSnapshot());
        copy.setSearchText(source.getSearchText());
        copy.setStatus(source.getStatus());
        copy.setIndexStatus(source.getIndexStatus());
        copy.setRuntimeStatus(source.getRuntimeStatus());
        copy.setMcpSyncStatus(source.getMcpSyncStatus());
        copy.setMcpSyncMessage(source.getMcpSyncMessage());
        copy.setToolName(source.getToolName());
        copy.setPublishedAt(source.getPublishedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        return copy;
    }

    private String searchText(PythonTemplateEntity t) {
        return "模板名称：\n" + t.getTemplateName() + "\n\n使用场景：\n" + t.getScenario() + "\n\n功能：\n" + t.getDescription() + "\n\n关键词：\n" + t.getKeywords() + "\n\n领域：\n" + t.getDomain() + "\n\n输入：\n" + t.getInputSchemaJson() + "\n\n输出：\n" + t.getOutputSchemaJson();
    }

    private String toolName(String name) {
        String slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_|_$", "");
        if (slug.isBlank()) slug = "python_template";
        return "python_" + slug + "_" + UUID.randomUUID().toString().substring(0, 8);
    }

    private void validateJsonObject(String value, String label) {
        try {
            JsonNode node = objectMapper.readTree(or(value, "{}"));
            if (!node.isObject()) throw new IllegalArgumentException(label + " 必须是 JSON 对象");
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException(label + " 不是合法 JSON");
        }
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalArgumentException("JSON 序列化失败", ex);
        }
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String safeDataFileName(String value) {
        String name = value == null ? "" : value.trim();
        if (name.isBlank() || name.length() > 255 || name.contains("/") || name.contains("\\") || name.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("数据文件名不合法");
        return name;
    }

    static String fileType(String name) {
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return switch (extension) {
            case "csv" -> "CSV";
            case "xls" -> "XLS";
            case "xlsx" -> "XLSX";
            case "json" -> "JSON";
            case "txt" -> "TXT";
            case "log" -> "LOG";
            case "parquet" -> "PARQUET";
            case "orc" -> "ORC";
            case "zip" -> "ZIP";
            default -> throw new IllegalArgumentException("仅支持 CSV、XLS、XLSX、JSON、TXT、LOG、PARQUET、ORC、ZIP");
        };
    }

    private Instant expireAt(String retention) {
        return switch (or(retention, "PERMANENT").toUpperCase(Locale.ROOT)) {
            case "7_DAYS" -> Instant.now().plusSeconds(7L * 86400);
            case "30_DAYS" -> Instant.now().plusSeconds(30L * 86400);
            case "PERMANENT" -> null;
            default -> throw new IllegalArgumentException("数据保留期限不合法");
        };
    }

    private void requireText(String value, String message) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(message);
    }

    private String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private String or(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    public record Workbench(List<PythonAssetEntity> assets, List<PythonScriptFolderEntity> folders,
                            List<PythonScriptEntity> scripts, List<PythonExecutionEntity> executions,
                            List<PythonDataFileEntity> dataFiles,
                            List<PythonSystemExampleCatalog.Example> systemExamples, String defaultAssetId) {
    }

    public record DataDownload(String fileName, byte[] content) {
    }

    public record AssetRequest(String name, String description, String environmentId) {
    }

    public record ScriptRequest(String id, String assetId, String folderId, String fileName, String title,
                                String sourceCode, Integer expectedVersion) {
    }

    public record FolderRequest(String id, String parentId, String name, Integer sortOrder) {
    }

    public record PublishRequest(String templateName, String scenario, String description, String keywords,
                                 String domain, String version, String inputSchema, String outputSchema) {
    }
}
