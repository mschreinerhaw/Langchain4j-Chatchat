package com.chatchat.api.runtime.evidence;

import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.analysis.evidence.*;
import com.chatchat.common.runtime.analysis.execution.AdaptiveAnalysisController.Decision;
import com.chatchat.common.runtime.analysis.execution.AdaptiveAnalysisController;
import com.chatchat.common.runtime.analysis.execution.AnalysisExecutionOutcome;
import com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent;
import com.chatchat.common.runtime.analysis.model.AnalysisContext;
import com.chatchat.common.runtime.analysis.recovery.EvidenceGap;
import com.chatchat.common.runtime.analysis.spi.AnalysisProgressPort;
import com.chatchat.common.runtime.evidence.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Immutable facts plus a durable revision-driven controller journal. All mutations serialize on the owner partition. */
@Component
public class JdbcRuntimeEvidenceStore implements EvidenceStorePort, AnalysisProgressPort, AtomicRuntimeExecutionCheckpointPort {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int PAYLOAD_CLEANUP_PAGE_SIZE = 32;
    private record PayloadCleanupPage(String lastId, int removed, boolean hasMore) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final ThreadLocal<String> atomicExecutionPartition=new ThreadLocal<>();
    // Maintenance cursor only; losing it repeats a safe scan, never an execution.
    private String payloadCleanupCursor = "";

    public JdbcRuntimeEvidenceStore(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.mapper = mapper.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout(30);
    }

    @Override public Optional<String> readExecutionCheckpoint(KernelDataScope scope, String key) {
        if (entry(entryId(partition(scope), "EXEC_CHECKPOINT", key)).isEmpty()) return Optional.empty();
        // Manifest and chunks share the owner lock with CAS and payload maintenance.
        return locked(scope, () -> readExecutionCheckpointLocked(scope, key));
    }

    private Optional<String> readExecutionCheckpointLocked(KernelDataScope scope, String key) {
        var row = entry(entryId(partition(scope), "EXEC_CHECKPOINT", key));
        if (row.isEmpty()) return Optional.empty();
        verify(row);
        var envelope = decode(row.get("record_json"), Map.class);
        if (!key.equals(envelope.get("key"))) throw new IllegalStateException("Execution checkpoint identity is invalid");
        if ("runtime_execution_checkpoint.v1".equals(envelope.get("schemaVersion")))
            return Optional.of((String)envelope.get("value"));
        if (!"runtime_execution_checkpoint.v2".equals(envelope.get("schemaVersion")))
            throw new IllegalStateException("Execution checkpoint version is invalid");
        String checksum = (String)envelope.get("contentSha256");
        int count = ((Number)envelope.get("chunkCount")).intValue();
        if (count <= 0) throw new IllegalStateException("Execution checkpoint chunks are invalid");
        var content = new StringBuilder();
        // Bound each query, and restore manifest order independently of the database's row order.
        for (int offset = 0; offset < count;) {
            int batch = Math.min(32, count - offset);
            var ids = new String[batch];
            for (int i = 0; i < batch; i++)
                ids[i] = entryId(partition(scope), "EXEC_PAYLOAD", checksum + ":" + (offset + i));
            var chunks = new HashMap<String,Map<String,Object>>();
            String slots = String.join(",", Collections.nCopies(batch, "?"));
            for (var chunk : jdbc.queryForList("select * from runtime_evidence_entry where id in (" + slots + ")", (Object[]) ids))
                chunks.put((String)chunk.get("id"), chunk);
            for (String id : ids) {
                int index = offset++;
                var chunk = chunks.get(id);
                if (chunk == null) throw new IllegalStateException("Execution checkpoint payload is missing");
                verify(chunk);
                var payload = decode(chunk.get("record_json"), Map.class);
                if (!checksum.equals(payload.get("contentSha256")) || ((Number)payload.get("index")).intValue() != index)
                    throw new IllegalStateException("Execution checkpoint payload identity is invalid");
                content.append((String)payload.get("value"));
            }
        }
        if (!checksum.equals(hash(content.toString()))) throw new IllegalStateException("Execution checkpoint payload checksum is invalid");
        return Optional.of(content.toString());
    }

    @Override public boolean compareAndSetExecutionCheckpoint(KernelDataScope scope, String key, String expectedJson, String nextJson) {
        if (nextJson == null) throw new IllegalArgumentException("Execution checkpoint value is required");
        return locked(scope, () -> {
            var current = readExecutionCheckpointLocked(scope, key).orElse(null);
            if (!Objects.equals(current, expectedJson)) return false;
            writeExecutionCheckpointLocked(scope, key, current, nextJson);
            return true;
        });
    }

    @Override public Map<String,String> executionCheckpointPage(KernelDataScope scope, String prefix, String after, int limit) {
        if (prefix == null || !prefix.endsWith(":") || after == null || !after.startsWith(prefix) || limit < 1 || limit > 256)
            throw new IllegalArgumentException("Execution checkpoint page bounds are invalid");
        String pattern = prefix.replace("!","!!").replace("%","!%").replace("_","!_")+"%";
        return locked(scope, () -> {
            List<String> keys = jdbc.queryForList(
                "select entry_id from runtime_evidence_entry where partition_id=? and entry_kind='EXEC_CHECKPOINT' "
                    + "and entry_id>? and entry_id like ? escape '!' order by entry_id limit ?",
                String.class, partition(scope), after, pattern, limit);
            var result = new LinkedHashMap<String,String>();
            for (String key:keys)
                result.put(key,readExecutionCheckpointLocked(scope,key).orElseThrow());
            return Collections.unmodifiableMap(result);
        });
    }

    @Override public String mutateExecutionCheckpoint(KernelDataScope scope, String key,
                                                       java.util.function.UnaryOperator<String> mutation) {
        Objects.requireNonNull(mutation, "mutation");
        return locked(scope, () -> {
            String current = readExecutionCheckpointLocked(scope, key).orElse(null);
            String next = Objects.requireNonNull(mutation.apply(current), "checkpoint mutation result");
            if (!Objects.equals(current, next)) writeExecutionCheckpointLocked(scope, key, current, next);
            return next;
        });
    }

    private void writeExecutionCheckpointLocked(KernelDataScope scope, String key, String current, String next) {
        String id = entryId(partition(scope), "EXEC_CHECKPOINT", key);
        Map<String, Object> previous = entry(id);
        long revision = advance(partition(scope));
        long now = System.currentTimeMillis();
        String body = executionCheckpointBody(scope, key, next, revision, now);
        if (current == null) jdbc.update("insert into runtime_evidence_entry (id,partition_id,entry_kind,entry_id,revision,stored_at,occurred_at,sha256,record_json) values (?,?,?,?,?,?,?,?,?)",
            id, partition(scope), "EXEC_CHECKPOINT", key, revision, now, now, hash(body + "\u0000"), body);
        else if (jdbc.update("update runtime_evidence_entry set revision=?,stored_at=?,sha256=?,record_json=? where id=? and revision=?",
            revision, now, hash(body + "\u0000"), body, id, number(previous, "revision")) != 1)
            throw new IllegalStateException("Execution checkpoint revision conflict");
    }

    /** Chunk payload and manifest commit in the same owner transaction; ordinary evidence limits stay unchanged. */
    private String executionCheckpointBody(KernelDataScope scope, String key, String value, long revision, long now) {
        String inline;
        try { inline = mapper.writeValueAsString(Map.of("schemaVersion", "runtime_execution_checkpoint.v1", "key", key, "value", value)); }
        catch (com.fasterxml.jackson.core.JsonProcessingException failure) { throw new IllegalArgumentException("Execution checkpoint cannot be encoded", failure); }
        if (inline.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES) return inline;
        String checksum = hash(value);
        // Even an escaped UTF-16 code unit fits within the existing per-row JSON byte limit.
        int chunkCharacters = MAX_BYTES / 16;
        int count = 0;
        for (int offset = 0; offset < value.length();) {
            int end = Math.min(value.length(), offset + chunkCharacters);
            if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) end--;
            String chunkKey = checksum + ":" + count;
            String id = entryId(partition(scope), "EXEC_PAYLOAD", chunkKey);
            String body = json(Map.of("contentSha256", checksum, "index", count, "value", value.substring(offset, end)));
            var existing = entry(id);
            if (existing.isEmpty()) jdbc.update("insert into runtime_evidence_entry (id,partition_id,entry_kind,entry_id,revision,stored_at,occurred_at,sha256,record_json) values (?,?,?,?,?,?,?,?,?)",
                id, partition(scope), "EXEC_PAYLOAD", chunkKey, revision, now, now, hash(body + "\u0000"), body);
            else {
                verify(existing);
                if (!body.equals(existing.get("record_json"))) throw new IllegalStateException("Execution payload is immutable");
            }
            count++; offset = end;
        }
        return json(Map.of("schemaVersion", "runtime_execution_checkpoint.v2", "key", key,
            "contentSha256", checksum, "chunkCount", count));
    }

    @Override public synchronized int cleanupUnreferencedExecutionPayloads() {
        int removed = 0;
        var partitions = jdbc.queryForList("select p.* from runtime_evidence_partition p where p.id>? and exists (select 1 from runtime_evidence_entry e where e.partition_id=p.id and e.entry_kind='EXEC_PAYLOAD') order by p.id limit 128", payloadCleanupCursor);
        for (var owner : partitions) {
            var scope = new KernelDataScope((String)owner.get("tenant_id"), (String)owner.get("user_id"), null, null,
                (String)owner.get("run_id"), null, Map.of());
            var page = new PayloadCleanupPage("", 0, true);
            while (page.hasMore()) {
                String after = page.lastId();
                page = locked(scope, () -> cleanupPayloadPage(scope, after));
                removed += page.removed();
            }
            payloadCleanupCursor = (String)owner.get("id");
        }
        if (partitions.size() < 128) payloadCleanupCursor = "";
        return removed;
    }

    private PayloadCleanupPage cleanupPayloadPage(KernelDataScope scope, String after) {
        String owner = partition(scope);
        // A checkpoint may change between pages. Recheck its references under the
        // same owner lock used by reads and writes before deleting this page.
        var referenced = new HashSet<String>();
        for (var row : jdbc.queryForList("select * from runtime_evidence_entry where partition_id=? and entry_kind='EXEC_CHECKPOINT'", owner)) {
            verify(row);
            var manifest = decode(row.get("record_json"), Map.class);
            if ("runtime_execution_checkpoint.v2".equals(manifest.get("schemaVersion"))) referenced.add((String)manifest.get("contentSha256"));
            else if (!"runtime_execution_checkpoint.v1".equals(manifest.get("schemaVersion")))
                throw new IllegalStateException("Cannot clean payloads referenced by an unknown checkpoint protocol");
        }
        var rows = jdbc.queryForList(
            "select * from runtime_evidence_entry where partition_id=? and entry_kind='EXEC_PAYLOAD' and id>? order by id limit ?",
            owner, after, PAYLOAD_CLEANUP_PAGE_SIZE);
        int removed = 0;
        String lastId = after;
        for (var row : rows) {
            verify(row);
            lastId = (String)row.get("id");
            var chunk = decode(row.get("record_json"), Map.class);
            if (!referenced.contains((String)chunk.get("contentSha256")))
                removed += jdbc.update("delete from runtime_evidence_entry where id=?", lastId);
        }
        if (removed > 0) advance(owner);
        return new PayloadCleanupPage(lastId, removed, rows.size() == PAYLOAD_CLEANUP_PAGE_SIZE);
    }

    /** A source digest does not publish its body as an evidence row. Callers retain
     * their source/file limits; register still enforces MAX_BYTES on stored records. */
    public String contentHash(Map<String, Object> payload) {
        try { return hash(mapper.writeValueAsString(payload)); }
        catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalArgumentException("Runtime evidence cannot be encoded",failure);
        }
    }

    /** Compatibility for a verified stored receipt whose original embedded record used
     * declaration order. Decoding preserves that wire order; require its exact old digest,
     * never replace the stored hash or change the normal source hashing policy. */
    public String contentHashInPersistedOrder(Map<String,Object> payload) {
        // EvidenceRecord copies the outer map; restore its known canonical order,
        // while preserving nested declaration order from the stored JSON.
        try {return hash(mapper.copy().disable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(new TreeMap<>(payload)));}
        catch(com.fasterxml.jackson.core.JsonProcessingException invalid) {throw new IllegalArgumentException("Stored receipt cannot be encoded",invalid);}
    }

    @Override public EvidenceRegistration register(EvidenceRecord record, EvidenceLineage lineage) {
        validate(record, lineage);
        return locked(record.scope(), () -> registerLocked(record, lineage));
    }

    /** Publishes a verified coding batch, its bundle, and the stage transition under one owner lock. */
    public EvidenceSnapshot commitCodingEvidence(KernelDataScope scope, String checkpointKey,
            String verifiedJson, String committedJson, List<EvidenceRecord> records,
            List<EvidenceLineage> lineages, String bundleId, List<String> bundleEvidenceIds,
            Map<String, Object> bundleMetadata) {
        if (records == null || lineages == null || records.size() != lineages.size() || records.isEmpty())
            throw new IllegalArgumentException("A nonempty aligned coding evidence batch is required");
        for (int i = 0; i < records.size(); i++) {
            validate(records.get(i), lineages.get(i));
            if (!partition(scope).equals(partition(records.get(i).scope())))
                throw new SecurityException("Coding evidence crosses the owner partition");
        }
        if (verifiedJson == null || committedJson == null) throw new IllegalArgumentException("Evidence stage is required");
        return locked(scope, () -> {
            String current = readExecutionCheckpointLocked(scope, checkpointKey).orElse(null);
            if (committedJson.equals(current)) return snapshotLocked(scope, bundleId,
                bundleEvidenceIds, bundleMetadata);
            if (!verifiedJson.equals(current)) throw new IllegalStateException("Coding evidence is not verified");
            for (int i = 0; i < records.size(); i++) registerLocked(records.get(i), lineages.get(i));
            EvidenceSnapshot bundle = snapshotLocked(scope, bundleId, bundleEvidenceIds, bundleMetadata);
            writeExecutionCheckpointLocked(scope, checkpointKey, current, committedJson);
            return bundle;
        });
    }

    private EvidenceRegistration registerLocked(EvidenceRecord record, EvidenceLineage lineage) {
        String partition = partition(record.scope());
        String id = entryId(partition, "EVIDENCE", record.evidenceId());
        var existing = entry(id);
        if (!existing.isEmpty()) {
            verify(existing);
            EvidenceRecord stored = decode(existing.get("record_json"), EvidenceRecord.class);
            EvidenceLineage oldLineage = decode(existing.get("lineage_json"), EvidenceLineage.class);
            if (!stored.contentSha256().equals(record.contentSha256())
                || !stored.evidenceType().equals(record.evidenceType())
                || !stored.sourceNode().equals(record.sourceNode())
                || !stored.metadata().equals(record.metadata())
                || !oldLineage.equals(lineage))
                throw new IllegalArgumentException("Evidence identity is immutable; use a new version ID");
            return receipt(record, number(existing, "revision"), number(existing, "stored_at"));
        }
        for (String parent : lineage.parentEvidenceIds()) {
            if (parent.equals(record.evidenceId()) || find(record.scope(), parent).isEmpty())
                throw new IllegalArgumentException("Evidence parent must already exist in the same owner partition");
        }
        long revision = advance(partition);
        long now = System.currentTimeMillis();
        String body = json(record);
        String lineageBody = json(lineage);
        jdbc.update("insert into runtime_evidence_entry (id,partition_id,entry_kind,entry_id,revision,stored_at,occurred_at,evidence_type,source_node,sha256,record_json,lineage_json) values (?,?,?,?,?,?,?,?,?,?,?,?)",
            id, partition, "EVIDENCE", record.evidenceId(), revision, now, record.occurredAtEpochMs(),
            record.evidenceType(), record.sourceNode(), hash(body + "\u0000" + lineageBody), body, lineageBody);
        return receipt(record, revision, now);
    }

    private void validate(EvidenceRecord record, EvidenceLineage lineage) {
        partition(record.scope());
        if (lineage == null || !record.evidenceId().equals(lineage.evidenceId())
            || !partition(record.scope()).equals(partition(lineage.scope())))
            throw new IllegalArgumentException("Evidence and lineage must share an identity and owner partition");
        if (record.evidenceId().length() > 256 || !record.contentSha256().equals(contentHash(record.payload())))
            throw new IllegalArgumentException("Evidence content digest is invalid");
        if (record.payloadReference() != null)
            throw new IllegalArgumentException("External payload references require a governed payload adapter");
        json(record);
    }

    @Override public Optional<EvidenceRecord> find(KernelDataScope scope, String evidenceId) {
        return read(scope, "EVIDENCE", evidenceId, EvidenceRecord.class);
    }

    @Override public Optional<EvidenceLineage> lineage(KernelDataScope scope, String evidenceId) {
        var row = entry(entryId(partition(scope), "EVIDENCE", evidenceId));
        if (row.isEmpty()) return Optional.empty();
        verify(row);
        return Optional.of(decode(row.get("lineage_json"), EvidenceLineage.class));
    }

    @Override public List<EvidenceRecord> query(EvidenceQuery query) {
        // Filter before limiting so a newer unrelated node cannot hide matching evidence.
        List<Object> args = new ArrayList<>(List.of(partition(query.scope()), query.occurredAfterEpochMs(), query.occurredBeforeEpochMs()));
        String sql = "select * from runtime_evidence_entry where partition_id=? and entry_kind='EVIDENCE' and occurred_at>=? and occurred_at<=?";
        if (!query.evidenceTypes().isEmpty()) {
            sql += " and evidence_type in (" + String.join(",", Collections.nCopies(query.evidenceTypes().size(), "?")) + ")";
            args.addAll(query.evidenceTypes());
        }
        if (!query.sourceNodes().isEmpty()) {
            sql += " and source_node in (" + String.join(",", Collections.nCopies(query.sourceNodes().size(), "?")) + ")";
            args.addAll(query.sourceNodes());
        }
        sql += " order by revision desc limit ?";
        args.add(query.limit());
        return jdbc.queryForList(sql, args.toArray()).stream().map(row -> {
            verify(row);
            return decode(row.get("record_json"), EvidenceRecord.class);
        }).filter(record -> query.evidenceTypes().isEmpty() || query.evidenceTypes().contains(record.evidenceType()))
            .filter(record -> query.sourceNodes().isEmpty() || query.sourceNodes().contains(record.sourceNode()))
            .filter(record -> record.occurredAtEpochMs() >= query.occurredAfterEpochMs()
                && record.occurredAtEpochMs() <= query.occurredBeforeEpochMs())
            .limit(query.limit()).toList();
    }

    @Override public EvidenceSnapshot createSnapshot(KernelDataScope scope, String snapshotId,
            List<String> evidenceIds, Map<String, Object> metadata) {
        return locked(scope, () -> snapshotLocked(scope, snapshotId, evidenceIds, metadata));
    }

    private EvidenceSnapshot snapshotLocked(KernelDataScope scope, String snapshotId,
            List<String> evidenceIds, Map<String, Object> metadata) {
            var old = snapshot(scope, snapshotId);
            List<String> ids = evidenceIds == null ? List.of() : evidenceIds.stream().distinct().toList();
            if (old.isPresent()) {
                if (!old.get().evidenceIds().equals(ids) || !old.get().metadata().equals(metadata == null ? Map.of() : metadata))
                    throw new IllegalArgumentException("Snapshot identity is immutable");
                return old.get();
            }
            if (snapshotId == null || snapshotId.length() > 256 || ids.size() > 10_000)
                throw new IllegalArgumentException("Snapshot exceeds limits");
            ids.forEach(id -> find(scope, id).orElseThrow(() -> new IllegalArgumentException("Snapshot evidence not found")));
            long revision = advance(partition(scope));
            var snapshot = new EvidenceSnapshot(null, snapshotId, scope, revision, ids, System.currentTimeMillis(), metadata);
            String body = json(snapshot);
            jdbc.update("insert into runtime_evidence_entry (id,partition_id,entry_kind,entry_id,revision,stored_at,occurred_at,sha256,record_json) values (?,?,?,?,?,?,?,?,?)",
                entryId(partition(scope), "SNAPSHOT", snapshotId), partition(scope), "SNAPSHOT", snapshotId,
                revision, snapshot.createdAtEpochMs(), snapshot.createdAtEpochMs(), hash(body + "\u0000"), body);
            return snapshot;
    }

    @Override public Optional<EvidenceSnapshot> snapshot(KernelDataScope scope, String snapshotId) {
        return read(scope, "SNAPSHOT", snapshotId, EvidenceSnapshot.class);
    }

    @Override public boolean delete(KernelDataScope scope, String evidenceId) {
        return locked(scope, () -> {
            for (var row : jdbc.queryForList("select * from runtime_evidence_entry where partition_id=? and entry_kind in ('EVIDENCE','SNAPSHOT')", partition(scope))) {
                verify(row);
                boolean referenced = "SNAPSHOT".equals(row.get("entry_kind"))
                    ? decode(row.get("record_json"), EvidenceSnapshot.class).evidenceIds().contains(evidenceId)
                    : decode(row.get("lineage_json"), EvidenceLineage.class).parentEvidenceIds().contains(evidenceId);
                if (referenced) throw new IllegalStateException("Referenced evidence cannot be deleted");
            }
            int changed = jdbc.update("delete from runtime_evidence_entry where id=?", entryId(partition(scope), "EVIDENCE", evidenceId));
            if (changed > 0) advance(partition(scope));
            return changed > 0;
        });
    }

    @Override public State start(KernelDataScope scope, int maxRounds) {
        return locked(scope, () -> {
            var current = state(scope).orElseThrow();
            if (current.rounds() > 0) return new State(false, current.rounds(), current.maxRounds(),
                current.revision(), current.consumedRevision(), current.action(), "RUN_ALREADY_STARTED");
            jdbc.update("update runtime_evidence_partition set analysis_rounds=1,max_rounds=?,analysis_action='EXECUTE',analysis_reason='PRIMARY_ANALYSIS' where id=?",
                Math.max(1, AdaptiveAnalysisController.boundedRounds(maxRounds)), partition(scope));
            return admitted(scope);
        });
    }

    @Override public State observe(AnalysisContext context, AnalysisExecutionOutcome outcome,
            List<EvidenceGap> gaps, int round, Decision decision) {
        return locked(context.kernelScope(), () -> {
            KernelDataScope scope = context.kernelScope();
            var current = state(scope).orElseThrow();
            if (current.rounds() != round || !"EXECUTE".equals(current.action()))
                throw new IllegalStateException("Observation requires its reserved round");
            Map<String, List<String>> ids = new LinkedHashMap<>();
            List<String> fingerprints = new ArrayList<>();
            List<String> snapshotIds = new ArrayList<>();
            for (AnalysisEvidence evidence : outcome.evidenceBundle().evidence()) {
                Map<String, Object> payload = Map.of("content", evidence.content(), "attributes", evidence.attributes());
                String versionId = versionId(evidence, outcome);
                ids.computeIfAbsent(evidence.evidenceId(), ignored -> new ArrayList<>()).add(versionId);
                snapshotIds.add(versionId);
                fingerprints.add(effectiveObservationIdentity(evidence, outcome));
            }
            // Facts remain immutable. Computations are inserted after their source facts.
            List<AnalysisEvidence> ordered = new ArrayList<>(outcome.evidenceBundle().evidence());
            ordered.sort(Comparator.comparing(e -> e instanceof ComputationEvidence ? 1 : 0));
            for (AnalysisEvidence evidence : ordered) {
                Map<String, Object> payload = Map.of("content", evidence.content(), "attributes", evidence.attributes());
                String digest = contentHash(payload);
                String id = versionId(evidence, outcome);
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("originalEvidenceId", evidence.evidenceId());
                metadata.put("skillId", evidence.attributes().getOrDefault("skillId", context.skillId()));
                metadata.put("verified", verified(evidence, outcome));
                if (evidence instanceof DocumentAnalysisEvidence document) metadata.put("documentId", document.documentId());
                if (evidence instanceof ToolAnalysisEvidence tool) metadata.put("toolName", tool.toolName());
                if (evidence instanceof StructuredDataEvidence && evidence.attributes().get("sourceTool") instanceof String tool)
                    metadata.put("toolName", tool);
                String node = evidence.capability().name();
                var record = new EvidenceRecord(null, id, scope, evidence.capability().name(), node,
                    digest, payload, null, System.currentTimeMillis(), metadata);
                List<String> parents = evidence instanceof ComputationEvidence computation
                    ? computation.inputEvidenceIds().stream().flatMap(parent -> {
                        if (!ids.containsKey(parent)) throw new IllegalArgumentException("Computation source evidence is missing");
                        return ids.get(parent).stream();
                    }).distinct().toList() : List.of();
                var lineage = new EvidenceLineage(null, id, scope, parents, run(scope), node,
                    evidence instanceof ToolAnalysisEvidence tool ? tool.invocationId() : null, Map.of());
                validate(record, lineage);
                registerLocked(record, lineage);
            }
            Collections.sort(fingerprints);
            String fingerprint = hash(json(Map.of("evidence", fingerprints.stream().distinct().toList(),
                "gaps", gaps.stream().map(this::json).distinct().sorted().toList())));
            String previous = (String) jdbc.queryForMap("select observation_hash from runtime_evidence_partition where id=?", partition(scope)).get("observation_hash");
            boolean changed = !fingerprint.equals(previous);
            String action = decision.action().name();
            String reason = decision.reason();
            boolean modelDirected = ModelAnalysisIntent.active(outcome.metadata());
            if (!modelDirected && !changed && "RECOVER".equals(action)) { action = "STOP"; reason = "NO_NEW_EVIDENCE"; }
            if ("RECOVER".equals(action) && round >= current.maxRounds()) { action = "STOP"; reason = "BUDGET_EXHAUSTED"; }
            var snapshotMetadata = new LinkedHashMap<String,Object>(Map.of("round", round, "action", action, "reason", reason,
                "planId", outcome.plan() == null ? "" : outcome.plan().planId(),
                "workflowType", outcome.workflowType().name(),
                "gapReasons", gaps.stream().map(gap -> gap.reason().name()).toList()));
            if (modelDirected) for (String key : List.of("modelAnalysisProtocol", "modelDecision", "executionState",
                "executionStopReason", "publicationState", "modelPublicationRequest", "modelEvidenceSnapshotRef", "modelNativeReportDraft"))
                if (outcome.metadata().containsKey(key)) snapshotMetadata.put(key, outcome.metadata().get(key));
            if (modelDirected && "BUDGET_EXHAUSTED".equals(reason)) {
                snapshotMetadata.put("executionState", "STOPPED");
                snapshotMetadata.put("executionStopReason", "RESOURCE_BUDGET_EXHAUSTED");
                snapshotMetadata.put("publicationState", "NOT_REQUESTED");
            }
            snapshotLocked(scope, "analysis-round-" + round, snapshotIds.stream().distinct().sorted().toList(), snapshotMetadata);
            jdbc.update("update runtime_evidence_partition set observation_hash=?,observation_revision=observation_revision+?,analysis_action=?,analysis_reason=?,terminal=? where id=?",
                fingerprint, changed || modelDirected ? 1 : 0, action, reason, !"RECOVER".equals(action), partition(scope));
            return admitted(scope);
        });
    }

    @Override public State reserveRecovery(KernelDataScope scope, long expectedRevision) {
        return locked(scope, () -> {
            State state = state(scope).orElseThrow();
            if (!"RECOVER".equals(state.action()) || state.revision() != expectedRevision
                || state.revision() <= state.consumedRevision() || state.rounds() >= state.maxRounds())
                return new State(false, state.rounds(), state.maxRounds(), state.revision(),
                    state.consumedRevision(), "STOP", "WAKE_NOT_ADMITTED");
            jdbc.update("update runtime_evidence_partition set consumed_revision=?,analysis_rounds=analysis_rounds+1,analysis_action='EXECUTE',analysis_reason='EVIDENCE_REVISION' where id=?",
                expectedRevision, partition(scope));
            return admitted(scope);
        });
    }

    @Override public void stop(KernelDataScope scope, String reason) {
        locked(scope, () -> jdbc.update("update runtime_evidence_partition set terminal=true,analysis_action='STOP',analysis_reason=? where id=?",
            reason, partition(scope)));
    }

    @Override public Optional<State> state(KernelDataScope scope) {
        return jdbc.queryForList("select * from runtime_evidence_partition where id=?", partition(scope)).stream()
            .findFirst().map(row -> new State(false, (int) number(row, "analysis_rounds"), (int) number(row, "max_rounds"),
                number(row, "observation_revision"), number(row, "consumed_revision"),
                (String) row.get("analysis_action"), (String) row.get("analysis_reason")));
    }

    private State admitted(KernelDataScope scope) {
        State s = state(scope).orElseThrow();
        return new State(true, s.rounds(), s.maxRounds(), s.revision(), s.consumedRevision(), s.action(), s.reason());
    }

    private <T> T locked(KernelDataScope scope, Supplier<T> work) {
        String id = partition(scope);
        var atomic=atomicExecutionPartition.get();
        if(atomic!=null){if(!atomic.equals(id))throw new SecurityException("Atomic execution transaction cannot cross owner partitions");return work.get();}
        // Creation is its own transaction: a competing insert cannot poison the subsequent lock transaction.
        try {
            tx.execute(status -> {
                if (jdbc.queryForObject("select count(*) from runtime_evidence_partition where id=?", Integer.class, id) == 0)
                    jdbc.update("insert into runtime_evidence_partition (id,tenant_id,user_id,run_id,revision,analysis_rounds,max_rounds,observation_revision,consumed_revision,terminal) values (?,?,?,?,0,0,3,0,0,false)",
                        id, scope.tenantId(), scope.userId(), run(scope));
                return null;
            });
        } catch (DuplicateKeyException concurrentCreate) { /* winner created the same immutable partition */ }
        return tx.execute(status -> {
            jdbc.queryForObject("select id from runtime_evidence_partition where id=? for update", String.class, id);
            return work.get();
        });
    }
    /** Trusted composition of existing checkpoints/evidence for one owner run.
     * The original partition lock and REQUIRES_NEW transaction remain the
     * authority; nested work in this scope joins it rather than self-deadlocking.
     */
    @Override public <T>T atomicExecutionCheckpoints(KernelDataScope scope,Supplier<T> action){
        return locked(scope,()->{String prior=atomicExecutionPartition.get();atomicExecutionPartition.set(partition(scope));
            try{return action.get();}finally{if(prior==null)atomicExecutionPartition.remove();else atomicExecutionPartition.set(prior);}
        });
    }

    private long advance(String id) {
        jdbc.update("update runtime_evidence_partition set revision=revision+1 where id=?", id);
        return jdbc.queryForObject("select revision from runtime_evidence_partition where id=?", Long.class, id);
    }
    private EvidenceRegistration receipt(EvidenceRecord r, long revision, long timestamp) {
        return new EvidenceRegistration(null, r.evidenceId(), r.partitionKey(), "runtime-evidence:" + r.evidenceId(), revision, timestamp, Map.of());
    }
    private <T> Optional<T> read(KernelDataScope scope, String kind, String id, Class<T> type) {
        var row = entry(entryId(partition(scope), kind, id));
        if (row.isEmpty()) return Optional.empty();
        verify(row);
        return Optional.of(decode(row.get("record_json"), type));
    }
    private Map<String, Object> entry(String id) {
        return jdbc.queryForList("select * from runtime_evidence_entry where id=?", id).stream().findFirst().orElse(Map.of());
    }
    private void verify(Map<String, Object> row) {
        String lineage = row.get("lineage_json") == null ? "" : (String) row.get("lineage_json");
        if (!hash(row.get("record_json") + "\u0000" + lineage).equals(row.get("sha256")))
            throw new IllegalStateException("Runtime evidence integrity check failed");
    }
    private <T> T decode(Object json, Class<T> type) {
        try { return mapper.readValue((String) json, type); }
        catch (Exception failure) { throw new IllegalStateException("Runtime evidence cannot be decoded", failure); }
    }
    private String json(Object value) {
        try {
            String json = mapper.writeValueAsString(value);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Runtime evidence exceeds size limit");
            return json;
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalArgumentException("Runtime evidence cannot be encoded", failure);
        }
    }
    private static String entryId(String partition, String kind, String id) {
        if (id == null || id.isBlank() || id.length() > 256) throw new IllegalArgumentException("Bounded evidence identity required");
        return hash(partition + "\u0000" + kind + "\u0000" + id);
    }
    private boolean verified(AnalysisEvidence evidence, AnalysisExecutionOutcome outcome) {
        return outcome.verification() != null && outcome.verification().accepted()
            && outcome.verification().acceptedEvidence().contains(evidence);
    }
    private String versionId(AnalysisEvidence evidence, AnalysisExecutionOutcome outcome) {
        return hash(evidence.evidenceId() + "\u0000" + evidence.capability() + "\u0000"
            + contentHash(Map.of("content", evidence.content(), "attributes", evidence.attributes()))
            + "\u0000" + verified(evidence, outcome));
    }
    private String effectiveObservationIdentity(AnalysisEvidence evidence, AnalysisExecutionOutcome outcome) {
        Map<String, Object> attributes = new LinkedHashMap<>(evidence.attributes());
        // Invocation identifiers and process-local counters describe execution, not a change in source facts.
        for (String key : List.of("toolRevision", "requestId", "traceId", "invocationId", "executionId")) attributes.remove(key);
        String origin = evidence instanceof ToolAnalysisEvidence tool ? tool.toolName()
            : evidence instanceof DocumentAnalysisEvidence document ? document.documentId() + ":" + document.chunkId()
            : evidence instanceof StructuredDataEvidence data ? data.dataset() + ":" + data.query() + ":" + data.asOf()
            : evidence instanceof ComputationEvidence computation ? computation.formula()
            : evidence.capability().name();
        return hash(json(Map.of("capability", evidence.capability().name(), "origin", origin,
            "content", evidence.content(), "attributes", attributes, "verified", verified(evidence, outcome))));
    }
    private static String partition(KernelDataScope scope) {
        if (scope == null || scope.tenantId() == null || scope.userId() == null || run(scope) == null
            || scope.tenantId().length() > 128 || scope.userId().length() > 128 || run(scope).length() > 128)
            throw new IllegalArgumentException("Authenticated tenant, owner and bounded run scope required");
        return hash(scope.tenantId() + "\u0000" + scope.userId() + "\u0000" + run(scope));
    }
    private static String run(KernelDataScope scope) { return scope.runId() == null ? scope.requestId() : scope.runId(); }
    private static long number(Map<String, Object> row, String key) { return ((Number) row.get(key)).longValue(); }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
