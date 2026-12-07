package com.chatchat.api.runtime.coding.monitor;

import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Projects verified observations without equating Runtime delivery with independent grading. */
public final class EvidenceAcceptanceMetrics {
    private EvidenceAcceptanceMetrics() {}

    public record Rate(int numerator, int denominator, int unconfirmed) {}
    public record Assessment(Boolean expected, String verdict) {}
    public record Summary(Rate execution, Rate delivery, Rate adjustment, Rate correctness, int observedCalls) {}

    private record Call(String session, String id) {}
    private record Receipt(Call call, String hash) {}
    private record Candidate(String dataset, String field) {}
    private record Decision(Call call, JsonNode question, Instant at, Set<Candidate> selected, Set<Candidate> bad,
                            Set<Candidate> compatible) {}

    public static Summary summarize(List<JsonNode> events, CodingTaskOutcome outcome, Assessment assessment) {
        var starts = new HashMap<Call, JsonNode>();
        var checks = new HashMap<Receipt, JsonNode>();
        var deliveries = new HashMap<Receipt, Instant>();
        for (var row : events) {
            String session = row.path("session").asText();
            if (session.isBlank()) continue;
            switch (row.path("type").asText()) {
                case "tool.started" -> {
                    String id = row.path("toolCallId").asText();
                    if (!id.isBlank()) starts.put(new Call(session, id), row);
                }
                case "evidence.checked" -> {
                    var receipt = receipt(session, row);
                    if (receipt != null) checks.put(receipt, row);
                }
                case "model.request.evidence_observed" -> {
                    var at = instant(row);
                    for (var detail : row.path("receipts")) {
                        var receipt = receipt(session, detail);
                        if (receipt != null && at != null)
                            deliveries.merge(receipt, at, (first, second) -> first.isBefore(second) ? first : second);
                    }
                }
                default -> { }
            }
        }
        boolean called = !starts.isEmpty() || !checks.isEmpty();
        boolean expected = assessment != null && Boolean.TRUE.equals(assessment.expected());
        var execution = new Rate(expected && called ? 1 : 0, expected ? 1 : 0,
            expected && !called && !outcome.status().terminal() ? 1 : 0);
        int delivered = (int)checks.keySet().stream().filter(deliveries::containsKey).count();
        var delivery = new Rate(delivered, checks.size(), checks.size() - delivered);
        var adjustment = adjustment(starts, checks, deliveries);
        String verdict = assessment == null ? null : assessment.verdict();
        var correctness = new Rate("PASSED".equals(verdict) ? 1 : 0,
            "PASSED".equals(verdict) || "FAILED".equals(verdict) ? 1 : 0, 0);
        var observed = new HashSet<>(starts.keySet());
        checks.keySet().forEach(r -> observed.add(r.call()));
        return new Summary(execution, delivery, adjustment, correctness, observed.size());
    }

    private static Rate adjustment(Map<Call, JsonNode> starts, Map<Receipt, JsonNode> checks, Map<Receipt, Instant> deliveries) {
        var decisions = new ArrayList<Decision>();
        var challenges = new HashMap<Receipt, Decision>();
        checks.forEach((receipt, check) -> {
            var start = starts.get(receipt.call());
            Decision decision = start == null ? null : decision(receipt.call(), start, check);
            if (decision != null) decisions.add(decision);
            if (deliveries.containsKey(receipt) && decision != null && !decision.bad().isEmpty())
                challenges.put(receipt, decision);
        });
        int changed = 0;
        for (var item : challenges.entrySet()) {
            var earlier = item.getValue();
            Instant receivedAt = deliveries.get(item.getKey());
            boolean replaced = decisions.stream().anyMatch(next -> !next.call().equals(earlier.call())
                && next.at().isAfter(receivedAt)
                && next.question().equals(earlier.question())
                && next.selected().stream().noneMatch(earlier.bad()::contains)
                && next.compatible().stream().anyMatch(candidate -> !earlier.selected().contains(candidate)));
            if (replaced) changed++;
        }
        return new Rate(changed, challenges.size(), challenges.size() - changed);
    }

    private static Decision decision(Call call, JsonNode start, JsonNode check) {
        if (!(start.path("input") instanceof ObjectNode input) || instant(start) == null
            || input.path("questionId").asText().isBlank()) return null;
        var question = input.deepCopy();
        question.remove("candidateSources");
        var proposed = input.path("candidateSources");
        var selected = new HashSet<Candidate>();
        var bad = new HashSet<Candidate>();
        var compatible = new HashSet<Candidate>();
        for (var item : check.path("result").path("candidates")) {
            int index = item.path("candidate").asInt(0) - 1;
            if (index < 0 || index >= proposed.size()) continue;
            var source = proposed.get(index);
            String dataset = source.path("datasetReference").asText();
            if (dataset.isBlank()) continue;
            var candidate = new Candidate(dataset, source.path("fieldName").asText());
            selected.add(candidate);
            if (Set.of("MISMATCH", "UNKNOWN").contains(item.path("status").asText())) bad.add(candidate);
            if ("MATCH".equals(item.path("status").asText()) && !item.path("evidenceId").asText().isBlank())
                compatible.add(candidate);
        }
        return selected.isEmpty() ? null : new Decision(call, question, instant(start), selected, bad, compatible);
    }

    private static Receipt receipt(String session, JsonNode row) {
        String id = row.path("toolCallId").asText(), hash = row.path("receiptSha256").asText();
        return id.isBlank() || !hash.matches("[a-f0-9]{64}") ? null : new Receipt(new Call(session, id), hash);
    }

    private static Instant instant(JsonNode row) {
        try { return Instant.parse(row.path("occurredAt").asText()); }
        catch (DateTimeParseException missing) { return null; }
    }
}
