package com.chatchat.chat.skills.catalog;

import com.chatchat.chat.interaction.model.InteractionMode;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.skills.model.SkillRoutingSettings;
import com.chatchat.chat.skills.model.SkillToolConfig;
import com.chatchat.chat.skills.persistence.SkillConfigEntity;
import com.chatchat.chat.skills.persistence.SkillConfigRepository;
import com.chatchat.chat.skills.persistence.SkillConfigVersionEntity;
import com.chatchat.chat.skills.persistence.SkillConfigVersionRepository;
import com.chatchat.chat.skills.runtime.AgentRuntimePolicy;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.chatchat.chat.skills.release.AgentReleaseService;
import com.chatchat.chat.skills.summary.SummaryContractService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Persistent skill catalog for enterprise scenarios.
 */
@Service
@RequiredArgsConstructor
public class SkillCatalogService {

    private static final String DEFAULT_SKILL_ID = "general";
    public static final String RESULT_HANDLING_POLICY = "resultHandlingPolicy";
    public static final String SUMMARIZE_AVAILABLE = "SUMMARIZE_AVAILABLE";
    public static final String MARKET_STATUS_DRAFT = "draft";
    public static final String MARKET_STATUS_PUBLISHED = "published";
    public static final String MARKET_STATUS_RECALLED = "recalled";
    private static final String LEGACY_SQL_SCRIPT_EXECUTOR = "sql_script_execute";
    private static final String SQL_QUERY_GATEWAY = "sql_query_execute";
    private static final Pattern SKILL_ID_PATTERN = Pattern.compile("^[a-z0-9_-]{2,64}$");
    private static final List<String> CUSTOM_EDITABLE_FIELDS = List.of(
        "label",
        "description",
        "usageScenarios",
        "skillTags",
        "defaultMode",
        "systemPrompt",
        "firstUseGreeting",
        "preferredToolPrefixes",
        "boundMcpServiceIds",
        "boundMcpToolNames",
        "toolConfigs",
        "routingSettings",
        "workflowConfig",
        "defaultDataAsset",
        "assetSelectionPolicy",
        "quickQuestions"
    );

    private final SkillConfigRepository repository;
    private final SkillConfigVersionRepository versionRepository;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final SummaryContractService summaryContractService;
    private AgentReleaseService agentReleaseService;
    private ApplicationEventPublisher catalogEvents;

    @Autowired(required = false)
    public void setCatalogEvents(ApplicationEventPublisher catalogEvents) {
        this.catalogEvents = catalogEvents;
    }

    private void notifyRegistry(String skillId, boolean deleted) {
        if (catalogEvents != null) catalogEvents.publishEvent(new SkillCatalogChange(skillId, deleted));
    }

    @Autowired
    public void setAgentReleaseService(AgentReleaseService agentReleaseService) {
        this.agentReleaseService = agentReleaseService;
    }

    /**
     * Performs the initialize defaults operation.
     */
    @PostConstruct
    @Transactional
    public void initializeDefaults() {
        ensureSkillSchemaCompatibility();
        ensureDefaultAgentPresent();
        ensureResultHandlingPolicyPersisted();
        ensureUnifiedSqlGatewayPersisted();
    }

    /**
     * Lists the list.
     *
     * @return the list list
     */
    @Transactional(readOnly = true)
    public synchronized List<SkillDefinition> list() {
        return repository.findAll().stream()
            .map(this::toDefinition)
            .sorted(Comparator
                .comparing((SkillDefinition skill) -> !Boolean.TRUE.equals(skill.defaultAgent()))
                .thenComparing(SkillDefinition::label, String.CASE_INSENSITIVE_ORDER))
            .toList();
    }

    /**
     * Resolves the resolve.
     *
     * @param skillId the skill id value
     * @return the resolved resolve
     */
    @Transactional(readOnly = true)
    public synchronized SkillDefinition resolve(String skillId) {
        if (skillId == null || skillId.isBlank()) {
            return resolveDefaultAgent();
        }
        String id = skillId.trim().toLowerCase(Locale.ROOT);
        return repository.findById(id)
            .map(entity -> releasedOrMutable(id, entity))
            .orElseGet(this::resolveDefaultAgent);
    }

    private SkillDefinition releasedOrMutable(String id, SkillConfigEntity entity) {
        if (agentReleaseService != null && MARKET_STATUS_PUBLISHED.equalsIgnoreCase(entity.getMarketStatus())) {
            SkillDefinition current = toDefinition(entity);
            // Older builds allowed a published configuration to be edited without refreshing
            // its release artifact. Prefer the current published configuration when the two
            // differ so existing installations do not keep executing stale bindings forever.
            return agentReleaseService.resolvePublished(id)
                .filter(current::equals)
                .orElse(current);
        }
        return toDefinition(entity);
    }

    /** Returns whether the exact Agent exists and is currently published. */
    @Transactional(readOnly = true)
    public synchronized boolean isPublished(String skillId) {
        if (skillId == null || skillId.isBlank()) {
            return false;
        }
        String id = skillId.trim().toLowerCase(Locale.ROOT);
        return repository.findById(id)
            .map(SkillConfigEntity::getMarketStatus)
            .map(MARKET_STATUS_PUBLISHED::equalsIgnoreCase)
            .orElse(false);
    }

    /**
     * Returns whether is builtin skill.
     *
     * @param skillId the skill id value
     * @return whether the condition is satisfied
     */
    @Transactional(readOnly = true)
    public synchronized boolean isBuiltinSkill(String skillId) {
        if (skillId == null || skillId.isBlank()) {
            return false;
        }
        return repository.findById(skillId.trim().toLowerCase(Locale.ROOT))
            .map(SkillConfigEntity::isBuiltin)
            .orElse(false);
    }

    /**
     * Performs the editable fields operation.
     *
     * @param skillId the skill id value
     * @return the operation result
     */
    public synchronized List<String> editableFields(String skillId) {
        return CUSTOM_EDITABLE_FIELDS;
    }

    /**
     * Resolves the tools.
     *
     * @param skillId the skill id value
     * @param allTools the all tools value
     * @return the resolved tools
     */
    @Transactional(readOnly = true)
    public synchronized List<String> resolveTools(String skillId, Collection<String> allTools) {
        return resolveTools(skillId, allTools, Map.of());
    }

    /**
     * Resolves the tools.
     *
     * @param skillId the skill id value
     * @param allTools the all tools value
     * @param mcpToolsByServiceId the mcp tools by service id value
     * @return the resolved tools
     */
    @Transactional(readOnly = true)
    public synchronized List<String> resolveTools(String skillId,
                                                  Collection<String> allTools,
                                                  Map<String, List<String>> mcpToolsByServiceId) {
        return resolveTools(resolve(skillId), allTools, mcpToolsByServiceId);
    }

    /** Resolves tools for an already loaded definition without querying the catalog again. */
    public synchronized List<String> resolveTools(SkillDefinition skill,
                                                  Collection<String> allTools,
                                                  Map<String, List<String>> mcpToolsByServiceId) {
        if (skill == null) {
            return List.of();
        }
        if (InteractionMode.fromAgentConfiguration(skill.defaultMode()).isRoleConversation()) {
            return List.of();
        }
        if (allTools == null || allTools.isEmpty()) {
            return List.of();
        }

        Set<String> explicitTemplateTools = new LinkedHashSet<>();
        normalizeList(skill.boundMcpToolNames()).stream().map(com.chatchat.common.tool.TemplateToolNames::remote)
            .filter(Objects::nonNull).forEach(explicitTemplateTools::add);
        normalizeToolConfigs(skill.toolConfigs()).stream().filter(config -> Boolean.TRUE.equals(config.enabled()))
            .map(config -> com.chatchat.common.tool.TemplateToolNames.remote(config.toolName())).filter(Objects::nonNull).forEach(explicitTemplateTools::add);
        normalizeToolConfigs(skill.toolConfigs()).stream().filter(config -> Boolean.FALSE.equals(config.enabled()))
            .map(config -> com.chatchat.common.tool.TemplateToolNames.remote(config.toolName())).filter(Objects::nonNull).forEach(explicitTemplateTools::remove);
        List<String> sortedAllTools = allTools.stream()
            .filter(name -> name != null && !name.isBlank())
            .filter(name -> com.chatchat.common.tool.TemplateToolNames.remote(name) == null
                || explicitTemplateTools.contains(com.chatchat.common.tool.TemplateToolNames.remote(name)))
            .distinct()
            .sorted()
            .toList();
        List<String> prefixes = normalizeList(skill.preferredToolPrefixes());
        List<String> boundMcpServiceIds = normalizeList(skill.boundMcpServiceIds());
        List<String> boundMcpToolNames = normalizeList(skill.boundMcpToolNames());
        List<SkillToolConfig> enabledToolConfigs = normalizeToolConfigs(skill.toolConfigs()).stream()
            .filter(config -> Boolean.TRUE.equals(config.enabled()))
            .toList();

        if (boundMcpServiceIds.isEmpty() && boundMcpToolNames.isEmpty() && enabledToolConfigs.isEmpty()) {
            return applyPrefixSelection(sortedAllTools, prefixes);
        }

        // The remote MCP catalog may be temporarily empty while the runtime
        // registry has already recovered. Explicit Agent bindings remain safe
        // to resolve against allTools, which is the authoritative executable
        // registry. Dropping them here produces an empty frontend capability
        // list and a misleading RESOURCE_PREFLIGHT_FAILED run.
        if (mcpToolsByServiceId == null || mcpToolsByServiceId.isEmpty()) {
            Set<String> executableTools = new LinkedHashSet<>(sortedAllTools);
            LinkedHashSet<String> selected = new LinkedHashSet<>(applyPrefixSelection(sortedAllTools, prefixes));
            boundMcpToolNames.stream()
                .filter(executableTools::contains)
                .sorted()
                .forEach(selected::add);
            enabledToolConfigs.stream()
                .filter(config -> config.toolName() != null && executableTools.contains(config.toolName()))
                .sorted(Comparator
                    .comparingInt((SkillToolConfig config) -> config.callWeight() == null ? 5 : config.callWeight())
                    .reversed()
                    .thenComparing(config -> config.toolName().toLowerCase(Locale.ROOT)))
                .map(SkillToolConfig::toolName)
                .forEach(selected::add);
            return List.copyOf(selected);
        }

        Set<String> registeredMcpTools = new LinkedHashSet<>();
        mcpToolsByServiceId.values().forEach(toolNames -> {
            if (toolNames != null) {
                registeredMcpTools.addAll(toolNames);
            }
        });

        LinkedHashSet<String> selected = new LinkedHashSet<>();
        List<String> nonMcpTools = sortedAllTools.stream()
            .filter(toolName -> !registeredMcpTools.contains(toolName))
            .toList();
        if (!prefixes.isEmpty()) {
            selected.addAll(applyPrefixSelection(nonMcpTools, prefixes));
        }

        boundMcpServiceIds.stream()
            .map(mcpToolsByServiceId::get)
            .filter(toolNames -> toolNames != null && !toolNames.isEmpty())
            .flatMap(Collection::stream)
            .sorted()
            .forEach(selected::add);

        boundMcpToolNames.stream()
            .filter(registeredMcpTools::contains)
            .sorted()
            .forEach(selected::add);

        enabledToolConfigs.stream()
            .filter(config -> config.toolName() != null && !config.toolName().isBlank())
            .filter(config -> registeredMcpTools.contains(config.toolName()))
            .sorted(Comparator
                .comparingInt((SkillToolConfig config) -> config.callWeight() == null ? 5 : config.callWeight())
                .reversed()
                .thenComparing(config -> config.toolName().toLowerCase(Locale.ROOT)))
            .map(SkillToolConfig::toolName)
            .forEach(selected::add);

        return List.copyOf(selected);
    }

    /**
     * Performs the upsert operation.
     *
     * @param draft the draft value
     * @return the operation result
     */
    @Transactional
    public synchronized SkillDefinition upsert(SkillDefinition draft) {
        if (draft == null) {
            throw new IllegalArgumentException("skill payload is required");
        }

        String id = normalizeId(draft.id());
        String label = normalizeText(draft.label());
        if (label == null) {
            throw new IllegalArgumentException("skill label is required");
        }

        String defaultMode = normalizeText(draft.defaultMode());
        if (defaultMode == null) {
            defaultMode = "agent_chat";
        }

        boolean roleChatMode = InteractionMode.fromAgentConfiguration(defaultMode).isRoleConversation();
        List<SkillToolConfig> toolConfigs = roleChatMode
            ? List.of()
            : normalizeToolConfigs(draft.toolConfigs());
        List<String> boundMcpToolNames = !toolConfigs.isEmpty()
            ? toolConfigs.stream()
                .filter(config -> Boolean.TRUE.equals(config.enabled()))
                .map(SkillToolConfig::toolName)
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .toList()
            : normalizeSqlGatewayToolNames(draft.boundMcpToolNames());

        SkillConfigEntity existing = repository.findById(id).orElse(null);
        // Saving configuration must never publish an Agent. Publication is a licensed operation
        // and is only allowed through AgentPublicationLicenseService.
        normalizeMarketStatus(draft.marketStatus());
        String marketStatus = existing == null
            ? MARKET_STATUS_DRAFT
            : Objects.requireNonNullElse(normalizeMarketStatus(existing.getMarketStatus()), MARKET_STATUS_DRAFT);

        SkillDefinition normalized = new SkillDefinition(
            id,
            label,
            normalizeText(draft.description()),
            normalizeList(draft.usageScenarios()),
            normalizeList(draft.skillTags()),
            defaultMode,
            normalizeText(draft.modelName()),
            normalizeText(draft.systemPrompt()),
            normalizeText(draft.firstUseGreeting()),
            roleChatMode ? List.of() : normalizeList(draft.preferredToolPrefixes()),
            roleChatMode ? List.of() : normalizeList(draft.boundMcpServiceIds()),
            roleChatMode ? List.of() : boundMcpToolNames,
            normalizeList(draft.boundDocumentIds()),
            normalizeList(draft.boundDocumentTags()),
            toolConfigs,
            normalizeRoutingSettings(draft.routingSettings()),
            roleChatMode ? normalizeRoleRuntimePolicy(draft.workflowConfig()) : normalizeWorkflowConfig(draft.workflowConfig()),
            roleChatMode ? null : normalizeDefaultDataAsset(draft.defaultDataAsset()),
            normalizeAssetSelectionPolicy(draft.assetSelectionPolicy()),
            normalizeList(draft.quickQuestions()),
            marketStatus,
            resolveDefaultAgentFlag(draft.defaultAgent(), existing)
        );

        SkillConfigEntity entity = existing == null ? new SkillConfigEntity() : existing;
        boolean exists = existing != null;
        if (Boolean.TRUE.equals(normalized.defaultAgent())) {
            clearDefaultAgentExcept(id);
        }
        entity.setId(id);
        entity.setLabel(normalized.label());
        entity.setDescription(normalized.description());
        entity.setUsageScenariosJson(writeListJson(normalized.usageScenarios()));
        entity.setSkillTagsJson(writeListJson(normalized.skillTags()));
        entity.setDefaultMode(normalized.defaultMode());
        entity.setModelName(normalized.modelName());
        entity.setFirstUseGreeting(normalized.firstUseGreeting());
        entity.setSystemPrompt(normalized.systemPrompt());
        entity.setPreferredToolPrefixesJson(writeListJson(normalized.preferredToolPrefixes()));
        entity.setBoundMcpServiceIdsJson(writeListJson(normalized.boundMcpServiceIds()));
        entity.setBoundMcpToolNamesJson(writeListJson(normalized.boundMcpToolNames()));
        entity.setBoundDocumentIdsJson(writeListJson(normalized.boundDocumentIds()));
        entity.setBoundDocumentTagsJson(writeListJson(normalized.boundDocumentTags()));
        entity.setToolConfigsJson(writeToolConfigsJson(normalized.toolConfigs()));
        entity.setRoutingSettingsJson(writeRoutingSettingsJson(normalized.routingSettings()));
        entity.setWorkflowConfigJson(writeWorkflowConfigJson(normalized.workflowConfig()));
        entity.setDefaultDataAssetJson(writeDefaultDataAssetJson(normalized.defaultDataAsset()));
        entity.setAssetSelectionPolicyJson(writeAssetSelectionPolicyJson(normalized.assetSelectionPolicy()));
        entity.setQuickQuestionsJson(writeListJson(normalized.quickQuestions()));
        entity.setMarketStatus(normalized.marketStatus());
        entity.setDefaultAgent(Boolean.TRUE.equals(normalized.defaultAgent()));

        SkillConfigEntity saved = repository.save(entity);
        snapshotVersion(saved, exists ? "update" : "create");
        SkillDefinition savedDefinition = toDefinition(saved);
        // Published Agents do not have a separate editable draft in the current UI. Without
        // refreshing the release here, settings show the new bindings while Runtime executes
        // the previous immutable artifact.
        if (exists && MARKET_STATUS_PUBLISHED.equalsIgnoreCase(savedDefinition.marketStatus())
            && agentReleaseService != null) {
            AgentReleaseService.AgentReleaseView release = agentReleaseService.prepare(savedDefinition);
            agentReleaseService.markPublished(release.releaseId());
        }
        notifyRegistry(savedDefinition.id(), false);
        return savedDefinition;
    }

    /**
     * Lists the versions.
     *
     * @param skillId the skill id value
     * @return the versions list
     */
    @Transactional(readOnly = true)
    public synchronized List<SkillVersionSnapshot> listVersions(String skillId) {
        String id = normalizeId(skillId);
        return versionRepository.findTop30BySkillIdOrderByCreatedAtDesc(id).stream()
            .map(this::toSkillVersionSnapshot)
            .toList();
    }

    /**
     * Performs the rollback to version operation.
     *
     * @param skillId the skill id value
     * @param versionId the version id value
     * @return the operation result
     */
    @Transactional
    public synchronized SkillDefinition rollbackToVersion(String skillId, String versionId) {
        String id = normalizeId(skillId);
        if (versionId == null || versionId.isBlank()) {
            throw new IllegalArgumentException("versionId is required");
        }
        SkillConfigEntity current = repository.findById(id)
            .orElseThrow(() -> new IllegalArgumentException("skill not found: " + id));
        SkillConfigVersionEntity target = versionRepository.findById(versionId.trim())
            .orElseThrow(() -> new IllegalArgumentException("skill version not found: " + versionId));
        if (!id.equals(target.getSkillId())) {
            throw new IllegalArgumentException("version does not belong to skill: " + id);
        }

        snapshotVersion(current, "before_rollback");
        current.setLabel(target.getLabel());
        current.setDescription(target.getDescription());
        current.setUsageScenariosJson(target.getUsageScenariosJson());
        current.setSkillTagsJson(target.getSkillTagsJson());
        current.setDefaultMode(target.getDefaultMode());
        current.setModelName(target.getModelName());
        current.setSystemPrompt(target.getSystemPrompt());
        current.setFirstUseGreeting(target.getFirstUseGreeting());
        current.setPreferredToolPrefixesJson(target.getPreferredToolPrefixesJson());
        current.setBoundMcpServiceIdsJson(target.getBoundMcpServiceIdsJson());
        current.setBoundMcpToolNamesJson(target.getBoundMcpToolNamesJson());
        current.setBoundDocumentIdsJson(target.getBoundDocumentIdsJson());
        current.setBoundDocumentTagsJson(target.getBoundDocumentTagsJson());
        current.setToolConfigsJson(target.getToolConfigsJson());
        current.setRoutingSettingsJson(target.getRoutingSettingsJson());
        current.setWorkflowConfigJson(target.getWorkflowConfigJson());
        current.setDefaultDataAssetJson(target.getDefaultDataAssetJson());
        current.setAssetSelectionPolicyJson(target.getAssetSelectionPolicyJson());
        current.setQuickQuestionsJson(target.getQuickQuestionsJson());
        current.setMarketStatus(normalizeMarketStatus(target.getMarketStatus()) == null
            ? defaultMarketStatus(id)
            : normalizeMarketStatus(target.getMarketStatus()));
        if (target.isDefaultAgent()) {
            clearDefaultAgentExcept(id);
        }
        current.setDefaultAgent(target.isDefaultAgent());
        SkillConfigEntity saved = repository.save(current);
        snapshotVersion(saved, "rollback");
        notifyRegistry(id, false);
        return toDefinition(saved);
    }

    /**
     * Sets one skill as the default Agent capability.
     *
     * @param skillId the skill id value
     * @return the operation result
     */
    @Transactional
    public synchronized SkillDefinition setDefaultAgent(String skillId) {
        String id = normalizeId(skillId);
        SkillConfigEntity entity = repository.findById(id)
            .orElseThrow(() -> new IllegalArgumentException("skill not found: " + id));
        clearDefaultAgentExcept(id);
        entity.setDefaultAgent(true);
        SkillConfigEntity saved = repository.save(entity);
        snapshotVersion(saved, "default_agent");
        notifyRegistry(id, false);
        return toDefinition(saved);
    }

    /**
     * Publishes the to market.
     *
     * @param skillId the skill id value
     * @return the operation result
     */
    @Transactional
    public synchronized SkillDefinition publishToMarket(String skillId) {
        return setMarketStatus(skillId, MARKET_STATUS_PUBLISHED, "publish");
    }

    /**
     * Performs the recall from market operation.
     *
     * @param skillId the skill id value
     * @return the operation result
     */
    @Transactional
    public synchronized SkillDefinition recallFromMarket(String skillId) {
        return setMarketStatus(skillId, MARKET_STATUS_RECALLED, "recall");
    }

    /**
     * Sets the market status.
     *
     * @param skillId the skill id value
     * @param status the status value
     * @param action the action value
     * @return the operation result
     */
    @Transactional
    public synchronized SkillDefinition setMarketStatus(String skillId, String status, String action) {
        String id = normalizeId(skillId);
        SkillConfigEntity entity = repository.findById(id)
            .orElseThrow(() -> new IllegalArgumentException("skill not found: " + id));
        String normalizedStatus = normalizeMarketStatus(status);
        if (normalizedStatus == null) {
            throw new IllegalArgumentException("market status is required");
        }
        entity.setMarketStatus(normalizedStatus);
        SkillConfigEntity saved = repository.save(entity);
        snapshotVersion(saved, action == null || action.isBlank() ? "market_status" : action);
        notifyRegistry(id, false);
        return toDefinition(saved);
    }

    /**
     * Returns whether delete.
     *
     * @param skillId the skill id value
     * @return whether the condition is satisfied
     */
    @Transactional
    public synchronized boolean delete(String skillId) {
        String id = normalizeId(skillId);
        SkillConfigEntity entity = repository.findById(id).orElse(null);
        if (entity == null) {
            return false;
        }
        if (entity.isDefaultAgent()) {
            throw new IllegalArgumentException("default Agent capability cannot be deleted");
        }
        if (isBuiltinSkill(id)) {
            throw new IllegalArgumentException("maintained Agent capability cannot be deleted");
        }
        repository.deleteById(id);
        notifyRegistry(id, true);
        return true;
    }

    /**
     * Converts the value to definition.
     *
     * @param entity the entity value
     * @return the converted definition
     */
    private SkillDefinition toDefinition(SkillConfigEntity entity) {
        String mode = normalizeText(entity.getDefaultMode()) == null
            ? "agent_chat"
            : normalizeText(entity.getDefaultMode());
        boolean roleChatMode = InteractionMode.fromAgentConfiguration(mode).isRoleConversation();
        return new SkillDefinition(
            entity.getId(),
            normalizeText(entity.getLabel()),
            normalizeText(entity.getDescription()),
            readListJson(entity.getUsageScenariosJson()),
            readListJson(entity.getSkillTagsJson()),
            mode,
            normalizeText(entity.getModelName()),
            normalizeText(entity.getSystemPrompt()),
            normalizeText(entity.getFirstUseGreeting()),
            roleChatMode ? List.of() : readListJson(entity.getPreferredToolPrefixesJson()),
            roleChatMode ? List.of() : readListJson(entity.getBoundMcpServiceIdsJson()),
            roleChatMode ? List.of() : normalizeSqlGatewayToolNames(readListJson(entity.getBoundMcpToolNamesJson())),
            readListJson(entity.getBoundDocumentIdsJson()),
            readListJson(entity.getBoundDocumentTagsJson()),
            roleChatMode ? List.of() : readToolConfigsJson(entity.getToolConfigsJson()),
            readRoutingSettingsJson(entity.getRoutingSettingsJson()),
            roleChatMode ? normalizeRoleRuntimePolicy(readWorkflowConfigJson(entity.getWorkflowConfigJson()))
                : readWorkflowConfigJson(entity.getWorkflowConfigJson()),
            roleChatMode ? null : readDefaultDataAssetJson(entity.getDefaultDataAssetJson()),
            readAssetSelectionPolicyJson(entity.getAssetSelectionPolicyJson()),
            readListJson(entity.getQuickQuestionsJson()),
            normalizeMarketStatus(entity.getMarketStatus()) == null
                ? defaultMarketStatus(entity.getId())
                : normalizeMarketStatus(entity.getMarketStatus()),
            entity.isDefaultAgent()
        );
    }

    /**
     * Converts the value to skill version snapshot.
     *
     * @param entity the entity value
     * @return the converted skill version snapshot
     */
    private SkillVersionSnapshot toSkillVersionSnapshot(SkillConfigVersionEntity entity) {
        return new SkillVersionSnapshot(
            entity.getId(),
            entity.getSkillId(),
            entity.getAction(),
            entity.getLabel(),
            entity.getDescription(),
            readListJson(entity.getUsageScenariosJson()),
            readListJson(entity.getSkillTagsJson()),
            entity.getDefaultMode(),
            entity.getModelName(),
            entity.getSystemPrompt(),
            entity.getFirstUseGreeting(),
            readListJson(entity.getPreferredToolPrefixesJson()),
            readListJson(entity.getBoundMcpServiceIdsJson()),
            readListJson(entity.getBoundMcpToolNamesJson()),
            readListJson(entity.getBoundDocumentIdsJson()),
            readListJson(entity.getBoundDocumentTagsJson()),
            readToolConfigsJson(entity.getToolConfigsJson()),
            readRoutingSettingsJson(entity.getRoutingSettingsJson()),
            readWorkflowConfigJson(entity.getWorkflowConfigJson()),
            readDefaultDataAssetJson(entity.getDefaultDataAssetJson()),
            readAssetSelectionPolicyJson(entity.getAssetSelectionPolicyJson()),
            readListJson(entity.getQuickQuestionsJson()),
            normalizeMarketStatus(entity.getMarketStatus()) == null
                ? defaultMarketStatus(entity.getSkillId())
                : normalizeMarketStatus(entity.getMarketStatus()),
            entity.isDefaultAgent(),
            entity.getCreatedAt() == null ? Instant.EPOCH.toEpochMilli() : entity.getCreatedAt().toEpochMilli()
        );
    }

    /**
     * Performs the snapshot version operation.
     *
     * @param source the source value
     * @param action the action value
     */
    private void snapshotVersion(SkillConfigEntity source, String action) {
        if (source == null || source.getId() == null || source.getId().isBlank()) {
            return;
        }
        SkillConfigVersionEntity version = new SkillConfigVersionEntity();
        version.setSkillId(source.getId());
        version.setAction(action == null ? "update" : action.trim());
        version.setLabel(source.getLabel());
        version.setDescription(source.getDescription());
        version.setUsageScenariosJson(source.getUsageScenariosJson());
        version.setSkillTagsJson(source.getSkillTagsJson());
        version.setDefaultMode(source.getDefaultMode());
        version.setModelName(source.getModelName());
        version.setSystemPrompt(source.getSystemPrompt());
        version.setFirstUseGreeting(source.getFirstUseGreeting());
        version.setPreferredToolPrefixesJson(source.getPreferredToolPrefixesJson());
        version.setBoundMcpServiceIdsJson(source.getBoundMcpServiceIdsJson());
        version.setBoundMcpToolNamesJson(source.getBoundMcpToolNamesJson());
        version.setBoundDocumentIdsJson(source.getBoundDocumentIdsJson());
        version.setBoundDocumentTagsJson(source.getBoundDocumentTagsJson());
        version.setToolConfigsJson(source.getToolConfigsJson());
        version.setRoutingSettingsJson(source.getRoutingSettingsJson());
        version.setWorkflowConfigJson(source.getWorkflowConfigJson());
        version.setDefaultDataAssetJson(source.getDefaultDataAssetJson());
        version.setAssetSelectionPolicyJson(source.getAssetSelectionPolicyJson());
        version.setQuickQuestionsJson(source.getQuickQuestionsJson());
        version.setMarketStatus(source.getMarketStatus());
        version.setDefaultAgent(source.isDefaultAgent());
        versionRepository.save(version);
    }

    /**
     * Ensures one default Agent capability exists after schema migration.
     */
    private void ensureDefaultAgentPresent() {
        if (!repository.findByDefaultAgentTrue().isEmpty()) {
            return;
        }
        SkillConfigEntity fallback = repository.findById(DEFAULT_SKILL_ID)
            .orElseGet(() -> repository.findAll().stream()
                .sorted(Comparator.comparing(SkillConfigEntity::getLabel, String.CASE_INSENSITIVE_ORDER))
                .findFirst()
                .orElse(null));
        if (fallback == null) {
            return;
        }
        fallback.setDefaultAgent(true);
        repository.save(fallback);
    }

    /** Persists the locked default result policy for existing Agent records. */
    void ensureResultHandlingPolicyPersisted() {
        List<SkillConfigEntity> changed = new ArrayList<>();
        for (SkillConfigEntity entity : repository.findAll()) {
            Map<String, Object> raw = readRawWorkflowConfigJson(entity.getWorkflowConfigJson());
            Map<String, Object> updated = new LinkedHashMap<>(raw);
            updated.remove("result_handling_policy");
            updated.put(RESULT_HANDLING_POLICY, normalizeResultHandlingPolicy(firstObject(
                raw, RESULT_HANDLING_POLICY, "result_handling_policy")));
            if (!raw.equals(updated)) {
                entity.setWorkflowConfigJson(writeRawWorkflowConfigJson(updated));
                changed.add(entity);
            }
        }
        if (!changed.isEmpty()) {
            repository.saveAll(changed);
        }
    }

    /** Migrates current Agent bindings from the retired public script tool to the unified SQL gateway. */
    void ensureUnifiedSqlGatewayPersisted() {
        List<SkillConfigEntity> changed = new ArrayList<>();
        for (SkillConfigEntity entity : repository.findAll()) {
            boolean updated = false;
            List<String> boundTools = readListJson(entity.getBoundMcpToolNamesJson());
            List<String> migratedBoundTools = normalizeSqlGatewayToolNames(boundTools);
            if (!boundTools.equals(migratedBoundTools)) {
                entity.setBoundMcpToolNamesJson(writeListJson(migratedBoundTools));
                updated = true;
            }
            List<SkillToolConfig> toolConfigs = readToolConfigsJson(entity.getToolConfigsJson());
            List<SkillToolConfig> migratedToolConfigs = normalizeToolConfigs(toolConfigs);
            if (containsLegacySqlScriptTool(entity.getToolConfigsJson())
                || !toolConfigs.equals(migratedToolConfigs)) {
                entity.setToolConfigsJson(writeToolConfigsJson(migratedToolConfigs));
                updated = true;
            }
            Map<String, Object> workflow = readRawWorkflowConfigJson(entity.getWorkflowConfigJson());
            Map<String, Object> migratedWorkflow = upgradeLegacySqlWorkflow(workflow);
            if (!workflow.equals(migratedWorkflow)) {
                entity.setWorkflowConfigJson(writeRawWorkflowConfigJson(migratedWorkflow));
                updated = true;
            }
            if (updated) {
                changed.add(entity);
            }
        }
        if (!changed.isEmpty()) {
            repository.saveAll(changed);
        }
    }

    /**
     * Clears default Agent flags from all skills except the provided id.
     *
     * @param skillId the skill id value
     */
    private void clearDefaultAgentExcept(String skillId) {
        List<SkillConfigEntity> defaultAgents = repository.findByDefaultAgentTrue();
        List<SkillConfigEntity> changed = new ArrayList<>();
        for (SkillConfigEntity entity : defaultAgents) {
            if (entity.getId() != null && entity.getId().equals(skillId)) {
                continue;
            }
            entity.setDefaultAgent(false);
            changed.add(entity);
        }
        if (!changed.isEmpty()) {
            repository.saveAll(changed);
        }
    }

    /**
     * Resolves whether the current skill should be marked as default Agent.
     *
     * @param requestedDefaultAgent the requested default agent flag
     * @param existing the existing entity value
     * @return whether this skill is the default Agent
     */
    private boolean resolveDefaultAgentFlag(Boolean requestedDefaultAgent, SkillConfigEntity existing) {
        if (requestedDefaultAgent != null) {
            return Boolean.TRUE.equals(requestedDefaultAgent);
        }
        if (existing != null) {
            return existing.isDefaultAgent();
        }
        return repository.findByDefaultAgentTrue().isEmpty();
    }

    private SkillDefinition resolveDefaultAgent() {
        Comparator<SkillDefinition> byLabel = Comparator.comparing(SkillDefinition::label, String.CASE_INSENSITIVE_ORDER);
        return repository.findByDefaultAgentTrue().stream().map(this::toDefinition).min(byLabel)
            .or(() -> repository.findById(DEFAULT_SKILL_ID).map(this::toDefinition))
            .or(() -> repository.findAll().stream().map(this::toDefinition).min(byLabel))
            .orElseGet(this::generalFallback);
    }

    /** Keeps ordinary conversations available before any business Agent is configured. */
    private SkillDefinition generalFallback() {
        SkillConfigEntity fallback = new SkillConfigEntity();
        fallback.setId(DEFAULT_SKILL_ID);
        fallback.setLabel("通用助手");
        fallback.setDefaultAgent(true);
        return toDefinition(fallback);
    }

    /**
     * Ensures the skill schema compatibility.
     */
    private void ensureSkillSchemaCompatibility() {
        ensureColumn("skill_config", "market_status", "varchar(32) default 'draft'");
        ensureColumn("skill_config", "default_agent", "boolean default false");
        ensureColumn("skill_config", "builtin", "boolean default false");
        ensureColumn("skill_config", "model_name", "varchar(128)");
        ensureColumn("skill_config", "preferred_tool_prefixes_json", "text");
        ensureColumn("skill_config", "bound_mcp_service_ids_json", "text");
        ensureColumn("skill_config", "bound_mcp_tool_names_json", "text");
        ensureColumn("skill_config", "bound_document_ids_json", "text");
        ensureColumn("skill_config", "bound_document_tags_json", "text");
        ensureColumn("skill_config", "tool_configs_json", "text");
        ensureColumn("skill_config", "routing_settings_json", "text");
        ensureColumn("skill_config", "workflow_config_json", "text");
        ensureColumn("skill_config", "default_data_asset_json", "text");
        ensureColumn("skill_config", "asset_selection_policy_json", "text");
        ensureColumn("skill_config", "quick_questions_json", "text");

        ensureColumn("skill_config_version", "market_status", "varchar(32)");
        ensureColumn("skill_config_version", "default_agent", "boolean default false");
        ensureColumn("skill_config_version", "model_name", "varchar(128)");
        ensureColumn("skill_config_version", "preferred_tool_prefixes_json", "text");
        ensureColumn("skill_config_version", "bound_mcp_service_ids_json", "text");
        ensureColumn("skill_config_version", "bound_mcp_tool_names_json", "text");
        ensureColumn("skill_config_version", "bound_document_ids_json", "text");
        ensureColumn("skill_config_version", "bound_document_tags_json", "text");
        ensureColumn("skill_config_version", "tool_configs_json", "text");
        ensureColumn("skill_config_version", "routing_settings_json", "text");
        ensureColumn("skill_config_version", "workflow_config_json", "text");
        ensureColumn("skill_config_version", "default_data_asset_json", "text");
        ensureColumn("skill_config_version", "asset_selection_policy_json", "text");
        ensureColumn("skill_config_version", "quick_questions_json", "text");
    }

    /**
     * Ensures the column.
     *
     * @param tableName the table name value
     * @param columnName the column name value
     * @param definition the definition value
     */
    private void ensureColumn(String tableName, String columnName, String definition) {
        if (!tableExists(tableName) || columnExists(tableName, columnName)) {
            return;
        }
        try {
            jdbcTemplate.execute("alter table " + tableName + " add column " + columnName + " " + definition);
        } catch (DataAccessException ex) {
            if (!columnExists(tableName, columnName)) {
                throw ex;
            }
        }
    }

    /**
     * Returns whether table exists.
     *
     * @param tableName the table name value
     * @return whether the condition is satisfied
     */
    private boolean tableExists(String tableName) {
        Integer count = jdbcTemplate.queryForObject(
            "select count(*) from information_schema.tables where lower(table_name) = ?",
            Integer.class,
            tableName.toLowerCase(Locale.ROOT)
        );
        return count != null && count > 0;
    }

    /**
     * Returns whether column exists.
     *
     * @param tableName the table name value
     * @param columnName the column name value
     * @return whether the condition is satisfied
     */
    private boolean columnExists(String tableName, String columnName) {
        Integer count = jdbcTemplate.queryForObject(
            "select count(*) from information_schema.columns where lower(table_name) = ? and lower(column_name) = ?",
            Integer.class,
            tableName.toLowerCase(Locale.ROOT),
            columnName.toLowerCase(Locale.ROOT)
        );
        return count != null && count > 0;
    }

    /**
     * Performs the default routing settings operation.
     *
     * @return the operation result
     */
    private SkillRoutingSettings defaultRoutingSettings() {
        return new SkillRoutingSettings(true, true, 3, 3);
    }

    /**
     * Normalizes the id.
     *
     * @param id the id value
     * @return the operation result
     */
    private String normalizeId(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("skill id is required");
        }
        String normalized = id.trim().toLowerCase(Locale.ROOT);
        if (!SKILL_ID_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException("skill id must match [a-z0-9_-], length 2-64");
        }
        return normalized;
    }

    /**
     * Normalizes the text.
     *
     * @param value the value value
     * @return the operation result
     */
    private String normalizeText(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    /**
     * Normalizes the market status.
     *
     * @param value the value value
     * @return the operation result
     */
    private String normalizeMarketStatus(String value) {
        String status = normalizeText(value);
        if (status == null) {
            return null;
        }
        status = status.toLowerCase(Locale.ROOT);
        if (MARKET_STATUS_PUBLISHED.equals(status)
            || MARKET_STATUS_RECALLED.equals(status)
            || MARKET_STATUS_DRAFT.equals(status)) {
            return status;
        }
        throw new IllegalArgumentException("market status must be draft, published or recalled");
    }

    /**
     * Performs the default market status operation.
     *
     * @param skillId the skill id value
     * @return the operation result
     */
    private String defaultMarketStatus(String skillId) {
        return MARKET_STATUS_DRAFT;
    }

    /**
     * Normalizes the list.
     *
     * @param input the input value
     * @return the operation result
     */
    private List<String> normalizeList(List<String> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>();
        for (String item : input) {
            String trimmed = normalizeText(item);
            if (trimmed != null && !normalized.contains(trimmed)) {
                normalized.add(trimmed);
            }
        }
        return List.copyOf(normalized);
    }

    /**
     * Normalizes the tool configs.
     *
     * @param input the input value
     * @return the operation result
     */
    private List<SkillToolConfig> normalizeToolConfigs(List<SkillToolConfig> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        List<SkillToolConfig> normalized = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (SkillToolConfig config : input) {
            if (config == null) {
                continue;
            }
            String toolName = canonicalSqlGatewayToolName(normalizeText(config.toolName()));
            if (toolName == null || !seen.add(toolName.toLowerCase(Locale.ROOT))) {
                continue;
            }
            normalized.add(new SkillToolConfig(
                toolName,
                normalizeText(config.displayName()),
                normalizeText(config.serviceId()),
                normalizeText(config.description()),
                normalizeList(config.tags()),
                normalizeText(config.permissionScope()) == null ? "read" : normalizeText(config.permissionScope()),
                config.callWeight() == null ? 5 : Math.max(0, Math.min(10, config.callWeight())),
                config.enabled() == null || config.enabled()
            ));
        }
        return List.copyOf(normalized);
    }

    private List<String> normalizeSqlGatewayToolNames(List<String> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        LinkedHashMap<String, String> normalized = new LinkedHashMap<>();
        for (String item : input) {
            String toolName = canonicalSqlGatewayToolName(normalizeText(item));
            if (toolName != null) {
                normalized.putIfAbsent(toolName.toLowerCase(Locale.ROOT), toolName);
            }
        }
        return List.copyOf(normalized.values());
    }

    private String canonicalSqlGatewayToolName(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return toolName;
        }
        String normalized = toolName.trim();
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (LEGACY_SQL_SCRIPT_EXECUTOR.equals(lower)) {
            return SQL_QUERY_GATEWAY;
        }
        String suffix = "_" + LEGACY_SQL_SCRIPT_EXECUTOR;
        if (lower.endsWith(suffix)) {
            return normalized.substring(0, normalized.length() - LEGACY_SQL_SCRIPT_EXECUTOR.length())
                + SQL_QUERY_GATEWAY;
        }
        return normalized;
    }

    /**
     * Upgrades only protocol identifiers. Descriptions and business parameters are
     * untouched. When an old workflow contained both query and script nodes, the
     * nodes collapse into the single public gateway and their dependencies merge.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> upgradeLegacySqlWorkflow(Map<String, Object> workflow) {
        if (workflow == null || workflow.isEmpty()) {
            return workflow == null ? Map.of() : new LinkedHashMap<>(workflow);
        }
        return (Map<String, Object>) upgradeLegacySqlWorkflowValue(workflow, null);
    }

    @SuppressWarnings("unchecked")
    private Object upgradeLegacySqlWorkflowValue(Object value, String fieldName) {
        if (value instanceof Map<?, ?> rawMap) {
            Map<String, Object> upgraded = new LinkedHashMap<>();
            rawMap.forEach((rawKey, rawValue) -> {
                String key = canonicalSqlGatewayToolName(String.valueOf(rawKey));
                Object migratedValue = upgradeLegacySqlWorkflowValue(rawValue, String.valueOf(rawKey));
                Object existing = upgraded.get(key);
                upgraded.put(key, mergeLegacyWorkflowValues(existing, migratedValue));
            });
            return upgraded;
        }
        if (value instanceof List<?> list) {
            boolean containsLegacyStep = list.stream()
                .filter(Map.class::isInstance)
                .map(Map.class::cast)
                .map(step -> firstObjectFromMap(step, "tool", "toolName"))
                .filter(Objects::nonNull)
                .map(String::valueOf)
                .anyMatch(this::legacySqlScriptToolName);
            List<Object> upgraded = list.stream()
                .map(item -> upgradeLegacySqlWorkflowValue(item, fieldName))
                .toList();
            return containsLegacyStep ? collapseUnifiedSqlGatewaySteps(upgraded) : upgraded;
        }
        if (value instanceof String text) {
            return isWorkflowToolReferenceField(fieldName)
                ? canonicalSqlGatewayToolName(text)
                : text;
        }
        return value;
    }

    private boolean isWorkflowToolReferenceField(String fieldName) {
        if (fieldName == null || fieldName.isBlank()) {
            return false;
        }
        String normalized = fieldName.trim().toLowerCase(Locale.ROOT)
            .replace("_", "")
            .replace("-", "");
        return normalized.equals("tool")
            || normalized.equals("toolname")
            || normalized.equals("mcptoolname")
            || normalized.equals("calltool")
            || normalized.equals("executor")
            || normalized.equals("executiontool")
            || normalized.equals("dependson")
            || normalized.equals("dependencies")
            || normalized.equals("requires")
            || normalized.equals("after")
            || normalized.equals("requiredtools")
            || normalized.equals("mandatorytools")
            || normalized.equals("allowedtools")
            || normalized.equals("stepid")
            || normalized.equals("nodeid");
    }

    private Object mergeLegacyWorkflowValues(Object existing, Object incoming) {
        if (existing == null) {
            return incoming;
        }
        if (existing instanceof List<?> left && incoming instanceof List<?> right) {
            LinkedHashSet<Object> merged = new LinkedHashSet<>(left);
            merged.addAll(right);
            return List.copyOf(merged);
        }
        if (existing instanceof Map<?, ?> left && incoming instanceof Map<?, ?> right) {
            Map<String, Object> merged = new LinkedHashMap<>();
            left.forEach((key, value) -> merged.put(String.valueOf(key), value));
            right.forEach((key, value) -> merged.merge(String.valueOf(key), value,
                this::mergeLegacyWorkflowValues));
            return merged;
        }
        return existing;
    }

    @SuppressWarnings("unchecked")
    private List<Object> collapseUnifiedSqlGatewaySteps(List<Object> steps) {
        List<Object> collapsed = new ArrayList<>();
        Integer gatewayIndex = null;
        for (Object item : steps) {
            if (!(item instanceof Map<?, ?> rawStep)) {
                collapsed.add(item);
                continue;
            }
            Map<String, Object> step = new LinkedHashMap<>((Map<String, Object>) rawStep);
            String toolName = normalizeText(String.valueOf(firstObject(step, "tool", "toolName")));
            if (toolName == null || !isSqlQueryGateway(toolName)) {
                collapsed.add(step);
                continue;
            }
            if (gatewayIndex == null) {
                gatewayIndex = collapsed.size();
                collapsed.add(step);
                continue;
            }
            Map<String, Object> existing = new LinkedHashMap<>((Map<String, Object>) collapsed.get(gatewayIndex));
            mergeWorkflowStep(existing, step, toolName);
            collapsed.set(gatewayIndex, existing);
        }
        return List.copyOf(collapsed);
    }

    private void mergeWorkflowStep(Map<String, Object> target,
                                   Map<String, Object> duplicate,
                                   String gatewayTool) {
        duplicate.forEach(target::putIfAbsent);
        boolean required = booleanValue(firstObject(target, "required"))
            || booleanValue(firstObject(duplicate, "required"));
        if (required) {
            target.put("required", true);
        }
        LinkedHashSet<String> dependencies = new LinkedHashSet<>();
        dependencies.addAll(stringValues(firstObject(target,
            "dependsOn", "depends_on", "dependencies", "requires", "after")));
        dependencies.addAll(stringValues(firstObject(duplicate,
            "dependsOn", "depends_on", "dependencies", "requires", "after")));
        dependencies.removeIf(item -> isSqlQueryGateway(item)
            || item.equalsIgnoreCase(gatewayTool));
        if (dependencies.isEmpty()) {
            target.remove("dependsOn");
        } else {
            target.put("dependsOn", List.copyOf(dependencies));
        }
    }

    private boolean legacySqlScriptToolName(String toolName) {
        if (toolName == null) {
            return false;
        }
        String normalized = toolName.trim().toLowerCase(Locale.ROOT);
        return LEGACY_SQL_SCRIPT_EXECUTOR.equals(normalized)
            || normalized.endsWith("_" + LEGACY_SQL_SCRIPT_EXECUTOR);
    }

    private boolean containsLegacySqlScriptTool(String json) {
        return json != null && json.toLowerCase(Locale.ROOT).contains(LEGACY_SQL_SCRIPT_EXECUTOR);
    }

    private boolean isSqlQueryGateway(String toolName) {
        if (toolName == null) {
            return false;
        }
        String normalized = toolName.trim().toLowerCase(Locale.ROOT);
        return SQL_QUERY_GATEWAY.equals(normalized)
            || normalized.endsWith("_" + SQL_QUERY_GATEWAY);
    }

    /**
     * Normalizes the routing settings.
     *
     * @param settings the settings value
     * @return the operation result
     */
    private SkillRoutingSettings normalizeRoutingSettings(SkillRoutingSettings settings) {
        if (settings == null) {
            return defaultRoutingSettings();
        }
        return new SkillRoutingSettings(
            settings.smartSelectionEnabled() == null || settings.smartSelectionEnabled(),
            settings.limitParallelCalls() != null && settings.limitParallelCalls(),
            settings.maxParallelCalls() == null ? 3 : Math.max(1, Math.min(10, settings.maxParallelCalls())),
            settings.maxRelevantMcpTools() == null ? 3 : Math.max(1, Math.min(20, settings.maxRelevantMcpTools()))
        );
    }

    private Map<String, Object> normalizeRoleRuntimePolicy(Map<String, Object> config) {
        Map<String, Object> normalized = new LinkedHashMap<>(normalizeRuntimePolicy(config, 1200));
        preserveSkillConfiguration(config, normalized);
        return normalized.isEmpty() ? Map.of() : Map.copyOf(normalized);
    }

    private Map<String, Object> normalizeRuntimePolicy(Map<String, Object> config, int defaultBudget) {
        if (config == null || config.isEmpty()) {
            return Map.of();
        }
        Object nested = config.get("runtimePolicy");
        Map<?, ?> source = nested instanceof Map<?, ?> map ? map : config;
        if (!source.containsKey("knowledgeTokenBudget")
            && !source.containsKey("knowledgeSkillTimeoutMs")) {
            return Map.of();
        }
        AgentRuntimePolicy policy = AgentRuntimePolicy.from(config, defaultBudget);
        return Map.of("runtimePolicy", Map.of(
            "knowledgeTokenBudget", policy.knowledgeTokenBudget(),
            "knowledgeSkillTimeoutMs", policy.knowledgeSkillTimeoutMs()
        ));
    }

    /**
     * Normalizes the workflow config.
     *
     * @param config the config value
     * @return the operation result
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeWorkflowConfig(Map<String, Object> config) {
        Map<String, Object> source = upgradeLegacySqlWorkflow(config == null ? Map.of() : config);
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.putAll(normalizeRuntimePolicy(source, 1500));
        Object enabled = source.get("enabled");
        normalized.put("enabled", !(enabled instanceof Boolean bool) || bool);
        Object configuredEnvironment = firstObject(source, "runtimeEnvironment", "runtime_environment");
        String runtimeEnvironment = normalizeRuntimeEnvironment(configuredEnvironment);
        if (runtimeEnvironment != null) {
            normalized.put("runtimeEnvironment", runtimeEnvironment);
        }
        preserveSkillConfiguration(source, normalized);
        String documentScopeMode = normalizeText(String.valueOf(firstObject(
            source, "documentScopeMode", "document_scope_mode")));
        if (documentScopeMode != null && !"null".equalsIgnoreCase(documentScopeMode)) {
            String canonicalScopeMode = documentScopeMode.toLowerCase(Locale.ROOT);
            if (!Set.of("open", "strict").contains(canonicalScopeMode)) {
                throw new IllegalArgumentException(
                    "workflowConfig.documentScopeMode must be one of open, strict");
            }
            normalized.put("documentScopeMode", canonicalScopeMode);
        }
        Object requiredToolParameters = firstObject(source, "requiredToolParameters", "required_tool_parameters");
        if (requiredToolParameters instanceof Map<?, ?>) {
            normalized.put("requiredToolParameters", requiredToolParameters);
        }
        putText(normalized, "workflow", firstObject(source, "workflow", "workflowId", "id", "name"));
        Object mcpWorkflow = source.get("mcpWorkflow");
        if (mcpWorkflow instanceof List<?> || mcpWorkflow instanceof Map<?, ?>) {
            normalized.put("mcpWorkflow", mcpWorkflow);
        }
        Object strategy = firstObject(source, "executionStrategy", "execution_strategy");
        if (strategy instanceof Map<?, ?> strategyMap) {
            Map<String, Object> normalizedStrategy = new LinkedHashMap<>((Map<String, Object>) strategyMap);
            Object configuredMaxSteps = firstObjectFromMap(strategyMap, "maxSteps", "max_steps");
            Object configuredCostBudget = firstObjectFromMap(strategyMap, "costBudget", "cost_budget");
            Object configuredLatencyBudgetMs = firstObjectFromMap(strategyMap, "latencyBudgetMs", "latency_budget_ms");
            normalizedStrategy.remove("max_steps");
            normalizedStrategy.remove("cost_budget");
            normalizedStrategy.remove("latency_budget_ms");
            normalizedStrategy.put("maxSteps", normalizeWorkflowMaxSteps(configuredMaxSteps));
            normalizedStrategy.put("costBudget", normalizeWorkflowCostBudget(configuredCostBudget));
            normalizedStrategy.put("latencyBudgetMs", normalizeWorkflowLatencyBudgetMs(configuredLatencyBudgetMs));
            normalized.put("executionStrategy", normalizedStrategy);
        }
        Map<String, Object> configuredDependencies = new LinkedHashMap<>();
        Object dependencies = firstObject(source, "toolDependencies", "tool_dependencies");
        if (dependencies instanceof Map<?, ?> dependencyMap) {
            dependencyMap.forEach((key, value) -> {
                String toolName = normalizeText(String.valueOf(key));
                if (toolName != null) {
                    configuredDependencies.put(toolName, value);
                }
            });
        }
        Object steps = source.get("steps");
        if (steps instanceof List<?> list) {
            List<Map<String, Object>> normalizedSteps = new ArrayList<>();
            Map<String, Object> normalizedDependencies = new LinkedHashMap<>();
            int index = 1;
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> rawStep)) {
                    continue;
                }
                Map<String, Object> step = new LinkedHashMap<>((Map<String, Object>) rawStep);
                Object tool = firstObject(step, "tool", "toolName");
                String toolName = tool == null ? null : normalizeText(String.valueOf(tool));
                Object parallelSteps = firstObject(step, "parallelSteps", "parallel_steps");
                List<String> normalizedParallelSteps = stringValues(parallelSteps);
                if ((toolName == null || toolName.isBlank()) && normalizedParallelSteps.isEmpty()) {
                    continue;
                }
                if (toolName != null) {
                    step.put("tool", toolName);
                } else {
                    step.remove("tool");
                }
                if (!normalizedParallelSteps.isEmpty()) {
                    step.put("parallelSteps", normalizedParallelSteps);
                }
                List<String> dependsOn = stringValues(firstObject(step, "dependsOn", "depends_on", "dependencies", "requires", "after"));
                if (dependsOn.isEmpty() && toolName != null) {
                    Object configuredDependency = configuredDependencies.get(toolName);
                    if (configuredDependency instanceof Map<?, ?> dependencySpec) {
                        dependsOn = stringValues(firstObjectFromMap(dependencySpec, "dependsOn", "depends_on", "dependencies", "requires", "after"));
                    } else {
                        dependsOn = stringValues(configuredDependency);
                    }
                }
                String currentToolName = toolName;
                dependsOn = dependsOn.stream()
                    .filter(dependency -> currentToolName == null || !dependency.equals(currentToolName))
                    .distinct()
                    .toList();
                if (!dependsOn.isEmpty()) {
                    step.put("dependsOn", dependsOn);
                    if (toolName != null) {
                        normalizedDependencies.put(toolName, Map.of("dependsOn", dependsOn));
                    }
                } else {
                    step.remove("dependsOn");
                    step.remove("depends_on");
                    step.remove("dependencies");
                    step.remove("requires");
                    step.remove("after");
                }
                step.putIfAbsent("step", index);
                normalizedSteps.add(step);
                index++;
            }
            normalized.put("steps", normalizedSteps);
            if (!normalizedDependencies.isEmpty()) {
                normalized.put("toolDependencies", normalizedDependencies);
            }
        }
        Object parallelSteps = firstObject(source, "parallelSteps", "parallel_steps");
        List<String> normalizedParallelSteps = stringValues(parallelSteps);
        if (!normalizedParallelSteps.isEmpty()) {
            normalized.put("parallelSteps", normalizedParallelSteps);
        }
        normalized.put(RESULT_HANDLING_POLICY, normalizeResultHandlingPolicy(firstObject(
            source, RESULT_HANDLING_POLICY, "result_handling_policy")));
        return normalized;
    }

    private void preserveSkillConfiguration(Map<String, Object> source, Map<String, Object> target) {
        if (source == null || target == null) return;
        var resources=com.chatchat.common.retrieval.AgentResourcePolicy.read(source);
        if(resources.configured())target.put(com.chatchat.common.retrieval.AgentResourcePolicy.KEY,Map.of(
            "selectionStrategy",resources.selectionStrategy(),"resourcePermissions",List.of("knowledge_documents","financial_news","financial_market","internet_search").stream()
                .map(id->Map.of("resourceId",id,"enabled",resources.enabled().contains(id),"access","read")).toList()));
        if (source.get("openCodeSubagentIds") instanceof List<?> ids) {
            var children = ids.stream().filter(String.class::isInstance).map(String.class::cast)
                .filter(id -> id.matches("[a-z0-9_-]{2,64}")).distinct().limit(12).toList();
            if (!children.isEmpty()) target.put("openCodeSubagentIds", children);
        }
        boolean configured = source.containsKey("boundDomainSkillIds")
            || source.containsKey("bound_domain_skill_ids");
        if (!configured) return;
        // Retire legacy per-Agent image toggles on reads, saves and version restores.
        // Only business bindings survive; immutable history remains auditable.
        target.put("boundDomainSkillIds", com.chatchat.chat.skills.runtime.BuiltinCodingSkills.businessIds(
            stringValues(firstObject(source, "boundDomainSkillIds", "bound_domain_skill_ids"))));
    }

    private Map<String, Object> normalizeResultHandlingPolicy(Object rawPolicy) {
        Map<?, ?> configured = rawPolicy instanceof Map<?, ?> map ? map : Map.of();
        boolean overrideAllowed = booleanValue(firstObjectFromMap(
            configured, "overrideAllowed", "override_allowed"));
        if (!overrideAllowed) {
            return defaultResultHandlingPolicy();
        }
        String mode = normalizeText(String.valueOf(firstObjectFromMap(configured, "mode")));
        if (mode == null || "null".equalsIgnoreCase(mode)) {
            mode = SUMMARIZE_AVAILABLE;
        }
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("mode", mode.toUpperCase(Locale.ROOT));
        policy.put("continueOnPartialSuccess", booleanValueOrDefault(firstObjectFromMap(
            configured, "continueOnPartialSuccess", "continue_on_partial_success"), true));
        policy.put("summarizeSuccessfulResults", booleanValueOrDefault(firstObjectFromMap(
            configured, "summarizeSuccessfulResults", "summarize_successful_results"), true));
        policy.put("includeFailedResultReasons", booleanValueOrDefault(firstObjectFromMap(
            configured, "includeFailedResultReasons", "include_failed_result_reasons"), true));
        policy.put("failRunWhenAnyChildFails", booleanValue(firstObjectFromMap(
            configured, "failRunWhenAnyChildFails", "fail_run_when_any_child_fails")));
        policy.put("recordAnalysisPolicy", immutableRecordAnalysisPolicy());
        policy.put("overrideAllowed", true);
        return Map.copyOf(policy);
    }

    private Map<String, Object> defaultResultHandlingPolicy() {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("mode", SUMMARIZE_AVAILABLE);
        policy.put("continueOnPartialSuccess", true);
        policy.put("summarizeSuccessfulResults", true);
        policy.put("includeFailedResultReasons", true);
        policy.put("failRunWhenAnyChildFails", false);
        policy.put("recordAnalysisPolicy", immutableRecordAnalysisPolicy());
        policy.put("overrideAllowed", false);
        return Map.copyOf(policy);
    }

    private Map<String, Object> immutableRecordAnalysisPolicy() {
        return summaryContractService.recordAnalysisPolicy();
    }

    private boolean booleanValueOrDefault(Object value, boolean fallback) {
        return value == null ? fallback : booleanValue(value);
    }

    private boolean booleanValue(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return value != null && Boolean.parseBoolean(String.valueOf(value).trim());
    }

    private String normalizeRuntimeEnvironment(Object value) {
        String environment = value == null ? null : normalizeText(String.valueOf(value));
        if (environment == null) {
            return null;
        }
        String canonical = environment.toUpperCase(Locale.ROOT);
        if (!Set.of("DEV", "TEST", "UAT", "PROD").contains(canonical)) {
            throw new IllegalArgumentException(
                "workflowConfig.runtimeEnvironment must be one of DEV, TEST, UAT, PROD"
            );
        }
        return canonical;
    }

    private int normalizeWorkflowMaxSteps(Object value) {
        int maxSteps = 3;
        if (value instanceof Number number) {
            maxSteps = number.intValue();
        } else if (value != null) {
            try {
                maxSteps = Integer.parseInt(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                maxSteps = 3;
            }
        }
        return Math.max(1, Math.min(50, maxSteps));
    }

    private double normalizeWorkflowCostBudget(Object value) {
        double budget = 10.0d;
        if (value instanceof Number number) {
            budget = number.doubleValue();
        } else if (value != null) {
            try {
                budget = Double.parseDouble(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                budget = 10.0d;
            }
        }
        if (!Double.isFinite(budget)) {
            budget = 10.0d;
        }
        return Math.max(0.0d, Math.min(1_000_000.0d, budget));
    }

    private int normalizeWorkflowLatencyBudgetMs(Object value) {
        long budget = 1_800_000L;
        if (value instanceof Number number) {
            budget = number.longValue();
        } else if (value != null) {
            try {
                budget = Long.parseLong(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                budget = 1_800_000L;
            }
        }
        return (int) Math.max(1L, Math.min(3_600_000L, budget));
    }

    /**
     * Performs the apply prefix selection operation.
     *
     * @param candidates the candidates value
     * @param prefixes the prefixes value
     * @return the operation result
     */
    private List<String> applyPrefixSelection(List<String> candidates, List<String> prefixes) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<String> normalizedPrefixes = normalizeList(prefixes);
        if (normalizedPrefixes.isEmpty()) {
            return List.of();
        }
        List<String> selected = candidates.stream()
            .filter(name -> normalizedPrefixes.stream().anyMatch(name::startsWith))
            .sorted()
            .toList();
        return selected.isEmpty() ? candidates.stream().sorted().toList() : selected;
    }

    /**
     * Writes the list json.
     *
     * @param list the list value
     * @return the operation result
     */
    private String writeListJson(List<String> list) {
        List<String> normalized = normalizeList(list);
        if (normalized.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(normalized);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("failed to serialize skill list", e);
        }
    }

    /**
     * Writes the tool configs json.
     *
     * @param toolConfigs the tool configs value
     * @return the operation result
     */
    private String writeToolConfigsJson(List<SkillToolConfig> toolConfigs) {
        List<SkillToolConfig> normalized = normalizeToolConfigs(toolConfigs);
        if (normalized.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(normalized);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("failed to serialize tool configs", e);
        }
    }

    /**
     * Writes the routing settings json.
     *
     * @param routingSettings the routing settings value
     * @return the operation result
     */
    private String writeRoutingSettingsJson(SkillRoutingSettings routingSettings) {
        SkillRoutingSettings normalized = normalizeRoutingSettings(routingSettings);
        try {
            return objectMapper.writeValueAsString(normalized);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("failed to serialize routing settings", e);
        }
    }

    /**
     * Writes the workflow config json.
     *
     * @param workflowConfig the workflow config value
     * @return the operation result
     */
    private String writeWorkflowConfigJson(Map<String, Object> workflowConfig) {
        Map<String, Object> normalized = normalizeWorkflowConfig(workflowConfig);
        if (normalized.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(normalized);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("failed to serialize workflow config", e);
        }
    }

    private String writeDefaultDataAssetJson(SkillDefinition.DefaultDataAsset defaultDataAsset) {
        SkillDefinition.DefaultDataAsset normalized = normalizeDefaultDataAsset(defaultDataAsset);
        if (normalized == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(normalized);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("failed to serialize default data asset", e);
        }
    }

    private String writeAssetSelectionPolicyJson(SkillDefinition.AssetSelectionPolicy policy) {
        SkillDefinition.AssetSelectionPolicy normalized = normalizeAssetSelectionPolicy(policy);
        if (normalized == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(normalized);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("failed to serialize asset selection policy", e);
        }
    }

    /**
     * Reads the list json.
     *
     * @param json the json value
     * @return the operation result
     */
    private List<String> readListJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> values = objectMapper.readValue(json, new TypeReference<List<String>>() {
            });
            return normalizeList(values);
        } catch (Exception ignored) {
            String[] parts = json.split("[,\\r\\n]");
            List<String> fallback = new ArrayList<>();
            for (String part : parts) {
                String trimmed = normalizeText(part);
                if (trimmed != null && !fallback.contains(trimmed)) {
                    fallback.add(trimmed);
                }
            }
            return List.copyOf(fallback);
        }
    }

    /**
     * Reads the tool configs json.
     *
     * @param json the json value
     * @return the operation result
     */
    private List<SkillToolConfig> readToolConfigsJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<SkillToolConfig> values = objectMapper.readValue(json, new TypeReference<List<SkillToolConfig>>() {
            });
            return normalizeToolConfigs(values);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    /**
     * Reads the routing settings json.
     *
     * @param json the json value
     * @return the operation result
     */
    private SkillRoutingSettings readRoutingSettingsJson(String json) {
        if (json == null || json.isBlank()) {
            return defaultRoutingSettings();
        }
        try {
            return normalizeRoutingSettings(objectMapper.readValue(json, SkillRoutingSettings.class));
        } catch (Exception ignored) {
            return defaultRoutingSettings();
        }
    }

    /**
     * Reads the workflow config json.
     *
     * @param json the json value
     * @return the operation result
     */
    private Map<String, Object> readWorkflowConfigJson(String json) {
        if (json == null || json.isBlank()) {
            return normalizeWorkflowConfig(Map.of());
        }
        try {
            Map<String, Object> values = objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
            return normalizeWorkflowConfig(values);
        } catch (Exception ignored) {
            return normalizeWorkflowConfig(Map.of());
        }
    }

    private Map<String, Object> readRawWorkflowConfigJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private String writeRawWorkflowConfigJson(Map<String, Object> workflowConfig) {
        try {
            return objectMapper.writeValueAsString(workflowConfig == null ? Map.of() : workflowConfig);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("failed to persist Agent result handling policy", ex);
        }
    }

    private SkillDefinition.DefaultDataAsset readDefaultDataAssetJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return normalizeDefaultDataAsset(objectMapper.readValue(json, SkillDefinition.DefaultDataAsset.class));
        } catch (Exception ignored) {
            return null;
        }
    }

    private SkillDefinition.AssetSelectionPolicy readAssetSelectionPolicyJson(String json) {
        if (json == null || json.isBlank()) {
            return defaultAssetSelectionPolicy();
        }
        try {
            return normalizeAssetSelectionPolicy(objectMapper.readValue(json, SkillDefinition.AssetSelectionPolicy.class));
        } catch (Exception ignored) {
            return defaultAssetSelectionPolicy();
        }
    }

    private SkillDefinition.DefaultDataAsset normalizeDefaultDataAsset(SkillDefinition.DefaultDataAsset asset) {
        if (asset == null) {
            return null;
        }
        String assetId = normalizeText(asset.assetId());
        String assetName = normalizeText(asset.assetName());
        if (assetId == null && assetName == null) {
            return null;
        }
        return new SkillDefinition.DefaultDataAsset(
            assetId,
            assetName,
            "DATABASE",
            normalizeText(asset.warehouseId()),
            asset.enabled() == null ? Boolean.TRUE : asset.enabled()
        );
    }

    private SkillDefinition.AssetSelectionPolicy normalizeAssetSelectionPolicy(SkillDefinition.AssetSelectionPolicy policy) {
        return defaultAssetSelectionPolicy();
    }

    private SkillDefinition.AssetSelectionPolicy defaultAssetSelectionPolicy() {
        return new SkillDefinition.AssetSelectionPolicy(
            "BOUND_ASSET_ONLY",
            1.0D,
            false,
            false
        );
    }

    /**
     * Performs the first object operation.
     *
     * @param values the values value
     * @param keys the keys value
     * @return the operation result
     */
    private Object firstObject(Map<String, Object> values, String... keys) {
        if (values == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            if (values.containsKey(key) && values.get(key) != null) {
                return values.get(key);
            }
        }
        return null;
    }

    /**
     * Performs the first object from map operation.
     *
     * @param values the values value
     * @param keys the keys value
     * @return the operation result
     */
    private Object firstObjectFromMap(Map<?, ?> values, String... keys) {
        if (values == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            if (values.containsKey(key) && values.get(key) != null) {
                return values.get(key);
            }
        }
        return null;
    }

    /**
     * Performs the string values operation.
     *
     * @param value the value value
     * @return the operation result
     */
    private List<String> stringValues(Object value) {
        if (value == null) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                String text = normalizeText(item == null ? null : String.valueOf(item));
                if (text != null && !values.contains(text)) {
                    values.add(text);
                }
            }
            return List.copyOf(values);
        }
        String text = normalizeText(String.valueOf(value));
        if (text == null) {
            return List.of();
        }
        for (String item : text.split("[,;\\r\\n]")) {
            String normalized = normalizeText(item);
            if (normalized != null && !values.contains(normalized)) {
                values.add(normalized);
            }
        }
        return List.copyOf(values);
    }

    /**
     * Stores the text.
     *
     * @param target the target value
     * @param key the key value
     * @param value the value value
     */
    private void putText(Map<String, Object> target, String key, Object value) {
        String text = value == null ? null : String.valueOf(value).trim();
        if (text != null && !text.isBlank()) {
            target.put(key, text);
        }
    }

    public record SkillVersionSnapshot(
        String id,
        String skillId,
        String action,
        String label,
        String description,
        List<String> usageScenarios,
        List<String> skillTags,
        String defaultMode,
        String modelName,
        String systemPrompt,
        String firstUseGreeting,
        List<String> preferredToolPrefixes,
        List<String> boundMcpServiceIds,
        List<String> boundMcpToolNames,
        List<String> boundDocumentIds,
        List<String> boundDocumentTags,
        List<SkillToolConfig> toolConfigs,
        SkillRoutingSettings routingSettings,
        Map<String, Object> workflowConfig,
        SkillDefinition.DefaultDataAsset defaultDataAsset,
        SkillDefinition.AssetSelectionPolicy assetSelectionPolicy,
        List<String> quickQuestions,
        String marketStatus,
        Boolean defaultAgent,
        Long createdAt
    ) {
    }
}
