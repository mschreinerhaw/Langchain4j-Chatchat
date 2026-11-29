package com.chatchat.api.enterprise.service;

import com.chatchat.agents.orchestration.model.ModelBillingRoleBinding;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.enterprise.repository.identity.SysUserRepository;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
class EnterpriseModelBillingRoleBinding implements ModelBillingRoleBinding {
    private final TokenQuotaLedger ledger;
    private final SysUserRepository users;
    private final EnterpriseAdminService identities;
    @Override
    public void freezeBillingRole(KernelDataScope scope) {
        KernelDataScope verified;
        try {
            verified = verifiedScope(scope);
        } catch (ResponseStatusException unavailable) {
            return; // Service tasks without an enterprise actor keep their existing non-model entry point.
        }
        ledger.bind(verified);
    }

    private KernelDataScope verifiedScope(KernelDataScope scope) {
        if (scope.tenantId() == null || scope.userId() == null || scope.runId() == null || scope.runId().length() > 196)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "模型请求缺少可验证的用户身份");
        var user = users.findById(scope.userId()).or(() -> users.findByUsername(scope.userId()))
            .filter(identity -> scope.tenantId().equals(identity.getTenantId()));
        if (user.isEmpty() || !identities.isActiveIdentity(scope.tenantId(), user.get().getId()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "模型请求身份已失效");
        return new KernelDataScope(scope.tenantId(), user.get().getId(), scope.requestId(),
            scope.conversationId(), scope.runId(), scope.environment(), scope.attributes());
    }
}
