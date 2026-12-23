package com.chatchat.mcpserver.ops.http;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/** One machine session per saved gateway and policy. No caller arguments enter authentication. */
@Component
public class GatewaySessions {
    public record Endpoint(String path, String method, String headers, String body, String source, String field) {}
    public record Policy(Endpoint login, Endpoint refresh, int ttlSeconds, boolean retry,
                         String target, String name, String prefix, GatewayAuthFlow.Flow flow) {
        public Policy(Endpoint login, Endpoint refresh, int ttlSeconds, boolean retry,
                      String target, String name, String prefix) {
            this(login, refresh, ttlSeconds, retry, target, name, prefix, null);
        }
    }
    public record Reply(int status, String body, Map<String,List<String>> headers) {}
    private record Key(String id, URI origin, Policy policy) {}
    private static final class Slot {
        String token;
        Map<String,String> variables;
        long issued;
    }

    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{(sessionId|secret\\.[A-Za-z0-9_-]+)}}");
    private final Map<Key,Slot> slots = new LinkedHashMap<>(16, .75f, true);
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER).build();

    private final GatewayAuthFlow authFlow = new GatewayAuthFlow(JSON, client);

    public static Policy validate(String config, String template, String method) {
        if (config == null || config.isBlank()) return null;
        try {
            Policy policy = JSON.readValue(config, Policy.class);
            URI origin = origin(template);
            check(policy.ttlSeconds >= 0 && policy.ttlSeconds <= 31536000, "刷新周期须在 0 到 31536000 秒之间");
            if (policy.flow != null) {
                new GatewayAuthFlow(JSON, null).validate(policy.flow, origin, method, policy.ttlSeconds);
                return policy;
            }
            check(policy.name != null && !policy.name.isBlank(), "请填写会话写入字段");
            if ("header".equals(policy.target)) {
                HttpRequest.newBuilder().header(policy.name, Objects.toString(policy.prefix, "") + "token");
            } else {
                check("body".equals(policy.target) && Set.of("POST","PUT","PATCH").contains(method.toUpperCase(Locale.ROOT)),
                    "会话写入 JSON 请求体仅支持 POST、PUT、PATCH");
            }
            check(policy.login != null, "请配置会话获取接口");
            validateEndpoint(origin, policy.login, false);
            if (policy.refresh != null) {
                check(policy.ttlSeconds > 0, "每次获取模式不使用独立刷新接口");
                validateEndpoint(origin, policy.refresh, true);
            }
            return policy;
        } catch (IllegalArgumentException e) {
            if (e instanceof GatewayAuthFlow.FlowException)
                throw new IllegalArgumentException("网关会话配置错误：" + e.getMessage());
            if (e.getMessage() != null && e.getMessage().startsWith("网关会话")) throw e;
            throw new IllegalArgumentException("网关会话地址或请求头无效");
        } catch (Exception e) {
            throw new IllegalArgumentException("网关会话配置无效，请检查 JSON 格式和字段类型");
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException("网关会话配置错误：" + message);
    }

    private static URI origin(String url) {
        URI uri = URI.create(url.replaceAll("\\{[^}]*}", "_"));
        check(uri.getHost() != null && uri.getUserInfo() == null &&
            Set.of("https", "http").contains(uri.getScheme()) && url.startsWith(uri.getScheme() + "://" + uri.getRawAuthority()),
            "网关必须使用固定 HTTP(S) 主机");
        return URI.create(uri.getScheme() + "://" + uri.getRawAuthority());
    }

    private static void validateEndpoint(URI origin, Endpoint e, boolean refresh) throws Exception {
        check(e.path != null && e.path.startsWith("/") && !e.path.startsWith("//") &&
            origin.resolve(e.path).getFragment() == null && origin.equals(origin(origin.resolve(e.path).toString())),
            "认证接口请填写同源路径，如 /auth/login");
        check(Set.of("GET","POST").contains(e.method), "请选择 GET 或 POST");
        check(Set.of("header","json").contains(e.source) && e.field != null && !e.field.isBlank(), "请填写会话提取字段");
        JsonNode headers = JSON.readTree(blank(e.headers) ? "{}" : e.headers);
        check(headers.isObject(), "请求头应为 JSON 对象");
        headers.fields().forEachRemaining(entry -> {
            check(entry.getValue().isTextual(), "请求头值必须为字符串");
            HttpRequest.newBuilder().header(entry.getKey(), entry.getValue().textValue());
        });
        if (!blank(e.body)) {
            check("POST".equals(e.method) && JSON.readTree(e.body).isObject(), "认证请求体应为 POST JSON 对象");
        }
        check(refresh || !(e.headers + " " + e.body).contains("{{sessionId}}"), "仅刷新接口可引用当前会话");
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private synchronized Slot slot(Key key) {
        if (blank(key.id) || key.policy.ttlSeconds == 0) return new Slot();
        Slot result = slots.computeIfAbsent(key, ignored -> new Slot());
        if (slots.size() > 512) slots.remove(slots.keySet().iterator().next());
        return result;
    }

    private String token(Key key, Slot slot, Duration timeout) throws Exception {
        synchronized (slot) {
            if (slot.token != null && System.nanoTime() - slot.issued < Duration.ofSeconds(key.policy.ttlSeconds).toNanos())
                return slot.token;
            Endpoint endpoint = slot.token != null && key.policy.refresh != null ? key.policy.refresh : key.policy.login;
            String previous = slot.token;
            slot.token = null;
            URI uri = key.origin.resolve(endpoint.path);
            var builder = HttpRequest.newBuilder(uri).timeout(timeout);
            JsonNode headers = expand(endpoint.headers, uri, previous);
            headers.fields().forEachRemaining(entry -> builder.header(entry.getKey(), entry.getValue().asText()));
            if ("POST".equals(endpoint.method)) {
                if (builder.build().headers().firstValue("Content-Type").isEmpty()) builder.header("Content-Type","application/json");
                builder.POST(HttpRequest.BodyPublishers.ofString(expand(endpoint.body, uri, previous).toString()));
            }
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            check(response.statusCode() / 100 == 2, "认证接口返回 HTTP " + response.statusCode());
            String value;
            if ("header".equals(endpoint.source)) {
                value = response.headers().firstValue(endpoint.field).orElse(null);
            } else {
                JsonNode node = JSON.readTree(response.body());
                for (String part : endpoint.field.split("\\.")) node = node.path(part);
                value = node.isTextual() || node.isNumber() ? node.asText() : null;
            }
            check(!blank(value) && value.length() <= 8192, "未提取到有效会话，请检查响应字段");
            slot.issued = System.nanoTime();
            slot.token = value;
            return value;
        }
    }

    private JsonNode expand(String raw, URI uri, String previous) throws Exception {
        JsonNode node = JSON.readTree(blank(raw) ? "{}" : raw);
        // Substitute only inside JSON strings, escaping the values before parsing again.
        var matcher = VARIABLE.matcher(node.toString());
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String value = previous;
            if (name.startsWith("secret.")) {
                value = JSON.readTree(Objects.toString(System.getenv("GATEWAY_SESSION_SECRETS"), "{}"))
                    .path(uri.toString()).path(name.substring(7)).textValue();
                check(!blank(value), "认证接口未配置对应的服务端凭据");
            }
            String encoded = JSON.writeValueAsString(value);
            matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(encoded.substring(1, encoded.length()-1)));
        }
        return JSON.readTree(matcher.appendTail(result).toString());
    }

    public record Probe(boolean success, String message) {}

    // Never use the shared login cache or send the assembled business request.
    Probe probe(String base, String method, String config, Map<String,String> headers, Duration timeout) {
        Policy policy = validate(config, base, method);
        try {
            var builder = HttpRequest.newBuilder(URI.create(base)).timeout(timeout);
            headers.forEach(builder::header);
            if (policy == null) {
                var request = builder.method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
                int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                return new Probe(status / 100 == 2, "未配置动态认证，仅测试基础地址。HEAD 返回 HTTP " + status
                    + (status == 405 ? "，网关不支持 HEAD，无法确认服务可用性。" : "。"));
            }
            var request = builder.method(method, HttpRequest.BodyPublishers.noBody()).build();
            var key = new Key(null, origin(base), policy);
            if (policy.flow != null) {
                var values = flowVariables(key, new Slot(), timeout);
                authFlow.bind(policy.flow, request, "{}", values);
                return new Probe(true, "已通过 " + policy.flow.steps().size() + " 步认证，验证了 "
                    + policy.flow.bindings().size() + " 条凭据写入规则。未调用业务接口。");
            }
            String value = Objects.toString(policy.prefix, "") + token(key, new Slot(), timeout);
            if ("header".equals(policy.target)) builder.setHeader(policy.name, value);
            else JSON.createObjectNode().put(policy.name, value);
            return new Probe(true, "会话获取与凭据写入验证通过。未调用业务接口。");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Probe(false, "网关测试已中断");
        } catch (Exception error) {
            if (error instanceof GatewayAuthFlow.FlowException ||
                (error instanceof IllegalArgumentException && Objects.toString(error.getMessage(), "").startsWith("网关会话配置错误：")))
                return new Probe(false, error.getMessage());
            return new Probe(false, "网关测试失败，请检查地址、请求头、连接超时及认证响应格式。");
        }
    }

    public Reply send(String id, String template, String config, HttpRequest request, String body) {
        Policy policy = validate(config, template, request.method());
        String scope = policy.flow == null ? null : policy.flow.cacheScope();
        String cacheId = !blank(id) && !blank(scope) ? "scope:" + scope : id;
        Key key = new Key(cacheId, origin(template), policy);
        check(key.origin.equals(origin(request.uri().toString())), "实际请求与配置的网关主机不一致");
        Slot slot = slot(key);
        Duration timeout = request.timeout().orElse(Duration.ofSeconds(10));
        try {
            if (policy.flow != null) return sendFlow(key, slot, request, body, timeout);
            ObjectNode payload = null;
            if ("body".equals(policy.target)) {
                JsonNode parsed = JSON.readTree(blank(body) ? "{}" : body);
                check(parsed.isObject(), "写入会话需要 JSON 对象请求体");
                payload = (ObjectNode) parsed;
            }
            for (int attempt = 0; ; attempt++) {
                String token = token(key, slot, timeout);
                String value = Objects.toString(policy.prefix, "") + token;
                var builder = HttpRequest.newBuilder(request, (name, v) -> true);
                if (payload == null) {
                    builder.setHeader(policy.name, value);
                } else {
                    payload.put(policy.name, value);
                    if (request.headers().firstValue("Content-Type").isEmpty()) builder.header("Content-Type","application/json");
                    builder.method(request.method(), HttpRequest.BodyPublishers.ofString(payload.toString()));
                }
                var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 401 || response.statusCode() == 403) {
                    synchronized (slot) {
                        if (Objects.equals(slot.token, token)) slot.token = null;
                    }
                    if (policy.retry && attempt == 0) continue;
                }
                Map<String,List<String>> safe = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                response.headers().map().forEach((name, values) -> {
                    if (!"set-cookie".equalsIgnoreCase(name) && values.stream().noneMatch(v -> v.contains(token)))
                        safe.put(name, values);
                });
                String quoted = JSON.writeValueAsString(token);
                String encoded = quoted.substring(1, quoted.length()-1);
                String text = response.body().replace(encoded, "***");
                if (!encoded.equals(token)) text = text.replace(token, "***");
                return new Reply(response.statusCode(), text, safe);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("网关会话请求已中断");
        } catch (Exception e) {
            if (e instanceof GatewayAuthFlow.FlowException) throw new IllegalStateException(e.getMessage());
            if (e.getMessage() != null && e.getMessage().startsWith("网关会话配置错误：")) throw new IllegalStateException(e.getMessage());
            throw new IllegalStateException("网关会话请求失败，请检查接口连通性、超时和响应格式");
        }
    }
    private Map<String,String> flowVariables(Key key, Slot slot, Duration timeout) throws Exception {
        synchronized (slot) {
            if (slot.variables != null && System.nanoTime() - slot.issued < Duration.ofSeconds(key.policy.ttlSeconds).toNanos())
                return slot.variables;
            var flow = key.policy.flow;
            Map<String,String> previous = slot.variables;
            slot.variables = null;
            boolean refresh = previous != null && flow.refreshSteps() != null && !flow.refreshSteps().isEmpty();
            slot.variables = authFlow.execute(refresh ? flow.refreshSteps() : flow.steps(), key.origin,
                refresh ? previous : Map.of(), timeout);
            slot.issued = System.nanoTime();
            return slot.variables;
        }
    }

    private Reply sendFlow(Key key, Slot slot, HttpRequest request, String body, Duration timeout) throws Exception {
        for (int attempt = 0; ; attempt++) {
            Map<String,String> variables = flowVariables(key, slot, timeout);
            var response = client.send(authFlow.bind(key.policy.flow, request, body, variables), HttpResponse.BodyHandlers.ofString());
            if (authFlow.invalidated(key.policy.flow, response)) {
                synchronized (slot) {
                    if (slot.variables == variables) slot.variables = null;
                }
                if (key.policy.retry && attempt == 0) continue;
            }
            List<String> secrets = variables.values().stream().distinct().sorted(Comparator.comparingInt(String::length).reversed()).toList();
            Map<String,List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            response.headers().map().forEach((name, values) -> {
                if (!"set-cookie".equalsIgnoreCase(name) && values.stream().noneMatch(v -> secrets.stream().anyMatch(v::contains)))
                    headers.put(name, values);
            });
            String text = response.body();
            for (String value : secrets) {
                String encoded = JSON.writeValueAsString(value);
                text = text.replace(encoded.substring(1, encoded.length()-1), "***").replace(value, "***");
            }
            return new Reply(response.statusCode(), text, headers);
        }
    }
}
