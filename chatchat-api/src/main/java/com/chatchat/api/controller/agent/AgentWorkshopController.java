package com.chatchat.api.controller.agent;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.mcp.catalog.McpToolCatalogQueryPort;
import com.chatchat.knowledgebase.search.document.api.library.LibraryDocumentItem;
import com.chatchat.knowledgebase.search.security.SearchPermissionContext;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.skills.model.SkillRoutingSettings;
import com.chatchat.chat.skills.model.SkillToolConfig;
import com.chatchat.chat.skills.release.AgentReleaseService;
import com.chatchat.common.constants.AppConstants;
import com.chatchat.common.response.ApiResponse;
import com.chatchat.common.config.ModelResourceRegistry;
import com.chatchat.common.retrieval.ResourceAuthorizationPort;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.api.license.AgentPublicationLicenseService;
import com.chatchat.chat.skills.domain.catalog.DomainSkillEntity;
import com.chatchat.chat.skills.domain.application.DomainSkillService;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.chatchat.enterprise.service.SkillResourceScopeSynchronizationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Business-facing Agent workshop APIs backed by the persistent skill catalog.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping(AppConstants.API_V1 + "/agents/workshop")
@Tag(name = "Agent Workshop", description = "Manage reusable business agents")
public class AgentWorkshopController {

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.chatchat.enterprise.repository.audit.SysAuditLogRepository resourceAudit;

    @GetMapping("/resource-options")
    public ApiResponse<List<Map<String,Object>>> resourceOptions(HttpServletRequest request) {
        var allowed=assignableResourceIds(request);var result=new ArrayList<Map<String,Object>>();
        for(String id:List.of("knowledge_documents","financial_news","financial_market","internet_search"))if(allowed.contains(id))
            result.add(Map.of("id",id,"label",switch(id){case "knowledge_documents"->"企业知识文档";case "financial_news"->"新闻资讯";case "internet_search"->"互联网搜索与网页读取";default->"金融市场数据";},"access","read"));
        return ApiResponse.success(result);
    }

    private Set<String> assignableResourceIds(HttpServletRequest request) {
        if(currentUserId(request)==null)return Set.of();
        var result=new java.util.HashSet<>(resourceAuthorization.explicitlyAllowedIds(
            com.chatchat.common.retrieval.AgentResourcePolicy.GRANT_TYPE,tenantId(request),currentUserId(request),Set.of(),
            Set.of("financial_news","financial_market","internet_search")));
        if(!documentLibrary.list(documentPermissionContext(request)).isEmpty())result.add("knowledge_documents");
        return result;
    }

    private void auditResourcePolicy(SkillDefinition saved,HttpServletRequest request) {
        if(resourceAudit==null)return;
        var log=new com.chatchat.enterprise.entity.audit.SysAuditLog();
        log.setTenantId(tenantId(request));log.setActorId(currentUserId(request));log.setModuleName("AGENT_RESOURCES");
        log.setActionName("SAVE_RESOURCE_POLICY");log.setResourceType("AGENT_SKILL");log.setResourceId(saved.id());
        log.setDetail(String.valueOf(saved.workflowConfig().get(com.chatchat.common.retrieval.AgentResourcePolicy.KEY)));
        log.setResult("SUCCESS");resourceAudit.save(log);
    }

    private final SkillCatalogService skillCatalogService;
    private final ToolRegistry toolRegistry;
    private final McpToolCatalogQueryPort mcpCatalog;
    private final ModelResourceRegistry modelResources;
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.api.runtime.coding.analysis.CodingReasoningPolicy codingReasoning;
    private final DocumentLibraryReadPort documentLibrary;
    private final EnterpriseAdminService enterpriseAdminService;
    private final AgentPublicationLicenseService agentPublicationLicenseService;
    private final AgentReleaseService agentReleaseService;
    private final DomainSkillService domainSkillService;
    private final ResourceAuthorizationPort resourceAuthorization;
    private final SkillResourceScopeSynchronizationService skillResourceScopes;
    private final com.chatchat.api.service.PublishedMcpToolCatalog publishedTools;

    /** Caller discovery must not depend on management catalogs or unrelated document/MCP availability. */
    public Map<String, Object> authorizedCatalog(HttpServletRequest request) {
        var visibility = agentVisibility(request);
        var agents = skillCatalogService.list().stream()
            .filter(skill -> "published".equalsIgnoreCase(skill.marketStatus()) && visibility.canView(skill.id(), skill.marketStatus()))
            .map(skill -> toAgentCard(skill, List.of(), Map.of())).toList();
        return Map.of("agents", agents, "models", modelOptions());
    }

    public ApiResponse<AgentCard> authorizedAgent(String agentId, HttpServletRequest request) {
        if (!skillCatalogService.isPublished(agentId)) return ApiResponse.notFound("Agent unavailable or unauthorized");
        var agent = skillCatalogService.resolve(agentId);
        if (!agentId.equalsIgnoreCase(agent.id()) || !canCurrentUserViewAgent(request, agent.id(), agent.marketStatus()))
            return ApiResponse.notFound("Agent unavailable or unauthorized");
        return ApiResponse.success(toAgentCard(agent, List.of(), Map.of()));
    }

    public Map<String,Object> authorizedWorkflows(HttpServletRequest request,String keyword,int page,int size) {
        var visibility=agentVisibility(request);
        var workflows=new ArrayList<Map<String,Object>>();
        var toolNames=new com.chatchat.agents.orchestration.tool.AgentToolNameResolver();
        var topology=new com.chatchat.agents.orchestration.workflow.MandatoryWorkflowTopology(toolNames,
            new com.chatchat.agents.orchestration.workflow.AgentWorkflowToolResolver(toolNames));
        String query=keyword.toLowerCase(java.util.Locale.ROOT);
        for(var agent:skillCatalogService.list()){
            if(!"published".equalsIgnoreCase(agent.marketStatus())||!visibility.canView(agent.id(),agent.marketStatus())
                    ||!(agent.id()+" "+agent.label()).toLowerCase(java.util.Locale.ROOT).contains(query))continue;
            var release=agentReleaseService.publishedRelease(agent.id()).orElse(null);
            if(release==null)continue;
            var workflow=release.skill().workflowConfig();
            if(workflow==null||Boolean.FALSE.equals(workflow.get("enabled")))continue;
            Object configured=workflow.getOrDefault("mcpWorkflow",workflow);
            Object entries=configured instanceof Map<?,?> map?map.get("steps"):configured;
            if(!(entries instanceof List<?> steps)||steps.isEmpty())continue;
            var descriptors=new ArrayList<Map<String,Object>>();
            for(var item:steps){
                if(!(item instanceof Map<?,?> step))continue;
                Object tool=step.get("tool");
                if(tool==null)tool=step.get("toolName");
                if(!(tool instanceof String name)||name.isBlank())continue;
                var dependencies=topology.configuredDependencies(configured,name);
                descriptors.add(Map.of("tool",name,"required",!Boolean.FALSE.equals(step.get("required")),"dependsOnTools",dependencies));
            }
            if(descriptors.size()!=steps.size())continue;
            workflows.add(Map.of("workflowId",release.releaseId(),"agentId",agent.id(),
                "name",agent.label(),"steps",List.copyOf(descriptors)));
        }
        int bounded=Math.max(1,Math.min(size,100));
        return Map.of("workflows",workflows.stream().skip((long)Math.max(0,page)*bounded).limit(bounded).toList(),
            "total",workflows.size(),"page",Math.max(0,page),"pageSize",bounded);
    }

    @GetMapping("/{agentId}/releases")
    @Operation(summary = "List immutable Agent releases and quality-gate reports")
    public ApiResponse<List<AgentReleaseService.AgentReleaseView>> releases(
        @PathVariable("agentId") String agentId) {
        return ApiResponse.success(agentReleaseService.list(agentId));
    }

    /**
     * Returns the workshop.
     *
     * @param keyword the keyword value
     * @param category the category value
     * @param status the status value
     * @param model the model value
     * @param page the page value
     * @param pageSize the page size value
     * @return the workshop
     */
    @GetMapping
    @Operation(summary = "Get Agent workshop overview")
    public ApiResponse<WorkshopPayload> getWorkshop(@RequestParam(value = "keyword", required = false) String keyword,
                                                    @RequestParam(value = "category", required = false) String category,
                                                    @RequestParam(value = "status", required = false) String status,
                                                    @RequestParam(value = "model", required = false) String model,
                                                    @RequestParam(value = "page", required = false) Integer page,
                                                    @RequestParam(value = "pageSize", required = false) Integer pageSize,
                                                    HttpServletRequest request) {
        List<String> availableTools = availableTools();
        List<McpToolCatalogQueryPort.RegisteredTool> registeredMcpTools = publishedTools.registeredTools(request);
        Map<String, List<String>> mcpToolsByServiceId = mcpToolsByServiceId(registeredMcpTools);
        AgentVisibility visibility = agentVisibility(request);
        List<AgentCard> allAgents = skillCatalogService.list().stream()
            .filter(skill -> visibility.canView(skill.id(), skill.marketStatus()))
            .map(skill -> toAgentCard(skill, availableTools, mcpToolsByServiceId))
            .toList();
        List<AgentCard> filteredAgents = allAgents.stream()
            .filter(agent -> matchesAgentFilters(agent, keyword, category, status, model))
            .toList();
        PageInfo pageInfo = null;
        List<AgentCard> agents = filteredAgents;
        if (page != null || pageSize != null) {
            int normalizedPage = normalizePage(page);
            int normalizedPageSize = normalizePageSize(pageSize, 5, 100);
            agents = filteredAgents.stream()
                .skip(pageOffset(normalizedPage, normalizedPageSize))
                .limit(normalizedPageSize)
                .toList();
            pageInfo = new PageInfo(
                filteredAgents.size(),
                normalizedPage,
                normalizedPageSize,
                totalPages(filteredAgents.size(), normalizedPageSize)
            );
        }
        WorkshopSummary summary = new WorkshopSummary(
            allAgents.size(),
            (int) allAgents.stream().filter(AgentCard::builtin).count(),
            (int) allAgents.stream().filter(agent -> !agent.builtin()).count(),
            (int) allAgents.stream().filter(agent -> "published".equalsIgnoreCase(agent.marketStatus())).count(),
            (int) allAgents.stream().filter(agent -> !"published".equalsIgnoreCase(agent.marketStatus())).count(),
            availableTools.size(),
            registeredMcpTools.size()
        );
        return ApiResponse.success(new WorkshopPayload(
            summary,
            agents,
            availableTools,
            registeredMcpTools,
            modelOptions(),
            modelResources.defaultChatModel(),
            documentLibrary.list(documentPermissionContext(request)),
            authorizedDomainSkills(request),
            pageInfo,
            agentCategories(allAgents)
        ));
    }

    /**
     * Returns the agent.
     *
     * @param agentId the agent id value
     * @return the agent
     */
    @GetMapping("/{agentId}")
    @Operation(summary = "Get one Agent workshop configuration")
    public ApiResponse<AgentCard> getAgent(@PathVariable("agentId") String agentId,
                                           HttpServletRequest request) {
        SkillDefinition skill = skillCatalogService.resolve(agentId);
        if (!canCurrentUserViewAgent(request, skill.id(), skill.marketStatus())) {
            return ApiResponse.badRequest("Current role is not allowed to use this Agent");
        }
        return ApiResponse.success(toAgentCard(skill, availableTools(), mcpToolsByServiceId()));
    }

    /**
     * Creates the agent.
     *
     * @param request the request value
     * @return the created agent
     */
    @PostMapping
    @Transactional
    @Operation(summary = "Create one workshop Agent")
    public ApiResponse<AgentCard> createAgent(@RequestBody AgentUpsertRequest request,
                                               HttpServletRequest servletRequest) {
        governRuntimeConfiguration(request, servletRequest, null);
        validatePublishedToolBindings(request, servletRequest, null);
        validateResourceBindings(request, servletRequest);
        SkillDefinition saved = skillCatalogService.upsert(toSkillDefinition(request, null));
        synchronizeKnowledgeBindings(saved, servletRequest);
        auditResourcePolicy(saved,servletRequest);
        return ApiResponse.success(toAgentCard(saved, availableTools(), mcpToolsByServiceId()), "Agent created");
    }

    /**
     * Updates the agent.
     *
     * @param agentId the agent id value
     * @param request the request value
     * @return the updated agent
     */
    @PutMapping("/{agentId}")
    @Transactional
    @Operation(summary = "Update one workshop Agent")
    public ApiResponse<AgentCard> updateAgent(@PathVariable("agentId") String agentId,
                                              @RequestBody AgentUpsertRequest request,
                                              HttpServletRequest servletRequest) {
        governRuntimeConfiguration(request, servletRequest, agentId);
        validatePublishedToolBindings(request, servletRequest, agentId);
        removeDeletedSkillBindings(request, agentId);
        validateResourceBindings(request, servletRequest);
        SkillDefinition saved = skillCatalogService.upsert(toSkillDefinition(request, agentId));
        synchronizeKnowledgeBindings(saved, servletRequest);
        auditResourcePolicy(saved,servletRequest);
        return ApiResponse.success(toAgentCard(saved, availableTools(), mcpToolsByServiceId()), "Agent updated");
    }

    private void synchronizeKnowledgeBindings(SkillDefinition skill, HttpServletRequest request) {
        skillResourceScopes.synchronize(tenantId(request), skill.id(),
            skill.boundDocumentIds() == null ? List.of() : skill.boundDocumentIds(),
            skill.boundDocumentTags() == null ? List.of() : skill.boundDocumentTags());
    }

    /**
     * Deletes the agent.
     *
     * @param agentId the agent id value
     * @return the operation result
     */
    @DeleteMapping("/{agentId}")
    @Operation(summary = "Delete one custom workshop Agent")
    public ApiResponse<Void> deleteAgent(@PathVariable("agentId") String agentId) {
        boolean deleted = skillCatalogService.delete(agentId);
        return ApiResponse.success(null, deleted ? "Agent deleted" : "Agent not found");
    }

    /**
     * Publishes the agent.
     *
     * @param agentId the agent id value
     * @return the operation result
     */
    @PostMapping("/{agentId}/publish")
    @Operation(summary = "Publish one Agent to capability market")
    public ApiResponse<AgentCard> publishAgent(@PathVariable("agentId") String agentId) {
        SkillDefinition saved = agentPublicationLicenseService.publish(agentId);
        return ApiResponse.success(toAgentCard(saved, availableTools(), mcpToolsByServiceId()), "Agent published");
    }

    /**
     * Performs the recall agent operation.
     *
     * @param agentId the agent id value
     * @return the operation result
     */
    @PostMapping("/{agentId}/recall")
    @Operation(summary = "Recall one Agent from capability market")
    public ApiResponse<AgentCard> recallAgent(@PathVariable("agentId") String agentId) {
        SkillDefinition saved = skillCatalogService.recallFromMarket(agentId);
        return ApiResponse.success(toAgentCard(saved, availableTools(), mcpToolsByServiceId()), "Agent recalled");
    }

    /**
     * Sets the default Agent capability.
     *
     * @param agentId the agent id value
     * @return the operation result
     */
    @PostMapping("/{agentId}/default")
    @Operation(summary = "Set one Agent as default capability")
    public ApiResponse<AgentCard> setDefaultAgent(@PathVariable("agentId") String agentId) {
        SkillDefinition saved = skillCatalogService.setDefaultAgent(agentId);
        return ApiResponse.success(toAgentCard(saved, availableTools(), mcpToolsByServiceId()), "Default Agent updated");
    }

    /**
     * Converts the value to agent card.
     *
     * @param skill the skill value
     * @param availableTools the available tools value
     * @param mcpToolsByServiceId the mcp tools by service id value
     * @return the converted agent card
     */
    private AgentCard toAgentCard(SkillDefinition skill,
                                  List<String> availableTools,
                                  Map<String, List<String>> mcpToolsByServiceId) {
        List<String> resolvedTools = skillCatalogService.resolveTools(skill, availableTools, mcpToolsByServiceId);
        LinkedHashSet<String> explicitlyBoundTools = new LinkedHashSet<>();
        if (skill.boundMcpToolNames() != null) {
            explicitlyBoundTools.addAll(skill.boundMcpToolNames());
        }
        if (skill.toolConfigs() != null) {
            skill.toolConfigs().stream()
                .filter(config -> config != null && config.toolName() != null && Boolean.TRUE.equals(config.enabled()))
                .map(SkillToolConfig::toolName)
                .forEach(explicitlyBoundTools::add);
        }

        String status = resolveStatus(skill, resolvedTools, explicitlyBoundTools);
        List<String> boundDomainSkillIds = domainSkillIds(skill.workflowConfig());
        LinkedHashSet<String> boundKnowledgeResources = new LinkedHashSet<>();
        if (skill.boundDocumentIds() != null) boundKnowledgeResources.addAll(skill.boundDocumentIds());
        boundKnowledgeResources.addAll(boundDomainSkillIds);
        boundKnowledgeResources.removeIf(value -> value == null || value.isBlank());
        return new AgentCard(
            skill.id(),
            shortName(skill.label(), skill.id()),
            skill.label(),
            skill.description(),
            status,
            skill.defaultMode(),
            skill.modelName(),
            skill.usageScenarios(),
            skill.skillTags(),
            skill.systemPrompt(),
            skill.firstUseGreeting(),
            skill.preferredToolPrefixes(),
            skill.boundMcpServiceIds(),
            List.copyOf(explicitlyBoundTools),
            skill.boundDocumentIds(),
            boundDomainSkillIds,
            skill.boundDocumentTags(),
            skill.toolConfigs(),
            skill.routingSettings(),
            skill.workflowConfig(),
            skill.defaultDataAsset(),
            skill.assetSelectionPolicy(),
            skill.quickQuestions(),
            skill.marketStatus(),
            marketStatusLabel(skill.marketStatus()),
            Boolean.TRUE.equals(skill.defaultAgent()),
            resolvedTools,
            resolvedTools.size(),
            skill.boundMcpServiceIds() == null ? 0 : skill.boundMcpServiceIds().size(),
            boundKnowledgeResources.size(),
            skillCatalogService.isBuiltinSkill(skill.id()),
            skillCatalogService.editableFields(skill.id())
        );
    }

    /**
     * Resolves the status.
     *
     * @param skill the skill value
     * @param resolvedTools the resolved tools value
     * @param explicitlyBoundTools the explicitly bound tools value
     * @return the resolved status
     */
    private String resolveStatus(SkillDefinition skill, List<String> resolvedTools, LinkedHashSet<String> explicitlyBoundTools) {
        if ("role_chat".equalsIgnoreCase(skill.defaultMode()) || "llm_chat".equalsIgnoreCase(skill.defaultMode())) {
            return "角色问答";
        }
        if (!"agent_chat".equalsIgnoreCase(skill.defaultMode())) {
            return "提示词助手";
        }
        if (!explicitlyBoundTools.isEmpty()) {
            return "已绑定工具";
        }
        if (resolvedTools == null || resolvedTools.isEmpty()) {
            return "待接入工具";
        }
        return "自动匹配工具";
    }

    /**
     * Returns whether matches agent filters.
     *
     * @param agent the agent value
     * @param keyword the keyword value
     * @param category the category value
     * @param status the status value
     * @param model the model value
     * @return whether the condition is satisfied
     */
    private boolean matchesAgentFilters(AgentCard agent, String keyword, String category, String status, String model) {
        String normalizedKeyword = normalizeKeyword(keyword);
        String normalizedCategory = normalizeKeyword(category);
        String normalizedStatus = normalizeKeyword(status);
        String normalizedModel = normalizeKeyword(model);
        boolean keywordMatched = normalizedKeyword.isEmpty() || agentSearchText(agent).contains(normalizedKeyword);
        boolean categoryMatched = normalizedCategory.isEmpty()
            || listContainsIgnoreCase(agent.skillTags(), normalizedCategory);
        boolean statusMatched = normalizedStatus.isEmpty()
            || ("published".equals(normalizedStatus) && "published".equalsIgnoreCase(agent.marketStatus()))
            || ("unpublished".equals(normalizedStatus) && !"published".equalsIgnoreCase(agent.marketStatus()))
            || ("builtin".equals(normalizedStatus) && agent.builtin())
            || ("default".equals(normalizedStatus) && agent.defaultAgent())
            || ("custom".equals(normalizedStatus) && !agent.builtin());
        boolean modelMatched = normalizedModel.isEmpty() || containsIgnoreCase(agent.modelName(), normalizedModel);
        return keywordMatched && categoryMatched && statusMatched && modelMatched;
    }

    /**
     * Performs the agent search text operation.
     *
     * @param agent the agent value
     * @return the operation result
     */
    private String agentSearchText(AgentCard agent) {
        List<String> fields = new ArrayList<>();
        fields.add(agent.id());
        fields.add(agent.name());
        fields.add(agent.description());
        fields.add(agent.status());
        fields.add(agent.marketStatus());
        fields.add(agent.marketStatusLabel());
        fields.add(agent.defaultMode());
        fields.add(agent.modelName());
        appendAll(fields, agent.usageScenarios());
        appendAll(fields, agent.skillTags());
        appendAll(fields, agent.quickQuestions());
        appendAll(fields, agent.preferredToolPrefixes());
        appendAll(fields, agent.boundMcpServiceIds());
        appendAll(fields, agent.boundMcpToolNames());
        appendAll(fields, agent.boundDocumentIds());
        appendAll(fields, agent.boundDocumentTags());
        appendAll(fields, agent.resolvedToolNames());
        return fields.stream()
            .filter(value -> value != null && !value.isBlank())
            .map(value -> value.toLowerCase(java.util.Locale.ROOT))
            .reduce("", (left, right) -> left + " " + right);
    }

    /**
     * Appends the all.
     *
     * @param target the target value
     * @param values the values value
     */
    private void appendAll(List<String> target, List<String> values) {
        if (values != null) {
            target.addAll(values);
        }
    }

    /**
     * Returns whether list contains ignore case.
     *
     * @param values the values value
     * @param keyword the keyword value
     * @return whether the condition is satisfied
     */
    private boolean listContainsIgnoreCase(List<String> values, String keyword) {
        return values != null && values.stream().anyMatch(value -> containsIgnoreCase(value, keyword));
    }

    /**
     * Returns whether contains ignore case.
     *
     * @param value the value value
     * @param keyword the keyword value
     * @return whether the condition is satisfied
     */
    private boolean containsIgnoreCase(String value, String keyword) {
        return value != null && value.toLowerCase(java.util.Locale.ROOT).contains(keyword);
    }

    /**
     * Normalizes the keyword.
     *
     * @param value the value value
     * @return the operation result
     */
    private String normalizeKeyword(String value) {
        return value == null || value.isBlank() || "all".equalsIgnoreCase(value.trim())
            ? ""
            : value.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Normalizes the page.
     *
     * @param page the page value
     * @return the operation result
     */
    private int normalizePage(Integer page) {
        return page == null || page <= 0 ? 1 : page;
    }

    /**
     * Normalizes the page size.
     *
     * @param pageSize the page size value
     * @param defaultSize the default size value
     * @param maxSize the max size value
     * @return the operation result
     */
    private int normalizePageSize(Integer pageSize, int defaultSize, int maxSize) {
        int value = pageSize == null || pageSize <= 0 ? defaultSize : pageSize;
        return Math.min(value, maxSize);
    }

    /**
     * Performs the page offset operation.
     *
     * @param page the page value
     * @param pageSize the page size value
     * @return the operation result
     */
    private long pageOffset(int page, int pageSize) {
        return (long) Math.max(0, page - 1) * Math.max(1, pageSize);
    }

    /**
     * Converts the value to tal pages.
     *
     * @param total the total value
     * @param pageSize the page size value
     * @return the converted tal pages
     */
    private int totalPages(int total, int pageSize) {
        return Math.max(1, (int) Math.ceil((double) Math.max(0, total) / Math.max(1, pageSize)));
    }

    /**
     * Performs the agent categories operation.
     *
     * @param agents the agents value
     * @return the operation result
     */
    private List<String> agentCategories(List<AgentCard> agents) {
        return agents.stream()
            .flatMap(agent -> agent.skillTags() == null ? java.util.stream.Stream.empty() : agent.skillTags().stream())
            .filter(tag -> tag != null && !tag.isBlank())
            .distinct()
            .sorted(String::compareToIgnoreCase)
            .toList();
    }

    /**
     * Performs the available tools operation.
     *
     * @return the operation result
     */
    private List<String> availableTools() {
        return toolRegistry.getAllToolNames().stream()
            .filter(name -> name != null && !name.isBlank())
            .filter(name -> com.chatchat.common.tool.TemplateToolNames.remote(name) == null)
            .filter(this::isUserVisibleAgentTool)
            .distinct()
            .sorted(Comparator.naturalOrder())
            .toList();
    }

    private boolean canCurrentUserViewAgent(HttpServletRequest request, String agentId, String marketStatus) {
        if (request != null && request.getAttribute(com.chatchat.api.enterprise.OpenPageService.REQUEST_SCOPE)
            instanceof com.chatchat.api.enterprise.OpenPageService.Access scope) {
            return "published".equalsIgnoreCase(marketStatus)
                && com.chatchat.api.enterprise.OpenPageService.allowsAgent(enterpriseAdminService, scope, agentId);
        }
        String currentUserId = currentUserId(request);
        if (currentUserId == null) {
            return true;
        }
        if (enterpriseAdminService.hasAllAgentAccess(currentUserId)) {
            return true;
        }
        if (!"published".equalsIgnoreCase(marketStatus)) {
            return false;
        }
        return enterpriseAdminService.canAccessAgent(currentUserId, agentId);
    }

    private AgentVisibility agentVisibility(HttpServletRequest request) {
        if (request != null && request.getAttribute(com.chatchat.api.enterprise.OpenPageService.REQUEST_SCOPE)
            instanceof com.chatchat.api.enterprise.OpenPageService.Access scope) {
            return AgentVisibility.restricted(skillCatalogService.list().stream()
                .map(SkillDefinition::id)
                .filter(id -> com.chatchat.api.enterprise.OpenPageService.allowsAgent(enterpriseAdminService, scope, id))
                .collect(java.util.stream.Collectors.toSet()));
        }
        String currentUserId = currentUserId(request);
        EnterpriseAdminService.UserView currentUser = currentUserView(request);
        if (currentUserId == null
            || (currentUser != null && enterpriseAdminService.hasAllAgentAccess(currentUser))
            || (currentUser == null && enterpriseAdminService.hasAllAgentAccess(currentUserId))) {
            return AgentVisibility.allAccess();
        }
        var accessible = enterpriseAdminService.accessibleAgentIds(currentUserId);
        return AgentVisibility.restricted(skillCatalogService.list().stream()
            .filter(skill -> accessible.contains(skill.id()) || enterpriseAdminService.canAccessAgent(currentUserId, skill.id()))
            .map(SkillDefinition::id).collect(java.util.stream.Collectors.toSet()));
    }

    private String currentUserId(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Object value = request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_ID);
        return value == null ? null : String.valueOf(value);
    }

    private SearchPermissionContext documentPermissionContext(HttpServletRequest request) {
        String userId = currentUserId(request);
        String tenantId = requestAttribute(request, ApiAuthenticationFilter.CURRENT_TENANT_ID);
        if (userId == null) {
            return SearchPermissionContext.of(tenantId, null, List.of());
        }
        EnterpriseAdminService.UserView user = currentUserView(request);
        if (user == null) {
            user = enterpriseAdminService.getUserView(userId);
        }
        return SearchPermissionContext.of(
            tenantId == null ? user.tenantId() : tenantId,
            userId,
            enterpriseAdminService.authorizationRoleKeys(userId)
        );
    }

    private List<DomainSkillOption> authorizedDomainSkills(HttpServletRequest request) {
        String tenantId = tenantId(request);
        List<DomainSkillEntity> published = domainSkillService.publishedOptions(tenantId);
        String userId = currentUserId(request);
        if (userId == null || published.isEmpty()) {
            return published.stream().map(DomainSkillOption::from).toList();
        }
        Set<String> candidateIds = published.stream()
            .map(DomainSkillEntity::getId)
            .filter(id -> id != null && !id.isBlank())
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<String> allowedIds = resourceAuthorization.allowedIds(
            ResourceAuthorizationPort.SKILL,
            tenantId,
            userId,
            Set.copyOf(enterpriseAdminService.authorizationRoleKeys(userId)),
            candidateIds
        );
        return published.stream()
            .filter(skill -> allowedIds.contains(skill.getId()))
            .map(DomainSkillOption::from)
            .toList();
    }

    private void validatePublishedToolBindings(AgentUpsertRequest input, HttpServletRequest request, String agentId) {
        if (input == null || request == null || currentUserId(request) == null) return;
        SkillDefinition existing = agentId == null ? null : skillCatalogService.resolve(agentId);
        if (existing != null && !agentId.equals(existing.id())) throw new SecurityException("Unknown Agent");
        Set<String> previous = new java.util.LinkedHashSet<>();
        if (existing != null) {
            if (existing.boundMcpToolNames() != null) previous.addAll(existing.boundMcpToolNames());
            if (existing.toolConfigs() != null) existing.toolConfigs().stream().filter(c -> !Boolean.FALSE.equals(c.enabled())).forEach(c -> previous.add(c.toolName()));
            addWorkflowToolNames(previous, existing.workflowConfig());
        }
        Set<String> requested = new java.util.LinkedHashSet<>();
        if (input.getBoundMcpToolNames() != null) requested.addAll(input.getBoundMcpToolNames());
        if (input.getToolConfigs() != null) input.getToolConfigs().stream().filter(c -> !Boolean.FALSE.equals(c.enabled())).forEach(c -> requested.add(c.toolName()));
        addWorkflowToolNames(requested, input.getWorkflowConfig());
        requested.removeAll(previous); // Preserve existing configurations; new selections must come from the published directory.
        Set<String> allowed = publishedTools.registeredTools(request).stream().map(McpToolCatalogQueryPort.RegisteredTool::localToolName).collect(java.util.stream.Collectors.toSet());
        if (!allowed.containsAll(requested)) throw new SecurityException("只能选择已发布且有权使用的工具，请刷新工具列表");
        if (input.getBoundMcpServiceIds() != null && !input.getBoundMcpServiceIds().isEmpty()
            && (existing == null || existing.boundMcpServiceIds() == null || !existing.boundMcpServiceIds().containsAll(input.getBoundMcpServiceIds())))
            throw new SecurityException("请选择具体的已发布工具，不能按服务批量绑定");
        if (input.getPreferredToolPrefixes() != null && !input.getPreferredToolPrefixes().isEmpty()
            && (existing == null || existing.preferredToolPrefixes() == null || !existing.preferredToolPrefixes().containsAll(input.getPreferredToolPrefixes())))
            throw new SecurityException("请选择具体的已发布工具，不能按名称前缀批量绑定");
    }
    private void addWorkflowToolNames(Set<String> names, Map<String, Object> workflow) {
        if (workflow == null || !(workflow.get("steps") instanceof Iterable<?> steps)) return;
        for (Object item : steps) if (item instanceof Map<?, ?> step) {
            for (String key : List.of("tool", "toolName")) {
                Object value = step.get(key);
                if (value != null && !value.toString().isBlank()) names.add(value.toString());
            }
        }
    }
    private void validateResourceBindings(AgentUpsertRequest input, HttpServletRequest request) {
        var resourcePolicy=com.chatchat.common.retrieval.AgentResourcePolicy.read(input==null?null:input.getWorkflowConfig());
        if (input == null || request == null || currentUserId(request) == null) {
            return;
        }
        if(resourcePolicy.configured()&&!assignableResourceIds(request).containsAll(resourcePolicy.enabled()))
            throw new SecurityException("Agent data resources exceed the current user's permissions");
        Set<String> allowedDocuments = documentLibrary.list(documentPermissionContext(request)).stream()
            .map(LibraryDocumentItem::docId)
            .filter(id -> id != null && !id.isBlank())
            .collect(java.util.stream.Collectors.toSet());
        Set<String> requestedTemplateTools = new java.util.LinkedHashSet<>();
        if (input.getBoundMcpToolNames() != null) requestedTemplateTools.addAll(input.getBoundMcpToolNames());
        if (input.getToolConfigs() != null) input.getToolConfigs().stream().filter(config -> !Boolean.FALSE.equals(config.enabled()))
            .forEach(config -> requestedTemplateTools.add(config.toolName()));
        Set<String> templateIds = requestedTemplateTools.stream().map(com.chatchat.common.tool.TemplateToolNames::remote)
            .filter(java.util.Objects::nonNull).map(com.chatchat.common.tool.TemplateToolNames::local).collect(java.util.stream.Collectors.toSet());
        if (!templateIds.isEmpty() && !resourceAuthorization.allowedIds(com.chatchat.common.retrieval.ResourceAuthorizationPort.MCP_TOOL,
            tenantId(request), currentUserId(request), Set.of(), templateIds).containsAll(templateIds)) {
            throw new SecurityException("Agent contains template tools outside the current user's permissions");
        }
        List<String> requestedDocuments = existingDocumentIds(input.getBoundDocumentIds());
        if (requestedDocuments != null && !allowedDocuments.containsAll(requestedDocuments)) {
            throw new SecurityException("Agent contains knowledge documents outside the current user's permissions");
        }
        Set<String> allowedSkills = authorizedDomainSkills(request).stream()
            .map(DomainSkillOption::id)
            .collect(java.util.stream.Collectors.toSet());
        List<String> requestedSkills = com.chatchat.chat.skills.runtime.BuiltinCodingSkills.businessIds(input.getBoundDomainSkillIds());
        if (!allowedSkills.containsAll(requestedSkills)) {
            throw new SecurityException("Agent contains domain Skills outside the current user's permissions");
        }
    }

    /** Remove dangling historical references only; existing/unknown selections still require authorization. */
    private void removeDeletedSkillBindings(AgentUpsertRequest input, String agentId) {
        if (input.getBoundDomainSkillIds() == null) return;
        SkillDefinition previous = skillCatalogService.resolve(agentId);
        if (previous == null || !agentId.equals(previous.id())) return;
        Set<String> historical = Set.copyOf(domainSkillIds(previous.workflowConfig()));
        input.setBoundDomainSkillIds(input.getBoundDomainSkillIds().stream()
            .filter(id -> id != null && !id.isBlank()).map(String::trim).distinct()
            .filter(id -> !historical.contains(id) || domainSkillService.exists(id)).toList());
    }

    private EnterpriseAdminService.UserView currentUserView(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Object value = request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_VIEW);
        return value instanceof EnterpriseAdminService.UserView user ? user : null;
    }

    private String requestAttribute(HttpServletRequest request, String name) {
        if (request == null) {
            return null;
        }
        Object value = request.getAttribute(name);
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }

    /**
     * Returns whether is user visible agent tool.
     *
     * @param toolName the tool name value
     * @return whether the condition is satisfied
     */
    private boolean isUserVisibleAgentTool(String toolName) {
        ToolMetadata metadata = toolRegistry.getToolMetadata(toolName);
        return metadata == null || (metadata.isAgentCompatible() && metadata.isUserVisible());
    }

    /**
     * Performs the mcp tools by service id operation.
     *
     * @return the operation result
     */
    private Map<String, List<String>> mcpToolsByServiceId() {
        return mcpToolsByServiceId(mcpCatalog.registeredTools());
    }

    private Map<String, List<String>> mcpToolsByServiceId(
        List<McpToolCatalogQueryPort.RegisteredTool> registeredTools
    ) {
        Map<String, List<String>> toolsByService = new LinkedHashMap<>();
        for (McpToolCatalogQueryPort.RegisteredTool tool : registeredTools == null ? List.<McpToolCatalogQueryPort.RegisteredTool>of() : registeredTools) {
            if (tool.serviceId() == null || tool.localToolName() == null) {
                continue;
            }
            toolsByService.computeIfAbsent(tool.serviceId(), ignored -> new ArrayList<>()).add(tool.localToolName());
        }
        toolsByService.replaceAll((serviceId, tools) -> tools.stream().distinct().sorted().toList());
        return toolsByService;
    }

    private record AgentVisibility(boolean unrestricted, Set<String> accessibleAgentIds) {
        private static AgentVisibility allAccess() {
            return new AgentVisibility(true, Set.of());
        }

        private static AgentVisibility restricted(Set<String> accessibleAgentIds) {
            return new AgentVisibility(false, accessibleAgentIds == null ? Set.of() : Set.copyOf(accessibleAgentIds));
        }

        private boolean canView(String agentId, String marketStatus) {
            return unrestricted || ("published".equalsIgnoreCase(marketStatus) && accessibleAgentIds.contains(agentId));
        }
    }

    /**
     * Converts the value to skill definition.
     *
     * @param request the request value
     * @param pathAgentId the path agent id value
     * @return the converted skill definition
     */
    private SkillDefinition toSkillDefinition(AgentUpsertRequest request, String pathAgentId) {
        if (request == null) {
            throw new IllegalArgumentException("agent payload is required");
        }
        String id = pathAgentId == null || pathAgentId.isBlank() ? request.getId() : pathAgentId;
        return new SkillDefinition(
            id,
            request.getName(),
            request.getDescription(),
            request.getUsageScenarios(),
            request.getSkillTags(),
            request.getDefaultMode(),
            resolveBoundModelName(request.getModelName()),
            request.getSystemPrompt(),
            request.getFirstUseGreeting(),
            request.getPreferredToolPrefixes(),
            request.getBoundMcpServiceIds(),
            request.getBoundMcpToolNames(),
            existingDocumentIds(request.getBoundDocumentIds()),
            request.getBoundDocumentTags(),
            request.getToolConfigs(),
            request.getRoutingSettings(),
            workflowConfig(request),
            request.getDefaultDataAsset(),
            request.getAssetSelectionPolicy(),
            request.getQuickQuestions(),
            request.getMarketStatus(),
            request.getDefaultAgent()
        );
    }

    private void governRuntimeConfiguration(AgentUpsertRequest payload,HttpServletRequest request,String id) {
        String user=currentUserId(request);
        if(user==null || enterpriseAdminService.hasPermission(user,"system:agent-registry:manage"))return;
        Map<String,Object> existing=id==null?Map.of():skillCatalogService.resolve(id).workflowConfig();
        payload.setWorkflowConfig(RuntimeConfigurationPolicy.forUser(payload.getWorkflowConfig(),existing));
    }

    private Map<String, Object> workflowConfig(AgentUpsertRequest request) {
        Map<String, Object> workflow = new LinkedHashMap<>();
        if (request.getWorkflowConfig() != null) workflow.putAll(request.getWorkflowConfig());
        workflow.remove("disabledBuiltinSkillIds");
        workflow.remove("builtinSkillPolicy");
        workflow.put("boundDomainSkillIds", request.getBoundDomainSkillIds() == null ? List.of()
            : com.chatchat.chat.skills.runtime.BuiltinCodingSkills.businessIds(request.getBoundDomainSkillIds()));
        return workflow;
    }

    private List<String> domainSkillIds(Map<String, Object> workflow) {
        if (workflow == null || !(workflow.get("boundDomainSkillIds") instanceof Iterable<?> values)) return List.of();
        List<String> ids = new ArrayList<>();
        values.forEach(value -> { if (value != null && !String.valueOf(value).isBlank()) ids.add(String.valueOf(value)); });
        return com.chatchat.chat.skills.runtime.BuiltinCodingSkills.businessIds(ids);
    }

    private String tenantId(HttpServletRequest request) {
        Object value = request == null ? null : request.getAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID);
        return value == null || String.valueOf(value).isBlank() ? "default" : String.valueOf(value).trim();
    }

    /**
     * Drops stale document bindings when an Agent is saved. Agent configurations can
     * outlive knowledge documents after migration or deletion, so persisted bindings
     * must be reconciled against the current document store.
     */
    private List<String> existingDocumentIds(List<String> documentIds) {
        if (documentIds == null) {
            return null;
        }
        return documentIds.stream()
            .filter(documentId -> documentId != null && !documentId.isBlank())
            .map(String::trim)
            .distinct()
            .filter(documentLibrary::exists)
            .toList();
    }

    /**
     * Resolves the bound model name.
     *
     * @param requestedModelName the requested model name value
     * @return the resolved bound model name
     */
    private String resolveBoundModelName(String requestedModelName) {
        String selected = requestedModelName != null
            && !requestedModelName.isBlank()
            && !"default".equalsIgnoreCase(requestedModelName.trim())
            ? requestedModelName.trim()
            : modelResources.defaultChatModel();
        return modelResources.canonicalName(selected);
    }

    /**
     * Performs the model options operation.
     *
     * @return the operation result
     */
    private List<ModelOption> modelOptions() {
        List<String> candidates = new ArrayList<>(modelResources.selectableChatModels());
        return candidates.stream()
            .filter(name -> name != null && !name.isBlank())
            .distinct()
            .map(name -> new ModelOption(name, name, codingReasoning == null ? List.of() : codingReasoning.options(name)))
            .toList();
    }

    /**
     * Performs the market status label operation.
     *
     * @param marketStatus the market status value
     * @return the operation result
     */
    private String marketStatusLabel(String marketStatus) {
        if ("published".equalsIgnoreCase(marketStatus)) {
            return "已发布";
        }
        if ("recalled".equalsIgnoreCase(marketStatus)) {
            return "已回收";
        }
        return "未发布";
    }

    /**
     * Performs the short name operation.
     *
     * @param label the label value
     * @param fallback the fallback value
     * @return the operation result
     */
    private String shortName(String label, String fallback) {
        String source = label == null || label.isBlank() ? fallback : label.trim();
        if (source == null || source.isBlank()) {
            return "A";
        }
        int codePointLength = Character.charCount(source.codePointAt(0));
        return source.substring(0, codePointLength).toUpperCase();
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AgentUpsertRequest {
        private String id;
        private String name;
        private String description;
        private List<String> usageScenarios;
        private List<String> skillTags;
        private String defaultMode;
        private String modelName;
        private String systemPrompt;
        private String firstUseGreeting;
        private List<String> preferredToolPrefixes;
        private List<String> boundMcpServiceIds;
        private List<String> boundMcpToolNames;
        private List<String> boundDocumentIds;
        private List<String> boundDomainSkillIds;
        private List<String> boundDocumentTags;
        private List<SkillToolConfig> toolConfigs;
        private SkillRoutingSettings routingSettings;
        private Map<String, Object> workflowConfig;
        private SkillDefinition.DefaultDataAsset defaultDataAsset;
        private SkillDefinition.AssetSelectionPolicy assetSelectionPolicy;
        private List<String> quickQuestions;
        private String marketStatus;
        private Boolean defaultAgent;
    }

    public record WorkshopPayload(
        WorkshopSummary summary,
        List<AgentCard> agents,
        List<String> availableTools,
        List<McpToolCatalogQueryPort.RegisteredTool> registeredMcpTools,
        List<ModelOption> models,
        String defaultModelName,
        List<LibraryDocumentItem> documents,
        List<DomainSkillOption> domainSkills,
        PageInfo page,
        List<String> agentCategories
    ) {
    }

    public record PageInfo(
        int total,
        int page,
        int pageSize,
        int totalPages
    ) {
    }

    public record ModelOption(String value, String label, List<String> reasoningEfforts) {
    }

    public record DomainSkillOption(String id, String name, String category, String description) {
        static DomainSkillOption from(DomainSkillEntity skill) {
            return new DomainSkillOption(skill.getId(), skill.getName(), skill.getCategory(), skill.getDescription());
        }
    }

    @Data
    @NoArgsConstructor
    public static class WorkshopSummary {
        private int agentCount;
        private int builtinCount;
        private int customCount;
        private int publishedCount;
        private int unpublishedCount;
        private int availableToolCount;
        private int registeredMcpToolCount;

        /**
         * Creates a new AgentWorkshopController instance.
         *
         * @param agentCount the agent count value
         * @param builtinCount the builtin count value
         * @param customCount the custom count value
         * @param publishedCount the published count value
         * @param unpublishedCount the unpublished count value
         * @param availableToolCount the available tool count value
         * @param registeredMcpToolCount the registered mcp tool count value
         */
        public WorkshopSummary(int agentCount,
                               int builtinCount,
                               int customCount,
                               int publishedCount,
                               int unpublishedCount,
                               int availableToolCount,
                               int registeredMcpToolCount) {
            this.agentCount = agentCount;
            this.builtinCount = builtinCount;
            this.customCount = customCount;
            this.publishedCount = publishedCount;
            this.unpublishedCount = unpublishedCount;
            this.availableToolCount = availableToolCount;
            this.registeredMcpToolCount = registeredMcpToolCount;
        }
    }

    public record AgentCard(
        String id,
        String shortName,
        String name,
        String description,
        String status,
        String defaultMode,
        String modelName,
        List<String> usageScenarios,
        List<String> skillTags,
        String systemPrompt,
        String firstUseGreeting,
        List<String> preferredToolPrefixes,
        List<String> boundMcpServiceIds,
        List<String> boundMcpToolNames,
        List<String> boundDocumentIds,
        List<String> boundDomainSkillIds,
        List<String> boundDocumentTags,
        List<SkillToolConfig> toolConfigs,
        SkillRoutingSettings routingSettings,
        Map<String, Object> workflowConfig,
        SkillDefinition.DefaultDataAsset defaultDataAsset,
        SkillDefinition.AssetSelectionPolicy assetSelectionPolicy,
        List<String> quickQuestions,
        String marketStatus,
        String marketStatusLabel,
        boolean defaultAgent,
        List<String> resolvedToolNames,
        int resolvedToolCount,
        int boundServiceCount,
        int boundDocumentCount,
        boolean builtin,
        List<String> editableFields
    ) {
    }
}
