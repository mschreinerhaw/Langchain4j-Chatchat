package com.chatchat.api.datascience.python;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.PythonCodeProject;
import com.chatchat.common.runtime.evidence.RuntimeExecutionCheckpointPort;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/** Owner-scoped index and immutable project bytes backed by the existing evidence and asset stores. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "chatchat.assets", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "chatchat.coding.analysis", name = "enabled", havingValue = "true")
public class AnalysisProgramLibrary {
    private static final String CATALOG = "analysis-program-index.v1";
    private static final String VERSION = "[0-9]{1,8}\\.[0-9]{1,8}\\.[0-9]{1,8}";
    private final UserAssetService assets;
    private final RuntimeExecutionCheckpointPort checkpoints;
    private final ObjectMapper json;

    public enum Status { CANDIDATE, PUBLISHED, DISABLED }

    public record Input(String dataset, List<String> requiredFields) {
        public Input {
            dataset = text(dataset, 240);
            requiredFields = terms(requiredFields);
        }
    }

    public record Metadata(String analysisId, String version, String parentVersion, String name,
                           String domain, String description, List<String> keywords,
                           List<Input> inputs, List<String> parameters, List<String> outputs,
                           String sdkVersion) {
        public Metadata {
            if (analysisId == null || !analysisId.matches("[a-z0-9][a-z0-9-]{0,62}"))
                throw new IllegalArgumentException("Invalid analysis ID");
            version = version(version);
            if (parentVersion != null) parentVersion = version(parentVersion);
            if (version.equals(parentVersion)) throw new IllegalArgumentException("Parent version must differ");
            name = text(name, 160);
            domain = text(domain, 80);
            description = text(description, 1000);
            keywords = terms(keywords);
            if (inputs == null || inputs.size() > 32) throw new IllegalArgumentException("Invalid dataset requirements");
            inputs = List.copyOf(inputs);
            parameters = terms(parameters);
            outputs = terms(outputs);
            sdkVersion = version(sdkVersion);
        }

        String reference() { return analysisId + "@" + version; }

        private static String version(String value) {
            if (value == null || !value.matches(VERSION)) throw new IllegalArgumentException("Expected x.y.z version");
            return value;
        }
    }

    public record CodeFile(String path, String sha256) {}
    public record Receipt(String requestId, String taskId, String operationId, String codeSha256,
                          String validationStatus) {}
    public record Program(Metadata metadata, Status status, String assetId, String sha256,
                          String entryPath, List<CodeFile> files, Receipt receipt) {}
    public record Candidate(String operationId, String codeSha256, Metadata metadata, boolean sourceReviewed) {}
    public record Transition(Status expected, Status status, String sha256) {}
    public record Filter(String query, String domain, String dataset, String field, String parameter,
                         String output, String sdkVersion, Status status) {}

    public static final String NATIVE_OUTPUT = "native-analysis.v1";
    public record Binding(String program, String sha256, String objectiveSha256, java.util.Map<String,String> parameters) {
        public Binding {
            if (program == null || !program.matches("[a-z0-9][a-z0-9-]{0,62}@[0-9]{1,8}\\.[0-9]{1,8}\\.[0-9]{1,8}")
                    || sha256 == null || !sha256.matches("[a-f0-9]{64}")
                    || objectiveSha256 == null || !objectiveSha256.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Exact published program and approved objective digests are required");
            parameters = parameters == null ? java.util.Map.of() : java.util.Map.copyOf(parameters);
            if (parameters.size() > 32 || parameters.entrySet().stream().anyMatch(e ->
                    !e.getKey().matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || e.getValue().length() > 256))
                throw new IllegalArgumentException("Invalid bounded analysis parameters");
        }
    }

    /** The binding applies only to this owner's runs using the specified Runtime Agent. */
    public Binding bind(PythonCodeReuseService.Actor actor, String agentId, Binding binding) {
        var program = find(read(actor), binding.program());
        if (!eligible(program, binding)) throw new ResponseStatusException(CONFLICT, "Program is not eligible for direct execution");
        verifiedBytes(actor, program);
        checkpoints.mutateExecutionCheckpoint(indexScope(actor), bindingKey(agentId, binding.objectiveSha256()), current -> encode(binding));
        return binding;
    }

    public void unbind(PythonCodeReuseService.Actor actor, String agentId, String objectiveSha256) {
        checkpoints.mutateExecutionCheckpoint(indexScope(actor), bindingKey(agentId, objectiveSha256), current -> "null");
    }

    public java.util.Optional<Binding> binding(PythonCodeReuseService.Actor actor, String agentId, String objective) {
        if (agentId == null || agentId.isBlank() || objective == null || objective.isBlank()) return java.util.Optional.empty();
        return checkpoints.readExecutionCheckpoint(indexScope(actor), bindingKey(agentId, PythonCodeProject.hash(objective.strip())))
            .map(value -> json.convertValue(readTree(value), Binding.class));
    }

    public java.util.Optional<Program> boundProgram(PythonCodeReuseService.Actor actor, Binding binding) {
        return read(actor).stream().filter(program -> program.metadata().reference().equals(binding.program())
            && eligible(program, binding)).findFirst();
    }

    public UserAssetService.VersionedRead downloadBound(PythonCodeReuseService.Actor actor, Binding binding) {
        var program = boundProgram(actor, binding).orElseThrow(() ->
            new ResponseStatusException(CONFLICT, "Published analysis binding is no longer eligible"));
        var object = assets.readVersioned(actor.owner(), program.assetId());
        if (!UserAssetService.hash(object.data()).equals(program.sha256()) || object.objectVersion() == null
                || object.objectVersion().isBlank() || "null".equals(object.objectVersion()))
            throw new SecurityException("Published analysis program must have the indexed hash and an immutable object version");
        return object;
    }

    private static boolean eligible(Program program, Binding binding) {
        return program.status() == Status.PUBLISHED && program.sha256().equals(binding.sha256())
            && program.metadata().outputs().contains(NATIVE_OUTPUT) && !program.metadata().inputs().isEmpty()
            && java.util.Set.copyOf(program.metadata().parameters()).equals(binding.parameters().keySet());
    }

    private static String bindingKey(String agentId, String objectiveSha256) {
        if (agentId == null || !agentId.matches("[A-Za-z0-9_.-]{1,128}"))
            throw new IllegalArgumentException("Invalid Runtime Agent identifier");
        if (objectiveSha256 == null || !objectiveSha256.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Invalid approved objective digest");
        return "native-analysis-program:" + PythonCodeProject.hash(agentId + "\0" + objectiveSha256);
    }

    private com.fasterxml.jackson.databind.JsonNode readTree(String value) {
        try {
            return json.readTree(value);
        } catch (IOException failure) {
            throw new IllegalStateException("Invalid analysis program binding", failure);
        }
    }

    public List<Program> search(PythonCodeReuseService.Actor actor, Filter filter) {
        String query = filter.query() == null || filter.query().isBlank()
            ? "" : text(filter.query(), 200).toLowerCase(Locale.ROOT);
        Status status = filter.status() == null ? Status.PUBLISHED : filter.status();
        return read(actor).stream().filter(p -> p.status() == status)
            .filter(p -> {
                var m = p.metadata();
                var searchable = String.join(" ", m.name(), m.description(), String.join(" ", m.keywords()))
                    .toLowerCase(Locale.ROOT);
                return List.of(query.split("\\s+")).stream().allMatch(searchable::contains)
                    && matches(filter.domain(), m.domain()) && matches(filter.sdkVersion(), m.sdkVersion())
                    && (filter.dataset() == null && filter.field() == null || m.inputs().stream().anyMatch(input ->
                        matches(filter.dataset(), input.dataset()) && contains(filter.field(), input.requiredFields())))
                    && contains(filter.parameter(), m.parameters()) && contains(filter.output(), m.outputs());
            })
            .sorted(Comparator.comparing(p -> p.metadata().reference()))
            .limit(30).toList();
    }

    Program save(PythonCodeReuseService.Actor actor, Metadata metadata, PythonCodeProject.Project project,
                 Receipt receipt) {
        var verified = PythonCodeProject.validate(project);
        var content = encode(verified);
        var digest = PythonCodeProject.hash(content);
        var scope = indexScope(actor);
        var saved = checkpoints.mutateExecutionCheckpoint(scope, CATALOG, current -> {
            var programs = new ArrayList<>(decode(current));
            var existing = programs.stream().filter(p -> p.metadata().reference().equals(metadata.reference())).findFirst();
            if (existing.isPresent()) {
                var previous = existing.get();
                if (!previous.metadata().equals(metadata) || !previous.sha256().equals(digest)
                    || !previous.receipt().equals(receipt))
                    throw new ResponseStatusException(CONFLICT, "Analysis program version already exists");
                return current;
            }
            if (metadata.parentVersion() != null)
                find(programs, metadata.analysisId() + "@" + metadata.parentVersion());
            var asset = assets.store(actor.owner(), UserAssetService.Kind.CODE, CATALOG, scope.runId(),
                "analysis-program:" + metadata.reference(), metadata.analysisId() + ".json",
                "application/json", content.getBytes(StandardCharsets.UTF_8));
            programs.add(new Program(metadata, Status.CANDIDATE, asset.id(), digest, verified.entryPath(),
                verified.files().stream().map(f -> new CodeFile(f.path(), PythonCodeProject.hash(f.content()))).toList(), receipt));
            return encode(programs);
        });
        return find(decode(saved), metadata.reference());
    }

    public Program transition(PythonCodeReuseService.Actor actor, String id, Transition change) {
        if (change == null || change.expected() == null || change.status() == null
            || !allowed(change.expected(), change.status()))
            throw new IllegalArgumentException("Invalid analysis program status transition");
        var checked = find(read(actor), id);
        project(actor, checked);
        var saved = checkpoints.mutateExecutionCheckpoint(indexScope(actor), CATALOG, current -> {
            var programs = new ArrayList<>(decode(current));
            var program = find(programs, id);
            if (!Objects.equals(program.sha256(), change.sha256()))
                throw new ResponseStatusException(CONFLICT, "Analysis program digest changed");
            if (program.status() == change.status()) return current;
            if (program.status() != change.expected())
                throw new ResponseStatusException(CONFLICT, "Analysis program status changed");
            programs.set(programs.indexOf(program), new Program(program.metadata(), change.status(),
                program.assetId(), program.sha256(), program.entryPath(), program.files(), program.receipt()));
            return encode(programs);
        });
        return find(decode(saved), id);
    }

    public PythonCodeProject.Project project(PythonCodeReuseService.Actor actor, String id) {
        return project(actor, find(read(actor), id));
    }

    public Optional<PythonCodeProject.Project> publishedProject(PythonCodeReuseService.Actor actor, Program discovered) {
        return read(actor).stream()
            .filter(current -> current.status()==Status.PUBLISHED
                && current.metadata().reference().equals(discovered.metadata().reference())
                && current.sha256().equals(discovered.sha256()))
            .findFirst().map(current -> project(actor,current));
    }

    String publishedSource(PythonCodeReuseService.Actor actor, String id, String path) {
        var program = find(read(actor), id);
        if (program.status() != Status.PUBLISHED)
            throw new ResponseStatusException(NOT_FOUND, "Published analysis program unavailable");
        return project(actor, program).files().stream().filter(f -> f.path().equals(path))
            .findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Analysis source file unavailable")).content();
    }

    private PythonCodeProject.Project project(PythonCodeReuseService.Actor actor, Program program) {
        var bytes = verifiedBytes(actor, program);
        try {
            return PythonCodeProject.validate(json.readValue(bytes, PythonCodeProject.Project.class));
        } catch (IOException failure) {
            throw new IllegalStateException("Invalid analysis source package", failure);
        }
    }

    private byte[] verifiedBytes(PythonCodeReuseService.Actor actor, Program program) {
        var bytes = assets.read(actor.owner(), program.assetId());
        if (!UserAssetService.hash(bytes).equals(program.sha256()))
            throw new SecurityException("Published program digest mismatch");
        return bytes;
    }

    private static boolean allowed(Status from, Status to) {
        return from == Status.CANDIDATE && to == Status.PUBLISHED
            || from == Status.PUBLISHED && to == Status.DISABLED
            || from == Status.DISABLED && to == Status.PUBLISHED;
    }

    private static boolean matches(String filter, String value) {
        return filter == null || filter.equalsIgnoreCase(value);
    }

    private static boolean contains(String filter, List<String> values) {
        return filter == null || values.stream().anyMatch(value -> matches(filter, value));
    }

    private static List<String> terms(List<String> values) {
        if (values == null) return List.of();
        if (values.size() > 32) throw new IllegalArgumentException("Too many analysis metadata terms");
        return values.stream().map(value -> text(value, 160)).distinct().toList();
    }

    private static String text(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max)
            throw new IllegalArgumentException("Invalid analysis metadata text");
        return value.strip();
    }

    private static KernelDataScope indexScope(PythonCodeReuseService.Actor actor) {
        return PythonCodeReuseService.scope(actor, "analysis-program-library");
    }

    private List<Program> read(PythonCodeReuseService.Actor actor) {
        return decode(checkpoints.readExecutionCheckpoint(indexScope(actor), CATALOG).orElse(null));
    }

    private static Program find(List<Program> programs, String id) {
        return programs.stream().filter(p -> p.metadata().reference().equals(id)).findFirst()
            .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Analysis program version unavailable"));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot encode analysis program metadata", failure);
        }
    }

    private List<Program> decode(String value) {
        try {
            return value == null ? List.of() : json.readValue(value, new TypeReference<>() {});
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot decode analysis program index", failure);
        }
    }
}
