package com.chatchat.agents.orchestration;

import java.util.*;

/** Accept only settled reports grounded in Java-observed workflow deliveries. */
final class NativeBusinessDelivery {
    static String finish(Map<String,Object> report, Map<String,Object> metadata) {
        if (report.get("taskId") != null) metadata.put("nativeAnalysisTaskId", report.get("taskId"));
        if (report.get("reasonCode") != null) metadata.put("nativeAnalysisReason", report.get("reasonCode"));
        metadata.put("nativeAnalysisStatus", Objects.toString(report.get("status"), "UNKNOWN"));
        if (!Boolean.TRUE.equals(report.get("terminal")) || !"COMPLETED".equals(report.get("status"))
                || "PARTIAL".equals(report.get("businessCompletionStatus"))
                || Boolean.TRUE.equals(report.get("reconciliationRequired"))
                || Boolean.TRUE.equals(report.get("cancellationRequested")))
            return blocked(metadata, "native_business_unsettled");
        if (!(report.get("workflowDatasets") instanceof List<?> datasets) || datasets.isEmpty())
            return blocked(metadata, "no_business_receipt");
        if (!(report.get("results") instanceof List<?> rows) || rows.size()!=1
                || !(rows.get(0) instanceof Map<?,?> row)
                || !(row.get("reportMarkdown") instanceof String answer) || answer.isBlank())
            return blocked(metadata, "missing_business_report");
        if (row.containsKey("analysisStatus") && !"COMPLETE".equals(row.get("analysisStatus")))
            return blocked(metadata, "incomplete_business_report");
        var references = new LinkedHashSet<String>();
        boolean empty = true;
        for (Object raw : datasets) {
            if (!(raw instanceof Map<?,?> item) || !(item.get("executionId") instanceof String id)
                    || !id.matches("[0-9a-f]{64}") || !("workflow:"+id).equals(item.get("datasetReference"))
                    || !(item.get("sha256") instanceof String hash) || !hash.matches("[0-9a-f]{64}")
                    || !(item.get("rowCount") instanceof Number count) || count.longValue()<0
                    || !(count.longValue()==0 ? "VERIFIED_EMPTY_SNAPSHOT" : "DELIVERED_SNAPSHOT").equals(item.get("inputStatus")))
                return blocked(metadata, "incomplete_business_receipt");
            empty &= count.longValue()==0;
            if (answer.contains("dataset://"+hash+"#snapshot") || answer.contains("workflow:"+id))
                references.add("workflow:"+id);
        }
        metadata.put("workflowDatasets", datasets);
        if (!empty && references.isEmpty()) return blocked(metadata, "missing_business_citation");
        metadata.put("codingOwnedReportEvidenceReferences", List.copyOf(references));
        metadata.put("executionStatus","SUCCESS");
        metadata.put("analysisGraphStatus","COMPLETED");
        if (empty) return "业务接口已完成查询，本次授权查询未返回记录。";
        if (report.get("visualReport") instanceof Map<?,?> visual) metadata.put("visualReport", visual);
        metadata.put("analyticalReport", answer);
        return answer;
    }

    private static String blocked(Map<String,Object> metadata, String reason) {
        metadata.put("executionStatus", "FAILED");
        metadata.put("analysisGraphStatus", "FAILED");
        metadata.put("analysisSynthesisBlocked", true);
        metadata.put("stopReason", reason);
        return "业务查询未完成，无法核验业务结论（" + reason + "）。";
    }
}
