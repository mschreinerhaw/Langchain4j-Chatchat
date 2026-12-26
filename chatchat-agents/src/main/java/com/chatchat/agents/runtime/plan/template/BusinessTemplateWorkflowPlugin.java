package com.chatchat.agents.runtime.plan.template;

import java.util.Set;

public final class BusinessTemplateWorkflowPlugin extends ProtocolFamilyTemplateWorkflowPlugin {
    public BusinessTemplateWorkflowPlugin() {
        super("business-template-workflow.v1", Set.of("mcp.business-template.v1"),Set.of("business_system"));
    }
    @Override public String templateIdInputPath(){return "$.template";}
}
