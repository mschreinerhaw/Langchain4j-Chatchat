package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.AssetAnalysisInputs;
import com.chatchat.common.runtime.capability.WorkflowOutcome;
import com.chatchat.chat.interaction.service.SessionArtifactCatalog;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.analysis.CodingReasoningPolicy;
import com.chatchat.common.runtime.coding.AnalysisExecutionDeadline;
import com.chatchat.common.runtime.coding.CodingReasoning;
import com.chatchat.common.runtime.coding.ReportPresentation;
import com.chatchat.common.runtime.coding.VisualReportMode;
import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.chat.interaction.service.IndependentCodingPort;
import com.chatchat.chat.interaction.service.InteractionExecution;
import com.chatchat.chat.interaction.service.TaskRouter;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.common.kernel.KernelDataScope;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import static com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ;
import static com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT;
import static com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.STOP;

@Service
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public class IndependentNativeCoding implements IndependentCodingPort {
    @org.springframework.beans.factory.annotation.Autowired
    private ObjectProvider<SessionArtifactCatalog> history;

    static boolean committed(Map<String,Object> result) {
        return "COMPLETED".equals(result.get("status"))
            && !Boolean.TRUE.equals(result.get("reconciliationRequired"))
            && !Boolean.TRUE.equals(result.get("cancellationRequested"))
            && (Boolean.TRUE.equals(result.get("fileDeliveryCompleted"))
                || Boolean.TRUE.equals(result.get("consoleDeliveryCompleted")));
    }

    private final NativeCodingTasks coding;
    private final CodingInvocationContext identity;
    private final ObjectProvider<AssetAnalysisInputs> attachments;
    private final CodingReasoningPolicy reasoning;

    public IndependentNativeCoding(NativeCodingTasks coding, CodingInvocationContext identity,
                                  ObjectProvider<AssetAnalysisInputs> attachments, CodingReasoningPolicy reasoning) {
        this.coding = coding;
        this.identity = identity;
        this.attachments = attachments;
        this.reasoning = reasoning;
    }

    @org.springframework.beans.factory.annotation.Value("${runtime.analysis.quick-report-max-bytes:131072}")
    private long quickReportMaxBytes = 131072;

    boolean smallTable(Map<String,Object> settings, String name, long bytes) {
        return VisualReportMode.active(settings) && ReportPresentation.outputMode(settings)==ReportPresentation.OutputMode.HTML_JS
            && bytes > 0 && bytes <= quickReportMaxBytes && name != null
            && name.toLowerCase(java.util.Locale.ROOT).matches(".*[.](csv|tsv)");
    }

    // Carry explicit preferences through the independent coding route. Never
    // forward arbitrary tool input or switch a coding task to a report builder.
    Map<String,Object> preferences(InteractionRequest request, String model, int files) {
        var settings = new LinkedHashMap<String,Object>();
        if (request.getAnalysisDeadline() != null)
            settings.put(AnalysisExecutionDeadline.ATTRIBUTE, request.getAnalysisDeadline());
        if (!coding.usesOpenCode(model)) return settings;
        var input = request.getToolInput();
        String effort = CodingReasoning.requested(input);
        if (effort != null)
            settings.put(CodingReasoning.CONTEXT_KEY, reasoning.freeze(effort, model, files, 0));
        if (VisualReportMode.active(input) && !ReportPresentation.composable(input)) {
            settings.put("reportMode", "visual");
            settings.put("reportPresentation", ReportPresentation.read(input));
        }
        return settings;
    }

    @Override
    public InteractionResponse execute(InteractionRequest request, InteractionContext context, SkillDefinition skill) {
        InteractionExecution.checkCancellation(request);
        var ids = TaskRouter.currentAttachments(request);
        UserAssetService.File single = null;
        if (!ids.isEmpty()) {
            var files = attachments.getIfAvailable();
            if (files == null) throw new IllegalStateException("附件分析暂不可用。");
            var checked = files.validate(new UserAssetService.Owner(request.getTenantId(), request.getUserId()), ids);
            if (checked.size()==1) single = checked.get(0);
        }
        var refs = request.getSessionArtifactRefs();
        var inputs = refs == null || refs.isEmpty() ? ids : history.getObject().resolve(request, context, skill, refs);
        String run = context.requestId();
        var scope = new KernelDataScope(request.getTenantId(), request.getUserId(), context.requestId(),
            context.conversationId(), run, null, Map.of());
        String model = skill != null && skill.modelName() != null && !skill.modelName().isBlank()
            ? skill.modelName() : request.getModelName();
        var settings = preferences(request, model, inputs.size());
        boolean quick = single != null && (refs == null || refs.isEmpty())
            && smallTable(settings, single.fileName(), single.size());
        if (quick) reasoning.applyStructuredDefault(settings, coding.resolveModel(model));
        String instruction = request.getQuery() + "\nPerform requested coding work inside the authorized workspace. "
            + (coding.usesOpenCode(model)
                ? "Deliver the file formats the user requests. Use Markdown for a written report when no format is specified."
                : "Save a Markdown report of the result and its limitations. Include any source files you create in delivery.");
        if (quick) instruction += "\nFor this small table, inspect analysis_catalog once. Prefer one DuckDB SELECT at the requested grain "
            + "with all needed columns, calculated fields and ordering. Reuse that resultTable across frontend_generate_report sections. "
            + "Use x,y for series and row (1-based) with columns for a single observation. Do not query separately per chart. "
            + "Use the returned browserBatch on desktop. Avoid duplicate summaries and unrequested calculations.";
        final String objective = instruction;
        var progress = InteractionExecution.modelProgress(request);
        progress.accept(Map.of("phase", "NATIVE_PREPARING"));
        return identity.as(scope, Set.of(READ, SUBMIT, STOP), () -> {
            var task = coding.submit(scope, "conversation-coding-v1", inputs, objective, model, List.of("REPORT"),
                Map.of(), settings);
            var codingTask = Map.of("runId", run, "taskId", task.taskId());
            progress.accept(Map.of("phase", "NATIVE_PREPARING", "codingRunId", run, "codingTaskId", task.taskId()));
            var lastPhase = new java.util.concurrent.atomic.AtomicReference<String>();
            var result = coding.await(scope, task.taskId(), () -> {
                InteractionExecution.checkCancellation(request);
                return false;
            }, event -> {
                if (Boolean.TRUE.equals(event.get("openCode")) && request.getNativeProgressObserver() != null) {
                    request.getNativeProgressObserver().accept(event);
                }
                String phase = switch (Objects.toString(event.get("summary"), "")) {
                    case "MODEL_REQUEST_STARTED" -> "GENERATING";
                    case "TOOL_STARTED", "COMMAND_STARTED" -> "NATIVE_TOOL";
                    case "FILE_CHANGED" -> "NATIVE_WRITING";
                    case "ARTIFACT_UPLOADED", "ARTIFACT_SEALED" -> "NATIVE_DELIVERY";
                    default -> null;
                };
                if (phase != null && !phase.equals(lastPhase.getAndSet(phase))) progress.accept(Map.of("phase", phase));
            });
            if ("DEADLINE_EXCEEDED".equals(result.get("reasonCode")) && Boolean.TRUE.equals(result.get("terminal"))
                && !Boolean.TRUE.equals(result.get("reconciliationRequired"))
                && !Boolean.TRUE.equals(result.get("cancellationRequested"))) {
                return deadlineResponse(codingTask, result);
            }
            if (!"COMPLETED".equals(result.get("status")))
                throw new IllegalStateException("代码任务未完成。请查看任务运行记录。");
            String answer = result.get("results") instanceof List<?> rows && !rows.isEmpty() && rows.get(0) instanceof Map<?,?> row
                ? Objects.toString(row.get("reportMarkdown"), "") : "";
            if (answer.isBlank()) throw new IllegalStateException("代码任务未取得可显示的结果。请查看任务运行记录。");
            var metadata = new LinkedHashMap<String,Object>();
            if (committed(result)) {
                if (Boolean.TRUE.equals(result.get("fileDeliveryCompleted"))) metadata.put("sessionDelivery", codingTask);
                metadata.put(WorkflowOutcome.METADATA_KEY, new WorkflowOutcome(WorkflowOutcome.Type.READY_TO_ANSWER,
                    "NATIVE_DELIVERY_COMPLETED", List.of(), List.of(), true));
            }
            if (refs != null && !refs.isEmpty()) metadata.put("sessionArtifactRefs", refs);
            metadata.put("codingTaskId", task.taskId());
            metadata.put("codingTask", codingTask);
            metadata.put("executionEngine", coding.usesOpenCode(model) ? "OPENCODE" : "CLINE");
            if (result.get("artifacts") != null) metadata.put("codingArtifacts", result.get("artifacts"));
            if (result.get("visualReport") != null) metadata.put("visualReport", result.get("visualReport"));
            return InteractionResponse.builder().answer(answer).metadata(metadata).toolTraces(List.of()).build();
        });
    }

    private InteractionResponse deadlineResponse(Map<String, String> codingTask, Map<String, Object> receipt) {
        String report = receipt.get("results") instanceof List<?> rows && rows.size() == 1
            && rows.get(0) instanceof Map<?, ?> row ? Objects.toString(row.get("reportMarkdown"), "") : "";
        boolean recovered = !report.isBlank();
        var outcome = new com.chatchat.common.runtime.capability.WorkflowOutcome(recovered
            ? com.chatchat.common.runtime.capability.WorkflowOutcome.Type.PARTIAL_RESULT
            : com.chatchat.common.runtime.capability.WorkflowOutcome.Type.TIME_BUDGET_EXHAUSTED,
            "ANALYSIS_TIMEOUT", List.of(), List.of(), recovered);
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("codingTask", codingTask);
        metadata.put("agent", Map.of("nativeAnalysisSettled", true, "nativeAnalysisReason", "DEADLINE_EXCEEDED"));
        metadata.put(com.chatchat.common.runtime.capability.WorkflowOutcome.METADATA_KEY, outcome);
        if (receipt.get("artifacts") != null) metadata.put("codingArtifacts", receipt.get("artifacts"));
        return InteractionResponse.builder().metadata(metadata)
            .answer(recovered ? "本次分析已达到执行时间上限。以下为已归档的报告。\n\n" + report : "")
            .build();
    }
}
