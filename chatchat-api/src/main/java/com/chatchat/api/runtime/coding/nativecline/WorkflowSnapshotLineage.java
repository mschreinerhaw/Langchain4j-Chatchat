package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.tool.ToolRuntimeAction;
import com.chatchat.agents.runtime.tool.ToolRuntimeRequest;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import java.util.*;

/** Only complete prefetches with an unchanged publication and an independently recheckable read scope. */
final class WorkflowSnapshotLineage {
    static final String PIN = "template_workflow:history_v1";

    static String policy(TemplateWorkflowDirectory directory, KernelDataScope scope, String revision) {
        var business = directory.business();
        var user = business.users().getUserView(scope.userId());
        if (!scope.tenantId().equals(user.tenantId()) || !scope.userId().equals(user.id())
            || !"enabled".equalsIgnoreCase(user.status())) throw new SecurityException();
        var scopes = new TreeMap<String,List<String>>();
        for (String role : user.roleIds()) {
            var authorization = business.users().getRoleAuthorization(role);
            scopes.put(role, authorization.orgScopes().stream()
                .map(s -> business.evidence().hash(Arrays.asList(s.getScopeType(),s.getOrgId()))).sorted().toList());
        }
        return business.evidence().hash(List.of(scope.tenantId(),scope.userId(),revision,scopes,
            Objects.toString(user.orgId(),""),new TreeSet<>(user.permissionCodes())));
    }

    static void require(CodingTaskContract task, String agent, List<UserAssetService.File> inputs,
                        TemplateWorkflowDirectory directory) {
        var ctx = task.runtimeContext();
        if (!(ctx.get("workflowSnapshots") instanceof List<?> snapshots) || snapshots.isEmpty()
            || !Collections.disjoint(ctx.keySet(), Set.of("continuationParentTask","continuationSourceSession",
                "publishedTemplate","marketSearch","documentSearch","knowledgeExploration","internetSearch"))
            || !Collections.disjoint(task.authorization().allowedTools(), NativeBusinessResources.TOOLS))
            throw new SecurityException();
        var scope = task.scope();
        var tasks = directory.business().tasks();
        // No provenance inference for follow-up calls or dynamically downloaded datasets.
        if (tasks.startedDataRounds(scope,task.taskId()) != 0
            || tasks.privateState(scope,task.taskId(),"template-workflow:rounds") != null) throw new SecurityException();
        var sources = sources(task.taskId(),scope.runId(),inputs,snapshots);
        var entries = directory.historical(task,agent);
        for (var source : sources) {
            var matches = entries.values().stream().filter(e -> e.template().equals(source.get("template"))
                && e.executor().equals(source.get("executor")) && e.target().equals(source.get("target"))).toList();
            if (matches.size() != 1) throw new SecurityException();
            var entry = matches.get(0);
            var attributes = new HashMap<>(TemplateWorkflowMcp.executionScope(entry,scope.tenantId()));
            if (attributes.isEmpty()) throw new SecurityException();
            attributes.put("authorizationAgentId",agent);
            var metadata = directory.registry().getToolMetadata(entry.executor());
            if (metadata == null || !"readonly".equalsIgnoreCase(metadata.getRuntimeLevel())
                || !"read".equalsIgnoreCase(metadata.getOperationType())
                || metadata.getConfirmation()!=null && !metadata.getConfirmation().isEmpty()) throw new SecurityException();
            var request = ToolRuntimeRequest.builder().tenantId(scope.tenantId()).userId(scope.userId())
                .runtimeMode("analysis").toolName(entry.executor()).attributes(attributes).build();
            var decision = directory.business().policy().resolve(request,metadata);
            if (decision == null || !Boolean.TRUE.equals(decision.allowed()) ||
                decision.executionAction()!=null && decision.executionAction()!=ToolRuntimeAction.AUTO_EXECUTE)
                throw new SecurityException();
        }
    }

    static List<Map<?,?>> sources(String task, String run, List<UserAssetService.File> inputs, List<?> snapshots) {
        var data = new HashMap<String,String>();
        var contexts = new HashSet<String>();
        boolean manifest = false;
        for (var file : inputs) {
            if (!task.equals(file.taskId()) || !run.equals(file.runId()) || !"AVAILABLE".equals(file.state())
                || !"DATASET".equals(file.kind()) || file.sourceRef()==null) throw new SecurityException();
            String ref = file.sourceRef();
            if (ref.startsWith("native-runtime-data:") && ref.endsWith(":"+file.sha256())) {
                if (data.put(file.id(),file.sha256())!=null) throw new SecurityException();
            } else if (ref.startsWith("native-runtime-context:")) {
                if (!contexts.add(ref.substring("native-runtime-context:".length()))) throw new SecurityException();
            } else if (!manifest && ref.equals("native-supply-inventory:"+file.sha256())) manifest = true;
            else throw new SecurityException();
        }
        if (!manifest || data.isEmpty() || !contexts.equals(data.keySet())) throw new SecurityException();
        var verified = new ArrayList<Map<?,?>>();
        for (Object item : snapshots) {
            if (!(item instanceof Map<?,?> source) || !(source.get("sha256") instanceof String digest)
                || !digest.equals(data.remove(source.get("file")))) throw new SecurityException();
            verified.add(source);
        }
        if (!data.isEmpty()) throw new SecurityException();
        return verified;
    }
}
