package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.service.SessionArtifactCatalog;
import com.chatchat.chat.interaction.service.TaskRouter;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ;

@Service
@lombok.RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public class NativeSessionArtifactCatalog implements SessionArtifactCatalog {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final EnterpriseAdminService access;
    private final SkillCatalogService skills;
    private final NativeSiloTaskService capture;
    private final NativeCodingTasks coding;
    private final CodingInvocationContext identity;
    private final UserAssetService assets;

    private record Candidate(KernelDataScope scope, UserAssetService.File file) {
        Item item() {
            return new Item(file.id().substring(0, 20), file.fileName(), file.size(), file.createdAt());
        }
    }

    public List<Item> list(InteractionRequest request, InteractionContext context, SkillDefinition skill) {
        try {
            return discover(request, context, skill).stream().map(Candidate::item).toList();
        } catch (RuntimeException unavailable) {
            log.warn("Session catalog unavailable request={} reason={}", context.requestId(), unavailable.getClass().getSimpleName());
            return List.of();
        }
    }

    public List<String> resolve(InteractionRequest request, InteractionContext context, SkillDefinition skill, List<String> refs) {
        if (refs.isEmpty() || refs.size() > MAX_SELECTION || Set.copyOf(refs).size() != refs.size())
            throw new SecurityException("Invalid history selection");
        var current = discover(request, context, skill);
        return refs.stream().map(ref -> {
            var matches = current.stream().filter(c -> c.item().ref().equals(ref)).toList();
            if (matches.size() != 1) throw new SecurityException("历史成果不可用或权限已变更");
            var candidate = matches.get(0);
            var scope = candidate.scope();
            var file = candidate.file();
            return identity.as(scope, Set.of(READ), () -> {
                var live = coding.deliveryAsset(scope, file.taskId(), file.id());
                if (!file.equals(live)) throw new SecurityException("Historical file changed");
                assets.checkTaskPreviewDisclosure(scope, assets.readTask(scope, file.taskId(), file.id()));
                return file.id();
            });
        }).toList();
    }

    private List<Candidate> discover(InteractionRequest request, InteractionContext context, SkillDefinition skill) {
        String session = context.conversationId();
        if (skill == null || session == null || session.isBlank() || !TaskRouter.currentAttachments(request).isEmpty()
            || !skills.isPublished(skill.id()) || !access.canAccessAgent(request.getUserId(), skill.id())) return List.of();
        var rows = jdbc.queryForList("""
            select final_notification_json from agent_task_latest
            where tenant_id=? and user_id=? and session_id=? and agent_id=?
              and status in ('SUCCESS','NO_PRESENTABLE_RESULT','PARTIAL_SUCCESS')
              and (final_notification_json like '%"reportArchive"%' or final_notification_json like '%"sessionDelivery"%')
            order by create_time desc limit 5
            """, String.class, request.getTenantId(), request.getUserId(), session, skill.id());
        var candidates = new ArrayList<Candidate>();
        for (String row : rows) {
            try {
                var root = json.readTree(row);
                var archive = root.has("sessionDelivery") ? root.path("sessionDelivery") : root.path("reportArchive");
                String run = archive.path("runId").asText("");
                String task = archive.path("taskId").asText("");
                if (run.isBlank() || run.equals(context.requestId())) continue;
                var scope = new KernelDataScope(request.getTenantId(), request.getUserId(), run, session, run, null, Map.of());
                String key = NativeCodingTasks.taskId(scope, "conversation-coding-v1");
                if (!key.equals(task) && !("temporal-" + key).equals(task)) continue;
                candidates.addAll(identity.as(scope, Set.of(READ),
                    () -> eligible(scope, task, archive.path("entryFileId").asText(""))));
            } catch (Exception denied) {
                log.debug("Session archive skipped request={} reason={}", context.requestId(), denied.getClass().getSimpleName());
            }
        }
        return candidates.stream().distinct().limit(16).toList();
    }

    private List<Candidate> eligible(KernelDataScope scope, String task, String entry) {
        var contract = capture.prepared(scope, task);
        if (!scope.conversationId().equals(contract.scope().conversationId())) return List.of();
        var snapshot = capture.requireAuthorized(contract);
        var owner = UserAssetService.Owner.of(scope);
        // Until upstream ACLs can be revalidated, only accept standalone jobs without external inputs.
        if (!(snapshot.get("originalFileIds") instanceof List<?> ids) || ids.size() != 1
            || !("native-empty-input:" + task).equals(assets.get(owner, ids.get(0).toString()).sourceRef())) return List.of();
        if (!entry.isBlank()) coding.deliveryAsset(scope, task, entry);
        assets.checkTaskPreviewDisclosure(scope, new byte[0]);
        var files = assets.list(owner, UserAssetService.Kind.ARTIFACT, task, 100).stream()
            .filter(file -> eligibleFile(scope.runId(), task, file)).map(file -> new Candidate(scope, file)).toList();
        if (entry.isBlank() && !files.isEmpty()) coding.deliveryAsset(scope, task, files.get(0).file().id());
        return files;
    }

    static boolean eligibleFile(String run, String task, UserAssetService.File file) {
        return task.equals(file.taskId()) && run.equals(file.runId()) && file.sealedNativeArtifact()
            && "AVAILABLE".equals(file.state()) && "ARTIFACT".equals(file.kind()) && file.id().length() >= 20
            && file.size() > 0 && file.size() <= 4 * 1024 * 1024
            && file.fileName().matches("(?iu)[\\p{L}0-9 _.()-]{1,100}\\.(csv|json|txt|md|html|tsv)");
    }
}
