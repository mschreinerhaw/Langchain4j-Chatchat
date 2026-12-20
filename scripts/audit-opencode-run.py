"""Project authorized Runtime monitor records into a metadata-only audit timeline."""

import argparse
from collections import Counter
from datetime import datetime
import json
import os
from pathlib import Path
import re
import ssl
from urllib import parse, request


def instant(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00")) if value else None


def milliseconds(end, start):
    return round((end - start).total_seconds() * 1000) if end and start else None


def select(record, keys):
    return {key: record[key] for key in keys if key in record}


def browser_receipt(raw, call_id):
    """Retain only counts. Report paths, screenshots and page contents stay out of the audit."""
    try:
        receipt = json.loads(raw) if isinstance(raw, str) else raw
    except ValueError:
        return {}
    if not isinstance(receipt, dict):
        return {}
    if str(call_id).startswith("delivery-browser-"):
        elapsed = receipt.get("elapsedMs")
        return {"browserElapsedMs": elapsed} if type(elapsed) is int else {}
    views = receipt.get("reports", [receipt])
    if not isinstance(views, list) or not 1 <= len(views) <= 3 or any(
            not isinstance(view, dict) or view.get("viewport") not in ("desktop", "tablet", "phone")
            for view in views):
        return {}
    reused = [v for v in views if v.get("reused") is True and v.get("executed") is False]
    return dict(browserViews=len(views), reusedViews=len(reused),
                copiedViews=sum(bool(v.get("checkedEntry")) and bool(receipt.get("entry"))
                                and v["checkedEntry"] != receipt["entry"] for v in reused))


def browser_cost(timeline, elapsed):
    """Measure browser waits and the wider edit/recheck window separately."""
    pending, intervals = {}, []
    unmatched = failures = timed_receipts = 0
    for event in timeline:
        key = event.get("toolCallId")
        kind = "TOOL_FAILED" if event.get("nativeEventType") == "tool.failed" else event.get("type")
        if event.get("tool") != "runtime_browser_test" and key not in pending:
            continue
        at = event.get("atMs")
        if kind == "TOOL_STARTED":
            if not key or key in pending or at is None:
                unmatched += 1
            else:
                pending[key] = at
        elif kind in ("TOOL_COMPLETED", "TOOL_FAILED"):
            failures += kind == "TOOL_FAILED"
            start = pending.pop(key, None)
            if start is None and at is not None and str(key).startswith("delivery-browser-"):
                duration = event.get("browserElapsedMs")
                if type(duration) is int and 0 <= duration <= min(at, 42000):
                    start = at - duration
                    timed_receipts += 1
            if start is None or at is None or at < start:
                unmatched += 1
            else:
                intervals.append((start, at))
    unmatched += len(pending)
    end = None
    busy = 0
    for start, stop in sorted(intervals):
        busy += max(0, stop - (max(start, end) if end is not None else start))
        end = max(end, stop) if end is not None else stop
    window = end - min(intervals)[0] if intervals else None
    def percent(ms):
        return round(ms * 100 / elapsed, 2) if ms is not None and elapsed and elapsed > 0 else None
    observed = [e for e in timeline if e.get("browserViews")]
    return dict(observedModelChecks=len(observed),
                multiViewportCalls=sum(e["browserViews"] > 1 for e in observed),
                reusedViews=sum(e.get("reusedViews", 0) for e in observed),
                copiedViews=sum(e.get("copiedViews", 0) for e in observed),
                pairedCalls=len(intervals)-timed_receipts, timedDeliveryChecks=timed_receipts, unmatchedEvents=unmatched, failures=failures,
                browserWaitMs=busy, observedWaitPct=percent(busy), firstToLastCheckMs=window,
                observedWindowPct=percent(window),
                under15Pct=(window * 100 < elapsed * 15) if window is not None and not unmatched
                and elapsed and elapsed > 0 else None)


def after_first_preview(timeline, rounds, elapsed):
    """Measure subsequent work without assuming it was unnecessary."""
    first = min((e["atMs"] for e in timeline if e.get("tool") == "runtime_browser_test"
                 and e.get("type") == "TOOL_COMPLETED" and e.get("atMs") is not None
                 and not str(e.get("toolCallId")).startswith("delivery-browser-")), default=None)
    if first is None:
        return None
    later = [row for row in rounds if row.get("startMs") is not None and row["startMs"] >= first]
    tools = Counter(e.get("tool", "unclassified") for e in timeline if e.get("type") == "TOOL_STARTED"
                    and e.get("atMs") is not None and e["atMs"] >= first)
    tokens = [row["usage"].get("totalTokens") for row in later]
    return dict(firstPassMs=first, remainingMs=elapsed-first if elapsed is not None else None,
                modelRequests=len(later), toolStarts=dict(tools),
                observedTokens=sum(t for t in tokens if t is not None), unmetered=tokens.count(None))


def audit(api, row):
    path = f"/coding-monitor/tasks/{row['runId']}/{row['taskId']}"
    detail = api(path)
    outcome = detail["outcome"]
    created = instant(outcome["createdAt"])
    ended = instant(outcome.get("endedAt"))
    cursor = 0
    timeline = []
    while True:
        page = api(f"{path}/events?limit=100&afterSequence={cursor}")
        if not page["events"]:
            break
        for event in page["events"]:
            item = select(event, ("sequence", "type", "nativeEventType", "source", "status", "toolCallId"))
            item["atMs"] = milliseconds(instant(event.get("occurredAt")), created)
            native_failure = item.get("nativeEventType") == "tool.failed"
            if native_failure or item.get("type", "").startswith("TOOL_"):
                name = event.get("tool") or event.get("summary", "")
                if re.fullmatch(r"[a-zA-Z0-9_:.\-]{1,80}", name):
                    item["tool"] = name
            if item.get("tool") == "runtime_browser_test" and (native_failure or item.get("type") in ("TOOL_COMPLETED", "TOOL_FAILED")):
                view = event.get("workbench") or {}
                item.update(browser_receipt(view.get("result") or view.get("error"), item.get("toolCallId")))
            timeline.append(item)
        if page["nextSequence"] <= cursor:
            raise ValueError("Monitor cursor did not advance")
        cursor = page["nextSequence"]

    requests = {}
    for receipt in detail["modelReceipts"]:
        key = receipt.get("requestId")
        if not key or receipt.get("providerDispatched") is False:
            continue
        if key not in requests or receipt["eventType"] == "model.request.completed":
            requests[key] = receipt
    rounds = []
    active = []
    for receipt in sorted(requests.values(), key=lambda item: item.get("startedAt", "")):
        start = instant(receipt.get("startedAt"))
        end = instant(receipt.get("finishedAt"))
        if start and end:
            active.append((start, end))
        item = select(receipt, ("eventType", "model", "providerModel", "status", "usageStatus",
                                "admissionMs", "durationMs", "httpStatus",
                                "responseTiming", "lastObservedReasoningDeltaMs"))
        item.update(startMs=milliseconds(start, created), endMs=milliseconds(end, created))
        item["usage"] = select(receipt.get("usage") or {}, ("inputTokens", "outputTokens", "totalTokens",
                                                            "cacheReadTokens", "reasoningTokens", "totalSource"))
        item["context"] = {key: value for key, value in (receipt.get("requestContext") or {}).items()
                           if isinstance(value, (int, float, bool)) or value is None}
        item["toolResultCallIds"] = (receipt.get("requestContext") or {}).get("toolResultCallIds", [])
        rounds.append(item)
    intervals = []
    for start, end in sorted(active):
        if intervals and start <= intervals[-1][1]:
            intervals[-1][1] = max(intervals[-1][1], end)
        else:
            intervals.append([start, end])
    executions = []
    for item in detail.get("executions", []):
        row_item = select(item, ("status", "exitCode", "pythonObserved", "durationMs", "signal",
                                 "pythonExceptionWithZeroShellExit"))
        row_item["startMs"] = milliseconds(instant(item.get("startedAt")), created)
        row_item["endMs"] = milliseconds(instant(item.get("finishedAt")), created)
        executions.append(row_item)
    result_ids = {call for item in rounds for call in item["toolResultCallIds"]}
    last_request_at = max((item["startMs"] for item in rounds if item["startMs"] is not None), default=-1)
    closed = [item for item in timeline if (item.get("nativeEventType") == "tool.failed" or item.get("type") in ("TOOL_COMPLETED", "TOOL_FAILED"))
              and item.get("toolCallId")]
    delivery = {
        "closed": len(closed),
        "matchedByCallId": sum(item["toolCallId"] in result_ids for item in closed),
        "afterLastObservedRequest": sum(item["toolCallId"] not in result_ids
                                        and (item["atMs"] or 0) > last_request_at for item in closed),
    }
    return {
        "taskId": row["taskId"], "engineVersion": detail.get("engineVersion"), "status": outcome["status"],
        "reason": outcome.get("reasonCode"), "formalArtifactStatus": detail.get("formalArtifactDeliveryStatus"),
        "elapsedMs": milliseconds(ended, created),
        "browserCost": browser_cost(timeline, milliseconds(ended, created)),
        "afterFirstPreview": after_first_preview(timeline, rounds, milliseconds(ended, created)),
        "providerIntervalUnionMs": sum(milliseconds(end, start) for start, end in intervals),
        "observedProviderTokens": sum(item["usage"].get("totalTokens") or 0 for item in rounds),
        "providerUsageReceipts": sum(item["usage"].get("totalTokens") is not None for item in rounds),
        "toolStarts": dict(Counter(item.get("tool", "unclassified") for item in timeline
                                   if item.get("type") == "TOOL_STARTED")),
        "toolDelivery": delivery,
        "firstSuccessfulPythonEndMs": min((item["endMs"] for item in executions
            if item.get("pythonObserved") and item.get("exitCode") == 0 and item["endMs"] is not None), default=None),
        "executions": executions, "modelRounds": rounds, "timeline": timeline,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--origin", required=True)
    parser.add_argument("--user", required=True)
    parser.add_argument("--ca", type=Path)
    parser.add_argument("--task-ids", type=Path, required=True)
    args = parser.parse_args()
    task_ids = set(json.loads(args.task_ids.read_text(encoding="utf-8")))
    context = ssl.create_default_context(cafile=args.ca)
    opener = request.build_opener(request.ProxyHandler({}), request.HTTPSHandler(context=context))
    token = None

    def api(path, data=None):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        payload = json.dumps(data).encode() if data is not None else None
        with opener.open(request.Request(args.origin + "/api/v1" + path, data=payload, headers=headers), timeout=45) as response:
            result = json.load(response)
        if result.get("code") != 200:
            raise RuntimeError(f"Monitor rejected request with code {result.get('code')}")
        return result["data"]

    token = api("/enterprise/auth/login", {"username": args.user, "password": os.environ["AUDIT_PASSWORD"]})["token"]
    matched = {}
    for page in range(10):
        entries = api("/coding-monitor/tasks?" + parse.urlencode({"page": page, "size": 100}))["items"]
        matched.update((row["taskId"], row) for row in entries if row["taskId"] in task_ids)
        if matched.keys() == task_ids or not entries:
            break
    if missing := task_ids - matched.keys():
        raise LookupError(f"{len(missing)} requested tasks absent from authorized monitor listing")
    print(json.dumps([audit(api, matched[task]) for task in sorted(task_ids)], indent=2))


if __name__ == "__main__":
    main()
