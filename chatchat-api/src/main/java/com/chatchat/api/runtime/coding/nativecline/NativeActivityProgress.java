package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService.Owner;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Owner-scoped progress for requests that return a synchronous result. */
public final class NativeActivityProgress {
    private final Map<Key, Window> active = new ConcurrentHashMap<>();

    public Runnable attach(Owner owner, String requestId, Window window) {
        if (requestId == null) return () -> {};
        var key = key(owner, requestId);
        if (active.putIfAbsent(key, window) != null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Progress request already active");
        return () -> active.remove(key, window);
    }

    public List<Map<String, Object>> read(Owner owner, String requestId) {
        var window = active.get(key(owner, requestId));
        return window == null ? List.of() : window.snapshot();
    }

    public static void validateRequestId(String requestId) {
        if (requestId != null && !requestId.matches("[A-Za-z0-9_-]{16,64}"))
            throw new IllegalArgumentException("Invalid progress request ID");
    }

    private static Key key(Owner owner, String requestId) {
        validateRequestId(requestId);
        return new Key(owner, requestId);
    }

    private record Key(Owner owner, String requestId) {}

    public static final class Window {
        private final ArrayDeque<Map<String, Object>> events = new ArrayDeque<>();

        public synchronized void observe(Map<String, Object> receipt) {
            if (!Boolean.TRUE.equals(receipt.get("openCode"))) return;
            if (events.size() >= 128) events.removeFirst();
            events.addLast(Map.of("type", "RUNTIME_OBSERVATION", "payload", Map.of("metadata", receipt)));
        }

        private synchronized List<Map<String, Object>> snapshot() {
            return List.copyOf(events);
        }
    }
}
