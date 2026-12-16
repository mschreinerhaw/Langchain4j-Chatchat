"""Compare monitor exports from repeated runs of the same standalone web objective."""
import argparse
from datetime import datetime
import hashlib
import json
from pathlib import Path
from statistics import mean


def instant(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def request_groups(rows):
    """Attribute a whole request to its emitted tools, never to inferred intent."""
    groups = {}
    for row in rows:
        names = (row.get("observedOutput") or {}).get("toolNames")
        if names is None:
            key = "unobserved"
        elif not names:
            key = "noTool"
        else:
            kinds = {"browser" if name == "runtime_browser_test" else
                     "shell" if name in ("shell", "bash") else
                     "editor" if name in ("write", "edit", "runtime_browser_chunk") else "otherTool"
                     for name in names}
            key = kinds.pop() if len(kinds) == 1 else "mixed"
        group = groups.setdefault(key, dict(requests=0, inputTokens=0, outputTokens=0))
        group["requests"] += 1
        for field in ("inputTokens", "outputTokens"):
            amount = (row.get("usage") or {}).get(field)
            group[field] = None if amount is None or group[field] is None else group[field] + amount
    return groups


def sample(task):
    rows = task["modelReceipts"]
    ids = [row["requestId"] for row in rows]
    if not rows or len(set(ids)) != len(rows):
        raise ValueError("Missing or duplicate model receipts for " + task["taskId"])
    if any(row["taskId"] != task["taskId"] for row in rows):
        raise ValueError("Mixed task receipts")
    if task["observed"]["gatewayRequests"] != len(rows):
        raise ValueError("Incomplete monitor export")
    identity = dict(objective=hashlib.sha256(task["userTask"].encode()).hexdigest(),
                    runtime=sorted(task["observed"]["runtimeVersions"]),
                    skills=sorted(task["observed"]["skillVersions"]),
                    providerModels=sorted({row["providerModel"] for row in rows if row.get("providerModel")}),
                    engine=task["engineType"], version=task["engineVersion"],
                    models=sorted(task["observed"]["models"]), delivery=task["artifactTypes"],
                    effort=task.get("requestedReasoningEffort"),
                    limits=sorted({row["requestedOutputTokens"] for row in rows
                                   if row.get("requestedOutputTokens") is not None}))
    contexts = [row.get("requestContext") or {} for row in rows]
    observations = [c.get("reasoningOffObservation") for c in contexts]
    totals = {}
    for key in ("inputTokens", "outputTokens", "reasoningTokens"):
        counts = [(row.get("usage") or {}).get(key) for row in rows]
        totals[key] = sum(counts) if None not in counts else None
    history = [c.get("reasoningHistoryChars") for c in contexts]
    completed = [instant(row["finishedAt"]) for row in rows if row.get("finishedAt")]
    duration = None
    if len(completed) == len(rows):
        duration = round((max(completed) - min(instant(row["startedAt"]) for row in rows)).total_seconds(), 2)
    outcome = task["outcome"]
    wall = None
    if outcome.get("endedAt") and outcome.get("createdAt"):
        wall = round((instant(outcome["endedAt"]) - instant(outcome["createdAt"])).total_seconds(), 2)
    return identity, dict(status=task["outcome"]["status"], requests=len(rows),
                          byEmittedTool=request_groups(rows),
                          tools=task["observed"].get("toolCalls"), seconds=duration, wallSeconds=wall,
                          reasoningStreams=sum((row.get("responseTiming") or {}).get("firstReasoningDeltaMs")
                                               is not None for row in rows),
                          meteredInput=sum((row.get("usage") or {}).get("inputTokens") or 0 for row in rows),
                          unmetered=sum((row.get("usage") or {}).get("inputTokens") is None for row in rows),
                          peakReasoningChars=max(history) if None not in history else None,
                          disabledRequests=sum(c.get("enableThinking") is False and c.get("templateThinking") is False
                                               for c in contexts),
                          zeroReported=observations.count("ZERO_REPORTED"),
                          offUnknown=observations.count("UNKNOWN"),
                          offMismatches=observations.count("REASONING_OBSERVED"),
                          **totals)


def compare(paths, max_input=None, max_seconds=None):
    samples = {}
    group = None
    for path in paths:
        task = json.loads(path.read_bytes())
        identity, data = sample(task)
        if task["taskId"] in samples:
            raise ValueError("Repeated task " + task["taskId"])
        if group is not None and group != identity:
            raise ValueError("Objective, model, runtime, skills, engine, effort, delivery or output limit differs")
        group = identity
        samples[task["taskId"]] = data
    summary = {}
    for key in ("requests", "tools", "seconds", "wallSeconds", "inputTokens", "outputTokens", "reasoningTokens",
                "peakReasoningChars", "offMismatches"):
        values = {task: row[key] for task, row in samples.items()}
        if None in values.values():
            summary[key] = None
            continue
        worst = max(values, key=values.get)
        summary[key] = dict(mean=round(mean(values.values()), 2), worst=values[worst], task=worst)
    violations = {}
    for key, limit in (("inputTokens", max_input), ("wallSeconds", max_seconds)):
        if limit is not None and (summary[key] is None or summary[key]["worst"] > limit):
            violations[key] = dict(limit=limit, observed=summary[key])
    print(json.dumps(dict(group=group, samples=samples, summary=summary, violations=violations), indent=2))
    return not violations and all(data["status"] == "COMPLETED" and not data["offMismatches"] and
               (group["effort"] != "off" or data["zeroReported"] == data["disabledRequests"] == data["requests"]) and
               data["seconds"] is not None and data["inputTokens"] is not None and data["outputTokens"] is not None
               for data in samples.values())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("exports", type=Path, nargs="+")
    parser.add_argument("--max-input", type=int, help="Maximum total input tokens for any one run")
    parser.add_argument("--max-seconds", type=int, help="Maximum elapsed wall time for any one run")
    args = parser.parse_args()
    raise SystemExit(0 if compare(args.exports, args.max_input, args.max_seconds) else 1)
