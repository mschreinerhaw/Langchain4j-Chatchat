package com.chatchat.agents.orchestration.model;

import com.chatchat.common.kernel.KernelDataScope;

/** Binds a verified task identity to its enterprise billing role before dispatch. */
public interface ModelBillingRoleBinding {
    void freezeBillingRole(KernelDataScope scope);
}
