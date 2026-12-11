package com.chatchat.chat.interaction.service;

import com.chatchat.chat.asset.AssetGuidanceInteractionBridge;
import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.common.runtime.analysis.model.RuntimeWorkflowFamily;
import com.chatchat.common.runtime.capability.*;
import java.util.ArrayList;
import java.util.Locale;

/** One planning owner per invocation; every branch joins before common outcome projection. */
public final class InteractionWorkflowCoordinator {
    @FunctionalInterface
    public interface GovernedExecution {
        InteractionResponse execute(InteractionContext context, ProblemAnalysisPlan understanding);
    }

    private final AgentToolPolicyResolver policies;
    private final DirectAnswerWorkflow direct;
    private final AssetGuidanceInteractionBridge assets;

    public InteractionWorkflowCoordinator(AgentToolPolicyResolver policies,
                                          DirectAnswerWorkflow direct, AssetGuidanceInteractionBridge assets) {
        this.policies = policies;
        this.direct = direct;
        this.assets = assets;
    }

    public InteractionResponse execute(InteractionRequest request, InteractionContext context, SkillDefinition skill,
                                       GovernedExecution governed) {
        var execution = new InteractionExecution(request);
        var currentAttachments = TaskRouter.currentAttachments(request);
        if (context.problemAnalysisPlan() == null && AgentToolPolicyResolver.hasMcpBinding(skill)) {
            var route = new TaskRouter.Route(TaskRouter.Type.MCP_ANALYSIS, !currentAttachments.isEmpty(),
                true, true, TaskRouter.reportRequested(request), "AGENT_MCP_BINDING_REQUIRES_INTERPRETATION", 0, 0);
            TaskRouter.reportRoute(request, route);
            var response = executeGoverned(execution, request, context, skill, governed);
            preserveAttachmentHistory(response, currentAttachments);
            return DirectAnswerWorkflow.record(request, response, route, java.util.Map.of());
        }
        if (context.problemAnalysisPlan() == null && !TaskRouter.explicitTool(request)) {
            var reply = execution.call("ROUTE_TASK", () -> direct.route(request, context, skill));
            var route = reply.route();
            if (TaskRouter.publicWebSearch(route)) {
                var response = execution.call("PUBLIC_WEB_SEARCH", () -> direct.executePublicSearch(request, context, skill, reply.publicQuery()));
                return execution.complete(DirectAnswerWorkflow.record(request, response, route, reply.modelReceipt()),
                    WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME, route.reason()));
            }
            if (route.type() != TaskRouter.Type.MCP_ANALYSIS) {
                var response = switch (route.type()) {
                    case CHAT -> reply.response();
                    case FILE_ANALYSIS -> execution.call("ANALYZE_AUTHORIZED_FILES",
                        () -> direct.analyzeFiles(request, context, skill, route));
                    case CODING -> execution.call("EXECUTE_CODING",
                        () -> direct.executeCoding(request, context, skill, route));
                    default -> throw new IllegalStateException("Invalid direct task type");
                };
                preserveAttachmentHistory(response, currentAttachments);
                return execution.complete(DirectAnswerWorkflow.record(request, response, route, reply.modelReceipt()),
                    WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.DIRECT_ANSWER, route.reason()));
            }
            if (!AgentToolPolicyResolver.hasSelectedCapabilities(request, skill)
                    && (skill == null || !com.chatchat.common.retrieval.AgentResourcePolicy.read(skill.workflowConfig()).configured())) {
                var response = InteractionResponse.builder()
                    .answer("本轮需要访问业务数据。请选择已绑定且你有权限使用的业务工具。")
                    .metadata(java.util.Map.of()).build();
                preserveAttachmentHistory(response, currentAttachments);
                return execution.complete(DirectAnswerWorkflow.record(request, response, route, reply.modelReceipt()),
                    WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.DIRECT_ANSWER, "NO_AUTHORIZED_DATA_ROUTE"));
            }
            if (route.attachments()) TaskRouter.selectAttachments(request, context);
            else TaskRouter.withoutAttachments(request);
            var analysisContext = context.toBuilder().taskType(ProblemAnalysisPlan.TaskType.DATA_ANALYSIS).build();
            var response = AgentToolPolicyResolver.hasSelectedCapabilities(request, skill)
                ? executeGoverned(execution, request, analysisContext, skill, governed)
                : execution.complete(execution.call("AUTHORIZED_RESOURCES", () -> governed.execute(analysisContext, null)),
                    WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME, route.reason()));
            preserveAttachmentHistory(response, currentAttachments);
            return DirectAnswerWorkflow.record(request, response, route, reply.modelReceipt());
        }
        var route = TaskRouter.selected(request, context);
        TaskRouter.reportRoute(request, route);
        var response = executeGoverned(execution, request, context, skill, governed);
        if (response.getMetadata() != null && response.getMetadata().containsKey("taskRoute")) return response;
        return DirectAnswerWorkflow.record(request, response, route, java.util.Map.of());
    }

    private InteractionResponse executeGoverned(InteractionExecution execution, InteractionRequest request,
            InteractionContext context, SkillDefinition skill, GovernedExecution governed) {
        var ids = TaskRouter.currentAttachments(request);
        if (!ids.isEmpty()) {
            boolean selectedCapabilities = AgentToolPolicyResolver.hasSelectedCapabilities(request, skill);
            if (!selectedCapabilities && context.problemAnalysisPlan() == null) {
                var planned = context.toBuilder().taskType(ProblemAnalysisPlan.TaskType.DATA_ANALYSIS).build();
                return execution.complete(execution.call("CLINE_SUBMITTING", () -> direct.execute(request, planned, skill)),
                    WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.DIRECT_ANSWER, "USER_FILE_ANALYSIS"));
            }
            var files = execution.call("FILE_REFERENCES_PREPARING", () -> direct.describeFiles(request));
            if (files == null || files.size() != ids.size()) throw new SecurityException("Complete authorized file manifest required");
            for (int index = 0; index < files.size(); index++) {
                if (!files.get(index).reference().split(":")[1].equals(ids.get(index)))
                    throw new SecurityException("Authorized file manifest differs from requested attachments");
            }
            var existing = context.problemAnalysisPlan();
            if (existing != null && !ProblemAnalysisContracts.executable(existing)) {
                return execution.complete(ProblemAnalysisContracts.blockedResponse(existing),
                    WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.PROVIDED_PLAN, "USER_FILE_ANALYSIS"));
            }
            var declared = existing == null ? null : existing.fileAnalysis();
            if (declared != null && !declared.inputs().equals(files))
                throw new SecurityException("File manifest differs from the accepted plan");
            var manifest = declared != null ? declared : new ProblemAnalysisPlan.FileAnalysis(files,
                ProblemAnalysisPlan.ToolDataDependency.OPTIONAL);
            var planned = context.toBuilder().authorizedFiles(manifest)
                .taskType(ProblemAnalysisPlan.TaskType.DATA_ANALYSIS).build();
            var result = execution.call("GOVERNED_RUNTIME", () -> governed.execute(planned, existing));
            return execution.complete(existing == null ? result : ProblemAnalysisContracts.attach(result, existing),
                WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME, "USER_FILE_ANALYSIS"));
        }
        if (ProblemAnalysisContracts.sqlSource(request.getQuery()) != null && context.problemAnalysisPlan() == null) {
            var entry = WorkflowEntryPlan.of(AgentToolPolicyResolver.hasSelectedCapabilities(request, skill)
                ? WorkflowEntryPlan.Owner.GOVERNED_RUNTIME : WorkflowEntryPlan.Owner.DIRECT_ANSWER, "SQL_SOURCE_INPUT");
            var response = entry.owner() == WorkflowEntryPlan.Owner.GOVERNED_RUNTIME
                ? execution.call("GOVERNED_RUNTIME", () -> governed.execute(context, null))
                : execution.call("CLINE_SUBMITTING", () -> direct.execute(request, context, skill));
            return execution.complete(response, entry);
        }
        WorkflowEntryPlan entry = execution.call("SELECT_PLANNING_OWNER", () -> {
            if (context.problemAnalysisPlan() != null)
                return WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.PROVIDED_PLAN, "EXISTING_PROBLEM_PLAN");
            if (!AgentToolPolicyResolver.hasSelectedCapabilities(request, skill))
                return WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.DIRECT_ANSWER, "NO_SELECTED_CAPABILITIES");
            return policies.planningSnapshot(request, skill);
        });
        InteractionResponse response = switch (entry.owner()) {
            case DIRECT_ANSWER -> executeWorkflow(execution, RuntimeWorkflowFamily.DIRECT_ANSWER,
                request, context, skill, null, governed);
            case GOVERNED_RUNTIME, PROBLEM_ANALYSIS -> {
                var planned = "COMPILED_REQUIRED_DATA_WORKFLOW".equals(entry.reason())
                    ? context.toBuilder().taskType(ProblemAnalysisPlan.TaskType.DATA_ANALYSIS).build()
                    : context;
                yield execution.call("GOVERNED_RUNTIME", () -> governed.execute(planned, null));
            }
            case PROVIDED_PLAN -> {
                var understanding = context.problemAnalysisPlan();
                if (!ProblemAnalysisContracts.executable(understanding)) yield ProblemAnalysisContracts.blockedResponse(understanding);
                RuntimeWorkflowFamily family = execution.call("SELECT_WORKFLOW", () -> new CapabilityWorkflowRouter().route(understanding));
                InteractionContext planned = context.toBuilder().problemAnalysisPlan(understanding).build();
                yield ProblemAnalysisContracts.attach(executeWorkflow(execution, family, request, planned, skill, understanding, governed), understanding);
            }
            case ROLE_CONVERSATION -> throw new IllegalStateException("Role conversation has its own context adapter");
        };
        return execution.complete(response, entry);
    }


    private void preserveAttachmentHistory(InteractionResponse response, java.util.List<String> current) {
        if (current.isEmpty()) return;
        var metadata = new java.util.LinkedHashMap<String, Object>(
            response.getMetadata() == null ? java.util.Map.of() : response.getMetadata());
        metadata.put("turnAttachmentIds", current);
        response.setMetadata(metadata);
    }

    private InteractionResponse executeWorkflow(InteractionExecution execution, RuntimeWorkflowFamily family,
            InteractionRequest request, InteractionContext context, SkillDefinition skill,
            ProblemAnalysisPlan understanding, GovernedExecution governed) {
        CapabilityWorkflowPlan plan = CapabilityWorkflowPlan.forFamily(family);
        var providers = new ArrayList<CapabilityWorkflowRuntime.Provider>();
        if (family == RuntimeWorkflowFamily.DIRECT_ANSWER) {
            if (direct != null) providers.add(new CapabilityWorkflowRuntime.Provider("direct-answer",
                CapabilityWorkflowRuntime.ProviderKind.NATIVE_RUNTIME, plan.requiredCapabilities(), () -> direct.answerText(request, context, skill)));
        } else if (family == RuntimeWorkflowFamily.ASSET_GUIDANCE) {
            if (assets != null) providers.add(new CapabilityWorkflowRuntime.Provider("asset-metadata-workflow",
                CapabilityWorkflowRuntime.ProviderKind.MCP_WORKFLOW, plan.requiredCapabilities(), () -> assets.execute(request, context, skill)));
        } else {
            providers.add(new CapabilityWorkflowRuntime.Provider("governed-" + family.name().toLowerCase(Locale.ROOT),
                family == RuntimeWorkflowFamily.DOCUMENT ? CapabilityWorkflowRuntime.ProviderKind.DOCUMENT_RETRIEVAL
                    : CapabilityWorkflowRuntime.ProviderKind.NATIVE_RUNTIME,
                plan.requiredCapabilities(), () -> governed.execute(context, understanding)));
        }
        return execution.call("EXECUTE_WORKFLOW", () -> new CapabilityWorkflowRuntime().execute(plan, providers));
    }
}
