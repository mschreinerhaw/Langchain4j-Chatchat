package com.chatchat.mcpserver.ops.http;

import com.chatchat.agents.protocol.ModelProtocolJson;

import com.chatchat.mcpserver.audit.InvocationAuditService;
import com.chatchat.mcpserver.http.ApiBusinessResponseEvaluator;
import com.chatchat.mcpserver.template.TemplateParameterValidator;
import com.chatchat.mcpserver.template.workflow.TemplateParameterWorkflow;
import com.chatchat.tools.livedata.LivedataSessionService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class HttpRequestToolService {

    private static final List<String> ALLOWED_METHODS = List.of("GET", "POST", "PUT", "DELETE");
    private static final Pattern DOUBLE_BRACE_TOKEN = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*}}");
    private static final Pattern SINGLE_BRACE_TOKEN = Pattern.compile("\\{([A-Za-z0-9_.-]+)}");
    private static final int LOG_DETAIL_LIMIT = 4000;

    private final ObjectMapper objectMapper;
    private final InvocationAuditService auditService;
    private final TemplateParameterValidator parameterValidator;
    private final ObjectProvider<LivedataSessionService> livedataSessionServiceProvider;
    private TemplateParameterWorkflow parameterWorkflow;
    @Autowired private GatewaySessions sessions;

    @Autowired
    void configureTemplateParameterWorkflow(TemplateParameterWorkflow parameterWorkflow) {
        this.parameterWorkflow = parameterWorkflow;
    }

    public HttpRequestToolResult execute(Map<String, Object> arguments) {
        return executeRequest(new LinkedHashMap<>(arguments == null ? Map.of() : arguments), false, null);
    }

    private HttpRequestToolResult executeRequest(Map<String, Object> request, boolean livedataRequest, HttpEndpointConfig gateway) {
        long startedAt = System.currentTimeMillis();
        HttpRequestToolResult result;
        try {
            result = send(request, startedAt, gateway, "HTTP_REQUEST");
            if (livedataRequest && isLivedataAuthenticationFailure(result.body())) {
                LivedataSessionService sessionService = livedataSessionServiceProvider.getIfAvailable();
                if (sessionService != null) {
                    applyLivedataSession(request, sessionService.refreshSessionId());
                    result = send(request, startedAt, null, "HTTP_REQUEST_RETRY");
                }
            }
        } catch (Exception ex) {
            long durationMs = Math.max(0, System.currentTimeMillis() - startedAt);
            result = new HttpRequestToolResult(
                false,
                text(request, "method"),
                text(request, "url"),
                0,
                null,
                null,
                Map.of(),
                durationMs,
                ex.getMessage(),
                httpSourceMetadata(request, text(request, "method"), text(request, "url"))
            );
        }
        logHttpResult(request, result);
        auditService.recordOpsHttpCall(request, result);
        return result;
    }

    private HttpRequestToolResult send(Map<String, Object> request,
                                       long startedAt,
                                       HttpEndpointConfig gateway,
                                       String executionType) throws Exception {
        String method = normalizeMethod(text(request, "method"));
        String url = requireText(text(request, "url"), "url is required");
        int timeoutMs = normalizeTimeout(request.get("timeoutMs"));
        Map<String, String> headers = readHeaders(request.get("headers"));
        Object body = request.get("body");
        log.info("MCP execution detail: executionType={}, tool={}, endpointId={}, method={}, url={}, timeoutMs={}, sourceTaskId={}, headers={}, body={}",
            executionType, text(request, "toolName"), text(request, "endpointId"), method, redactUrl(url), timeoutMs,
            text(request, "sourceTaskId"), redact(headers), truncate(toLogText(redact(body))));
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofMillis(timeoutMs));
        headers.forEach(builder::header);
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            String bodyText = bodyText(body);
            builder.method(method, HttpRequest.BodyPublishers.ofString(bodyText, StandardCharsets.UTF_8));
            if (headers.keySet().stream().noneMatch("content-type"::equalsIgnoreCase)) {
                builder.header("Content-Type", "application/json");
            }
        }
        GatewaySessions.Reply reply;
        if (gateway != null) {
            reply = sessions.send(gateway.getId(), gateway.getUrlTemplate(), gateway.getSessionConfigJson(),
                builder.build(), bodyText(body));
        } else {
            HttpResponse<String> response = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
                .send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            reply = new GatewaySessions.Reply(response.statusCode(), response.body(), response.headers().map());
        }
        Object parsedBody = parseBody(reply.body());
        boolean httpSuccess = reply.status() >= 200 && reply.status() < 300;
        String businessFailure = ApiBusinessResponseEvaluator.failure(parsedBody);
        boolean success = httpSuccess && businessFailure == null;
        String errorMessage = !httpSuccess
            ? "HTTP " + reply.status()
            : businessFailure;
        return new HttpRequestToolResult(
            success,
            method,
            url,
            reply.status(),
            parsedBody,
            reply.body(),
            Map.copyOf(reply.headers()),
            Math.max(0, System.currentTimeMillis() - startedAt),
            errorMessage,
            httpSourceMetadata(request, method, url)
        );
    }

    public HttpRequestToolResult execute(HttpEndpointConfig config, Map<String, Object> arguments) {
        assertExecutionCapability(config);
        Map<String, Object> safeArguments = validatedTemplateArguments(config, arguments == null ? Map.of() : arguments);
        boolean dynamic = config.getSessionConfigJson() != null && !config.getSessionConfigJson().isBlank();
        boolean livedataRequest = !dynamic && isLivedataEndpoint(config);
        if (livedataRequest) {
            LivedataSessionService sessionService = livedataSessionServiceProvider.getIfAvailable();
            if (sessionService != null) {
                safeArguments.put(LivedataSessionService.SESSION_ARGUMENT, sessionService.currentSessionId());
            }
        }
        Map<String, Object> request = toRequest(config, safeArguments);
        if (livedataRequest && safeArguments.containsKey(LivedataSessionService.SESSION_ARGUMENT)) {
            applyLivedataSession(request, String.valueOf(safeArguments.get(LivedataSessionService.SESSION_ARGUMENT)));
        }
        request.put("toolName", config.getToolName());
        request.put("endpointId", config.getId());
        request.put("endpointName", config.getName());
        request.put("endpointTitle", config.getTitle());
        request.put("endpointDescription", config.getDescription());
        request.put("endpointCategory", config.getCategory());
        request.put("environment", config.getEnvironment());
        return executeRequest(request, livedataRequest, dynamic ? config : null);
    }

    private Map<String, Object> httpSourceMetadata(Map<String, Object> request, String method, String url) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("toolName", text(request, "toolName"));
        metadata.put("endpointId", text(request, "endpointId"));
        metadata.put("endpointName", text(request, "endpointName"));
        metadata.put("environment", text(request, "environment"));
        metadata.put("method", method);
        metadata.put("url", url);
        metadata.put("businessName", firstNonBlank(text(request, "endpointTitle"), text(request, "endpointName")));
        metadata.put("businessDescription", text(request, "endpointDescription"));
        metadata.put("category", text(request, "endpointCategory"));
        return metadata;
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> validatedTemplateArguments(HttpEndpointConfig config, Map<String, Object> arguments) {
        Object explicit = arguments.get("parameters");
        Map<String, Object> explicitParameters = explicit instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : Map.of();
        Map<String, Object> parameters = new LinkedHashMap<>(templateParameterWorkflow().execute(
            new TemplateParameterWorkflow.Request(config.getToolName(), config.getInputSchemaJson(),
                explicitParameters, arguments)).parameters());
        copyIfPresent(arguments, parameters, "sourceTaskId");
        return parameters;
    }

    private TemplateParameterWorkflow templateParameterWorkflow() {
        if (parameterWorkflow == null) {
            parameterWorkflow = new TemplateParameterWorkflow(parameterValidator, objectMapper);
        }
        return parameterWorkflow;
    }

    private void copyIfPresent(Map<String, Object> source, Map<String, Object> target, String key) {
        if (source == null || target == null || key == null || !source.containsKey(key)) {
            return;
        }
        Object value = source.get(key);
        if (value != null && !String.valueOf(value).isBlank()) {
            target.put(key, value);
        }
    }

    private void assertExecutionCapability(HttpEndpointConfig config) {
        if (config.getCapabilitiesJson() == null || config.getCapabilitiesJson().isBlank()) {
            log.warn("MCP HTTP asset has no protocol capabilities configured; allowing legacy execution: endpointId={}, endpointName={}, tool={}",
                config.getId(), config.getName(), config.getToolName());
            return;
        }
        Set<String> capabilities;
        try {
            capabilities = objectMapper.readValue(config.getCapabilitiesJson(), new TypeReference<List<String>>() {}).stream()
                .filter(value -> value != null && !value.isBlank())
                .map(value -> value.trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        } catch (Exception ex) {
            throw new IllegalArgumentException("HTTP endpoint capabilities config is invalid");
        }
        if (capabilities.stream().noneMatch(value -> value.equals("http_request")
            || value.equals("http")
            || value.equals("rest")
            || value.equals("api_call"))) {
            throw new IllegalArgumentException("HTTP endpoint does not declare HTTP request execution capability: "
                + config.getToolName());
        }
    }

    private String normalizeMethod(String value) {
        String method = value == null || value.isBlank() ? "GET" : value.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(method)) {
            throw new IllegalArgumentException("HTTP method must be GET, POST, PUT or DELETE");
        }
        return method;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> readHeaders(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        map.forEach((key, headerValue) -> {
            if (key != null && headerValue != null) {
                headers.put(String.valueOf(key), String.valueOf(headerValue));
            }
        });
        return headers;
    }

    private String bodyText(Object body) throws Exception {
        if (body == null) {
            return "";
        }
        if (body instanceof String text) {
            return text;
        }
        return ModelProtocolJson.compact(body);
    }

    private Map<String, Object> toRequest(HttpEndpointConfig config, Map<String, Object> arguments) {
        Set<String> consumed = new LinkedHashSet<>();
        Map<String, Object> request = new LinkedHashMap<>();
        String method = normalizeMethod(config.getMethod());
        String url = replaceTokens(config.getUrlTemplate(), arguments, consumed, true);
        url = replaceSingleBraceTokens(url, arguments, consumed);
        Map<String, String> headers = renderHeaders(config.getHeadersJson(), arguments, consumed);
        Object body = renderBody(config, arguments, consumed);
        if ("GET".equals(method) || "DELETE".equals(method)) {
            url = appendQueryParams(url, arguments, consumed);
        }
        request.put("method", method);
        request.put("url", url);
        request.put("headers", headers);
        request.put("body", body);
        request.put("timeoutMs", config.getTimeoutMs());
        if (arguments.containsKey("sourceTaskId")) {
            request.put("sourceTaskId", arguments.get("sourceTaskId"));
        }
        return request;
    }

    private Map<String, String> renderHeaders(String headersJson, Map<String, Object> arguments, Set<String> consumed) {
        if (headersJson == null || headersJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> raw = objectMapper.readValue(headersJson, new TypeReference<>() {});
            Map<String, String> headers = new LinkedHashMap<>();
            raw.forEach((key, value) -> {
                if (key != null && value != null) {
                    headers.put(key, replaceTokens(String.valueOf(value), arguments, consumed, false));
                }
            });
            return headers;
        } catch (Exception ex) {
            throw new IllegalArgumentException("headers must be a JSON object");
        }
    }

    private Object renderBody(HttpEndpointConfig config, Map<String, Object> arguments, Set<String> consumed) {
        String method = normalizeMethod(config.getMethod());
        if ("GET".equals(method) || "DELETE".equals(method)) {
            return null;
        }
        if (config.getBodyTemplate() != null && !config.getBodyTemplate().isBlank()) {
            return replaceTokens(config.getBodyTemplate(), arguments, consumed, false);
        }
        Map<String, Object> body = new LinkedHashMap<>(arguments);
        body.remove("sourceTaskId");
        return body;
    }

    private String appendQueryParams(String url, Map<String, Object> arguments, Set<String> consumed) {
        StringBuilder builder = new StringBuilder(url);
        boolean hasQuery = url.contains("?");
        for (Map.Entry<String, Object> entry : arguments.entrySet()) {
            if (entry.getValue() == null || consumed.contains(entry.getKey()) || "sourceTaskId".equals(entry.getKey())) {
                continue;
            }
            if (entry.getValue() instanceof Iterable<?> iterable) {
                for (Object item : iterable) {
                    hasQuery = appendQueryParam(builder, hasQuery, entry.getKey(), item);
                }
            } else {
                hasQuery = appendQueryParam(builder, hasQuery, entry.getKey(), entry.getValue());
            }
        }
        return builder.toString();
    }

    private boolean appendQueryParam(StringBuilder builder, boolean hasQuery, String key, Object value) {
        if (value == null) {
            return hasQuery;
        }
        builder.append(hasQuery ? '&' : '?')
            .append(urlEncode(key))
            .append('=')
            .append(urlEncode(String.valueOf(value)));
        return true;
    }

    private String replaceSingleBraceTokens(String template, Map<String, Object> arguments, Set<String> consumed) {
        Matcher matcher = SINGLE_BRACE_TOKEN.matcher(template);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String key = matcher.group(1);
            Object value = arguments.get(key);
            if (value == null) {
                continue;
            }
            consumed.add(key);
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(urlEncode(String.valueOf(value))));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    private String replaceTokens(String template, Map<String, Object> arguments, Set<String> consumed, boolean urlEncode) {
        if (template == null || template.isBlank()) {
            return template;
        }
        Matcher matcher = DOUBLE_BRACE_TOKEN.matcher(template);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String key = matcher.group(1);
            Object value = arguments.get(key);
            if (value == null) {
                continue;
            }
            consumed.add(key);
            String replacement = String.valueOf(value);
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(urlEncode ? urlEncode(replacement) : replacement));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    private String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private Object parseBody(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        String trimmed = body.trim();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return body;
        }
        try {
            return objectMapper.readerFor(Object.class)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(trimmed);
        } catch (Exception ignored) {
            return body;
        }
    }

    private boolean isLivedataEndpoint(HttpEndpointConfig config) {
        String placeholder = "{{" + LivedataSessionService.SESSION_ARGUMENT + "}}";
        if ((config.getBodyTemplate() != null && config.getBodyTemplate().contains(placeholder))
            || (config.getHeadersJson() != null && config.getHeadersJson().contains(placeholder))) {
            return true;
        }
        try {
            Object parsed = parseBody(config.getBodyTemplate());
            if (parsed instanceof Map<?, ?> body && mapValue(body, "sessionId") != null) {
                Object namespace = mapValue(body, "namespace");
                Object headValue = mapValue(body, "head");
                boolean tokenHeader = headValue instanceof Map<?, ?> head
                    && head.keySet().stream().anyMatch(key ->
                        "x-ams-token".equalsIgnoreCase(String.valueOf(key)));
                return tokenHeader || (namespace != null
                    && "livedata".equalsIgnoreCase(String.valueOf(namespace)));
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private void applyLivedataSession(Map<String, Object> request, String sessionId) {
        if (request == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        Object bodyValue = request.get("body");
        if (bodyValue instanceof String bodyText) {
            Object parsed = parseBody(bodyText);
            if (parsed instanceof Map<?, ?> map) {
                Map<String, Object> body = new LinkedHashMap<>((Map<String, Object>) map);
                putCaseInsensitive(body, "sessionId", sessionId);
                request.put("body", ModelProtocolJson.compact(body));
            }
        } else if (bodyValue instanceof Map<?, ?> map) {
            Map<String, Object> body = new LinkedHashMap<>((Map<String, Object>) map);
            putCaseInsensitive(body, "sessionId", sessionId);
            request.put("body", body);
        }
        Object headersValue = request.get("headers");
        if (headersValue instanceof Map<?, ?> map) {
            Map<String, Object> headers = new LinkedHashMap<>((Map<String, Object>) map);
            String sessionHeader = headers.keySet().stream()
                .filter(key -> "sessionId".equalsIgnoreCase(key))
                .findFirst()
                .orElse(null);
            if (sessionHeader != null) {
                headers.put(sessionHeader, sessionId);
                request.put("headers", headers);
            }
        }
    }

    private void putCaseInsensitive(Map<String, Object> map, String name, Object value) {
        String existing = map.keySet().stream()
            .filter(key -> name.equalsIgnoreCase(key))
            .findFirst()
            .orElse(name);
        map.put(existing, value);
    }

    private boolean isLivedataAuthenticationFailure(Object body) {
        if (!(body instanceof Map<?, ?> map)) {
            return false;
        }
        String code = String.valueOf(mapValue(map, "code", "retu_code", "retuCode")).trim();
        String note = String.valueOf(mapValue(map, "note", "memo", "message", "msg"))
            .toUpperCase(Locale.ROOT);
        return "-10002".equals(code)
            || "-10014".equals(code)
            || "401".equals(code)
            || "403".equals(code)
            || note.contains("UNAUTHENTICATED")
            || (note.contains("SESSIONID")
                && (note.contains("无效") || note.contains("INVALID") || note.contains("EXPIRED")));
    }

    private Object mapValue(Map<?, ?> map, String... names) {
        for (String name : names) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null && name.equalsIgnoreCase(String.valueOf(entry.getKey()))) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    private void logHttpResult(Map<String, Object> request, HttpRequestToolResult result) {
        String message = "MCP HTTP request execution result: success={}, tool={}, endpointId={}, endpointName={}, env={}, method={}, url={}, statusCode={}, durationMs={}, responseHeaders={}, rawBody={}, error={}";
        if (result.success()) {
            log.info(message,
                result.success(), text(request, "toolName"), text(request, "endpointId"), text(request, "endpointName"),
                text(request, "environment"), result.method(), redactUrl(result.url()), result.statusCode(), result.durationMs(),
                redact(result.headers()), truncate(result.rawBody()), result.errorMessage());
        } else {
            log.warn(message,
                result.success(), text(request, "toolName"), text(request, "endpointId"), text(request, "endpointName"),
                text(request, "environment"), result.method(), redactUrl(result.url()), result.statusCode(), result.durationMs(),
                redact(result.headers()), truncate(result.rawBody()), result.errorMessage());
        }
    }

    private Object redact(Object value) {
        if (value instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                Object parsed = parseBody(trimmed);
                if (!(parsed instanceof String)) {
                    return redact(parsed);
                }
            }
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> redacted = new LinkedHashMap<>();
            map.forEach((key, item) -> {
                String name = String.valueOf(key);
                redacted.put(name, isSensitiveKey(name) ? "***" : redact(item));
            });
            return redacted;
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> redacted = new java.util.ArrayList<>();
            iterable.forEach(item -> redacted.add(redact(item)));
            return redacted;
        }
        return value;
    }

    private boolean isSensitiveKey(String key) {
        String normalized = key == null ? "" : key.toLowerCase(Locale.ROOT);
        return normalized.contains("authorization")
            || normalized.contains("token")
            || normalized.contains("password")
            || normalized.contains("secret")
            || normalized.contains("apikey")
            || normalized.contains("api_key")
            || normalized.contains("cookie")
            || normalized.contains("sessionid")
            || normalized.contains("session_id");
    }

    private String redactUrl(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        String[] pieces = url.split("\\?", 2);
        if (pieces.length < 2) {
            return url;
        }
        String[] pairs = pieces[1].split("&");
        for (int index = 0; index < pairs.length; index++) {
            int separator = pairs[index].indexOf('=');
            String key = separator >= 0 ? pairs[index].substring(0, separator) : pairs[index];
            if (isSensitiveKey(key)) {
                pairs[index] = key + "=***";
            }
        }
        return pieces[0] + "?" + String.join("&", pairs);
    }

    private String toLogText(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return value instanceof String text ? text : ModelProtocolJson.compact(value);
        } catch (Exception ex) {
            return String.valueOf(value);
        }
    }

    private String truncate(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.replace("\r", "\\r").replace("\n", "\\n");
        if (normalized.length() <= LOG_DETAIL_LIMIT) {
            return normalized;
        }
        return normalized.substring(0, LOG_DETAIL_LIMIT) + "...<truncated>";
    }

    private int normalizeTimeout(Object value) {
        if (value instanceof Number number) {
            return Math.max(1000, Math.min(number.intValue(), 60000));
        }
        return 10000;
    }

    private String text(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private String requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }
}
