package com.chatchat.api.runtime.tool;

import com.chatchat.agents.runtime.tool.ToolRuntimePolicy;
import com.chatchat.agents.runtime.tool.ToolRuntimePolicyProvider;
import com.chatchat.agents.runtime.tool.ToolRuntimeRequest;
import com.chatchat.common.retrieval.ResourceAuthorizationPort;
import com.chatchat.common.security.McpAdministratorPolicy;
import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.enterprise.entity.identity.SysRole;
import com.chatchat.enterprise.entity.identity.SysUser;
import com.chatchat.enterprise.entity.mcp.McpToolAsset;
import com.chatchat.enterprise.entity.mcp.McpToolPermission;
import com.chatchat.enterprise.repository.identity.SysRoleRepository;
import com.chatchat.enterprise.repository.identity.SysUserRepository;
import com.chatchat.enterprise.repository.identity.SysUserRoleRepository;
import com.chatchat.enterprise.repository.mcp.McpToolAssetRepository;
import com.chatchat.enterprise.repository.mcp.McpToolPermissionRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@org.springframework.core.annotation.Order(0)
public class EnterpriseToolRuntimePolicyProvider implements ToolRuntimePolicyProvider {

    private final McpToolPermissionRepository toolPermissionRepository;
    private final McpToolAssetRepository toolAssetRepository;
    private final SysRoleRepository roleRepository;
    private final SysUserRoleRepository userRoleRepository;
    private final SysUserRepository userRepository;
    @Autowired(required = false)
    private ResourceAuthorizationPort resourceAuthorization;
    @Autowired
    private com.chatchat.api.enterprise.OpenPageService openPages;

    /**
     * Resolves the resolve.
     *
     * @param request the request value
     * @param metadata the metadata value
     * @return the resolved resolve
     */
    @Override
    public ToolRuntimePolicy resolve(ToolRuntimeRequest request, ToolMetadata metadata) {
        String tenantId = normalize(request == null ? null : request.getTenantId());
        String toolName = normalize(request == null ? null : request.getToolName());
        if (toolName == null) {
            return null;
        }
        boolean managedMcpTool = isManagedMcpTool(toolName, metadata);
        if (!managedMcpTool && !isMcpRuntimeTool(metadata)) {
            return null;
        }
        if (tenantId == null) {
            return denied("MCP asset authorization requires tenant and tool context");
        }
        McpToolAsset asset = toolAssetRepository.findByLocalToolName(toolName)
            .or(() -> metadata == null || normalize(metadata.getId()) == null
                ? java.util.Optional.empty() : toolAssetRepository.findById(normalize(metadata.getId())))
            .orElse(null);
        if (asset != null && (!asset.isEnabled() || !"online".equalsIgnoreCase(asset.getStatus()))) {
            return denied("MCP tool is disabled or offline");
        }

        String requestedUserId = normalize(request.getUserId());
        Object agentId = request.getAttributes() == null ? null : request.getAttributes().get("authorizationAgentId");
        boolean delegated = com.chatchat.api.enterprise.OpenPageService.isRuntimeSession(requestedUserId);
        var subject = delegated && openPages != null
            ? openPages.resolve(tenantId, requestedUserId, agentId == null ? null : String.valueOf(agentId)).orElse(null) : null;
        if (delegated && subject == null) return denied("MCP tool is outside the portal application's authorized scope");
        SysUser caller = resolveUser(subject == null ? requestedUserId : subject.userId());
        if (caller != null && !tenantId.equals(normalize(caller.getTenantId()))) {
            return denied("Authenticated user does not belong to request tenant");
        }
        if (caller != null && !"enabled".equalsIgnoreCase(caller.getStatus())) {
            return denied("Authenticated user is disabled");
        }
        RequestScope requestedScope = requestedScope(request, tenantId);
        if (requestedScope != null && requestedScope.tenantId() != null
            && !tenantId.equals(requestedScope.tenantId())) {
            return denied("MCP scope tenant does not match caller tenant");
        }
        String userId = caller == null ? requestedUserId : normalize(caller.getId());
        Set<String> activeRoles = resolvedRoleIds(tenantId, caller);
        Set<String> roleIds = new LinkedHashSet<>(activeRoles);
        if (subject != null) roleIds.retainAll(subject.roleIds());
        attachCanonicalCallerContext(request, delegated ? null : caller, roleIds);
        if (!delegated && caller != null && "enabled".equalsIgnoreCase(caller.getStatus())
            && roleRepository.findByTenantIdOrderByRoleNameAsc(tenantId).stream()
                .filter(role -> roleIds.contains(normalize(role.getId())))
                .anyMatch(role -> McpAdministratorPolicy.isAdministratorRole(tenantId,
                    role.getTenantId(), role.getRoleCode(), role.getStatus()))) {
            return ToolRuntimePolicy.builder().allowed(true).build();
        }
        // Dynamic template-query children are governed by their publication binding
        // in MCP. API only resolves their canonical caller roles from the database;
        // they are intentionally not required to be duplicated in mcp_tool_asset.
        if (!managedMcpTool) {
            return null;
        }
        String resourceUser = delegated ? requestedUserId : userId;
        if (resourceAuthorization != null && !(agentId == null
            ? resourceAuthorization.allowedIds(ResourceAuthorizationPort.MCP_TOOL, tenantId, resourceUser, roleIds, Set.of(toolName))
            : resourceAuthorization.allowedIdsForAgent(ResourceAuthorizationPort.MCP_TOOL, tenantId, resourceUser,
                roleIds, Set.of(toolName), String.valueOf(agentId)))
            .contains(toolName)) {
            return denied("MCP tool denied by resource grant policy");
        }
        List<McpToolPermission> matched = new ArrayList<>();
        if (userId != null) {
            matched.addAll(toolPermissionRepository.findByTenantIdAndTargetTypeAndTargetIdAndEnabledTrueOrderByUpdatedAtDesc(
                tenantId,
                "USER",
                userId
            ));
        }
        for (String role : roleIds) {
            matched.addAll(toolPermissionRepository.findByTenantIdAndTargetTypeAndTargetIdAndEnabledTrueOrderByUpdatedAtDesc(
                tenantId,
                "ROLE",
                role
            ));
        }
        // Excluded roles must not contribute allows or cause an existing explicit deny to be ignored.
        for (String role : activeRoles) {
            if (!roleIds.contains(role)) {
                toolPermissionRepository.findByTenantIdAndTargetTypeAndTargetIdAndEnabledTrueOrderByUpdatedAtDesc(
                    tenantId, "ROLE", role).stream().filter(permission -> "deny".equalsIgnoreCase(permission.getEffect()))
                    .forEach(matched::add);
            }
        }
        matched.addAll(toolPermissionRepository.findByTenantIdAndTargetTypeAndTargetIdAndEnabledTrueOrderByUpdatedAtDesc(
            tenantId,
            "TENANT",
            tenantId
        ));
        matched = matched.stream().filter(this::active).distinct().toList();
        if (matched.isEmpty()) {
            return denied("No MCP asset authorization is assigned to caller");
        }

        List<McpToolPermission> effective = matched.stream()
            .filter(permission -> permissionMatches(permission, toolName, metadata, requestedScope))
            .toList();
        boolean hasAllowList = matched.stream().anyMatch(permission -> "allow".equalsIgnoreCase(permission.getEffect()));
        boolean denied = effective.stream().anyMatch(permission -> "deny".equalsIgnoreCase(permission.getEffect()));
        if (denied) {
            return denied("Tool denied by enterprise permission policy");
        }
        if (hasAllowList && effective.stream().noneMatch(permission -> "allow".equalsIgnoreCase(permission.getEffect()))) {
            return denied("Tool or asset not included in enterprise allow list");
        }
        if (!effective.isEmpty()) {
            return ToolRuntimePolicy.builder()
                .allowed(true)
                .build();
        }
        return denied("Tool or asset not authorized for caller");
    }

    private ToolRuntimePolicy denied(String reason) {
        return ToolRuntimePolicy.builder().allowed(false).reason(reason).build();
    }

    private boolean isManagedMcpTool(String toolName, ToolMetadata metadata) {
        if (toolAssetRepository.findByLocalToolName(toolName).isPresent()) {
            return true;
        }
        String metadataId = metadata == null ? null : normalize(metadata.getId());
        return metadataId != null && toolAssetRepository.findById(metadataId).isPresent();
    }

    private boolean isMcpRuntimeTool(ToolMetadata metadata) {
        if (metadata == null) {
            return false;
        }
        boolean mcpCategory = metadata.getCategories() != null && metadata.getCategories().stream()
            .anyMatch(value -> "mcp".equalsIgnoreCase(normalizeText(value)));
        String author = normalizeText(metadata.getAuthor());
        return mcpCategory || (author != null && author.regionMatches(true, 0, "MCP:", 0, 4));
    }

    private boolean active(McpToolPermission permission) {
        return permission != null && permission.isEnabled()
            && (permission.getExpiresAt() == null || permission.getExpiresAt().isAfter(Instant.now()));
    }

    private boolean permissionMatches(McpToolPermission permission,
                                      String toolName,
                                      ToolMetadata metadata,
                                      RequestScope requestedScope) {
        boolean toolMatched = toolMatches(permission, toolName, metadata);
        String configuredScope = normalizeText(permission.getScopeExpression());
        if (configuredScope == null) {
            return toolMatched;
        }
        return toolMatched && scopeMatches(configuredScope, requestedScope);
    }

    /**
     * Returns whether tool matches.
     *
     * @param permission the permission value
     * @param toolName the tool name value
     * @param metadata the metadata value
     * @return whether the condition is satisfied
     */
    private boolean toolMatches(McpToolPermission permission, String toolName, ToolMetadata metadata) {
        String localToolName = normalize(permission.getLocalToolName());
        if (localToolName != null) {
            return "*".equals(localToolName) || toolName.equals(localToolName);
        }
        String toolId = normalize(permission.getToolId());
        if (toolId != null && metadata != null && metadata.getId() != null) {
            return "*".equals(toolId) || toolId.equals(normalize(metadata.getId()));
        }
        return false;
    }

    private Set<String> resolvedRoleIds(String tenantId, SysUser user) {
        Set<String> roles = new LinkedHashSet<>();
        if (user == null) {
            return roles;
        }
        Map<String, SysRole> tenantRoles = new LinkedHashMap<>();
        roleRepository.findByTenantIdOrderByRoleNameAsc(tenantId).stream()
            .filter(role -> "enabled".equalsIgnoreCase(role.getStatus()))
            .forEach(role -> tenantRoles.put(normalize(role.getId()), role));
        userRoleRepository.findByUserId(user.getId()).stream()
            .filter(binding -> tenantId.equals(normalize(binding.getTenantId())))
            .map(binding -> normalize(binding.getRoleId()))
            .filter(tenantRoles::containsKey)
            .forEach(roles::add);
        roles.remove(null);
        return roles;
    }

    /**
     * Carries the roles resolved from the enterprise identity tables to the MCP
     * transport. These values are deliberately written after identity resolution,
     * so model supplied role arguments cannot become authorization claims.
     */
    private void attachCanonicalCallerContext(ToolRuntimeRequest request, SysUser caller, Set<String> roleIds) {
        ToolInput input = request == null ? null : request.getToolInput();
        if (input == null) {
            return;
        }
        Map<String, Object> context = new LinkedHashMap<>(
            input.getContext() == null ? Map.of() : input.getContext());
        context.put("roles", List.copyOf(roleIds == null ? Set.of() : roleIds));
        context.put("roleIds", List.copyOf(roleIds == null ? Set.of() : roleIds));
        context.put("canonicalRolesResolved", true);
        if (caller != null) {
            String username = normalizeText(caller.getUsername());
            if (username != null) {
                context.put("username", username);
            }
        }
        input.setContext(context);
    }

    private SysUser resolveUser(String userId) {
        if (userId == null) {
            return null;
        }
        return userRepository.findById(userId)
            .or(() -> userRepository.findByUsername(userId))
            .orElse(null);
    }

    private RequestScope requestedScope(ToolRuntimeRequest request, String tenantId) {
        Map<String, Object> attributes = request.getAttributes();
        Map<String, Object> context = request.getToolInput() == null ? null : request.getToolInput().getContext();
        Map<String, Object> parameters = request.getToolInput() == null ? null : request.getToolInput().getParameters();
        // An authorization expression is a Runtime claim, never a model argument.
        String explicit = firstValue("scopeExpression", attributes, context);
        if (explicit != null) {
            RequestScope parsed = RequestScope.parse(explicit);
            if (parsed != null) {
                return parsed;
            }
        }
        return new RequestScope(
            normalize(firstValue("assetType", attributes, context, parameters)),
            normalize(firstValue("capability", attributes, context, parameters)),
            normalize(firstValue("action", attributes, context, parameters)),
            tenantId,
            firstValue("domain", attributes, context, parameters),
            normalize(firstValue("permissionLevel", attributes, context, parameters))
        );
    }

    private boolean scopeMatches(String configured, RequestScope requested) {
        RequestScope permission = RequestScope.parse(configured);
        return permission != null && requested != null
            && matchesPart(permission.assetType(), requested.assetType())
            && matchesPart(permission.capability(), requested.capability())
            && matchesPart(permission.action(), requested.action())
            && matchesPart(permission.tenantId(), requested.tenantId())
            && matchesPart(permission.domain(), requested.domain())
            && matchesPart(permission.level(), requested.level());
    }

    private boolean matchesPart(String configured, String requested) {
        return configured == null || "*".equals(configured) || configured.equals(requested);
    }

    @SafeVarargs
    private final String firstValue(String key, Map<String, Object>... sources) {
        for (Map<String, Object> source : sources) {
            if (source != null && source.get(key) != null) {
                String value = normalizeText(String.valueOf(source.get(key)));
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * Normalizes the normalize.
     *
     * @param value the value value
     * @return the operation result
     */
    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeText(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private record RequestScope(String assetType,
                                String capability,
                                String action,
                                String tenantId,
                                String domain,
                                String level) {
        private static RequestScope parse(String expression) {
            if (expression == null || !expression.startsWith("mcp:")) {
                return null;
            }
            String[] sections = expression.split("@", 2);
            String[] head = sections[0].split(":");
            if (head.length < 4) {
                return null;
            }
            Map<String, String> attributes = new LinkedHashMap<>();
            if (sections.length > 1) {
                for (String item : sections[1].split(";")) {
                    String[] pair = item.split("=", 2);
                    if (pair.length == 2) {
                        attributes.put(normalizePart(pair[0]), textPart(pair[1]));
                    }
                }
            }
            return new RequestScope(
                normalizePart(head[1]),
                normalizePart(head[2]),
                normalizePart(head[3]),
                textPart(attributes.get("tenant")),
                textPart(attributes.get("domain")),
                normalizePart(attributes.get("level"))
            );
        }

        private static String normalizePart(String value) {
            String text = textPart(value);
            return text == null ? null : text.toLowerCase(Locale.ROOT);
        }

        private static String textPart(String value) {
            return value == null || value.isBlank() ? null : value.trim();
        }
    }
}
