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
    private final org.springframework.beans.factory.ObjectProvider<TemplateWorkflowDirectory> directories;

    private record Candidate(KernelDataScope scope, UserAssetService.File file, List<String> inputIds, int deliveryRank) {
        Item item() {
            return new Item(file.id().substring(0, 20), file.fileName(), file.size(), file.createdAt(),
                file.sha256() != null && file.sha256().matches("[0-9a-fA-F]{64}") ? file.sha256().substring(0, 16) : "");
        }
    }

    public List<Item> list(InteractionRequest request, InteractionContext context, SkillDefinition skill) {
        try {
            var visible = discover(request, context, skill);
            var refs = new HashMap<String, String>();
            for (var file : visible) refs.put(file.file().id(), file.item().ref());
            var outlines = new HashMap<String,List<String>>();
            int remaining = 3;
            for (var candidate : visible) {
                var file = candidate.file();
                if (remaining > 0 && file.size() <= 65536 && file.fileName().toLowerCase(Locale.ROOT).endsWith(".json")) {
                    remaining--;
                    outlines.put(file.id(), resultFields(candidate));
                }
            }
            return visible.stream().map(candidate -> {
                var item = candidate.item();
                var inputs = visibleInputs(candidate.inputIds(), refs);
                return new Item(item.ref(), item.name(), item.bytes(), item.createdAt(), item.sha256Prefix(), inputs, candidate.deliveryRank(),
                    outlines.getOrDefault(candidate.file().id(), List.of()));
            }).toList();
        } catch (RuntimeException unavailable) {
            log.warn("Session catalog unavailable request={} reason={}", context.requestId(), unavailable.getClass().getSimpleName());
            return List.of();
        }
    }

    // File names alone do not identify a calculation. Never disclose values during routing.
    private List<String> resultFields(Candidate candidate) {
        var scope = candidate.scope();
        var file = candidate.file();
        try {
            return identity.as(scope, Set.of(READ), () -> {
                if (!file.equals(coding.deliveryAsset(scope, file.taskId(), file.id()))) return List.of();
                byte[] bytes = assets.readTask(scope, file.taskId(), file.id());
                assets.checkTaskPreviewDisclosure(scope, bytes);
                return recordFields(json, bytes);
            });
        } catch (RuntimeException denied) {
            if (Thread.currentThread().isInterrupted() || denied instanceof java.util.concurrent.CancellationException) throw denied;
            return List.of();
        }
    }

    static List<String> recordFields(ObjectMapper mapper, byte[] bytes) {
        if (bytes.length > 65536) return List.of();
        try {
            com.fasterxml.jackson.databind.JsonNode rows = mapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .readTree(bytes);
            if (rows == null || !rows.isArray() || rows.isEmpty() || !rows.get(0).isObject()) return List.of();
            var fields = new ArrayList<String>();
            var keys = rows.get(0).fieldNames();
            while (keys.hasNext() && fields.size() < 8) {
                String key = keys.next();
                if (key.matches("[\\p{L}_][\\p{L}\\p{N}_ .%()-]{0,31}")) fields.add(key);
            }
            for (var row : rows) fields.removeIf(key -> !row.has(key) || row.get(key).isContainerNode());
            return List.copyOf(fields);
        } catch (java.io.IOException invalid) {
            return List.of();
        }
    }

    // Only expose complete source sets inside this request's already authorized window.
    static List<String> visibleInputs(List<String> ids, Map<String, String> visible) {
        if (ids.isEmpty() || !visible.keySet().containsAll(ids)) return List.of();
        if (new HashSet<>(visible.values()).size() != visible.size()) return List.of();
        return ids.stream().map(visible::get).toList();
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
        boolean plain = skill == null && "llm_chat".equals(request.getMode());
        if (session == null || session.isBlank() || !TaskRouter.currentAttachments(request).isEmpty()) return List.of();
        if (!plain && (skill == null || !skills.isPublished(skill.id())
                || !access.canAccessAgent(request.getUserId(), skill.id()))) return List.of();
        String agent = plain ? request.getSkillId() : skill.id();
        if (agent == null || agent.isBlank()) return List.of();
        // Ancestors may predate the visible window. Resolve only from the same owner/session/agent.
        var rows = jdbc.queryForList("""
            select final_notification_json, request_payload_json from agent_task_latest
            where tenant_id=? and user_id=? and session_id=? and agent_id=?
              and status in ('SUCCESS','NO_PRESENTABLE_RESULT','PARTIAL_SUCCESS')
              and (final_notification_json like '%"reportArchive"%' or final_notification_json like '%"sessionDelivery"%')
            order by create_time desc, task_id desc limit 64
            """, request.getTenantId(), request.getUserId(), session, agent);
        var archives = new LinkedHashMap<String,Archive>();
        for (var row : rows) {
            try {
                var prior = json.readTree(Objects.toString(row.get("request_payload_json"),"{}")).path("request");
                if (!sameMode(plain, agent, prior)) continue;
                var root = json.readTree((String)row.get("final_notification_json"));
                var ref = root.has("sessionDelivery") ? root.path("sessionDelivery") : root.path("reportArchive");
                String run = ref.path("runId").asText("");
                String task = ref.path("taskId").asText("");
                if (run.isBlank() || run.equals(context.requestId())) continue;
                var scope = new KernelDataScope(request.getTenantId(), request.getUserId(), run, session, run, null, Map.of());
                // Plain model chat has no maintained Agent and can only reuse its own isolated coding deliveries.
                if (plain && (!root.has("sessionDelivery") || !matches(scope,task,"conversation-coding-v1"))) continue;
                archives.putIfAbsent(task, new Archive(scope, task, ref.path("entryFileId").asText("")));
            } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
                log.debug("Skipped malformed session archive request={}", context.requestId());
            }
        }
        var graph = new Lineage();
        var inputsByTask = new HashMap<String, List<String>>();
        var candidates = new ArrayList<Candidate>();
        var batchRanks = new LinkedHashMap<String, Integer>();
        for (var archive : archives.values().stream().limit(16).toList()) {
            try {
                graph.verify(archive.task(), task -> parents(archives.get(task), agent, inputsByTask));
                var scope = archive.scope();
                var files = assets.list(UserAssetService.Owner.of(scope), UserAssetService.Kind.ARTIFACT, archive.task(), 100)
                    .stream().filter(file -> eligibleFile(scope.runId(), archive.task(), file)).toList();
                if (files.isEmpty()) continue;
                identity.as(scope, Set.of(READ), () -> coding.deliveryAsset(scope, archive.task(),
                    archive.entry().isBlank() ? files.get(0).id() : archive.entry()));
                // Rank only visible deliveries, never count denied tasks or expose their identifiers.
                int rank = batchRanks.computeIfAbsent(archive.task(), ignored -> batchRanks.size() + 1);
                var inputIds = inputsByTask.getOrDefault(archive.task(), List.of());
                files.forEach(file -> candidates.add(new Candidate(scope, file, inputIds, rank)));
            } catch (RuntimeException denied) {
                if (Thread.currentThread().isInterrupted() || denied instanceof java.util.concurrent.CancellationException) throw denied;
                log.debug("Session archive skipped request={} reason={}", context.requestId(), denied.getClass().getSimpleName());
            }
        }
        candidates.sort(Comparator.comparingLong((Candidate candidate) -> candidate.file().createdAt())
            .reversed().thenComparing(candidate -> candidate.file().id()));
        return catalogWindow(candidates, candidate -> candidate.file().fileName());
    }

    // Newest archive first. Keep earlier versions in the remaining catalog slots.
    static <T> List<T> catalogWindow(List<T> candidates, java.util.function.Function<T, String> name) {
        var latest = new LinkedHashMap<String, T>();
        var earliest = new LinkedHashMap<String, T>();
        for (T candidate : candidates) {
            var key = name.apply(candidate);
            latest.putIfAbsent(key, candidate);
            earliest.put(key, candidate);
        }
        // Reserve endpoints before filling remaining slots with intermediate revisions.
        // Keep the existing newest-first ordering within the selected history.
        var selected = java.util.stream.Stream.concat(
                java.util.stream.Stream.concat(latest.values().stream(), earliest.values().stream()),
                candidates.stream()).distinct().limit(16).collect(java.util.stream.Collectors.toSet());
        return java.util.stream.Stream.concat(latest.values().stream(), candidates.stream())
            .filter(selected::contains).distinct().toList();
    }

    private record Archive(KernelDataScope scope, String task, String entry) {}

    // Per discovery or mount only. A shared ancestor must never carry authorization across requests.
    static final class Lineage {
        private final Set<String> visiting = new HashSet<>();
        private final Map<String,Integer> heights = new HashMap<>();
        private int remaining = 32;

        int verify(String task, java.util.function.Function<String,List<String>> parents) {
            if (heights.containsKey(task)) return heights.get(task);
            if (visiting.size() >= 8 || --remaining < 0 || !visiting.add(task)) throw new SecurityException();
            try {
                int height = 1;
                for (String parent : parents.apply(task)) height = Math.max(height, 1 + verify(parent, parents));
                if (height > 8) throw new SecurityException();
                heights.put(task, height);
                return height;
            } finally {
                visiting.remove(task);
            }
        }
    }

    private List<String> parents(Archive archive, String agent, Map<String, List<String>> inputsByTask) {
        if (archive == null) throw new SecurityException();
        var scope = archive.scope();
        var task = archive.task();
        return identity.as(scope, Set.of(READ), () -> {
            var contract = capture.prepared(scope, task);
            var origin = contract.scope();
            if (!task.equals(contract.taskId()) || !scope.tenantId().equals(origin.tenantId())
                || !scope.userId().equals(origin.userId()) || !scope.runId().equals(origin.runId())
                || !scope.conversationId().equals(origin.conversationId())) throw new SecurityException();
            var inputs = capture.continuationInputs(contract);
            assets.checkTaskPreviewDisclosure(scope, new byte[0]);
            if (inputs.isEmpty()) throw new SecurityException();
            var owner = UserAssetService.Owner.of(scope);
            if (!matches(scope, task, "conversation-coding-v1")) {
                if (!matches(scope, task, "primary-data-analysis-visual-v1")
                    && !matches(scope, task, "primary-data-analysis-v1")) throw new SecurityException();
                var files = inputs.stream().map(i -> assets.get(owner, i.assetId())).toList();
                WorkflowSnapshotLineage.require(contract, agent, files, directories.getObject());
                return List.<String>of();
            }
            if (inputs.size() > MAX_SELECTION) throw new SecurityException();
            var parents = new ArrayList<String>();
            for (var input : inputs) {
                var file = assets.get(owner, input.assetId());
                // continuationInputs already reverified the owner-bound original and frozen digest.
                if (uploadedRoot(file, input.sha256())) continue;
                if (inputs.size() == 1 && task.equals(file.taskId()) && scope.runId().equals(file.runId())
                    && "DATASET".equals(file.kind()) && ("native-empty-input:" + task).equals(file.sourceRef())) continue;
                if (file.taskId() == null || file.runId() == null || !eligibleFile(file.runId(), file.taskId(), file))
                    throw new SecurityException();
                var parent = new KernelDataScope(scope.tenantId(), scope.userId(), file.runId(),
                    scope.conversationId(), file.runId(), null, Map.of());
                identity.as(parent, Set.of(READ), () -> {
                    if (!file.equals(coding.deliveryAsset(parent, file.taskId(), file.id()))) throw new SecurityException();
                    return file.id();
                });
                parents.add(file.taskId());
            }
            if (!parents.isEmpty())
                inputsByTask.put(task, inputs.stream().map(i -> i.assetId()).toList());
            return List.copyOf(parents);
        });
    }

    static boolean sameMode(boolean plain, String agent, com.fasterxml.jackson.databind.JsonNode prior) {
        String mode = prior.path("mode").asText("");
        if (!plain) return !"llm_chat".equalsIgnoreCase(mode);
        return "llm_chat".equals(mode) && agent.equals(prior.path("agentId").asText())
            && agent.equals(prior.path("skillId").asText(agent));
    }

    static boolean uploadedRoot(UserAssetService.File file, String frozenDigest) {
        return UserAssetService.isUserManaged(file) && "AVAILABLE".equals(file.state())
            && frozenDigest != null && frozenDigest.matches("[a-f0-9]{64}") && frozenDigest.equals(file.sha256());
    }

    private static boolean matches(KernelDataScope scope, String task, String request) {
        String key = NativeCodingTasks.taskId(scope, request);
        return key.equals(task) || ("temporal-" + key).equals(task);
    }

    static boolean eligibleFile(String run, String task, UserAssetService.File file) {
        return task.equals(file.taskId()) && run.equals(file.runId()) && file.sealedNativeArtifact()
            && "AVAILABLE".equals(file.state()) && "ARTIFACT".equals(file.kind()) && file.id().length() >= 20
            && file.size() > 0 && file.size() <= 4 * 1024 * 1024
            && file.fileName().matches("(?iu)[\\p{L}0-9 _.()-]{1,100}\\.(csv|json|txt|md|html|tsv|parquet)");
    }
}
