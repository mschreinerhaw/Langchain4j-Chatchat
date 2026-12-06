package com.chatchat.api.agent.published;

import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.nativecline.NativeHtmlReport;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.task.core.AgentExecutionState;
import com.chatchat.chat.task.core.AgentTaskResponse;
import com.chatchat.chat.task.core.AgentTaskService;
import com.chatchat.chat.task.core.AgentTaskSubmitRequest;
import com.chatchat.chat.task.event.AgentEvent;
import com.chatchat.common.constants.AppConstants;
import com.chatchat.common.response.ApiResponse;
import com.chatchat.common.runtime.coding.VisualReportMode;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Stable external API for invoking published Agents.
 *
 * <p>This controller intentionally owns the public curl contract instead of exposing the
 * internal task controller. Authentication is still handled by the global API filter, while
 * tenant identity, task ownership and role-to-Agent authorization are rechecked here for every
 * operation.</p>
 */
@RestController
@RequiredArgsConstructor
@RequestMapping(AppConstants.API_V1 + "/published-agents")
@Tag(name = "Published Agent API", description = "Authenticated question, status, cancellation and answer APIs for published Agents")
public class PublishedAgentApiController {

    private static final int MAX_HISTORY_WINDOW = 100;
    private static final int DEFAULT_EVENT_LIMIT = 50;
    private static final int MAX_EVENT_LIMIT = 200;
    private static final int MAX_PUBLIC_EVENT_TEXT_LENGTH = 2_000;
    private static final Set<String> PUBLIC_EVENT_PAYLOAD_FIELDS = Set.of(
        "message", "question", "query", "type", "source", "contentpreview", "stage",
        "status", "state", "scope", "toolname", "outcome", "action", "progress",
        "current", "total", "index", "count", "step", "stepid", "stepindex", "stepcount",
        "chunkindex", "chunkcount", "recordfrom", "recordto", "recordcount",
        "workindex", "workcount", "workerid", "heartbeatintervalms", "elapsedms",
        "latencyms", "errorcode", "errormessage", "retrycount", "retryable",
        "createdat", "occurredat", "timestamp", "mode", "handler", "tooltracecount",
        "contractversion", "runtimeeventtype", "ready", "answeravailable",
        "payload", "metadata", "request"
    );

    private final AgentTaskService taskService;
    private final SkillCatalogService skillCatalogService;
    private final EnterpriseAdminService enterpriseAdminService;
    private final ObjectMapper objectMapper;

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.chatchat.api.assets.AssetAnalysisInputs> attachmentInputs;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.chatchat.api.assets.UserAssetController> assetControllers;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<UserAssetService> reportAssets;

    @PostMapping(value="/{agentId}/attachments", consumes=org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary="Upload a supported analysis attachment to the authenticated caller's user space")
    public ApiResponse<?> uploadAttachment(@PathVariable("agentId") String agentId,
        @RequestParam("file") org.springframework.web.multipart.MultipartFile file,HttpServletRequest http) throws java.io.IOException {
        var identity=requireIdentity(http);
        requirePublishedAndAuthorized(agentId,identity.userId());
        var controller=assetControllers==null?null:assetControllers.getIfAvailable();
        if(controller==null)throw new PublishedAgentApiException(HttpStatus.SERVICE_UNAVAILABLE,"User assets are disabled");
        if(file.getSize()>com.chatchat.api.assets.AssetAnalysisInputs.MAX_BYTES)
            throw new PublishedAgentApiException(HttpStatus.PAYLOAD_TOO_LARGE,"Attachment exceeds the 16 MiB analysis limit");
        return controller.upload(http,file);
    }

    @PostMapping("/{agentId}/questions")
    @Operation(summary = "Submit a question to one published Agent")
    public ResponseEntity<ApiResponse<PublishedAgentSubmission>> submit(
        @PathVariable("agentId") String agentId,
        @RequestBody PublishedAgentQuestion request,
        HttpServletRequest servletRequest
    ) {
        RequestIdentity identity = requireIdentity(servletRequest);
        SkillDefinition agent = requirePublishedAndAuthorized(agentId, identity.userId());
        if (request == null || !hasText(request.question())) {
            return badRequest("question is required");
        }

        AgentTaskSubmitRequest taskRequest = new AgentTaskSubmitRequest();
        taskRequest.setTenantId(identity.tenantId());
        taskRequest.setUserId(identity.userId());
        taskRequest.setAgentId(agent.id());
        taskRequest.setSkillId(agent.id());
        taskRequest.setSessionId(hasText(request.sessionId()) ? request.sessionId().trim() : UUID.randomUUID().toString());
        taskRequest.setRequestSource("AGENT_API");
        taskRequest.setQuery(request.question().trim());
        taskRequest.setMode(publishedExecutionMode(agent));
        taskRequest.setStream(false);
        taskRequest.setHistoryWindow(normalizeHistoryWindow(request.historyWindow()));
        taskRequest.setIdempotencyKey(scopedIdempotencyKey(identity.userId(), agent.id(), request.idempotencyKey()));
        taskRequest.setImageAnalysisIds(cleanTextList(request.imageAnalysisIds()));
        taskRequest.setToolInput(sanitizeParameters(request.parameters()));

        try {
            if (request.reportMode() != null) taskRequest.getToolInput().put("reportMode", request.reportMode());
            taskRequest.getToolInput().putIfAbsent("reportMode", "visual");
            VisualReportMode.read(taskRequest.getToolInput());
            if(request.attachmentIds()!=null && !request.attachmentIds().isEmpty()) {
                var inputs=attachmentInputs==null?null:attachmentInputs.getIfAvailable();
                if(inputs==null)throw new PublishedAgentApiException(HttpStatus.SERVICE_UNAVAILABLE,"User assets are disabled");
                inputs.validate(new com.chatchat.api.assets.UserAssetService.Owner(identity.tenantId(),identity.userId()),request.attachmentIds());
                taskRequest.getToolInput().put(com.chatchat.api.assets.AssetAnalysisInputs.IDS,List.copyOf(request.attachmentIds()));
            }
            AgentTaskResponse task = taskService.submit(taskRequest);
            return accepted(
                new PublishedAgentSubmission(
                    task.taskId(), task.executionId(), task.attemptId(), task.sessionId(), agent.id(),
                    task.status(), task.canonicalState(), statusPath(agent.id(), task.taskId()),
                    cancelPath(agent.id(), task.taskId()), answerPath(agent.id(), task.taskId()), task.createTime()
                ),
                "Published Agent question accepted"
            );
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        }
    }

    private String publishedExecutionMode(SkillDefinition agent) {
        String configured = agent == null ? null : agent.defaultMode();
        return "role_chat".equalsIgnoreCase(configured) || "llm_chat".equalsIgnoreCase(configured)
            ? "role_chat"
            : "agent_chat";
    }

    @GetMapping("/{agentId}/questions/{taskId}/status")
    @Operation(summary = "Get the authenticated caller's published Agent run status")
    public ResponseEntity<ApiResponse<PublishedAgentRunStatus>> status(
        @PathVariable("agentId") String agentId,
        @PathVariable("taskId") String taskId,
        @RequestParam(value = "afterSequence", defaultValue = "0") long afterSequence,
        @RequestParam(value = "eventLimit", defaultValue = "50") int eventLimit,
        HttpServletRequest servletRequest
    ) {
        RequestIdentity identity = requireIdentity(servletRequest);
        AgentTaskResponse task = requireOwnedTask(identity, agentId, taskId);
        boolean terminal = terminal(task);
        long normalizedCursor = Math.max(0L, afterSequence);
        int normalizedLimit = Math.max(1, Math.min(MAX_EVENT_LIMIT,
            eventLimit <= 0 ? DEFAULT_EVENT_LIMIT : eventLimit));
        List<AgentEvent> eventPage = taskService.listEventsAfter(
            identity.tenantId(), task.taskId(), normalizedCursor, normalizedLimit + 1);
        boolean hasMoreEvents = eventPage.size() > normalizedLimit;
        List<PublishedAgentEvent> events = eventPage.stream()
            .limit(normalizedLimit)
            .map(this::toPublishedEvent)
            .toList();
        long eventCursor = events.isEmpty()
            ? normalizedCursor
            : events.get(events.size() - 1).sequence();
        return ok(new PublishedAgentRunStatus(
            task.taskId(), task.executionId(), task.attemptId(), task.attemptNumber(), task.sessionId(),
            task.agentId(), task.status(), task.canonicalState(), terminal,
            terminal && hasText(task.answerSummary()), task.errorMessage(), task.createTime(), task.updateTime(),
            cancelPath(task.agentId(), task.taskId()), answerPath(task.agentId(), task.taskId()),
            events, eventCursor, hasMoreEvents
        ));
    }

    private PublishedAgentEvent toPublishedEvent(AgentEvent event) {
        return new PublishedAgentEvent(
            event.getEventId(), event.getSequence() == null ? 0L : event.getSequence(),
            event.getType(), event.getStatus(), event.getEventScope(), event.getParentEventId(),
            event.getExecutionId(), event.getAttemptId(), event.getToolName(),
            publicEventPayload(event.getPayload()), event.getLatencyMs(), event.getErrorCode(),
            event.getRetryCount(), Instant.ofEpochMilli(event.getCreateTime())
        );
    }

    private Object publicEventPayload(String payload) {
        if (!hasText(payload)) {
            return null;
        }
        try {
            Object value = objectMapper.readValue(payload, Object.class);
            return projectPublicEventValue(value);
        } catch (JsonProcessingException ignored) {
            return Map.of("message", boundedEventText(payload));
        }
    }

    private Object projectPublicEventValue(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> target = new LinkedHashMap<>();
            source.forEach((key, child) -> {
                String name = String.valueOf(key);
                if ("TASK_CLASSIFICATION".equals(source.get("stage")) && "taskType".equals(name)
                        && ("QA".equals(child) || "DATA_ANALYSIS".equals(child))) {
                    target.put(name, child);
                } else if (publicEventField(name) && !sensitiveEventField(name) && !privateEventField(name)) {
                    target.put(name, projectPublicEventValue(child));
                }
            });
            return target;
        }
        if (value instanceof List<?> source) {
            return source.stream().limit(20).map(this::projectPublicEventValue).toList();
        }
        if (value instanceof String text) {
            return boundedEventText(text);
        }
        return value;
    }

    private boolean publicEventField(String name) {
        if (name == null) {
            return false;
        }
        String normalized = name.replace("_", "").replace("-", "").toLowerCase();
        return PUBLIC_EVENT_PAYLOAD_FIELDS.contains(normalized);
    }

    private String boundedEventText(String value) {
        if (value == null || value.length() <= MAX_PUBLIC_EVENT_TEXT_LENGTH) {
            return value;
        }
        return value.substring(0, MAX_PUBLIC_EVENT_TEXT_LENGTH) + "…";
    }

    private boolean sensitiveEventField(String name) {
        String normalized = name == null ? "" : name.replace("_", "").replace("-", "").toLowerCase();
        return normalized.contains("token") || normalized.contains("password")
            || normalized.contains("secret") || normalized.contains("authorization")
            || normalized.contains("apikey") || normalized.contains("credential")
            || normalized.contains("cookie");
    }

    private boolean privateEventField(String name) {
        if (name == null || name.startsWith("__")) {
            return true;
        }
        String normalized = name.replace("_", "").replace("-", "").toLowerCase();
        return normalized.equals("tenantid") || normalized.equals("userid")
            || normalized.equals("idempotencykey") || normalized.equals("resumetaskid")
            || normalized.equals("systemprompt") || normalized.equals("taskid")
            || normalized.equals("runid") || normalized.equals("runtimeeventid")
            || normalized.equals("executionid") || normalized.equals("attemptid")
            || normalized.equals("sessionid") || normalized.equals("rawobservationlocation");
    }

    @GetMapping("/{agentId}/questions/{taskId}/answer")
    @Operation(summary = "Get the final answer for the authenticated caller's published Agent run")
    public ResponseEntity<ApiResponse<PublishedAgentAnswer>> answer(
        @PathVariable("agentId") String agentId,
        @PathVariable("taskId") String taskId,
        HttpServletRequest servletRequest
    ) {
        RequestIdentity identity = requireIdentity(servletRequest);
        AgentTaskResponse task = requireOwnedTask(identity, agentId, taskId);
        AgentTaskService.AgentNotificationContent content = taskService
            .finalNotificationContent(identity.tenantId(), task.taskId())
            .orElse(null);
        boolean terminal = terminal(task);
        boolean hasAnswer = content != null && hasText(content.answer());
        PublishedAgentReport report = null;
        if (reportEligible(identity, task, content)) {
            var archive = content.reportArchive();
            if (servletRequest.getAttribute(ApiAuthenticationFilter.AGENT_API_TOKEN_ID) != null) {
                report = new PublishedAgentReport(reportPath(task), reportPath(task) + "?bundle=true",
                    archive == null ? "answer_html" : "archived_html",
                    archive == null ? "report.html" : archive.entryPath(), null);
            } else if (archive != null) {
                report = new PublishedAgentReport(null, null, "archived_html", archive.entryPath(),
                    "/api/v1/interactions/user-assets/" + archive.fileId() + "/report-bundle");
            }
        }
        return ok(new PublishedAgentAnswer(
            task.taskId(), task.executionId(), task.attemptId(), task.sessionId(), task.agentId(),
            task.status(), task.canonicalState(), terminal, hasAnswer || report != null,
            hasAnswer ? content.answer() : null,
            content == null ? List.of() : content.references(),
            task.errorMessage(), task.updateTime(), report
        ));
    }

    @GetMapping("/{agentId}/questions/{taskId}/report")
    @Operation(summary = "Download the caller's HTML report or complete report bundle using an Agent API token")
    public ResponseEntity<byte[]> report(@PathVariable("agentId") String agentId, @PathVariable("taskId") String taskId,
        @RequestParam(name = "bundle", defaultValue = "false") boolean bundle, HttpServletRequest request) throws java.io.IOException {
        var identity = requireIdentity(request);
        if (request.getAttribute(ApiAuthenticationFilter.AGENT_API_TOKEN_ID) == null) {
            throw new PublishedAgentApiException(HttpStatus.FORBIDDEN, "An Agent API token is required for HTML report delivery");
        }
        var task = requireOwnedTask(identity, agentId, taskId);
        var content = taskService.finalNotificationContent(identity.tenantId(), task.taskId()).orElse(null);
        if (!reportEligible(identity, task, content)) {
            throw new PublishedAgentApiException(HttpStatus.NOT_FOUND, "HTML report is not available");
        }
        var archive = content.reportArchive();
        List<NativeHtmlReport.Resource> files;
        String entry;
        if (archive != null) {
            var assets = reportAssets == null ? null : reportAssets.getIfAvailable();
            if (assets == null) throw new PublishedAgentApiException(HttpStatus.SERVICE_UNAVAILABLE, "Report storage is unavailable");
            var owner = new UserAssetService.Owner(identity.tenantId(), identity.userId());
            var file = assets.get(owner, archive.fileId());
            if (!archive.taskId().equals(file.taskId()) || !archive.runId().equals(file.runId())) {
                throw new PublishedAgentApiException(HttpStatus.NOT_FOUND, "HTML report is not available");
            }
            var loaded = NativeHtmlReport.load(assets, owner, archive.fileId());
            entry = NativeHtmlReport.path(loaded.entry());
            files = loaded.files();
        } else {
            entry = "report.html";
            files = List.of(NativeHtmlReport.Resource.of(entry, PublishedAgentHtml.render(content.answer())));
        }
        byte[] body = bundle ? PublishedAgentHtml.zip(files) : PublishedAgentHtml.entry(files, entry);
        return attachment(bundle ? MediaType.parseMediaType("application/zip") : PublishedAgentHtml.TYPE,
            bundle ? "report.zip" : "report.html", body);
    }

    private boolean reportEligible(RequestIdentity identity, AgentTaskResponse task, AgentTaskService.AgentNotificationContent content) {
        return terminal(task) && Set.of(AgentExecutionState.SUCCEEDED, AgentExecutionState.PARTIAL)
            .contains(AgentExecutionState.fromWire(task.canonicalState()))
            && content != null && (hasText(content.answer()) || content.reportArchive() != null)
            && taskService.publishedAgentReportEnabled(identity.tenantId(), task.taskId());
    }

    private String reportPath(AgentTaskResponse task) {
        return cancelPath(task.agentId(), task.taskId()) + "/report";
    }

    private ResponseEntity<byte[]> attachment(MediaType type, String filename, byte[] bytes) {
        return ResponseEntity.ok().contentType(type).cacheControl(CacheControl.noStore())
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString())
            .header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", "sandbox allow-scripts; default-src 'none'; style-src 'unsafe-inline' data:; img-src data: blob:; script-src 'unsafe-inline' data: blob:")
            .body(bytes);
    }

    @DeleteMapping("/{agentId}/questions/{taskId}")
    @Operation(summary = "Cancel the authenticated caller's published Agent run")
    public ResponseEntity<ApiResponse<PublishedAgentCancellation>> cancel(
        @PathVariable("agentId") String agentId,
        @PathVariable("taskId") String taskId,
        HttpServletRequest servletRequest
    ) {
        RequestIdentity identity = requireIdentity(servletRequest);
        AgentTaskResponse ownedTask = requireOwnedTask(identity, agentId, taskId);
        AgentTaskResponse cancelled = terminal(ownedTask)
            ? ownedTask
            : taskService.cancel(identity.tenantId(), ownedTask.taskId());
        return ok(new PublishedAgentCancellation(
            cancelled.taskId(), cancelled.executionId(), cancelled.attemptId(),
            cancelled.agentId(), cancelled.status(), cancelled.canonicalState(),
            terminal(cancelled), cancelled.updateTime()
        ));
    }

    @GetMapping(value = "/{agentId}/curl-example", params = "format!=markdown")
    @Operation(summary = "Generate admin-only curl examples for one published Agent")
    public ResponseEntity<ApiResponse<PublishedAgentCurlExample>> curlExample(
        @PathVariable("agentId") String agentId,
        HttpServletRequest servletRequest
    ) {
        RequestIdentity identity = requireIdentity(servletRequest);
        if (!isPlatformAdmin(identity, servletRequest)) {
            return forbidden("Only the platform administrator can view curl examples");
        }
        SkillDefinition agent = requirePublishedAndAuthorized(agentId, identity.userId());
        String baseUrl = ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
        return ok(buildCurlExample(baseUrl, agent));
    }

    @GetMapping(value = "/{agentId}/curl-example", params = "format=markdown")
    @Operation(summary = "Download a published Agent's Markdown integration guide")
    public ResponseEntity<byte[]> integrationGuide(@PathVariable("agentId") String agentId, HttpServletRequest request)
        throws java.io.IOException {
        var identity = requireIdentity(request);
        if (!isPlatformAdmin(identity, request)) {
            throw new PublishedAgentApiException(HttpStatus.FORBIDDEN, "Only the platform administrator can download the integration guide");
        }
        var agent = requirePublishedAndAuthorized(agentId, identity.userId());
        String baseUrl = ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
        String guide = new ClassPathResource("api-docs/published-agent.md").getContentAsString(StandardCharsets.UTF_8)
            .replace("{{AGENT_ID}}", agent.id())
            .replace("{{BASE_URL}}", shellDoubleQuoted(baseUrl));
        return attachment(MediaType.parseMediaType("text/markdown; charset=UTF-8"), agent.id() + "-api.md",
            guide.getBytes(StandardCharsets.UTF_8));
    }

    private PublishedAgentCurlExample buildCurlExample(String baseUrl, SkillDefinition agent) {
        String escapedBaseUrl = shellDoubleQuoted(baseUrl);
        String escapedAgentId = shellDoubleQuoted(agent.id());
        String body;
        try {
            body = objectMapper.writeValueAsString(Map.of(
                "sessionId", "6f2e7d6a-21b8-4ea4-a4d6-4cb81fa31c57",
                "question", "Describe your capabilities and answer an example question",
                "reportMode", "visual"
            ));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unable to generate curl request body", ex);
        }
        String submit = "curl --silent --show-error --fail --connect-timeout 10 --max-time 30 --request POST \"${AGENT_BASE_URL}/api/v1/published-agents/"
            + escapedAgentId + "/questions\" \\\n"
            + "  --header \"Authorization: Bearer ${AGENT_TOKEN}\" \\\n"
            + "  --header \"Accept: application/json\" \\\n"
            + "  --header \"Content-Type: application/json\" \\\n"
            + "  --data '" + body.replace("'", "'\\''") + "'";
        String status = "curl --silent --show-error --fail --connect-timeout 10 --max-time 30 --request GET \"${AGENT_BASE_URL}/api/v1/published-agents/"
            + escapedAgentId + "/questions/${TASK_ID}/status?afterSequence=${EVENT_CURSOR:-0}&eventLimit=100\" \\\n"
            + "  --header \"Authorization: Bearer ${AGENT_TOKEN}\" \\\n"
            + "  --header \"Accept: application/json\"";
        String cancel = "curl --silent --show-error --fail --connect-timeout 10 --max-time 30 --request DELETE \"${AGENT_BASE_URL}/api/v1/published-agents/"
            + escapedAgentId + "/questions/${TASK_ID}\" \\\n"
            + "  --header \"Authorization: Bearer ${AGENT_TOKEN}\" \\\n"
            + "  --header \"Accept: application/json\"";
        String answer = "curl --silent --show-error --fail --connect-timeout 10 --max-time 30 --request GET \"${AGENT_BASE_URL}/api/v1/published-agents/"
            + escapedAgentId + "/questions/${TASK_ID}/answer\" \\\n"
            + "  --header \"Authorization: Bearer ${AGENT_TOKEN}\" \\\n"
            + "  --header \"Accept: application/json\"";
        String upload = "curl --silent --show-error --fail --connect-timeout 10 --max-time 60 --request POST \"${AGENT_BASE_URL}/api/v1/published-agents/"
            + escapedAgentId + "/attachments\" --header \"Authorization: Bearer ${AGENT_TOKEN}\" --form \"file=@${ATTACHMENT_FILE}\"";
        String complete = "export AGENT_BASE_URL=\"" + escapedBaseUrl + "\"\n"
            + "export AGENT_TOKEN=\"<paste-agent-api-token>\"\n\n"
            + "# Optional: set ATTACHMENT_FILE to a supported local analysis file before running this example.\n"
            + "QUESTION_JSON='" + body.replace("'", "'\\''") + "'\n"
            + "if [ -n \"${ATTACHMENT_FILE:-}\" ]; then\n"
            + "  if ! UPLOAD_RESPONSE=$(" + upload + "); then exit 1; fi\n"
            + "  ATTACHMENT_ID=$(printf '%s' \"${UPLOAD_RESPONSE}\" | jq -r '.data.id // empty')\n"
            + "  if [ -z \"${ATTACHMENT_ID}\" ]; then echo \"Attachment upload failed\" >&2; exit 1; fi\n"
            + "  QUESTION_JSON=$(printf '%s' \"${QUESTION_JSON}\" | jq --arg id \"${ATTACHMENT_ID}\" '. + {attachmentIds: [$id]}')\n"
            + "fi\n\n"
            + "# Set STOP_AGENT_RUN=true to demonstrate caller-initiated cancellation after the first status query.\n"
            + "STOP_AGENT_RUN=\"${STOP_AGENT_RUN:-false}\"\n\n"
            + "# This example uses jq to read data.taskId from the submit response.\n"
            + "# 1. Submit a question. sessionId uses the same UUID format as ChatChat sessions.\n"
            + "if ! SUBMIT_RESPONSE=$(" + submit.replace("--data '" + body.replace("'", "'\\''") + "'", "--data \"${QUESTION_JSON}\"") + "); then\n"
            + "  echo \"Failed to submit the Agent question. Check the URL, token and HTTP error above.\" >&2\n"
            + "  exit 1\n"
            + "fi\n"
            + "printf '%s\\n' \"${SUBMIT_RESPONSE}\"\n"
            + "TASK_ID=$(printf '%s' \"${SUBMIT_RESPONSE}\" | jq -r '.data.taskId // empty')\n"
            + "if [ -z \"${TASK_ID}\" ]; then\n"
            + "  echo \"Unable to read data.taskId from the submit response.\" >&2\n"
            + "  exit 1\n"
            + "fi\n\n"
            + "EVENT_CURSOR=0\n"
            + "POLL_TIMEOUT_SECONDS=900\n"
            + "POLL_STARTED_AT=$(date +%s)\n"
            + "# 2. Query status and incremental events until data.terminal is true.\n"
            + "while true; do\n"
            + "  if ! STATUS_RESPONSE=$(" + status + "); then\n"
            + "    echo \"Failed to query Agent task ${TASK_ID}.\" >&2\n"
            + "    exit 1\n"
            + "  fi\n"
            + "  printf '%s\\n' \"${STATUS_RESPONSE}\"\n"
            + "  EVENT_CURSOR=$(printf '%s' \"${STATUS_RESPONSE}\" | jq -r '.data.eventCursor // 0')\n"
            + "  TERMINAL=$(printf '%s' \"${STATUS_RESPONSE}\" | jq -r '.data.terminal // false')\n"
            + "  ANSWER_AVAILABLE=$(printf '%s' \"${STATUS_RESPONSE}\" | jq -r '.data.answerAvailable // false')\n"
            + "  HAS_MORE_EVENTS=$(printf '%s' \"${STATUS_RESPONSE}\" | jq -r '.data.hasMoreEvents // false')\n"
            + "  # 3. Optionally stop a non-terminal run. DELETE is idempotent for an already terminal task.\n"
            + "  if [ \"${STOP_AGENT_RUN}\" = \"true\" ] && [ \"${TERMINAL}\" != \"true\" ]; then\n"
            + "    if ! CANCEL_RESPONSE=$(" + cancel + "); then\n"
            + "      echo \"Failed to stop Agent task ${TASK_ID}.\" >&2\n"
            + "      exit 1\n"
            + "    fi\n"
            + "    printf '%s\\n' \"${CANCEL_RESPONSE}\"\n"
            + "    STOP_AGENT_RUN=false\n"
            + "  fi\n"
            + "  if [ \"${TERMINAL}\" = \"true\" ] && [ \"${HAS_MORE_EVENTS}\" != \"true\" ]; then\n"
            + "    break\n"
            + "  fi\n"
            + "  if [ $(( $(date +%s) - POLL_STARTED_AT )) -ge \"${POLL_TIMEOUT_SECONDS}\" ]; then\n"
            + "    echo \"Timed out waiting for Agent task ${TASK_ID}; query the status URL again later.\" >&2\n"
            + "    exit 124\n"
            + "  fi\n"
            + "  sleep 2\n"
            + "done\n\n"
            + "# 4. Always query the answer endpoint after terminal state. A cancelled task normally returns ready=false.\n"
            + "if ! ANSWER_RESPONSE=$(" + answer + "); then\n"
            + "  echo \"Failed to query the answer for Agent task ${TASK_ID}.\" >&2\n"
            + "  exit 1\n"
            + "fi\n"
            + "printf '%s\\n' \"${ANSWER_RESPONSE}\"\n"
            + "ANSWER_READY=$(printf '%s' \"${ANSWER_RESPONSE}\" | jq -r '.data.ready // false')\n"
            + "if [ \"${ANSWER_READY}\" != \"true\" ]; then\n"
            + "  FINAL_STATE=$(printf '%s' \"${ANSWER_RESPONSE}\" | jq -r '.data.canonicalState // .data.status // \"UNKNOWN\"')\n"
            + "  echo \"Agent task ended in ${FINAL_STATE} without a final answer.\" >&2\n"
            + "fi";
        return new PublishedAgentCurlExample(
            agent.id(), agent.label(), baseUrl, "AGENT_TOKEN", submit, status, cancel, answer, complete,
            "Use a dedicated Agent API token issued by an administrator. Tenant, user and role-to-Agent authorization are enforced server-side.", upload
        );
    }

    private AgentTaskResponse requireOwnedTask(RequestIdentity identity, String requestedAgentId, String taskId) {
        if (!hasText(taskId)) {
            throw new PublishedAgentApiException(HttpStatus.BAD_REQUEST, "taskId is required");
        }
        String normalizedAgentId = normalizeAgentId(requestedAgentId);
        if (!enterpriseAdminService.canAccessAgent(identity.userId(), normalizedAgentId)) {
            throw new PublishedAgentApiException(HttpStatus.FORBIDDEN, "Current role is not allowed to use this Agent");
        }
        AgentTaskResponse task;
        try {
            task = taskService.get(identity.tenantId(), taskId.trim()).orElse(null);
        } catch (IllegalArgumentException ex) {
            task = null;
        }
        if (task == null || !identity.tenantId().equals(task.tenantId())) {
            throw new PublishedAgentApiException(HttpStatus.NOT_FOUND, "Published Agent task not found");
        }
        if (!normalizedAgentId.equals(normalizeAgentId(task.agentId()))) {
            throw new PublishedAgentApiException(HttpStatus.NOT_FOUND, "Published Agent task not found");
        }
        if (!identity.userId().equals(task.userId())) {
            throw new PublishedAgentApiException(HttpStatus.FORBIDDEN, "Task belongs to another user");
        }
        return task;
    }

    private SkillDefinition requirePublishedAndAuthorized(String agentId, String userId) {
        String normalizedAgentId = normalizeAgentId(agentId);
        if (!skillCatalogService.isPublished(normalizedAgentId)) {
            throw new PublishedAgentApiException(HttpStatus.NOT_FOUND, "Published Agent not found");
        }
        if (!enterpriseAdminService.canAccessAgent(userId, normalizedAgentId)) {
            throw new PublishedAgentApiException(HttpStatus.FORBIDDEN, "Current role is not allowed to use this Agent");
        }
        SkillDefinition agent = skillCatalogService.resolve(normalizedAgentId);
        if (agent == null || !normalizedAgentId.equals(normalizeAgentId(agent.id()))) {
            throw new PublishedAgentApiException(HttpStatus.NOT_FOUND, "Published Agent not found");
        }
        return agent;
    }

    private RequestIdentity requireIdentity(HttpServletRequest request) {
        String tenantId = requestAttribute(request, ApiAuthenticationFilter.CURRENT_TENANT_ID);
        String userId = requestAttribute(request, ApiAuthenticationFilter.CURRENT_USER_ID);
        if (!hasText(tenantId) || !hasText(userId)) {
            throw new PublishedAgentApiException(HttpStatus.UNAUTHORIZED, "Authentication is required");
        }
        return new RequestIdentity(tenantId.trim(), userId.trim());
    }

    private boolean isPlatformAdmin(RequestIdentity identity, HttpServletRequest request) {
        return enterpriseAdminService.hasAllAgentAccess(identity.userId());
    }

    private boolean terminal(AgentTaskResponse task) {
        try {
            return AgentExecutionState.fromWire(task.canonicalState()).terminal();
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private String scopedIdempotencyKey(String userId, String agentId, String value) {
        if (!hasText(value)) {
            return null;
        }
        String material = userId + "\n" + agentId + "\n" + value.trim();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return "published-api:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private Map<String, Object> sanitizeParameters(Map<String, Object> parameters) {
        Map<String, Object> sanitized = new LinkedHashMap<>();
        if (parameters == null) {
            return sanitized;
        }
        parameters.forEach((key, value) -> {
            if (hasText(key) && !key.trim().startsWith("__")) {
                sanitized.put(key.trim(), value);
            }
        });
        return sanitized;
    }

    private List<String> cleanTextList(List<String> values) {
        if (values == null) {
            return new ArrayList<>();
        }
        return values.stream().filter(this::hasText).map(String::trim).distinct().toList();
    }

    private Integer normalizeHistoryWindow(Integer value) {
        return value == null ? null : Math.max(0, Math.min(MAX_HISTORY_WINDOW, value));
    }

    private String normalizeAgentId(String value) {
        if (!hasText(value)) {
            throw new PublishedAgentApiException(HttpStatus.BAD_REQUEST, "agentId is required");
        }
        String normalized = value.trim().toLowerCase();
        if (!normalized.matches("[a-z0-9_-]{2,64}")) {
            throw new PublishedAgentApiException(HttpStatus.BAD_REQUEST, "agentId is invalid");
        }
        return normalized;
    }

    private String requestAttribute(HttpServletRequest request, String name) {
        Object value = request == null ? null : request.getAttribute(name);
        return value == null ? null : String.valueOf(value);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String shellDoubleQuoted(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$").replace("`", "\\`");
    }

    private String statusPath(String agentId, String taskId) {
        return AppConstants.API_V1 + "/published-agents/" + agentId + "/questions/" + taskId + "/status";
    }

    private String answerPath(String agentId, String taskId) {
        return AppConstants.API_V1 + "/published-agents/" + agentId + "/questions/" + taskId + "/answer";
    }

    private String cancelPath(String agentId, String taskId) {
        return AppConstants.API_V1 + "/published-agents/" + agentId + "/questions/" + taskId;
    }

    private <T> ResponseEntity<ApiResponse<T>> ok(T data) {
        return ResponseEntity.ok(ApiResponse.success(data));
    }

    private <T> ResponseEntity<ApiResponse<T>> accepted(T data, String message) {
        ApiResponse<T> response = ApiResponse.success(data, message);
        response.setCode(HttpStatus.ACCEPTED.value());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }

    private <T> ResponseEntity<ApiResponse<T>> badRequest(String message) {
        return ResponseEntity.badRequest().body(ApiResponse.badRequest(message));
    }

    private <T> ResponseEntity<ApiResponse<T>> forbidden(String message) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(403, message));
    }

    @org.springframework.web.bind.annotation.ExceptionHandler(PublishedAgentApiException.class)
    public ResponseEntity<ApiResponse<Void>> handleApiException(PublishedAgentApiException ex) {
        return ResponseEntity.status(ex.status()).body(ApiResponse.error(ex.status().value(), ex.getMessage()));
    }

    public record PublishedAgentQuestion(
        String question,
        String sessionId,
        String idempotencyKey,
        Integer historyWindow,
        List<String> imageAnalysisIds,
        Map<String, Object> parameters,
        List<String> attachmentIds,
        String reportMode
    ) {
    }

    public record PublishedAgentSubmission(
        String taskId,
        String executionId,
        String attemptId,
        String sessionId,
        String agentId,
        String status,
        String canonicalState,
        String statusUrl,
        String cancelUrl,
        String answerUrl,
        Instant submittedAt
    ) {
    }

    public record PublishedAgentRunStatus(
        String taskId,
        String executionId,
        String attemptId,
        int attemptNumber,
        String sessionId,
        String agentId,
        String status,
        String canonicalState,
        boolean terminal,
        boolean answerAvailable,
        String error,
        Instant createdAt,
        Instant updatedAt,
        String cancelUrl,
        String answerUrl,
        List<PublishedAgentEvent> events,
        long eventCursor,
        boolean hasMoreEvents
    ) {
    }

    public record PublishedAgentEvent(
        String eventId,
        long sequence,
        String type,
        String status,
        String scope,
        String parentEventId,
        String executionId,
        String attemptId,
        String toolName,
        Object payload,
        Long latencyMs,
        String errorCode,
        Integer retryCount,
        Instant occurredAt
    ) {
    }

    public record PublishedAgentAnswer(
        String taskId,
        String executionId,
        String attemptId,
        String sessionId,
        String agentId,
        String status,
        String canonicalState,
        boolean terminal,
        boolean ready,
        String answer,
        List<Map<String, Object>> references,
        String error,
        Instant updatedAt,
        PublishedAgentReport report
    ) {
    }

    public record PublishedAgentReport(String downloadUrl, String bundleUrl, String source, String entryPath,
                                       String viewUrl) {}

    public record PublishedAgentCancellation(
        String taskId,
        String executionId,
        String attemptId,
        String agentId,
        String status,
        String canonicalState,
        boolean terminal,
        Instant updatedAt
    ) {
    }

    public record PublishedAgentCurlExample(
        String agentId,
        String agentName,
        String baseUrl,
        String tokenEnvironmentVariable,
        String submitCurl,
        String statusCurl,
        String cancelCurl,
        String answerCurl,
        String completeExample,
        String securityNotice,
        String attachmentUploadCurl
    ) {
    }

    private record RequestIdentity(String tenantId, String userId) {
    }

    private static final class PublishedAgentApiException extends RuntimeException {
        private final HttpStatus status;

        private PublishedAgentApiException(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }

        private HttpStatus status() {
            return status;
        }
    }
}
