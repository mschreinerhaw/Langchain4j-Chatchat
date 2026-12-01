"""Measure native Cline planning from a Gateway JSONL audit log."""

import argparse
from collections import Counter
from datetime import datetime
import json
from pathlib import Path


def timestamp(event):
    return datetime.fromisoformat(event["timestamp"].replace("Z", "+00:00"))


def scoped_events(lines, worker_id, session_id, tenant_id):
    seen = set()
    for line in lines:
        event = json.loads(line)
        if (event.get("workerId"), event.get("sessionId"), event.get("tenantId")) != (
            worker_id, session_id, tenant_id
        ):
            continue
        if event["eventId"] in seen:
            continue
        seen.add(event["eventId"])
        yield event


def summarize(events):
    if not events:
        raise ValueError("No audit events match this worker, session and tenant")
    events = sorted(events, key=timestamp)
    checkpoint = next((event for event in events if event["type"] == "native.plan.checkpointed"), None)
    boundary = checkpoint or next(
        (event for event in events if event["type"] in ("native.execution.started", "worker.stopped")), None
    )
    planning = [event for event in events if boundary is None or timestamp(event) <= timestamp(boundary)]
    submissions = {}
    for event in planning:
        if event["type"] == "native.plan.submitted":
            submissions.setdefault(event["nativeToolCallId"], event)
    submissions = list(submissions.values())
    first_accepted = None
    if checkpoint and submissions and any(item["sha256"] == checkpoint["sha256"] for item in submissions):
        # An identical resubmission before the checkpoint is ambiguous without a checkpoint Tool Call ID.
        if len(submissions) == 1 or submissions[0]["sha256"] != checkpoint["sha256"]:
            first_accepted = len(submissions) == 1
    elif boundary and boundary["type"] == "worker.stopped" and submissions:
        first_accepted = False

    requests = {
        event["requestId"]: event for event in planning
        if event["type"] == "model.request.started" and event.get("executionStage") == "PLANNING"
    }
    completions = {
        event["requestId"]: event for event in planning
        if event["type"] == "model.request.completed" and event["requestId"] in requests
    }
    dispatched = [event for event in completions.values() if event.get("providerDispatched") is True]
    unknown_dispatch = len(requests) - len(completions) + sum(
        type(event.get("providerDispatched")) is not bool for event in completions.values()
    )
    usage = {}
    for field in ("inputTokens", "outputTokens", "totalTokens"):
        values = [(event.get("usage") or {}).get(field) for event in dispatched]
        observed = [value for value in values if type(value) is int and value >= 0]
        usage[field] = {
            "sumObserved": sum(observed) if observed else None,
            "observedRequests": len(observed),
            "complete": bool(boundary and not unknown_dispatch and dispatched and len(observed) == len(dispatched)),
        }
    elapsed = None
    if checkpoint and requests:
        first_request = min(timestamp(event) for event in requests.values())
        elapsed = round((timestamp(checkpoint) - first_request).total_seconds() * 1000)
    return {
        "schemaVersion": "runtime_os.native.planning.benchmark.v1",
        "workerId": events[0]["workerId"],
        "sessionId": events[0]["sessionId"],
        "tenantId": events[0]["tenantId"],
        "observationBoundary": boundary["type"] if boundary else None,
        "planSubmissions": len(submissions),
        "firstSubmissionAccepted": first_accepted,
        "checkpoint": {key: checkpoint[key] for key in ("eventId", "timestamp", "sha256")} if checkpoint else None,
        "firstModelStartToCheckpointMs": elapsed,
        "modelRequestsStarted": len(requests),
        "providerDispatchesConfirmed": len(dispatched),
        "providerDispatchUnknown": unknown_dispatch,
        "providerHttpStatuses": dict(Counter(str(event.get("httpStatus")) for event in dispatched)),
        "providerModels": sorted({event["providerModel"] for event in dispatched if event.get("providerModel")}),
        "usage": usage,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--audit", type=Path, required=True)
    parser.add_argument("--worker-id", required=True)
    parser.add_argument("--session-id", required=True)
    parser.add_argument("--tenant-id", required=True)
    args = parser.parse_args()
    with args.audit.open(encoding="utf-8") as audit:
        events = list(scoped_events(audit, args.worker_id, args.session_id, args.tenant_id))
    print(json.dumps(summarize(events), indent=2))


if __name__ == "__main__":
    main()
