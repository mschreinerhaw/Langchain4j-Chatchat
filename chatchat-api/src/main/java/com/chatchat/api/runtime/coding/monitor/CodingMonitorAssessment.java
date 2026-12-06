package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Reads only the operator-managed independent judgment file. */
public final class CodingMonitorAssessment {
    public static final List<String> ABILITIES = List.of("requirements", "planning", "discovery", "evidence",
        "reasoning", "coding", "tools", "repair", "delivery");
    private static final Set<String> CAUSES = Set.of("MODEL_REASONING", "DATA_QUALITY", "RUNTIME_INTEGRATION",
        "AUTHORIZATION", "CODE_EXECUTION", "DELIVERY");
    private static final String DIGEST = "[a-f0-9]{64}";
    private record Key(String tenant, String user, String run, String task, String input) {}
    private final Map<Key, JsonNode> rows = new HashMap<>();

    public CodingMonitorAssessment(String file, ObjectMapper json) {
        if (file.isBlank()) return;
        try (var stream = Files.newInputStream(Path.of(file))) {
            byte[] bytes = stream.readNBytes(1024 * 1024 + 1);
            if (bytes.length > 1024 * 1024) return;
            var doc = json.readTree(bytes);
            if (doc == null || !"coding-monitor.assessments.v1".equals(doc.path("schemaVersion").asText())) return;
            var duplicates = new HashSet<Key>();
            for (var row : doc.path("assessments")) {
                var key = new Key(row.path("tenantId").asText(), row.path("userId").asText(), row.path("runId").asText(),
                    row.path("taskId").asText(), row.path("inputSnapshotRef").asText());
                if (rows.putIfAbsent(key, row) != null) duplicates.add(key);
            }
            duplicates.forEach(rows::remove);
        } catch (java.io.IOException | RuntimeException unavailable) {
            rows.clear();
        }
    }

    public Map<String, Object> lookup(String tenant, String user, String run, String task, String input, String result, boolean terminal) {
        var row = rows.get(new Key(tenant, user, run, task, input));
        if (row == null || input == null || input.isBlank()) return Map.of();
        var view = new LinkedHashMap<String, Object>();
        if (row.path("evidenceExpected").isBoolean()) view.put("evidenceExpected", row.path("evidenceExpected").asBoolean());
        String verdict = row.path("verdict").asText();
        boolean bound = result != null && !result.isBlank() && result.equals(row.path("resultDatasetRef").asText());
        boolean terminalWithoutResult = (result == null || result.isBlank()) && terminal && "FAILED".equals(verdict)
            && row.path("noResult").isBoolean() && row.path("noResult").asBoolean() && !row.hasNonNull("resultDatasetRef");
        if ((!bound && !terminalWithoutResult) || row.path("judgmentRef").asText().isBlank()) return view;
        if (!Set.of("PASSED", "FAILED").contains(verdict)) return view;
        view.put("verdict", verdict);
        var scores = new LinkedHashMap<String, Number>();
        for (String ability : ABILITIES) {
            var score = row.path("scores").path(ability);
            if (score.isNumber() && score.asDouble() >= 0 && score.asDouble() <= 100)
                scores.put(ability, score.numberValue());
        }
        view.put("scores", scores);
        var causes = new ArrayList<String>();
        for (var cause : row.path("causes"))
            if (CAUSES.contains(cause.path("category").asText()) && !cause.path("evidenceRef").asText().isBlank())
                causes.add(cause.path("category").asText());
        view.put("causes", causes.stream().distinct().toList());
        var findings = new ArrayList<Map<String, String>>();
        for (var item : row.path("findings")) {
            String code = item.path("code").asText(), metric = item.path("metricId").asText();
            if (code.matches("[A-Z0-9_]{1,96}") && metric.matches("[A-Za-z0-9_.-]{0,96}") && findings.size() < 100)
                findings.add(Map.of("code", code, "metricId", metric));
        }
        view.put("findings", findings);
        if (bound && row.path("verifiedCorrections").isArray()) {
            var corrections = new ArrayList<Map<String,String>>();
            for (var item : row.path("verifiedCorrections")) {
                String metric = item.path("metricId").asText(), before = item.path("beforeSourceSha256").asText();
                String after = item.path("afterSourceSha256").asText(), receipt = item.path("receiptSha256").asText();
                String session = item.path("sessionId").asText(), call = item.path("toolCallId").asText();
                if (metric.matches("[A-Za-z0-9_.-]{1,96}") && before.matches(DIGEST) && after.matches(DIGEST)
                    && !before.equals(after) && receipt.matches(DIGEST) && session.matches("[A-Za-z0-9_-]{1,128}")
                    && call.matches("[A-Za-z0-9_-]{1,128}") && item.path("sourceOrScopeChanged").isBoolean()
                    && item.path("sourceOrScopeChanged").booleanValue() && item.path("calculationVerified").isBoolean()
                    && item.path("calculationVerified").booleanValue() && corrections.size()<100)
                    corrections.add(Map.of("metricId",metric,"sessionId",session,"toolCallId",call,"receiptSha256",receipt,
                        "beforeSourceSha256",before,"afterSourceSha256",after));
            }
            view.put("verifiedCorrections",corrections);
        }
        for (String name : List.of("repair", "evidenceUse")) {
            var rate = row.path(name);
            var denominator=rate.path("repair".equals(name)?"entered":"judged");
            if (rate.path("passed").canConvertToInt() && denominator.canConvertToInt()
                && rate.path("passed").isIntegralNumber() && denominator.isIntegralNumber()) {
                int passed = rate.path("passed").asInt(), judged = denominator.asInt();
                if (passed >= 0 && judged >= passed) view.put(name, Map.of("numerator", passed, "denominator", judged));
            }
        }
        return view;
    }
}
