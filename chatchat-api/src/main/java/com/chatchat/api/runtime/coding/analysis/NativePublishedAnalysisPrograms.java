package com.chatchat.api.runtime.coding.analysis;

import com.chatchat.api.datascience.python.AnalysisProgramLibrary;
import com.chatchat.api.datascience.python.PythonCodeReuseService;
import com.chatchat.common.kernel.KernelDataScope;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Discovers owner-published source and honors explicit execution bindings. */
final class NativePublishedAnalysisPrograms {
    record Source(String template, String reference, List<String> fields, boolean complete) {}
    record Selection(Map<String,Object> discovery, Map<String,Object> execution, List<Map<String,Object>> reusable) {
        Selection(Map<String,Object> discovery, Map<String,Object> execution) { this(discovery, execution, List.of()); }
    }

    static Selection discover(AnalysisProgramLibrary library, KernelDataScope scope, String taskId,
                              String agentId, String objective, String sdkVersion, List<Source> sources, boolean canStage) {
        var receipt = new LinkedHashMap<String,Object>();
        receipt.put("schemaVersion", "native-analysis-discovery.v1");
        receipt.put("taskId", taskId);
        receipt.put("invocationId", taskId + ":analysis-discover");
        receipt.put("repositoryScope", "TENANT_AND_TASK_OWNER");
        receipt.put("sdkVersion", sdkVersion);
        receipt.put("tools", List.of("analysis.discover", "analysis.describe", "analysis.profile", "analysis.execute"));
        var actor = new PythonCodeReuseService.Actor(scope.tenantId(), scope.userId(), scope.userId());
        var candidates = library == null ? List.<AnalysisProgramLibrary.Program>of() : library.search(actor,
            new AnalysisProgramLibrary.Filter(null,null,null,null,null,AnalysisProgramLibrary.NATIVE_OUTPUT,null,null));
        receipt.put("candidateCount", candidates.size());
        receipt.put("candidates", candidates.stream().map(program -> Map.of("metadata", program.metadata(),
            "artifactSha256", program.sha256())).toList());
        receipt.put("selectionSource", "NONE");
        receipt.put("inputCompatibility", library == null ? "CATALOG_UNAVAILABLE" : "NO_BINDING");
        if (library == null) return new Selection(receipt, null);
        var binding = library.binding(actor, agentId, objective).orElse(null);
        if (binding == null) {
            var reusable = canStage ? candidates.stream()
                .filter(program -> sdkVersion.equals(program.metadata().sdkVersion()))
                .filter(program -> match(program.metadata().inputs(), sources) != null)
                .limit(2)
                .flatMap(program -> library.publishedProject(actor,program)
                    .map(project -> Map.<String,Object>of("metadata",program.metadata(),
                        "artifactSha256",program.sha256(),"project",project)).stream())
                .toList() : List.<Map<String,Object>>of();
            return new Selection(receipt, null, reusable);
        }
        var program = library.boundProgram(actor, binding).orElse(null);
        receipt.put("selectionSource", "EXACT_OWNER_AGENT_OBJECTIVE_BINDING");
        if (program == null) {
            receipt.put("inputCompatibility", "PUBLISHED_BINDING_UNAVAILABLE");
            return new Selection(receipt, null);
        }
        var metadata = program.metadata();
        receipt.put("selectedAnalysisId", metadata.analysisId());
        receipt.put("selectedVersion", metadata.version());
        receipt.put("artifactSha256", program.sha256());
        if (!sdkVersion.equals(metadata.sdkVersion()) || !canStage) {
            receipt.put("inputCompatibility", canStage ? "SDK_VERSION_MISMATCH" : "INPUT_FILE_LIMIT");
            return new Selection(receipt, null);
        }
        var inputs = match(metadata.inputs(), sources);
        if (inputs == null) {
            receipt.put("inputCompatibility", "SNAPSHOT_CONTRACT_MISMATCH");
            return new Selection(receipt, null);
        }
        var download = library.downloadBound(actor, binding);
        byte[] bytes = download.data();
        receipt.put("inputCompatibility", "VERIFIED");
        receipt.put("download", Map.of("assetId", program.assetId(), "sha256", program.sha256(), "size", bytes.length,
            "objectVersion", download.objectVersion()));
        return new Selection(receipt, Map.of("schemaVersion", AnalysisProgramLibrary.NATIVE_OUTPUT,
            "analysisId", metadata.analysisId(), "version", metadata.version(), "sdkVersion", sdkVersion,
            "artifactSha256", program.sha256(), "projectBase64", java.util.Base64.getEncoder().encodeToString(bytes),
            "inputs", inputs, "parameters", binding.parameters(), "invocationId", taskId + ":analysis-execute"));
    }

    static List<Map<String,Object>> match(List<AnalysisProgramLibrary.Input> requirements, List<Source> sources) {
        var required = requirements.stream().map(AnalysisProgramLibrary.Input::dataset).collect(Collectors.toSet());
        if (required.size() != requirements.size() || sources.size() != required.size()
                || !sources.stream().map(Source::template).collect(Collectors.toSet()).equals(required)) return null;
        var available = sources.stream().collect(Collectors.toMap(Source::template, source -> source));
        var inputs = new java.util.ArrayList<Map<String,Object>>();
        for (var input : requirements) {
            var source = available.get(input.dataset());
            Set<String> fields = source.fields().stream().map(value -> value.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
            if (!source.complete() || !input.requiredFields().stream().allMatch(value -> fields.contains(value.toLowerCase(Locale.ROOT)))) return null;
            inputs.add(Map.of("dataset", input.dataset(), "datasetReference", Objects.requireNonNull(source.reference()),
                "requiredFields", input.requiredFields()));
        }
        return List.copyOf(inputs);
    }
}
