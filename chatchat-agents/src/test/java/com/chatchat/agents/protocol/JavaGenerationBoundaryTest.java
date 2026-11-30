package com.chatchat.agents.protocol;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JavaGenerationBoundaryTest {
    private static final Pattern GENERATION_ENDPOINT = Pattern.compile(
        "/(?:chat/completions|responses|v1/messages|api/chat|api/generate)(?:$|[/?])|:(?:stream)?[gG]enerateContent(?:$|[?/])");
    private static final Pattern MODEL_RECEIVER = Pattern.compile(
        "(?i)(model|provider|delegate|directModels|invocation|dispatch|llm|generate)");
    private static final Set<String> GENERATION_METHODS = Set.of(
        "chat", "doChat", "generate", "generateContent", "streamGenerateContent", "streamingChat");
    private static final Set<String> QUOTA_BRIDGE_METHODS = Set.of("text", "multimodal");
    private static final Pattern PROVIDER_CHAT_BUILDER = Pattern.compile(
        "(?:^|\\.)(?:OpenAi|Ollama|Anthropic|Gemini|VertexAi|MistralAi|DashScope|Bedrock|AzureOpenAi)(?:Streaming)?ChatModel$");
    // These sites only parse model endpoint paths for configuration.
    private static final Set<String> CONFIGURATION_ONLY = Set.of(
        "ModelEndpoint.java", "NativeS3Settings.java");

    @Test
    void generationSurfaceDoesNotGrow() throws IOException {
        Path module = Path.of(System.getProperty("basedir", ".")).toAbsolutePath();
        Path root = module.getParent();
        assertThat(root.resolve("pom.xml")).isRegularFile();
        List<Path> sources = new ArrayList<>();
        try (var modules = Files.list(root)) {
            for (Path directory : modules.filter(p -> Files.isRegularFile(p.resolve("pom.xml"))).sorted().toList()) {
                Path src = directory.resolve("src/main/java");
                if (!Files.isDirectory(src)) continue;
                try (var files = Files.walk(src)) {
                    sources.addAll(files.filter(path -> path.toString().endsWith(".java")).sorted().toList());
                }
            }
        }
        Path scripts = root.resolve("scripts");
        if (Files.isDirectory(scripts)) {
            try (var files = Files.walk(scripts)) {
                sources.addAll(files.filter(path -> path.toString().endsWith(".java")).sorted().toList());
            }
        }
        assertThat(sources).isNotEmpty();
        Map<String, Integer> current = new TreeMap<>();
        List<String> locations = new ArrayList<>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(null, manager, diagnostics,
                List.of("-proc:none"), null, manager.getJavaFileObjectsFromPaths(sources));
            var positions = Trees.instance(task).getSourcePositions();
            for (CompilationUnitTree unit : task.parse()) {
                Path file = Path.of(unit.getSourceFile().toUri());
                String relative = root.relativize(file).toString().replace('\\', '/');
                boolean configOnly = CONFIGURATION_ONLY.contains(file.getFileName().toString());
                new TreePathScanner<Void, String>() {
                    @Override public Void visitMethod(MethodTree tree, String method) {
                        return super.visitMethod(tree, tree.getName().toString());
                    }

                    @Override public Void visitMethodInvocation(MethodInvocationTree tree, String method) {
                        if (tree.getMethodSelect() instanceof MemberSelectTree call) {
                            String name = call.getIdentifier().toString();
                            String receiver = call.getExpression().toString();
                            boolean knownModel = MODEL_RECEIVER.matcher(receiver).find();
                            if (("chat".equals(name) && !"orchestrationService".equals(receiver))
                                    || (!"chat".equals(name) && GENERATION_METHODS.contains(name) && knownModel)
                                    || (QUOTA_BRIDGE_METHODS.contains(name) && knownModel)
                                    || ("builder".equals(name) && PROVIDER_CHAT_BUILDER.matcher(receiver).find())
                                    || ("runAsync".equals(name) && "GoogleAdkSkillRuntimeAdapter.java".equals(file.getFileName().toString()))
                                    || ("send".equals(name) && "DashScopeNativeChatModel.java".equals(file.getFileName().toString()))) {
                                record(method, "invoke:" + name, positions.getStartPosition(unit, tree));
                            }
                        }
                        return super.visitMethodInvocation(tree, method);
                    }

                    @Override public Void visitLiteral(LiteralTree tree, String method) {
                        if (tree.getValue() instanceof String value && GENERATION_ENDPOINT.matcher(value).find()) {
                            record(method, "endpoint-literal", positions.getStartPosition(unit, tree));
                        }
                        return super.visitLiteral(tree, method);
                    }

                    private void record(String method, String kind, long position) {
                        boolean endpointGuard = relative.equals("chatchat-common/src/main/java/com/chatchat/common/retrieval/embedding/EmbeddingSpace.java")
                            && "acceptsEndpoint".equals(method);
                        String role = (configOnly || endpointGuard) && "endpoint-literal".equals(kind)
                            ? "CONFIGURATION" : "REVIEW";
                        String key = role + "\t" + relative + "\t" + method + "\t" + kind;
                        current.merge(key, 1, Integer::sum);
                        locations.add(key + "\t" + unit.getLineMap().getLineNumber(position));
                    }
                }.scan(unit, "<initializer>");
            }
        }
        assertThat(diagnostics.getDiagnostics().stream().filter(item -> item.getKind() == Diagnostic.Kind.ERROR))
            .as("Source audit requires every Java module to parse").isEmpty();

        Path target = module.resolve("target");
        Files.createDirectories(target);
        Files.write(target.resolve("java-generation-inventory.tsv"), locations.stream().sorted().toList());
        Files.write(target.resolve("java-generation-current.tsv"),
            current.entrySet().stream().map(e -> e.getKey() + "\t" + e.getValue()).toList());
        Path baseline = module.resolve("src/test/resources/java-generation-baseline.tsv");
        assertThat(baseline).isRegularFile();
        Map<String, Integer> limits = new TreeMap<>();
        for (String entry : Files.readAllLines(baseline)) {
            if (entry.isBlank() || entry.startsWith("#")) continue;
            int delimiter = entry.lastIndexOf('\t');
            limits.put(entry.substring(0, delimiter), Integer.parseInt(entry.substring(delimiter + 1)));
        }
        assertThat(current.entrySet().stream()
            .filter(e -> e.getValue() > limits.getOrDefault(e.getKey(), 0)).toList())
            .as("New or expanded Java generation sites").isEmpty();
        if (Boolean.getBoolean("runtime.architecture.requireClineOnly")) {
            assertThat(current.keySet().stream().filter(key -> key.startsWith("REVIEW\t")).toList())
                .as("Review-class Java generation sites remaining before Cline-only release").isEmpty();
        }
    }
}
