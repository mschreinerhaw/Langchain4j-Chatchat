package com.chatchat.api.runtime.coding.nativecline;

import java.util.*;
import java.util.concurrent.*;

/** A single-use rendezvous with the authenticated task question endpoint. Never put the
 * Runtime confirmation token in a question, model context or worker response. */
@org.springframework.stereotype.Component
public final class TemplateApproval {
    static final String PREFIX = "frm_workflow_";
    private record Pending(String id, String description, CompletableFuture<String> decision) {}
    private final ConcurrentMap<String,Pending> active = new ConcurrentHashMap<>();

    String request(String task, String description) {
        var question = new Pending(PREFIX + UUID.randomUUID(), description, new CompletableFuture<>());
        if (active.putIfAbsent(task,question) != null) return "APPROVAL_REQUIRED";
        try {
            return question.decision.get(45, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "CANCELLED";
        } catch (TimeoutException | ExecutionException unavailable) {
            return "APPROVAL_EXPIRED";
        } finally {
            active.remove(task,question);
        }
    }

    Map<String,Object> form(String task) {
        var pending = active.get(task);
        if (pending == null || pending.decision.isDone()) return Map.of();
        var choices = List.of(Map.of("label","仅允许本次","value","approve","description","按所示参数执行一次"),
            Map.of("label","拒绝","value","reject","description","不执行本次调用"));
        return Map.of("id",pending.id,"fields",List.of(Map.of("key","q0","type","string",
            "title","确认执行模板","description",pending.description,"options",choices)));
    }

    void respond(String task,String form,Map<String,Object> answer) {
        if (answer == null || !(answer.equals(Map.of("q0","approve")) || answer.equals(Map.of("q0","reject"))))
            throw new IllegalArgumentException("Explicit approval choice required");
        var pending = active.get(task);
        if (pending == null || !pending.id.equals(form) ||
                !pending.decision.complete("approve".equals(answer.get("q0")) ? "APPROVED" : "REJECTED"))
            throw new IllegalStateException("Approval is no longer pending");
    }
}
