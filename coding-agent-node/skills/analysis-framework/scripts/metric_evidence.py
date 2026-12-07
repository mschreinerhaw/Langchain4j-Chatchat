"""Represent measured values and evidence gaps without coercing null to zero."""

from math import isfinite

UNAVAILABLE = {
    "MISSING": "未获取",
    "QUERY_FAILED": "查询失败",
    "UNSUPPORTED": "版本或能力不支持",
    "INSUFFICIENT": "证据不足",
}

DIAGNOSTICS = {
    "METRICS_LIST": "Return metrics as a list of objects.",
    "METRIC_OBJECT": "Return an object for this metric.",
    "METRIC_SOURCE": "Use the exact reference of a dataset loaded by this analysis.",
    "METRIC_LABELS": "Set name, unit and scope to nonempty strings.",
    "METRIC_NUMBER": "Use a finite number for a measured metric. Put version strings and other text in reportMarkdown.",
    "METRIC_ZERO_STATUS": "Use MEASURED or match MEASURED_ZERO and MEASURED_NONZERO to the numeric value.",
    "METRIC_FAILED_SOURCE": "Use null with QUERY_FAILED when the source failed.",
    "METRIC_STATUS": "Use MEASURED for a number, or MISSING, QUERY_FAILED, UNSUPPORTED or INSUFFICIENT for null.",
    "METRIC_NULL": "Set value to null when the metric is unavailable.",
}


class MetricContractError(ValueError):
    def __init__(self, code, index=None):
        self.diagnostic = {"code": code, "metricIndex": index, "repair": DIAGNOSTICS[code]}
        super().__init__(DIAGNOSTICS[code])


def evidence_rows(metrics, loaded, catalog):
    if not isinstance(metrics, list):
        raise MetricContractError("METRICS_LIST")
    rows = []
    for index, metric in enumerate(metrics):
        if not isinstance(metric, dict):
            raise MetricContractError("METRIC_OBJECT", index)
        source = metric.get("source")
        if not isinstance(source, str) or source not in loaded:
            raise MetricContractError("METRIC_SOURCE", index)
        name, unit, scope = (metric.get(key) for key in ("name", "unit", "scope"))
        if any(not isinstance(label, str) or not label.strip() for label in (name, unit, scope)):
            raise MetricContractError("METRIC_LABELS", index)
        value = metric.get("value")
        status = metric.get("status", "MEASURED" if value is not None else "MISSING")
        entry = catalog[source]
        if status in ("MEASURED", "MEASURED_ZERO", "MEASURED_NONZERO"):
            if type(value) not in (int, float) or (isinstance(value, float) and not isfinite(value)):
                raise MetricContractError("METRIC_NUMBER", index)
            if entry.get("acquisitionStatus") == "FAILED" or (
                entry.get("sourceContext", {}).get("recordType") == "DATA_SUPPLY_STATUS"
            ):
                raise MetricContractError("METRIC_FAILED_SOURCE", index)
            measured = "MEASURED_ZERO" if value == 0 else "MEASURED_NONZERO"
            if status != "MEASURED" and status != measured:
                raise MetricContractError("METRIC_ZERO_STATUS", index)
            status = measured
        elif not isinstance(status, str) or status not in UNAVAILABLE:
            raise MetricContractError("METRIC_STATUS", index)
        elif value is not None:
            raise MetricContractError("METRIC_NULL", index)
        rows.append({"name": name, "unit": unit, "scope": scope, "value": value, "status": status,
                     "source": source, "queryStartedAt": entry.get("queryStartedAt"),
                     "queryFinishedAt": entry.get("queryFinishedAt"),
                     "snapshotPersistedAt": entry.get("snapshotPersistedAt"),
                     "citation": entry.get("citation") or source})
    return rows


def metric_table(rows, source_labels=None):
    if not rows:
        return ""
    headers = ["指标", "值", "单位", "口径", "状态"]
    headers.extend(["证据"] if source_labels is not None else ["查询采样区间", "快照入库时间", "证据"])
    lines = ["\n\n| " + " | ".join(headers) + " |", "| " + " | ".join(["---"] * len(headers)) + " |"]
    labels = {**UNAVAILABLE, "MEASURED_ZERO": "实测为零", "MEASURED_NONZERO": "实测"}
    for row in rows:
        cells = [row["name"], row["value"] if row["value"] is not None else "—", row["unit"],
                 row["scope"], labels[row["status"]]]
        if source_labels is not None:
            cells.append(source_labels.get(row["source"], row["citation"]))
        else:
            start, end = row["queryStartedAt"], row["queryFinishedAt"]
            interval = f"{start or '未提供'} 至 {end or '未提供'}" if start or end else "未提供"
            cells.extend([interval, row["snapshotPersistedAt"] or "未提供", row["citation"]])
        lines.append("| " + " | ".join(" ".join(str(cell).splitlines()).replace("|", "\\|") for cell in cells) + " |")
    return "\n".join(lines)
