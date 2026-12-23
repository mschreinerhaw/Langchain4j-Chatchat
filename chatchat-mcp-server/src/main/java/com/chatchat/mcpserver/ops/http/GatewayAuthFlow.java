package com.chatchat.mcpserver.ops.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/** Executes administrator-defined HTTP authentication steps using privately held variables. */
final class GatewayAuthFlow {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(GatewayAuthFlow.class);
    record Output(String name, String source, String field) {}
    record Step(String path, String method, String headers, String body, String encoding, List<Output> outputs, String query) {
        Step(String path, String method, String headers, String body, String encoding, List<Output> outputs) {
            this(path, method, headers, body, encoding, outputs, null);
        }
    }
    record Binding(String target, String name, String value) {}
    record Invalidation(String field, List<String> values) {}
    record Flow(List<Step> steps, List<Step> refreshSteps, List<Binding> bindings, List<Invalidation> invalidResponses, String cacheScope) {
        Flow(List<Step> steps, List<Step> refreshSteps, List<Binding> bindings) {
            this(steps, refreshSteps, bindings, null, null);
        }
    }
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*");
    private static final Pattern REF = Pattern.compile("\\{\\{([^{}]+)}}");
    private final ObjectMapper json;
    private final HttpClient client;

    GatewayAuthFlow(ObjectMapper json, HttpClient client) {
        this.json = json;
        this.client = client;
    }

    void validate(Flow flow, URI origin, String method, int ttl) throws Exception {
        require(flow.steps != null && !flow.steps.isEmpty(), "请添加认证步骤");
        require(flow.bindings != null && !flow.bindings.isEmpty(), "请添加凭据写入规则");
        if (flow.invalidResponses != null) for (Invalidation rule : flow.invalidResponses) {
            require(rule.field != null && !rule.field.isBlank() && rule.values != null && !rule.values.isEmpty()
                && rule.values.stream().allMatch(value -> value != null && !value.isBlank()), "会话失效条件缺少字段或匹配值");
        }
        Set<String> names = validateSteps(flow.steps, origin, new HashSet<>());
        if (flow.refreshSteps != null && !flow.refreshSteps.isEmpty()) {
            require(ttl > 0, "每次获取模式不使用独立刷新流程");
            validateSteps(flow.refreshSteps, origin, new HashSet<>(names));
        }
        Set<String> targets = new HashSet<>();
        for (Binding binding : flow.bindings) {
            require(binding.name != null && !binding.name.isBlank(), "请填写写入字段");
            require(binding.value != null && REF.matcher(binding.value).find(), "请填写包含认证变量的凭据表达式");
            require(targets.add(binding.target + ":" + ("header".equals(binding.target) ? binding.name.toLowerCase(Locale.ROOT) : binding.name)), "存在重复写入字段");
            references(binding.value, names, false);
            if ("header".equals(binding.target)) HttpRequest.newBuilder().header(binding.name, "value");
            else require("body".equals(binding.target) && Set.of("POST","PUT","PATCH").contains(method.toUpperCase(Locale.ROOT)), "JSON 请求体写入仅支持 POST、PUT、PATCH");
        }
    }

    private Set<String> validateSteps(List<Step> steps, URI origin, Set<String> names) throws Exception {
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            address(origin, step.path);
            require(Set.of("GET","POST","PUT","PATCH","DELETE").contains(step.method), "认证步骤方法无效");
            ObjectNode query = object(step.query);
            query.fields().forEachRemaining(e -> require(e.getValue().isValueNode(), "查询参数必须是标量"));
            references(query.toString(), names, true);
            ObjectNode headers = object(step.headers);
            for (var it = headers.fields(); it.hasNext();) {
                var entry = it.next();
                require(entry.getValue().isTextual(), "请求头值必须为字符串");
                HttpRequest.newBuilder().header(entry.getKey(), entry.getValue().asText());
                references(entry.getValue().asText(), names, true);
            }
            if (step.body != null && !step.body.isBlank()) {
                require(!"GET".equals(step.method), "GET 认证步骤不能填写请求体");
                require(Set.of("json","form").contains(step.encoding), "请选择请求体编码");
                ObjectNode body = object(step.body);
                references(body.toString(), names, true);
                if ("form".equals(step.encoding)) body.fields().forEachRemaining(e -> require(e.getValue().isValueNode(), "表单字段必须是标量"));
            }
            Set<String> outputs = new HashSet<>();
            if (step.outputs != null) for (Output out : step.outputs) {
                require(out.name != null && NAME.matcher(out.name).matches() && outputs.add(out.name), "认证变量名称无效或重复");
                require(Set.of("json","header").contains(out.source) && out.field != null && !out.field.isBlank(), "请填写变量提取位置");
            }
            names.addAll(outputs);
        }
        return names;
    }

    private URI address(URI origin, String path) {
        require(path != null && !path.contains("{{"), "认证地址必须固定");
        URI uri = origin.resolve(path);
        require(uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null &&
            Set.of("http","https").contains(uri.getScheme()) && (path.startsWith("/") && !path.startsWith("//") ||
            path.startsWith("http://") || path.startsWith("https://")), "请输入固定 HTTP(S) 地址或网关相对路径");
        return uri;
    }

    private void references(String text, Set<String> names, boolean secrets) {
        var matcher = REF.matcher(text);
        while (matcher.find()) {
            String name = matcher.group(1);
            require(names.contains(name) || secrets && name.startsWith("secret.") && NAME.matcher(name.substring(7)).matches(),
                "引用了未定义的认证变量");
        }
    }

    Map<String,String> execute(List<Step> steps, URI origin, Map<String,String> previous, Duration timeout) throws Exception {
        Map<String,String> values = new LinkedHashMap<>(previous);
        long start = System.nanoTime();
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            try {
                long remaining = timeout.toNanos() - (System.nanoTime() - start);
                require(remaining > 0, "认证流程超时");
                URI uri = address(origin, step.path);
                String query = encodeFields(object(step.query), values, uri);
                URI requestUri = query.isEmpty() ? uri : URI.create(uri + (uri.getRawQuery() == null ? "?" : "&") + query);
                var builder = HttpRequest.newBuilder(requestUri).timeout(Duration.ofNanos(remaining));
                ObjectNode headers = object(step.headers);
                for (var it = headers.fields(); it.hasNext();) {
                    var e = it.next();
                    builder.header(e.getKey(), expand(e.getValue().asText(), values, uri));
                }
                String body = "";
                if (step.body != null && !step.body.isBlank()) {
                    ObjectNode payload = object(step.body);
                    if ("form".equals(step.encoding)) {
                        body = encodeFields(payload, values, uri);
                    } else {
                        body = expandJson(payload, values, uri).toString();
                    }
                    if (builder.build().headers().firstValue("Content-Type").isEmpty())
                        builder.header("Content-Type", "form".equals(step.encoding) ? "application/x-www-form-urlencoded" : "application/json");
                }
                var response = client.send(builder.method(step.method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody() :
                    HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
                require(response.statusCode()/100 == 2, "HTTP " + response.statusCode());
                Map<String,String> extracted = new LinkedHashMap<>();
                if (step.outputs != null) for (Output output : step.outputs) {
                    String value;
                    if ("header".equals(output.source)) value = response.headers().firstValue(output.field).orElse(null);
                    else {
                        JsonNode node = json.readTree(response.body());
                        if (node == null) value = null;
                        else {
                            if (output.field.startsWith("/")) node = node.at(output.field);
                            else for (String part : output.field.split("\\.")) node = node.path(part);
                            value = node.isTextual() || node.isNumber() ? node.asText() : null;
                        }
                    }
                    require(value != null && !value.isBlank() && value.length() <= 8192, "未提取到有效认证变量 " + output.name);
                    extracted.put(output.name, value);
                }
                values.putAll(extracted);
                LOG.info("Gateway authentication step {} completed, HTTP {}, extractedVariables={}",
                    i + 1, response.statusCode(), extracted.keySet());
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                String reason = failureReason(e);
                throw new FlowException("认证步骤 " + (i+1) + " 失败：" + reason);
            }
        }
        return Map.copyOf(values);
    }

    // Never surface transport exception messages or authentication response contents.
    static String failureReason(Exception error) {
        if (error instanceof FlowException) return error.getMessage();
        if (error instanceof HttpConnectTimeoutException) return "连接超时，请检查网关地址、路由和防火墙";
        if (error instanceof HttpTimeoutException) return "等待认证响应超时，请检查接口耗时与超时设置";
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.nio.channels.UnresolvedAddressException || cause instanceof java.net.UnknownHostException)
                return "认证主机名无法解析，请检查地址和 DNS";
            if (cause instanceof java.net.NoRouteToHostException) return "无法到达认证主机，请检查网络路由";
            if (cause instanceof javax.net.ssl.SSLException) return "TLS 连接失败，请检查证书和协议";
        }
        if (error instanceof java.net.ConnectException) return "无法连接认证接口，请检查网络路由、端口和服务状态";
        if (error instanceof com.fasterxml.jackson.core.JsonProcessingException) return "认证响应不是有效 JSON，请检查响应格式和变量来源";
        if (error instanceof IllegalArgumentException) return "请求配置无效，请检查地址及请求头";
        return "认证请求失败，请检查接口连通性及响应格式";
    }

    boolean invalidated(Flow flow, HttpResponse<String> response) {
        if (response.statusCode() == 401 || response.statusCode() == 403) return true;
        if (flow.invalidResponses == null || flow.invalidResponses.isEmpty()) return false;
        try {
            JsonNode body = json.readTree(response.body());
            if (body == null) return false;
            for (Invalidation rule : flow.invalidResponses) {
                JsonNode node = body;
                if (rule.field.startsWith("/")) node = node.at(rule.field);
                else for (String part : rule.field.split("\\.")) node = node.path(part);
                if (node.isValueNode() && rule.values.contains(node.asText())) return true;
            }
        } catch (Exception ignored) {
            // Non-JSON responses cannot match JSON-path conditions.
        }
        return false;
    }

    HttpRequest bind(Flow flow, HttpRequest request, String body, Map<String,String> values) throws Exception {
        var builder = HttpRequest.newBuilder(request,(name,value) -> true);
        ObjectNode payload = null;
        for (Binding binding : flow.bindings) {
            String value = expand(binding.value, values, null);
            if ("header".equals(binding.target)) builder.setHeader(binding.name,value);
            else {
                if (payload == null) payload = object(body);
                payload.put(binding.name,value);
            }
        }
        if (payload != null) {
            if (request.headers().firstValue("Content-Type").isEmpty()) builder.header("Content-Type","application/json");
            builder.method(request.method(),HttpRequest.BodyPublishers.ofString(payload.toString()));
        }
        return builder.build();
    }

    private JsonNode expandJson(JsonNode node, Map<String,String> values, URI uri) throws Exception {
        if (node.isTextual()) return json.getNodeFactory().textNode(expand(node.asText(),values,uri));
        if (node.isObject()) {
            ObjectNode result = json.createObjectNode();
            for (var it = node.fields(); it.hasNext();) {
                var e = it.next();
                result.set(e.getKey(),expandJson(e.getValue(),values,uri));
            }
            return result;
        }
        if (node.isArray()) {
            var result = json.createArrayNode();
            for (JsonNode child : node) result.add(expandJson(child,values,uri));
            return result;
        }
        return node;
    }

    private String expand(String text, Map<String,String> values, URI uri) throws Exception {
        var matcher = REF.matcher(text);
        var result = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String value = values.get(name);
            if (name.startsWith("secret.") && uri != null) {
                value = json.readTree(Objects.toString(System.getenv("GATEWAY_SESSION_SECRETS"), "{}"))
                    .path(uri.toString()).path(name.substring(7)).textValue();
            }
            require(value != null && !value.isBlank(), "缺少认证变量或服务端凭据");
            matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(value));
        }
        return matcher.appendTail(result).toString();
    }

    private ObjectNode object(String raw) throws Exception {
        JsonNode parsed = json.readTree(raw == null || raw.isBlank() ? "{}" : raw);
        require(parsed instanceof ObjectNode, "配置必须是 JSON 对象");
        return (ObjectNode) parsed;
    }

    private String encodeFields(ObjectNode payload, Map<String,String> values, URI uri) throws Exception {
        List<String> fields = new ArrayList<>();
        for (var it = payload.fields(); it.hasNext();) {
            var e = it.next();
            fields.add(encode(e.getKey()) + "=" + encode(expand(e.getValue().asText(), values, uri)));
        }
        return String.join("&", fields);
    }

    private static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }
    private static void require(boolean ok, String message) {
        if (!ok) throw new FlowException(message);
    }
    static final class FlowException extends IllegalArgumentException {
        FlowException(String message) { super(message); }
    }
}
