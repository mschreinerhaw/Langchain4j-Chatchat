"""Deterministic MySQL operations analysis for authorized Runtime snapshots."""

import argparse
import datetime
import json
import math
import re
from pathlib import Path

from analysis_sdk import AnalysisContext, AnalysisError, __version__


TEMPLATES = {
    "MYSQL_INSTANCE_VARIABLES": "variables",
    "MYSQL_CONNECTION_STATUS": "connections",
    "MYSQL_SHOW_PROCESSLIST": "processes",
    "MYSQL_SHOW_STATUS": "status",
    "MYSQL_INNODB_TRX": "transactions",
    "MYSQL_INNODB_STATUS": "engine",
    "MYSQL_STATEMENT_DIGEST_TOP": "digests",
    "MYSQL_DATABASE_SIZE": "databaseSizes",
    "MYSQL_TOP_TABLES_SIZE": "tableSizes",
}


def number(value):
    try:
        return int(str(value))
    except (ValueError, TypeError):
        return None


def ratio(numerator, denominator):
    return numerator / denominator if numerator is not None and denominator and denominator > 0 else None


def seconds(value):
    try:
        parsed = float(value)
    except (TypeError, ValueError, OverflowError):
        return None
    return parsed if math.isfinite(parsed) and parsed >= 0 else None


def variables(rows):
    return {str(r.get("variable_name", "")).lower(): r.get("value", r.get("variable_value")) for r in rows}


def throughput(previous, current):
    if not isinstance(previous, dict) or not current or not previous.get("instance") or previous["instance"] != current.get("instance"):
        return None
    try:
        start, end = [datetime.datetime.fromisoformat(x["observedAt"]) for x in (previous, current)]
        interval = (end - start).total_seconds()
        change = current["questions"] - previous["questions"]
        uptime = current["uptime"] - previous["uptime"]
        flush_age = current["flushAge"] - previous["flushAge"]
        if interval <= 0 or change < 0 or abs(uptime - interval) > 2 or abs(flush_age - interval) > 2:
            return None
        return change / interval
    except (TypeError, ValueError, KeyError):
        return None


def long_transactions(rows, observed_at, threshold):
    if not rows:
        return 0
    if not observed_at:
        return None
    try:
        end = datetime.datetime.fromisoformat(observed_at)
        starts = [datetime.datetime.fromisoformat(str(row["trx_started"])) for row in rows]
        # Offset-less database times need an explicit source timezone before they can be compared.
        if end.utcoffset() is None or any(start.utcoffset() is None for start in starts):
            return None
        ages = [(end - start).total_seconds() for start in starts]
        return sum(age >= threshold for age in ages) if all(age >= 0 for age in ages) else None
    except (KeyError, TypeError, ValueError):
        return None


def analyze(ctx, *, status_scope="unverified", instance=None, observed_at=None, previous=None,
            long_transaction_seconds=60, preloaded=None):
    if long_transaction_seconds < 1:
        raise ValueError("Long transaction threshold must be positive")
    sources = {}
    ambiguous = set()
    for ref in ctx.list_datasets():
        try:
            source = ctx.source_context(ref.id).get("sourceContext", {})
            template = source.get("sourceTemplateId")
            role = TEMPLATES.get(template)
            if role is None:
                continue
            if preloaded is not None and template not in preloaded:
                continue
            if role in sources:
                ambiguous.add(role)
            else:
                frame = ctx.load_dataset(ref.id) if preloaded is None else preloaded[template]
                sources[role] = (frame, ctx.evidence(ref.id))
        except AnalysisError:
            continue
    for role in ambiguous:
        sources.pop(role, None)

    def rows(role):
        if role not in sources:
            return []
        return [{key.lower(): value for key, value in row.items()} for row in sources[role][0].iter_rows(named=True)]

    def module(values, *roles):
        return {"state": "AVAILABLE" if any(value is not None for value in values.values()) else "UNDETERMINED",
                "metrics": values, "evidence": [sources[role][1] for role in roles if role in sources]}

    config, connections, status = [variables(rows(role)) for role in ("variables", "connections", "status")]
    def status_value(key):
        return number(status.get(key))

    current = number(connections.get("threads_connected"))
    maximum = number(config.get("max_connections"))
    process_rows = rows("processes")
    trx_rows = rows("transactions")
    waiting = status_value("innodb_row_lock_current_waits")
    count = status_value("innodb_row_lock_waits")
    # The provider's average is rounded. Use the direct cumulative millisecond counter.
    waited_ms = status_value("innodb_row_lock_time")
    logical_reads = status_value("innodb_buffer_pool_read_requests")
    physical_reads = status_value("innodb_buffer_pool_reads")
    miss_ratio = ratio(physical_reads, logical_reads)
    global_snapshot = None
    if status_scope == "global" and observed_at and instance:
        global_snapshot = {"instance": instance, "observedAt": observed_at, "questions": status_value("questions"),
                           "uptime": status_value("uptime"), "flushAge": status_value("uptime_since_flush_status")}
    digest_rows = rows("digests")
    db_sizes = [value for row in rows("databaseSizes") if (value := seconds(row.get("size_mb"))) is not None]
    table_sizes = [value for row in rows("tableSizes") if (value := seconds(row.get("total_mb"))) is not None]
    longest = max((n for r in digest_rows if (n := seconds(r.get("avg_seconds"))) is not None), default=None)
    max_scans = max((n for r in digest_rows if (n := ratio(number(r.get("sum_rows_examined")),
                                                        number(r.get("count_star")))) is not None), default=None)
    history = next((int(match.group(1)) for r in rows("engine")
                    if (match := re.search(r"History list length\s+(\d+)", str(r.get("status", ""))))), None)
    findings = []
    if waiting is not None:
        findings.append({"code": "CURRENT_ROW_LOCK_WAIT" if waiting else "NO_CURRENT_ROW_LOCK_WAIT", "module": "rowLocks"})
    if count and count > 0:
        findings.append({"code": "HISTORICAL_ROW_LOCK_CONTENTION", "module": "rowLocks"})
    if status_scope != "global":
        findings.append({"code": "INSTANCE_SCOPE_UNVERIFIED", "module": "instance"})
    modules = {
        "instance": module({"version": config.get("version"), "uptimeSeconds": status_value("uptime"),
                            "questions": status_value("questions") if status_scope == "global" else None,
                            "queriesPerSecond": throughput(previous, global_snapshot)}, "variables", "status"),
        "connections": module({"connected": current, "maxConnections": maximum, "utilization": ratio(current, maximum),
                               "running": number(connections.get("threads_running")),
                               "peak": number(connections.get("max_used_connections")),
                               "sleep": sum(r.get("command") == "Sleep" for r in process_rows) if "processes" in sources else None},
                              "connections", "variables", "processes"),
        "transactions": module({"active": len(trx_rows) if "transactions" in sources else None,
                                "lockWait": sum(r.get("trx_state") == "LOCK WAIT" for r in trx_rows) if "transactions" in sources else None,
                                "longRunning": long_transactions(trx_rows, observed_at, long_transaction_seconds)
                                if "transactions" in sources else None,
                                "historyListLength": history}, "transactions", "engine"),
        "rowLocks": module({"currentWaits": waiting, "cumulativeWaits": count, "cumulativeWaitMs": waited_ms,
                            "averageWaitMs": ratio(waited_ms, count), "maxWaitMs": status_value("innodb_row_lock_time_max")}, "status"),
        "statements": module({"digestSamples": len(digest_rows) if "digests" in sources else None,
                              "longestAverageSeconds": longest, "largestRowsExaminedPerExecution": max_scans,
                              "slowQueries": status_value("slow_queries") if status_scope == "global" else None}, "status", "digests"),
        "bufferPool": module({"logicalReads": logical_reads, "physicalReads": physical_reads,
                              "hitRatio": 1 - miss_ratio if miss_ratio is not None and 0 <= miss_ratio <= 1 else None}, "status"),
        "temporaryTables": module({key: status_value(name) if status_scope == "global" else None
                                   for key, name in (("created", "created_tmp_tables"), ("disk", "created_tmp_disk_tables"))}, "status"),
        "storage": module({"observedSchemas": len(db_sizes) if "databaseSizes" in sources else None,
                           "observedSchemaSizeMb": sum(db_sizes) if db_sizes else None,
                           "largestSampledTableMb": max(table_sizes, default=None)}, "databaseSizes", "tableSizes"),
    }
    return {"schemaVersion": "mysql-operations.v1", "sdkVersion": __version__, "snapshotVersion": ctx.snapshot_id,
            "statusScope": status_scope, "modules": modules, "findings": findings,
            "limitations": ["Historical counters cannot identify a blocking transaction without a blocking-chain snapshot."],
            "globalRateSnapshot": global_snapshot}


def run_analysis(ctx, datasets, parameters):
    """Published entry point. The Sandbox has loaded and verified the input frames."""
    result = analyze(ctx, preloaded=datasets, long_transaction_seconds=int(parameters.get("longTransactionSeconds", "60")))
    modules = result["modules"]
    locks = modules["rowLocks"]["metrics"]
    active = modules["transactions"]["metrics"]["active"]
    current = locks["currentWaits"]

    def number_or_unknown(value):
        return "未知" if value is None else str(value)

    lines = ["# MySQL 运行与事务检查", "",
             f"采样时 InnoDB 行锁等待 {number_or_unknown(current)}，活动事务 {number_or_unknown(active)}。",
             f"历史累计行锁等待 {number_or_unknown(locks['cumulativeWaits'])} 次，"
             f"最长记录 {number_or_unknown(locks['maxWaitMs'])} 毫秒。", "",
             "| 模块 | 指标 | 采样值 |", "| --- | --- | --- |"]
    for name, module in modules.items():
        for key, value in module["metrics"].items():
            lines.append(f"| {name} | {key} | {number_or_unknown(value)} |")
    limitations = ["单次采样无法还原历史阻塞链、SQL 或阻塞会话。",
                   "当前输入未证明查询计数采用全局口径，也未提供连续快照，实例吞吐率保持未知。"]
    lines.extend(["", "## 证据限制", "", *["- " + value for value in limitations]])
    return {"reportMarkdown": "\n".join(lines) + "\n", "limitations": limitations,
            "analysisStatus": "COMPLETE" if current is not None and active is not None else "PARTIAL",
            "fieldProvenance": []}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", default=".")
    parser.add_argument("--status-scope", choices=("global", "session", "unverified"), default="unverified")
    parser.add_argument("--instance-reference")
    parser.add_argument("--observed-at")
    parser.add_argument("--long-transaction-seconds", type=int, default=60)
    parser.add_argument("--previous", type=Path)
    args = parser.parse_args()
    ctx = AnalysisContext.from_task(args.workspace)
    previous = json.loads(args.previous.read_text(encoding="utf-8")) if args.previous else None
    if isinstance(previous, dict) and "globalRateSnapshot" in previous:
        previous = previous["globalRateSnapshot"]
    result = analyze(ctx, status_scope=args.status_scope, instance=args.instance_reference,
                     observed_at=args.observed_at, previous=previous,
                     long_transaction_seconds=args.long_transaction_seconds)
    ctx.write_result(result)
    report_rows = [{"Module": name, "Metric": metric, "Value": value,
                    "Availability": "AVAILABLE" if value is not None else "UNDETERMINED"}
                   for name, data in result["modules"].items() for metric, value in data["metrics"].items()]
    ctx.write_report("MySQL operations snapshot", report_rows, explanation=" ".join(result["limitations"]))


if __name__ == "__main__":
    main()
