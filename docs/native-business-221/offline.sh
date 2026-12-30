#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
unset RUNTIME_BUSINESS_EXECUTION_MODE
exec mvn -o -B -pl chatchat-api -am -Dfrontend.skip=true -Dfrontend.install.skip=true -Djacoco.skip=true \
  -Dtest=InterpretationPlanValidatorTest,InterpretationPlanOptimizerTest,PublishedTemplateSupplyTest,DataSupplyStatusTest,ReviewedTemplateParameterProtocolTest,TemplateWorkflowPluginRegistryTest,AgentPlannerDataRequestsTest,NativeBusinessDeliveryTest,PublishedDataSupplyWorkflowTest,TemplateWorkflowMcpTest,AgentToolPolicyResolverTest,NativeInterpretationPlanEnhancementTest,AgentPlanBudgetPolicyTest,AgentWorkflowApprovalPolicyTest,NativeRuntimeMcpControllerTest,NativeTaskCapabilitiesTest,NativeAnalysisBridgeTest,NativeReportEvidenceAdmissionTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
