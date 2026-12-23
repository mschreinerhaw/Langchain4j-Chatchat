package com.chatchat.mcpserver.python;

import com.chatchat.common.security.InternalCredentialProperties;
import com.chatchat.common.security.InternalSecretCipher;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

@Service
@RequiredArgsConstructor
public class PythonCapabilityService {
    private final PythonEnvironmentRepository environments;
    private final PythonTemplateAssetRepository templates;
    private final PythonRuntimeExecutionRepository executions;
    private final PythonDockerRuntime runtime;
    private final InternalCredentialProperties credentials;
    private final PythonMcpToolPublisher publisher;
    private final ObjectMapper objectMapper;
    private final PythonTemplateArgumentResolver argumentResolver;
    private final PythonTemplateSearchService templateSearch;
    private final PythonDataFileService dataFiles;

    public List<PythonEnvironment> environments(boolean published) {
        return environments(published, false);
    }

    public List<PythonEnvironment> environments(boolean published, boolean includeUnavailable) {
        var rows = published ? environments.findByStatusOrderByNameAsc("PUBLISHED")
                             : environments.findAllByOrderByUpdatedAtDesc();
        return rows.stream().map(this::inspectEnvironment)
            .filter(e -> !published || includeUnavailable || "READY".equals(e.getAvailability())).toList();
    }

    public PythonEnvironment environmentState(String id) {
        var view = inspectEnvironment(environment(id));
        // Legacy single-item consumers require a fail-closed effective status.
        if ("UNAVAILABLE".equals(view.getAvailability())) view.setStatus("UNAVAILABLE");
        return view;
    }

    private PythonEnvironment inspectEnvironment(PythonEnvironment environment) {
        if (!"PUBLISHED".equals(environment.getStatus())) return environment;
        var view = new PythonEnvironment();
        org.springframework.beans.BeanUtils.copyProperties(environment, view);
        String reason = imageProblem(environment);
        view.setAvailability(reason == null ? "READY" : "UNAVAILABLE");
        view.setAvailabilityMessage(reason);
        return view;
    }

    private String imageProblem(PythonEnvironment environment) {
        try {
            // A warm service for a different asset cannot provision a new binding.
            runtime.resolveImageId(environment);
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "检查被中断，请重试";
        } catch (PythonDockerRuntime.ImageFailure failure) {
            return failure.getMessage();
        } catch (IllegalArgumentException invalid) {
            return "请检查镜像版本、资源限制、运行用户及网络配置";
        } catch (java.io.IOException unavailable) {
            return "无法启动容器客户端，请检查 MCP 节点安装和权限";
        } catch (RuntimeException unavailable) {
            return "运行环境检查失败，请联系管理员";
        }
    }

    public com.chatchat.common.mcp.python.McpPythonControlPlanePort.EnvironmentRuntime environmentRuntime(String id) {
        try { return runtime.describeRuntime(publishedEnvironment(id)); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new IllegalStateException("Python 环境能力检查被中断，请重试。", interrupted);
        } catch (java.io.IOException unavailable) {
            throw new IllegalStateException("暂时无法检查 Python 镜像运行能力，请检查已发布镜像后重试。", unavailable);
        }
    }

    /** Coding operations may only be admitted against an active, immutable published version. */
    public PythonEnvironment managedEnvironmentState(String id) {
        return publishedEnvironment(id);
    }

    @Transactional
    public PythonEnvironment saveEnvironment(EnvironmentRequest r) {
        if (r == null || blank(r.name()) || blank(r.dockerImage()))
            throw new IllegalArgumentException("环境名称和 Docker 镜像不能为空");
        if (r.dockerImage().endsWith(":latest") || (!r.dockerImage().contains(":") && !r.dockerImage().contains("@sha256:")))
            throw new IllegalArgumentException("Docker 镜像必须固定版本，禁止 latest 或无标签镜像");
        PythonEnvironment e = blank(r.id()) ? new PythonEnvironment() : environments.findById(r.id()).orElseThrow(() -> new IllegalArgumentException("Python 环境不存在"));
        if ("PUBLISHED".equals(e.getStatus())) throw new IllegalArgumentException("请先取消发布环境再进行修改");
        boolean editingDisabled = "DISABLED".equals(e.getStatus());
        List<String> requirements = r.requirements() == null ? List.of() : r.requirements();
        if (requirements.stream().anyMatch(v -> v == null || !v.matches("[A-Za-z0-9_.-]+==[A-Za-z0-9_.+!-]+")))
            throw new IllegalArgumentException("依赖必须使用 package==version 固定版本");
        e.setName(r.name().trim());
        e.setDescription(text(r.description()));
        e.setDockerImage(r.dockerImage().trim());
        e.setPythonVersion(or(r.pythonVersion(), "3.11"));
        e.setCpuLimit(or(r.cpuLimit(), "2"));
        e.setMemoryLimit(or(r.memoryLimit(), "4g"));
        e.setDiskLimit(or(r.diskLimit(), "2g"));
        e.setTmpfsLimit(or(r.tmpfsLimit(), "512m"));
        e.setRuntimeUser(or(r.runtimeUser(), "10001:10001"));
        e.setNetworkPolicy(or(r.networkPolicy(), "NONE").toUpperCase(Locale.ROOT));
        e.setNetworkName(text(r.networkName()));
        e.setRequirementsJson(json(requirements));
        e.setTimeoutSeconds(r.timeoutSeconds() == null ? 300 : Math.max(1, r.timeoutSeconds()));
        e.setNetworkEnabled(!"NONE".equals(e.getNetworkPolicy()));
        if (e.getStatus() == null) e.setStatus("DRAFT");
        if (editingDisabled) {
            e.setVersionNumber(Math.max(1, e.getVersionNumber()) + 1);
            e.setStatus("DRAFT");
        }
        return environments.save(e);
    }

    @Transactional
    public PythonEnvironment publishEnvironment(String id, boolean published) {
        PythonEnvironment e = environment(id);
        if (published) {
            String reason = imageProblem(e);
            if (reason != null) throw new IllegalArgumentException("无法发布环境：" + reason);
        }
        e.setStatus(published ? "PUBLISHED" : "DISABLED");
        return environments.save(e);
    }

    public PythonDockerRuntime.ProvisionResult provision(ProvisionRequest r) {
        PythonEnvironment env = publishedEnvironment(r.environmentId());
        return runtime.provision(env, required(r.tenantId(), "tenantId"), required(r.ownerId(), "ownerId"), required(r.assetId(), "assetId"));
    }

    public boolean stopPreview(String tenant, String owner, java.util.UUID runId) {
        return runtime.stopPreview(required(tenant, "tenantId"), required(owner, "ownerId"),
                java.util.Objects.requireNonNull(runId));
    }

    @Transactional
    public PythonExecution preview(PreviewRequest r) {
        PythonEnvironment env = publishedEnvironment(r.environmentId());
        String source = decrypt(r.sourceCiphertext());
        String schema = or(r.inputSchemaJson(), "{}");
        Map<String, Object> resolved = argumentResolver.resolve(schema, r.parameters());
        resolved = dataFiles.resolveFileArguments(schema, resolved, r.tenantId(), r.ownerId());
        return execute(env, r.tenantId(), r.ownerId(), r.assetId(), null, or(r.fileName(), "preview.py"), source, resolved, r.runId() == null ? java.util.UUID.randomUUID() : r.runId());
    }

    @Transactional
    public PythonTemplate synchronizeTemplate(String id, TemplateSyncRequest r) {
        if (blank(id) || r == null) throw new IllegalArgumentException("模板同步数据不能为空");
        PythonEnvironment env = publishedEnvironment(r.environmentId());
        String source = decrypt(r.sourceCiphertext());
        String scriptFileName = text(r.scriptFileName());
        if (!scriptFileName.isBlank() && !scriptFileName.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,170}\\.py"))
            throw new IllegalArgumentException("scriptFileName 必须是安全的 .py 文件名");
        PythonTemplate t = templates.findById(id).orElseGet(PythonTemplate::new);
        t.setId(id);
        t.setTenantId(required(r.tenantId(), "tenantId"));
        t.setOwnerId(required(r.ownerId(), "ownerId"));
        t.setAssetId(required(r.assetId(), "assetId"));
        t.setAssetName(text(r.assetName()));
        t.setAssetDescription(text(r.assetDescription()));
        t.setEnvironmentId(env.getId());
        t.setScriptFileName(scriptFileName);
        t.setTemplateName(required(r.templateName(), "templateName"));
        t.setToolName(required(r.toolName(), "toolName"));
        t.setVersion(or(r.version(), "1.0.0"));
        t.setScenario(required(r.scenario(), "scenario"));
        t.setDescription(required(r.description(), "description"));
        t.setKeywords(text(r.keywords()));
        t.setDomain(text(r.domain()));
        t.setInputSchemaJson(or(r.inputSchemaJson(), "{}"));
        t.setOutputSchemaJson(or(r.outputSchemaJson(), "{}"));
        t.setSourceCiphertext(r.sourceCiphertext());
        t.setSourceHash(sha256(source));
        t.setStatus("PUBLISHED");
        t = templates.saveAndFlush(t);
        templateSearch.upsert(t);
        publisher.refresh();
        return t;
    }

    @Transactional
    public void deleteEnvironment(String id) {
        if (templates.existsByEnvironmentId(id))
            throw new IllegalArgumentException("仍有 Python 模板绑定该环境，请先解除绑定或删除相关模板");
        if (executions.existsByEnvironmentIdAndStatus(id, "RUNNING"))
            throw new IllegalArgumentException("环境仍有运行中的任务，请稍后再删除");
        if (environments.deleteUnpublished(id) != 1)
            throw new IllegalArgumentException("环境不存在或已发布，请刷新列表并先取消发布");
    }

    @Transactional
    public void deleteTemplate(String id) {
        if (executions.existsByTemplateIdAndStatus(id, "RUNNING"))
            throw new IllegalArgumentException("模板仍有运行中的任务，请稍后再删除");
        if (templates.deleteUnpublished(id) != 1)
            throw new IllegalArgumentException("模板不存在或已发布，请刷新列表并先取消发布");
        publisher.refresh();
    }

    @Transactional
    public PythonTemplate setTemplateEnabled(String id, boolean enabled) {
        PythonTemplate t = templates.findById(id).orElseThrow(() -> new IllegalArgumentException("Python 模板不存在"));
        if (enabled) publishedEnvironment(t.getEnvironmentId());
        t.setStatus(enabled ? "PUBLISHED" : "DISABLED");
        t = templates.save(t);
        publisher.refresh();
        return t;
    }

    public List<PythonTemplate> templates() {
        return templates.findAllByOrderByUpdatedAtDesc();
    }

    public List<PythonTemplateSearchService.SearchResult> searchTemplates(String query, String categoryId, int limit) {
        return templateSearch.search(query, categoryId, limit);
    }

    @Transactional
    public PythonTemplate updateTemplateMetadata(String id, TemplateMetadataRequest r) {
        PythonTemplate t = templates.findById(id).orElseThrow(() -> new IllegalArgumentException("Python 模板不存在"));
        if (r == null) throw new IllegalArgumentException("模板属性不能为空");
        t.setTemplateName(required(r.templateName(), "模板名称"));
        t.setScenario(required(r.scenario(), "场景描述"));
        t.setDescription(required(r.description(), "功能描述"));
        t.setCategoryId(text(r.categoryId()));
        t.setKeywords(text(r.keywords()));
        t.setDomain(text(r.domain()));
        t.setInputSchemaJson(or(r.inputSchemaJson(), "{}"));
        t.setOutputSchemaJson(or(r.outputSchemaJson(), "{}"));
        t = templates.saveAndFlush(t);
        templateSearch.upsert(t);
        publisher.refresh();
        return t;
    }

    public Map<String, Object> indexOverview() {
        List<PythonTemplate> all = templates.findAll();
        long published = all.stream().filter(t -> "PUBLISHED".equals(t.getStatus())).count();
        return Map.of("assetType", "python_template", "indexMode", "BM25 + KNN", "templates", all.size(), "published", published, "disabled", all.size() - published, "environments", environments.count());
    }

    @Transactional
    public PythonExecution executeTemplate(String id, Map<String, Object> params) {
        PythonTemplate t = templates.findById(id).orElseThrow(() -> new IllegalArgumentException("Python 模板不存在"));
        return executeTemplateForUser(t, t.getTenantId(), t.getOwnerId(), params);
    }

    @Transactional
    public PythonExecution executeTemplateForTenant(String id, String tenantId, Map<String, Object> params) {
        PythonTemplate t = templates.findByIdAndTenantId(id, required(tenantId, "tenantId")).orElseThrow(() -> new IllegalArgumentException("Python template does not exist in the current tenant"));
        return executeTemplateForUser(t, t.getTenantId(), t.getOwnerId(), params);
    }

    @Transactional
    public PythonExecution executeTemplateForUser(String id, String tenantId, String ownerId, Map<String, Object> params) {
        PythonTemplate t = templates.findByIdAndTenantId(id, required(tenantId, "tenantId")).orElseThrow(() -> new IllegalArgumentException("Python template does not exist in the current tenant"));
        return executeTemplateForUser(t, tenantId, required(ownerId, "ownerId"), params);
    }

    private PythonExecution executeTemplateForUser(PythonTemplate t, String tenantId, String ownerId, Map<String, Object> params) {
        if (!"PUBLISHED".equals(t.getStatus())) throw new IllegalArgumentException("Python 模板未发布");
        Map<String, Object> resolved = argumentResolver.resolve(t.getInputSchemaJson(), params);
        resolved = dataFiles.resolveFileArguments(t.getInputSchemaJson(), resolved, tenantId, ownerId);
        return execute(publishedEnvironment(t.getEnvironmentId()), tenantId, ownerId, t.getAssetId(), t.getId(), or(t.getScriptFileName(), "template_" + t.getId() + ".py"), decrypt(t.getSourceCiphertext()), resolved, null);
    }

    private PythonExecution execute(PythonEnvironment env, String tenant, String owner, String asset, String template, String file, String source, Map<String, Object> params, java.util.UUID runId) {
        PythonExecution e = new PythonExecution();
        e.setTenantId(required(tenant, "tenantId"));
        e.setOwnerId(required(owner, "ownerId"));
        e.setAssetId(required(asset, "assetId"));
        e.setEnvironmentId(env.getId());
        e.setTemplateId(template);
        e.setStatus("RUNNING");
        e = executions.saveAndFlush(e);
        PythonDockerRuntime.ExecResult result = runId != null
                ? runtime.executePreview(env, tenant, owner, asset, file, source, params, runId)
                : runtime.execute(env, tenant, owner, asset, file, source, params);
        e.setContainerId(result.containerId());
        e.setExitCode(result.exitCode());
        e.setStdout(result.stdout());
        e.setStderr(result.stderr());
        e.setDurationMs(result.durationMs());
        e.setFinishedAt(Instant.now());
        e.setStatus(result.cancelled() ? "CANCELLED" : result.exitCode() == 0 ? "SUCCEEDED" : result.timedOut() ? "TIMED_OUT" : "FAILED");
        return executions.save(e);
    }

    private PythonEnvironment environment(String id) {
        return environments.findById(id).orElseThrow(() -> new IllegalArgumentException("Python 环境不存在"));
    }

    private PythonEnvironment publishedEnvironment(String id) {
        PythonEnvironment e = environment(id);
        if (!"PUBLISHED".equals(e.getStatus())) throw new IllegalArgumentException("Python 环境未发布或已停用");
        return e;
    }

    private String decrypt(String cipher) {
        if (!InternalSecretCipher.isEncrypted(cipher))
            throw new IllegalArgumentException("脚本源码必须使用 AES-GCM 密文传输");
        return InternalSecretCipher.decryptIfNecessary(cipher, credentials.resolvedSecret());
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalArgumentException("JSON 序列化失败", ex);
        }
    }

    private String required(String v, String name) {
        if (blank(v)) throw new IllegalArgumentException(name + " 不能为空");
        return v.trim();
    }

    private boolean blank(String v) {
        return v == null || v.isBlank();
    }

    private String text(String v) {
        return v == null ? "" : v.trim();
    }

    private String or(String v, String f) {
        return blank(v) ? f : v.trim();
    }

    public record EnvironmentRequest(String id, String name, String description, String dockerImage,
                                     String pythonVersion, String cpuLimit, String memoryLimit, String diskLimit,
                                     String tmpfsLimit, String runtimeUser, String networkPolicy, String networkName,
                                     List<String> requirements, Integer timeoutSeconds) {
    }

    public record ProvisionRequest(String environmentId, String tenantId, String ownerId, String assetId) {
    }

    public record PreviewRequest(String environmentId, String tenantId, String ownerId, String assetId, String fileName,
                                 String sourceCiphertext, Map<String, Object> parameters, String inputSchemaJson, java.util.UUID runId) {
    }

    public record TemplateSyncRequest(String tenantId, String ownerId, String assetId, String assetName,
                                      String assetDescription, String environmentId, String scriptFileName,
                                      String templateName, String toolName, String version, String scenario,
                                      String description, String keywords, String domain, String inputSchemaJson,
                                      String outputSchemaJson, String sourceCiphertext) {
    }

    public record TemplateMetadataRequest(String templateName, String scenario, String description, String categoryId,
                                          String keywords, String domain, String inputSchemaJson,
                                          String outputSchemaJson) {
    }
}
