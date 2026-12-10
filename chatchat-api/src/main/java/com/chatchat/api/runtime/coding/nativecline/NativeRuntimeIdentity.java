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
        return businessTasks.findByExecutionAttemptId(scope.runId())
            .filter(task -> Objects.equals(scope.tenantId(), task.getTenantId())
                && Objects.equals(scope.userId(), task.getUserId()))
            .map(task -> task.getAgentId())
            .filter(agent -> agentId == null || agentId.isBlank() || agentId.equals(agent))
            .flatMap(agent -> pages.resolve(scope.tenantId(), scope.userId(), agent))
            .isPresent();
    }
}
