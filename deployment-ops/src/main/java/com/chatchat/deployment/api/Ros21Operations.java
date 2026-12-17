package com.chatchat.deployment.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

final class Ros21Operations {
    static final Set<String> ACTIONS = Set.of("inspect", "stop", "start", "restart", "check", "apply", "rollback");

    static JsonNode request(ObjectMapper json, String actor, String action, String digest) throws IOException {
        if (!ACTIONS.contains(action) && !"status".equals(action)) throw new IllegalArgumentException("Invalid operation");
        if (!digest.isEmpty() && !digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid digest");
        try (var socket = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            CompletableFuture.delayedExecutor(8, TimeUnit.SECONDS).execute(() -> {
                try { socket.close(); } catch (IOException ignored) {}
            });
            socket.connect(UnixDomainSocketAddress.of("/run/ros21-ops.sock"));
            var bytes = ByteBuffer.wrap(json.writeValueAsBytes(Map.of("action",action,"actor",actor,"digest",digest)));
            while (bytes.hasRemaining()) socket.write(bytes);
            socket.shutdownOutput();
            var reply = ByteBuffer.allocate(16384);
            while (reply.hasRemaining()) {
                if (socket.read(reply) < 0) break;
                if (reply.position() > 0 && reply.get(reply.position()-1) == 10) break;
            }
            var result = json.readTree(reply.array(),0,reply.position());
            if (result == null || !result.isObject()) throw new IOException("Invalid maintenance response");
            return result;
        }
    }
}
