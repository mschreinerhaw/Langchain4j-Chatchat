package com.chatchat.mcpserver.python;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Asset/workspace 持久化，Docker 容器只在单次执行期间存在。
 */
@Service
@RequiredArgsConstructor
public class PythonDockerRuntime {
    @org.springframework.beans.factory.annotation.Value("${chatchat.mcp.python.preserve-task-error-details:false}")
    private boolean preserveTaskErrorDetails;
    private final PythonRuntimeProperties properties;
    private final ObjectMapper objectMapper;
    private final PythonDataFileService dataFiles;
    private final Map<String, Map<String,Object>> runtimeCapabilities = new ConcurrentHashMap<>();

    public com.chatchat.common.mcp.python.McpPythonControlPlanePort.EnvironmentRuntime describeRuntime(PythonEnvironment env)
            throws IOException, InterruptedException {
        String image = resolveImageId(env);
        Map<String,Object> details = runtimeCapabilities.get(image);
        if (details == null) {
            String name = "chatchat-py-probe-" + UUID.randomUUID().toString().replace("-", "");
            String probe = "import sys,json,importlib.metadata as m; "
                + "names=['numpy','pandas','pyarrow','scipy','matplotlib','seaborn','plotly','polars','duckdb',"
                + "'openpyxl','xlrd','Pillow','pypdf','python-docx','scikit-learn','statsmodels','sympy','ruff']; "
                + "installed={d.metadata['Name'].lower():d.version for d in m.distributions() if d.metadata.get('Name')}; "
                + "print(json.dumps({'pythonVersion':sys.version.split()[0],'packages':{n:installed[n.lower()] for n in names if n.lower() in installed}}))";
            try {
                var result = run(List.of(properties.getDockerCommand(), "run", "--rm", "--name", name,
                    "--network", "none", "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges:true",
                    "--memory", "256m", "--cpus", "1", "--pids-limit", "64", "--user", env.getRuntimeUser(),
                    "--entrypoint", "python", image, "-c", probe), Duration.ofSeconds(20));
                if (result.exitCode() != 0 || result.timedOut() || result.stdout().length() > 8192)
                    throw new IllegalStateException("已发布 Python 镜像运行能力检查失败，请检查镜像后重试。");
                var node = objectMapper.readTree(result.stdout());
                String version = node.path("pythonVersion").asText();
                if (!version.matches("[0-9]+\\.[0-9]+\\.[0-9]+[A-Za-z0-9.+_-]*"))
                    throw new IllegalStateException("Invalid Python runtime version");
                Map<String,String> packages = new TreeMap<>();
                node.path("packages").fields().forEachRemaining(entry -> {
                    if (entry.getKey().matches("[A-Za-z0-9_.-]{1,80}")
                            && entry.getValue().asText().matches("[A-Za-z0-9_.+!_-]{1,80}"))
                        packages.put(entry.getKey(), entry.getValue().asText());
                });
                details = Map.of("pythonVersion", version, "packages", Map.copyOf(packages));
                if (runtimeCapabilities.size() >= 64) runtimeCapabilities.clear();
                runtimeCapabilities.put(image, details);
            } finally {
                run(List.of(properties.getDockerCommand(), "rm", "-f", name), Duration.ofSeconds(10));
            }
        }
        @SuppressWarnings("unchecked") var packages = (Map<String,String>) details.get("packages");
        return new com.chatchat.common.mcp.python.McpPythonControlPlanePort.EnvironmentRuntime(
            env.getId(), env.getVersionNumber(), env.getDockerImage(), image, (String) details.get("pythonVersion"), packages);
    }

    /** Stable name survives a lost HTTP response and a service restart. */
    public String managedContainerName(String tenant, String owner, String run, String task, String operation, int attempt) {
        String identity = String.join("\u0000", tenant, owner, run, task, operation, Integer.toString(attempt));
        return "chatchat-py-" + PythonOperationWorkspace.hash(identity.getBytes(StandardCharsets.UTF_8)).substring(0, 40);
    }

    public String resolveImageId(PythonEnvironment env) throws IOException, InterruptedException {
        validateEnvironment(env);
        ExecResult result = run(List.of(properties.getDockerCommand(), "image", "inspect", "--format", "{{.Id}}", env.getDockerImage()), Duration.ofSeconds(30));
        String id = result.stdout().trim();
        if (result.exitCode() != 0 || !id.matches("sha256:[0-9a-f]{64}"))
            throw new IllegalStateException("Python image digest cannot be resolved");
        return id;
    }

    public void createManaged(PythonEnvironment env, Path workspace, String container, String fileName, String imageId) throws IOException, InterruptedException {
        createManaged(env,workspace,container,fileName,imageId,"/workspace/scripts/"+fileName);
    }
    public void createManaged(PythonEnvironment env, Path workspace, String container, String fileName, String imageId,String scriptPath) throws IOException, InterruptedException {
        if(!("/workspace/scripts/"+fileName).equals(scriptPath))throw new SecurityException("Script path outside assigned mount");
        validateEnvironment(env);
        if (!container.matches("chatchat-py-[0-9a-f]{40}") || !com.chatchat.common.runtime.coding.CodingScript.safeFileName(fileName)
                || imageId == null || !imageId.matches("sha256:[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid managed execution identity");
        Path scripts = workspace.resolve("scripts");
        Path inputs = workspace.resolve("input");
        Path output = workspace.resolve("output");
        for (Path path : List.of(scripts, inputs, output)) {
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                throw new IllegalArgumentException("Invalid managed mount");
        }
        PythonOperationWorkspace.assignOutputOwner(workspace, env.getRuntimeUser());
        for (String helper : List.of("_runtime_capture.py", "runtime_input.py")) {
            if (fileName.equals(helper)) throw new IllegalArgumentException("Reserved Runtime script name");
            String resourceName = helper.equals("_runtime_capture.py") ? "runtime_capture.py" : helper;
            try (var resource = PythonDockerRuntime.class.getResourceAsStream("/python/" + resourceName)) {
                if (resource == null) throw new IOException("Runtime protocol helper is unavailable");
                Files.write(scripts.resolve(helper), resource.readAllBytes(), StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            }
        }
        String input = Files.readString(workspace.resolve("parameters.json"));
        List<String> command = new ArrayList<>(List.of(properties.getDockerCommand(), "create", "--name", container,
                "--label", "chatchat.python.operation=" + container,
                "--log-driver", "none",
                "--cpus", env.getCpuLimit(), "--memory", env.getMemoryLimit(), "--pids-limit", "256",
                "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges:true",
                "--user", env.getRuntimeUser(), "--tmpfs", "/tmp:rw,noexec,nosuid,size=" + env.getTmpfsLimit(),
                "-v", scripts.toAbsolutePath() + ":/workspace/scripts:ro",
                "-v", inputs.toAbsolutePath() + ":/data/input:ro",
                "-v", output.toAbsolutePath() + ":/workspace/output:rw",
                "-w", "/workspace", "-e", "CHATCHAT_INPUT_JSON=" + input));
        if(preserveTaskErrorDetails)command.addAll(List.of("-e","RUNTIME_CAPTURE_TASK_STDERR=1"));
        if ("NONE".equals(env.getNetworkPolicy())) command.addAll(List.of("--network", "none"));
        else command.addAll(List.of("--network", env.getNetworkName()));
        command.addAll(List.of(imageId, "python", "/workspace/scripts/_runtime_capture.py", scriptPath));
        ExecResult created = run(command, Duration.ofSeconds(60));
        if (created.exitCode() != 0) throw new IllegalStateException("Docker create failed: " + created.stderr());
    }

    public void startManagedDetached(String container) throws IOException, InterruptedException {
        ExecResult started = run(List.of(properties.getDockerCommand(), "start", container), Duration.ofSeconds(15));
        if (started.exitCode() != 0 || started.timedOut()) throw new IllegalStateException("Docker start failed: " + started.stderr());
    }

    public ExecResult waitManaged(String container, int timeoutSeconds) throws IOException, InterruptedException {
        ExecResult waited = run(List.of(properties.getDockerCommand(), "wait", container), Duration.ofSeconds(timeoutSeconds));
        if (waited.timedOut()) {
            StopCheck stopped = stopManaged(container);
            if (!stopped.confirmed()) throw new IllegalStateException("Docker timeout; container stop is unconfirmed: " + stopped.message());
        }
        ContainerState state = inspectManaged(container);
        return new ExecResult(container, state.exitCode() == null ? -1 : state.exitCode(), waited.stdout(), waited.stderr(), waited.durationMs(), waited.timedOut());
    }

    public ContainerState inspectManaged(String container) {
        try {
            ExecResult result = run(List.of(properties.getDockerCommand(), "inspect", "--format", "{{json .State}}", container), Duration.ofSeconds(15));
            if (result.exitCode() != 0) return new ContainerState(false, false, false, null, false, null, null, result.stderr());
            JsonNode state = objectMapper.readTree(result.stdout().trim());
            return new ContainerState(true, state.path("Running").asBoolean(), dockerTime(state.path("FinishedAt").asText("")) != null,
                    state.path("ExitCode").isNumber() ? state.path("ExitCode").asInt() : null, state.path("OOMKilled").asBoolean(),
                    dockerTime(state.path("StartedAt").asText("")), dockerTime(state.path("FinishedAt").asText("")),
                    state.path("Error").asText(""));
        } catch (Exception ex) { return new ContainerState(false, false, false, null, false, null, null, ex.getMessage()); }
    }

    private java.time.Instant dockerTime(String text) {
        try { return text == null || text.isBlank() || text.startsWith("0001-") ? null : java.time.Instant.parse(text); }
        catch (Exception ex) { return null; }
    }

    public StopCheck stopManaged(String container) {
        ContainerState before = inspectManaged(container);
        if (!before.exists()) return new StopCheck(false, "Container identity cannot be inspected: " + before.message());
        if (before.running()) {
            try { run(List.of(properties.getDockerCommand(), "stop", "--time", "2", container), Duration.ofSeconds(20)); }
            catch (Exception ex) { return new StopCheck(false, ex.getMessage()); }
        }
        ContainerState after = inspectManaged(container);
        return new StopCheck(after.exists() && !after.running(), after.message());
    }

    public boolean removeManaged(String container) {
        try {
            ExecResult removed = run(List.of(properties.getDockerCommand(), "rm", container), Duration.ofSeconds(15));
            return removed.exitCode() == 0;
        } catch (Exception ex) { return false; }
    }

    public ExecResult logsManaged(String container) throws IOException, InterruptedException {
        return run(List.of(properties.getDockerCommand(), "logs", container), Duration.ofSeconds(15));
    }

    public record ContainerState(boolean exists, boolean running, boolean finished, Integer exitCode,
                                 boolean oomKilled, java.time.Instant startedAt, java.time.Instant finishedAt, String message) {
        public ContainerState(boolean exists, boolean running, boolean finished, Integer exitCode, String message) {
            this(exists, running, finished, exitCode, false, null, null, message);
        }
    }
    public record StopCheck(boolean confirmed, String message) {}

    public ProvisionResult provision(PythonEnvironment environment, String tenantId, String ownerId, String assetId) {
        try {
            validateEnvironment(environment);
            Path workspace = workspace(tenantId, ownerId, assetId);
            Files.createDirectories(workspace.resolve("scripts"));
            Files.createDirectories(workspace.resolve("output"));
            ExecResult inspect = run(List.of(properties.getDockerCommand(), "image", "inspect", environment.getDockerImage()), Duration.ofSeconds(30));
            if (inspect.exitCode() != 0)
                return new ProvisionResult(false, "", workspace.toString(), "MCP 节点不存在受控 Runtime 镜像：" + environment.getDockerImage());
            return new ProvisionResult(true, "", workspace.toString(), "Asset workspace 已就绪；执行时创建临时容器");
        } catch (Exception ex) {
            return new ProvisionResult(false, "", "", ex.getMessage());
        }
    }

    private record PreviewKey(String tenant, String owner, UUID id) {}
    private static final class Preview {
        final String container = "chatchat-py-preview-" + UUID.randomUUID();
        boolean killed;
    }
    private final ConcurrentMap<PreviewKey, Preview> previews = new ConcurrentHashMap<>();

    public boolean stopPreview(String tenant, String owner, UUID id) {
        var key = new PreviewKey(tenant, owner, id);
        Preview preview = previews.get(key);
        if (preview == null) return false;
        synchronized (preview) {
            if (preview.killed) return true;
            if (previews.get(key) != preview) return false;
            try {
                // A request before docker run has started is retryable. Never accept a container name from the caller.
                ExecResult result = run(List.of(properties.getDockerCommand(), "kill", preview.container), Duration.ofSeconds(5));
                preview.killed = result.exitCode() == 0;
                return preview.killed;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("停止请求被中断", ex);
            } catch (IOException ex) {
                throw new IllegalStateException("无法停止脚本", ex);
            }
        }
    }

    public ExecResult executePreview(PythonEnvironment env, String tenant, String owner, String asset, String fileName,
                                     String source, Map<String,Object> parameters, UUID id) {
        var key = new PreviewKey(tenant, owner, id);
        var preview = new Preview();
        if (previews.putIfAbsent(key, preview) != null) throw new IllegalArgumentException("重复的运行编号");
        try {
            var result = execute(env, tenant, owner, asset, fileName, source, parameters, preview.container);
            synchronized (preview) {
                return preview.killed && result.exitCode() == 137
                        ? new ExecResult(result.containerId(), 137, result.stdout(), result.stderr(), result.durationMs(), false, true)
                        : result;
            }
        } finally {
            previews.remove(key, preview);
        }
    }

    public ExecResult execute(PythonEnvironment env, String tenant, String owner, String asset, String fileName, String source, Map<String, Object> parameters) {
        return execute(env, tenant, owner, asset, fileName, source, parameters,
                "chatchat-py-" + safe(asset).toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 8));
    }

    private ExecResult execute(PythonEnvironment env, String tenant, String owner, String asset, String fileName,
                               String source, Map<String,Object> parameters, String container) {
        if (fileName == null || !com.chatchat.common.runtime.coding.CodingScript.safeFileName(fileName))
            throw new IllegalArgumentException("非法 Python 文件名");
        validateEnvironment(env);

        try {
            ProvisionResult ready = provision(env, tenant, owner, asset);
            if (!ready.ready()) return new ExecResult(container, -1, "", ready.message(), 0, false);
            Path assetWorkspace = workspace(tenant, owner, asset);
            Path scripts = assetWorkspace.resolve("scripts");
            Path inputRoot = dataFiles.uploads(tenant, owner);
            Path script = scripts.resolve(fileName).normalize();
            if (!script.startsWith(scripts)) throw new IllegalArgumentException("非法脚本路径");
            Files.writeString(script, source, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            String input = objectMapper.writeValueAsString(parameters == null ? Map.of() : parameters);
            List<String> command = new ArrayList<>(List.of(properties.getDockerCommand(), "run", "--rm", "--name", container,
                    "--label", "chatchat.python.asset=" + asset, "--label", "chatchat.python.environment=" + env.getId(),
                    "--cpus", env.getCpuLimit(), "--memory", env.getMemoryLimit(), "--pids-limit", "256",
                    "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges:true",
                    "--user", env.getRuntimeUser(), "--tmpfs", "/tmp:rw,noexec,nosuid,size=" + env.getTmpfsLimit(),
                    "--tmpfs", "/workspace/output:rw,noexec,nosuid,size=" + env.getDiskLimit(),
                    "-v", assetWorkspace.toAbsolutePath() + ":/workspace:ro", "-v", inputRoot.toAbsolutePath() + ":/data/input:ro",
                    "-w", "/workspace", "-e", "CHATCHAT_INPUT_JSON=" + input));
            if ("NONE".equals(env.getNetworkPolicy())) command.addAll(List.of("--network", "none"));
            else command.addAll(List.of("--network", env.getNetworkName()));
            command.addAll(List.of(env.getDockerImage(), "python", "/workspace/scripts/" + fileName));
            ExecResult result = run(command, Duration.ofSeconds(env.getTimeoutSeconds()));
            return new ExecResult(container, result.exitCode(), result.stdout(), result.stderr(), result.durationMs(), result.timedOut());
        } catch (Exception ex) {
            return new ExecResult(container, -1, "", ex.getMessage(), 0, false);
        } finally {
            try {
                run(List.of(properties.getDockerCommand(), "rm", "-f", container), Duration.ofSeconds(15));
            } catch (Exception ignored) {
            }
        }
    }

    private void validateEnvironment(PythonEnvironment env) {
        String image = required(env.getDockerImage(), "Docker 镜像");
        if (!image.matches("[A-Za-z0-9][A-Za-z0-9._/:@-]{1,298}"))
            throw new IllegalArgumentException("Runtime 镜像名称不合法");
        if (image.endsWith(":latest") || (!image.contains(":") && !image.contains("@sha256:")))
            throw new IllegalArgumentException("Runtime 镜像必须固定版本，禁止 latest 或无标签镜像");
        if (!required(env.getRuntimeUser(), "运行用户").matches("[0-9]{1,10}(:[0-9]{1,10})?"))
            throw new IllegalArgumentException("运行用户必须是非 root UID[:GID]");
        if (env.getRuntimeUser().startsWith("0") && (env.getRuntimeUser().equals("0") || env.getRuntimeUser().startsWith("0:")))
            throw new IllegalArgumentException("禁止 root 用户运行 Python");
        if (!Set.of("NONE", "NAMED").contains(env.getNetworkPolicy()))
            throw new IllegalArgumentException("网络策略只能是 NONE 或 NAMED");
        if (env.getTimeoutSeconds() < 1 || env.getTimeoutSeconds() > 3600)
            throw new IllegalArgumentException("执行超时必须在 1 到 3600 秒之间");
        if ("NAMED".equals(env.getNetworkPolicy()) && (env.getNetworkName() == null || !env.getNetworkName().matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,126}")))
            throw new IllegalArgumentException("NAMED 网络必须指定平台预建 Docker 网络");
        if (env.getCpuLimit() == null || !env.getCpuLimit().matches("[0-9]+(\\.[0-9]+)?"))
            throw new IllegalArgumentException("CPU 限制格式不合法");
        size(env.getMemoryLimit(), "内存");
        size(env.getDiskLimit(), "临时磁盘");
        size(env.getTmpfsLimit(), "tmpfs");
    }

    private void size(String value, String label) {
        if (value == null || !value.matches("[1-9][0-9]*(k|m|g)"))
            throw new IllegalArgumentException(label + "限制格式不合法");
    }

    private String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
        return value.trim();
    }

    private Path workspace(String tenant, String owner, String asset) throws IOException {
        Path root = Paths.get(properties.getWorkspaceRoot()).toAbsolutePath().normalize();
        Files.createDirectories(root);
        Path path = root.resolve(safe(tenant)).resolve(safe(owner)).resolve(safe(asset)).normalize();
        if (!path.startsWith(root)) throw new IllegalArgumentException("非法 workspace");
        return path;
    }

    private String safe(String value) {
        return value == null ? "default" : value.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private ExecResult run(List<String> command, Duration timeout) throws IOException, InterruptedException {
        long started = System.nanoTime();
        Process process = new ProcessBuilder(command).start();
        ExecutorService readers = Executors.newFixedThreadPool(2);
        try {
            Future<String> stdout = readers.submit(() -> read(process.getInputStream()));
            Future<String> stderr = readers.submit(() -> read(process.getErrorStream()));
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            return new ExecResult("", finished ? process.exitValue() : 124, get(stdout), get(stderr), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), !finished);
        } finally {
            readers.shutdownNow();
        }
    }

    private String read(InputStream stream) throws IOException {
        int limit = properties.getOutputLimitBytes();
        ByteArrayOutputStream kept = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        int total = 0, read;
        while ((read = stream.read(buffer)) >= 0) {
            if (total < limit) {
                int copy = Math.min(read, limit - total);
                kept.write(buffer, 0, copy);
            }
            total += read;
        }
        String value = kept.toString(StandardCharsets.UTF_8);
        return total > limit ? value + "\n[输出已截断]" : value;
    }

    private String get(Future<String> f) {
        try {
            return f.get(5, TimeUnit.SECONDS);
        } catch (Exception ex) {
            return ex.getMessage();
        }
    }

    public record ProvisionResult(boolean ready, String containerName, String workspacePath, String message) {
    }

    public record ExecResult(String containerId, int exitCode, String stdout, String stderr, long durationMs,
                             boolean timedOut, boolean cancelled) {
        public ExecResult(String containerId, int exitCode, String stdout, String stderr, long durationMs, boolean timedOut) {
            this(containerId, exitCode, stdout, stderr, durationMs, timedOut, false);
        }
    }
}
