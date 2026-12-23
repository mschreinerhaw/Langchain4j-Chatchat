package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** The host publishes only observations, never a Docker socket or a command interface. */
final class NativeNetworkSnapshot {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int LIMIT = 131072;
    private static final Set<String> STATES = Set.of("UNKNOWN", "STOPPED", "MISMATCH", "SHARED",
        "ISOLATED", "HOST", "ATTACHED");
    private static final Set<String> RESULTS = Set.of("OK", "DNS", "TIMEOUT", "REFUSED", "UNREACHABLE",
        "UNKNOWN", "WRONG_IP", "CHANGED", "TARGET_DOWN");

    static Map<String,Object> read(Path file, long now) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return Map.of("status","MISSING");
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var bytes = in.readNBytes(LIMIT+1);
            if (bytes.length > LIMIT) throw new IOException();
            var data = JSON.readTree(bytes);
            long at = data.path("sampledAt").asLong();
            var rows = data.path("containers");
            if (at <= 0 || at > now + 5000 || !rows.isArray() || rows.isEmpty() || rows.size()>128)
                throw new IOException();
            var containers = new ArrayList<Map<String,Object>>();
            for (var row : rows) {
                var checks = new ArrayList<Map<String,Object>>();
                if (!row.path("checks").isArray() || row.path("checks").size()>64) throw new IOException();
                for (var check : row.path("checks")) {
                    int port = check.path("port").asInt();
                    String status = check.path("status").asText();
                    if (port<1 || port>65535 || !RESULTS.contains(status)) throw new IOException();
                    checks.add(Map.of("label", label(check,"label"), "port",port, "status",status));
                }
                String state = row.path("state").asText();
                if (!STATES.contains(state)) throw new IOException();
                containers.add(Map.of("name",label(row,"name"), "container",label(row,"container"),
                    "state",state, "checks",checks));
            }
            return Map.of("status",now-at>90000?"STALE":"OK", "sampledAt",at, "containers",containers);
        } catch (IOException | RuntimeException invalid) {
            return Map.of("status","INVALID");
        }
    }

    private static String label(JsonNode row, String key) throws IOException {
        String value = row.path(key).asText("");
        if (!value.matches("[\\p{L}0-9_. -]{1,128}")) throw new IOException();
        return value;
    }
}
