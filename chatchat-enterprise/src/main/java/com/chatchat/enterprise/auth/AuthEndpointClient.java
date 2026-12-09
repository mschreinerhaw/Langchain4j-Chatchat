package com.chatchat.enterprise.auth;

import jakarta.annotation.PreDestroy;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.RequestBuilder;
import org.apache.http.config.ConnectionConfig;
import org.apache.http.config.MessageConstraints;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Component
class AuthEndpointClient {
    private static final int MAX_BYTES = 128 * 1024;
    private static final int MAX_TIMEOUT = 5000;
    private final Map<String, InetAddress> pins;
    private final Semaphore concurrentRequests = new Semaphore(32);
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, work -> {
        Thread thread = new Thread(work, "external-auth-http-deadline");
        thread.setDaemon(true);
        return thread;
    });

    AuthEndpointClient(@Value("${chatchat.auth.trusted-endpoints:}") String trustedEndpoints) {
        pins = parsePins(trustedEndpoints);
        deadlines.setRemoveOnCancelPolicy(true);
    }

    @PreDestroy
    void close() {
        deadlines.shutdownNow();
    }

    URI trustedUri(String url) {
        return requirePin(httpsUri(url));
    }

    URI trustedSessionUri(String url) {
        return requirePin(endpointUri(url, true));
    }

    private URI requirePin(URI uri) {
        if (!pins.containsKey(authority(uri))) {
            throw new IllegalArgumentException("认证端点未列入部署信任清单");
        }
        return uri;
    }

    static URI httpsUri(String value) {
        return endpointUri(value, false);
    }

    private static URI endpointUri(String value, boolean allowHttp) {
        if (value == null || value.length() > 2048) {
            throw new IllegalArgumentException("认证端点无效");
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("认证端点格式无效");
        }
        boolean http = allowHttp && "http".equals(uri.getScheme());
        if ((!http && !"https".equals(uri.getScheme())) || uri.getHost() == null
            || !(validHost(uri.getHost()) || http && ipv4Host(uri.getHost()))
            || uri.getRawUserInfo() != null || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException(allowHttp ? "会话校验地址须使用已登记的 HTTP 或 HTTPS 端点"
                : "认证端点须使用受信任的 HTTPS 域名");
        }
        return uri;
    }

    static int timeout(Integer value) {
        if (value == null) return 3000;
        if (value < 100 || value > MAX_TIMEOUT) {
            throw new IllegalArgumentException("认证端点超时应在 100 至 5000 毫秒之间");
        }
        return value;
    }

    Response request(URI uri, String method, Map<String, String> headers, byte[] body, int timeout) {
        return execute(trustedUri(uri.toString()), method, headers, body, timeout);
    }

    Response requestSession(URI uri, String method, Map<String, String> headers, int timeout) {
        return execute(trustedSessionUri(uri.toString()), method, headers, null, timeout);
    }

    private Response execute(URI uri, String method, Map<String, String> headers, byte[] body, int timeout) {
        if (!concurrentRequests.tryAcquire()) throw new AuthDependencyUnavailable("认证端点请求繁忙");
        try {
            return requestPinned(uri, method, headers, body, timeout);
        } finally {
            concurrentRequests.release();
        }
    }

    private Response requestPinned(URI uri, String method, Map<String, String> headers, byte[] body, int timeout) {
        InetAddress address = pins.get(authority(uri));
        var sockets = RegistryBuilder.<ConnectionSocketFactory>create()
            .register("http", PlainConnectionSocketFactory.getSocketFactory())
            .register("https", SSLConnectionSocketFactory.getSystemSocketFactory()).build();
        try (var manager = new PoolingHttpClientConnectionManager(sockets, host -> {
            if (!host.equalsIgnoreCase(uri.getHost())) throw new UnknownHostException("Unpinned authentication host");
            return new InetAddress[]{address};
        })) {
            manager.setDefaultConnectionConfig(ConnectionConfig.custom().setMessageConstraints(
                MessageConstraints.custom().setMaxHeaderCount(64).setMaxLineLength(8192).build()).build());
            var builder = RequestBuilder.create(method).setUri(uri).setConfig(RequestConfig.custom()
                .setConnectTimeout(timeout).setConnectionRequestTimeout(timeout).setSocketTimeout(timeout)
                .setRedirectsEnabled(false).build());
            builder.setHeader("Accept", "application/json");
            builder.setHeader("Accept-Encoding", "identity");
            headers.forEach(builder::setHeader);
            if (body != null) builder.setEntity(new ByteArrayEntity(body));
            var request = builder.build();
            var deadline = deadlines.schedule(() -> ((org.apache.http.client.methods.AbstractExecutionAwareRequest) request).abort(),
                timeout, TimeUnit.MILLISECONDS);
            try (var client = HttpClients.custom().setConnectionManager(manager).disableRedirectHandling()
                     .disableAutomaticRetries().disableCookieManagement().disableContentCompression().build();
                 var response = client.execute(request)) {
                int status = response.getStatusLine().getStatusCode();
                if (status >= 300 && status < 400) throw new Rejected("认证端点返回了重定向");
                var entity = response.getEntity();
                if (entity == null) return new Response(status, new byte[0]);
                if (entity.getContentLength() > MAX_BYTES) throw new Rejected("认证端点响应过大");
                try (var stream = entity.getContent()) {
                    byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
                    if (bytes.length > MAX_BYTES) throw new Rejected("认证端点响应过大");
                    return new Response(status, bytes);
                }
            } finally {
                deadline.cancel(false);
            }
        } catch (IOException unavailable) {
            throw new AuthDependencyUnavailable("认证端点不可用或已超时");
        }
    }

    private static boolean validHost(String host) {
        return host.matches("(?i)[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?\\.[a-z][a-z0-9-]*")
            && !host.contains("..");
    }

    private static String authority(URI uri) {
        int port = uri.getPort() == -1 ? ("http".equals(uri.getScheme()) ? 80 : 443) : uri.getPort();
        return uri.getScheme() + "://" + uri.getHost().toLowerCase(Locale.ROOT) + ":" + port;
    }

    static boolean ipv4Host(String host) {
        return host.matches("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}");
    }

    private static Map<String, InetAddress> parsePins(String configured) {
        Map<String, InetAddress> result = new LinkedHashMap<>();
        for (String entry : configured.split(",")) {
            if (entry.isBlank()) continue;
            String[] pair = entry.strip().split("=", -1);
            if (pair.length != 2) throw new IllegalArgumentException("认证端点信任清单须使用 [协议://]主机[:端口]=IP");
            URI endpoint = endpointUri(pair[0].contains("://") ? pair[0] : "https://" + pair[0], true);
            if (!endpoint.getRawPath().isEmpty() || endpoint.getRawQuery() != null) {
                throw new IllegalArgumentException("认证端点信任清单须使用 域名[:端口]=IP");
            }
            InetAddress address = address(pair[1]);
            if (ipv4Host(endpoint.getHost()) && !endpoint.getHost().equals(address.getHostAddress())) {
                throw new IllegalArgumentException("HTTP IP 端点须与信任清单中的固定 IP 一致");
            }
            if (result.putIfAbsent(authority(endpoint), address) != null) {
                throw new IllegalArgumentException("认证端点信任清单不能重复配置协议、主机和端口");
            }
        }
        return Map.copyOf(result);
    }

    private static InetAddress address(String literal) {
        if (!(literal.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") || literal.matches("[0-9a-fA-F:]+") && literal.contains(":"))) {
            throw new IllegalArgumentException("认证端点必须固定到 IP 地址");
        }
        try {
            InetAddress address = InetAddress.getByName(literal);
            byte[] bytes = address.getAddress();
            if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isMulticastAddress() || bytes.length == 4 && ((bytes[0] & 255) == 0 || (bytes[0] & 255) >= 224)
                || Arrays.equals(bytes, new byte[]{100, 100, 100, (byte) 200})) {
                throw new IllegalArgumentException("认证端点 IP 不可用");
            }
            return address;
        } catch (UnknownHostException invalid) {
            throw new IllegalArgumentException("认证端点 IP 无效");
        }
    }

    record Response(int status, byte[] body) {
        boolean successful() {
            return status >= 200 && status < 300;
        }
    }
}
