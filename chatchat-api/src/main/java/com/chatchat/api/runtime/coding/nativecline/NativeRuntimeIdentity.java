package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.enterprise.OpenPageService;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import org.springframework.stereotype.Service;
import java.util.Objects;

/** Authorization remains live while task and artifact ownership stay with the original scope. */
@Service
public class NativeRuntimeIdentity {
    private final EnterpriseAdminService users;
    private final OpenPageService pages;
    private final AgentTaskLatestRepository businessTasks;

    public NativeRuntimeIdentity(EnterpriseAdminService users, OpenPageService pages, AgentTaskLatestRepository businessTasks) {
        this.users = users;
        this.pages = pages;
        this.businessTasks = businessTasks;
    }

    public boolean active(KernelDataScope scope, String agentId) {
        if (!OpenPageService.isRuntimeSession(scope.userId()))
            return users.isActiveIdentity(scope.tenantId(), scope.userId());
        if (scope.runId() == null) return false;
        var attempt = businessTasks.findByExecutionAttemptId(scope.runId()).orElse(null);
        if (attempt != null && (!Objects.equals(scope.tenantId(), attempt.getTenantId())
            || !Objects.equals(scope.userId(), attempt.getUserId()))) return false;
        String boundAgent = attempt == null ? null : attempt.getAgentId();
        if (boundAgent != null && agentId != null && !agentId.isBlank() && !agentId.equals(boundAgent)) return false;
        String agent = boundAgent == null ? agentId : boundAgent;
        if (agent != null && !agent.isBlank()) return pages.resolve(scope.tenantId(), scope.userId(), agent).isPresent();
        // The caller already checked the contract owner. Some planning and analysis nodes use
        // their own run identity; without an Agent binding they get no delegated MCP grants.
        return pages.runtimeAccess(scope.tenantId(), scope.userId())
            .filter(access -> access.user().permissionCodes().contains("workspace:chat:interact")).isPresent();
    }
}
