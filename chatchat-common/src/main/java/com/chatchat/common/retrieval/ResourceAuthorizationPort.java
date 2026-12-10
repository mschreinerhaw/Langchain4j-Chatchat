package com.chatchat.common.retrieval;

import java.util.Set;

/** Database-backed resource grants layered on top of each domain's native ACL. */
public interface ResourceAuthorizationPort {
    String KNOWLEDGE = "KNOWLEDGE";
    String KNOWLEDGE_BASE = "KNOWLEDGE_BASE";
    String MCP_TOOL = "MCP_TOOL";
    String SKILL = "SKILL";
    String AGENT_SKILL = "AGENT_SKILL";
    String WORKFLOW = "WORKFLOW";
    String TEMPLATE = "TEMPLATE";
    String DATA_RESOURCE = "DATA_RESOURCE";

    /** Resolves the restricted authorization subject of a server-owned MCP execution session. */
    interface McpDelegation {
        record Subject(String userId, Set<String> roleIds) {}
        boolean isDelegated(String ownerId);
        java.util.Optional<Subject> resolve(String tenantId, String ownerId, String agentId);
    }

    Set<String> allowedIds(String resourceType, String tenantId, String userId,
                           Set<String> roleIds, Set<String> candidateIds);

    /** The role limit comes from a verified server-side delegation, never a request parameter. */
    default Set<String> allowedIdsInRoleScope(String resourceType, String tenantId, String userId,
                                             Set<String> roleLimit, Set<String> candidateIds, String agentId) {
        return Set.of();
    }

    default boolean hasConfiguredRules(String resourceType, String tenantId) { return false; }

    /** Candidates must already be publisher-declared catalog readers, never executors. */
    default Set<String> readableMetadataIds(String tenantId,String userId,Set<String> candidateIds) {
        return allowedIds(MCP_TOOL,tenantId,userId,Set.of(),candidateIds);
    }

    default Set<String> allowedIdsForAgent(String resourceType, String tenantId, String userId,
                                           Set<String> roleIds, Set<String> candidateIds, String agentId) {
        return allowedIds(resourceType, tenantId, userId, roleIds, candidateIds);
    }

    default Set<String> explicitlyAllowedIdsForAgent(String resourceType, String tenantId, String userId,
                                                     Set<String> roleIds, Set<String> candidateIds, String agentId) {
        return explicitlyAllowedIds(resourceType, tenantId, userId, roleIds, candidateIds);
    }

    default Set<String> explicitlyAllowedIds(String resourceType, String tenantId, String userId,
                                             Set<String> roleIds, Set<String> candidateIds) {
        return Set.of();
    }
}
