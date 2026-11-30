package com.chatchat.chat.task.notification;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Polls the evidence-scoped Native decision for an opted-in scheduled run. */
public interface NotificationPolicyDecisionPort {
    Optional<NotificationPolicyEvaluator.Decision> poll(Request request);

    record Request(String tenantId, String userId, String runId, String condition,
                   List<Map<String, Object>> references) { }
}
