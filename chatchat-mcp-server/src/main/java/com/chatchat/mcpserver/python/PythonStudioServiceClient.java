package com.chatchat.mcpserver.python;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.*;

/** Local HTTP only. No external port or endpoint supplied by the script. */
final class PythonStudioServiceClient {
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, task -> {
        var thread = new Thread(task, "studio-api-deadline");
        thread.setDaemon(true);
        return thread;
    });

    PythonStudioServiceClient() { deadlines.setRemoveOnCancelPolicy(true); }

    void close() { deadlines.shutdownNow(); }

    boolean ready(ObjectMapper mapper, Path socket) {
        if (!Files.exists(socket)) return false;
        try { return call(mapper, socket, "health", Map.of(), 2).path("ready").asBoolean(); }
        catch (IOException unavailable) { return false; }
    }

    JsonNode call(ObjectMapper mapper, Path socket, String action, Map<String,Object> request, int timeout)
            throws IOException {
        byte[] body = mapper.writeValueAsBytes(request);
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            var guard = deadlines.schedule(() -> {
                try { channel.close(); } catch (IOException ignored) { }
            }, timeout, TimeUnit.SECONDS);
            try {
                channel.connect(UnixDomainSocketAddress.of(socket));
                var stream = Channels.newOutputStream(channel);
                stream.write(("POST /v1/" + action + " HTTP/1.0\r\nHost: localhost\r\n"
                        + "Content-Type: application/json\r\nContent-Length: " + body.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                stream.write(body);
                var reader = new BufferedReader(new InputStreamReader(Channels.newInputStream(channel), StandardCharsets.UTF_8));
                String status = reader.readLine();
                if (status == null || !status.startsWith("HTTP/1.0 200 "))
                    throw new IOException("Python 环境服务未接受请求");
                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) { }
                return mapper.readTree(reader);
            } finally { guard.cancel(false); }
        }
    }
}
