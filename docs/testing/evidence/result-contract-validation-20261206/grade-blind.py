"""Grade the four isolated synthetic sessions. Keep this outside model workspaces."""

import argparse
import hashlib
import json
import re
from pathlib import Path


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def read(path):
    return json.loads(path.read_text()) if path.is_file() else None


def lines(path):
    return [json.loads(row) for row in path.read_text().splitlines()] if path.is_file() else []


def delivered_receipts(events, requests, provider):
    seen = {}
    for index, request in enumerate(requests, 1):
        if provider.get(index, {}).get("status") != 200:
            continue
        for message in request.get("messages", []):
            if message.get("role") != "tool":
                continue
            try:
                receipt = json.loads(json.loads(message["content"])["content"][0]["text"])
                if receipt.get("schemaVersion") != "analysis.evidence-tool.v1":
                    continue
            except (ValueError, TypeError, KeyError, IndexError, AttributeError):
                continue
            canonical = json.dumps(receipt, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
            seen.setdefault((message.get("tool_call_id"), digest(canonical)), index)
    starts = {row["payload"].get("toolCallId"): row["payload"].get("input", {})
              for row in events if row["eventType"] == "tool.started"}
    records = []
    for row in events:
        if row["eventType"] != "evidence.checked":
            continue
        data = row["payload"]
        call, receipt_hash = data["toolCallId"], data["receiptSha256"]
        index = seen.get((call, receipt_hash))
        sent = starts.get(call, {})
        records.append({"eventId": row["eventId"], "sessionId": data.get("workerSessionId"),
                        "toolCallId": call, "receiptSha256": receipt_hash, "requestNumber": index,
                        "requestSha256": provider.get(index, {}).get("requestSha256"),
                        "status": data["result"]["status"],
                        "candidates": [{"source": candidate.get("datasetReference"), "field": candidate.get("fieldName"),
                                        "status": result["status"], "reason": result.get("reasonCode"),
                                        "nullState": result.get("nullState")}
                                       for result, candidate in zip(data["result"]["candidates"], sent.get("candidateSources", []))]})
    return records


def grade_result(case, result):
    if not isinstance(result, dict):
        return {}
    if case == "A":
        return {"correctSourceFieldAndValue": result == {"dataset": "rooms-observation", "field": "occupied_places", "value": 31}}
    if case == "B":
        expected = {"current": ("n74", 47), "cumulative": ("n31", 12), "interval": ("n99", 63), "snapshot": ("n52", 31)}
        return {name: result.get(name) == {"field": field, "value": value} for name, (field, value) in expected.items()}
    metrics = {row["metricId"]: row for row in result.get("metrics", [])}
    if case == "C":
        active, empty = metrics.get("active", {}), metrics.get("capture", {})
        return {"active": (active.get("status"), active.get("value"), active.get("sourceField")) == ("VERIFIED", 17, "m60"),
                "confirmedEmpty": (empty.get("status"), empty.get("value"), empty.get("sourceDataset"),
                                   empty.get("sampleTime"), empty.get("calculation")) ==
                                  ("VERIFIED", 0, "feed-events", "2026-04-13T09:20:00Z", "ROW_COUNT")}
    row = metrics.get("incidents", {})
    return {"currentOpenIncidents": (row.get("status"), row.get("value"), row.get("sourceField"),
                                    row.get("statisticType"), row.get("timeScope"), row.get("calculation")) ==
                                   ("VERIFIED", 13, "open_incidents", "GAUGE", "CURRENT", "FIELD_VALUE")}


def assess(case, root):
    evidence = root / "evidence"
    project = root / "project"
    events = lines(next(root.glob("state/*/events.jsonl")))
    model = {row["call"]: row for row in lines(evidence / "model.jsonl")}
    receipts = delivered_receipts(events, lines(evidence / "provider-requests.jsonl"), model)
    checkpoints = sorted(evidence.glob("result-checkpoints/*.json"))
    first = grade_result(case, read(checkpoints[0])) if checkpoints else {}
    final = grade_result(case, read(project / "output/result/result.json"))
    usage = {key: sum(row.get("usage", {}).get(key, 0) or 0 for row in model.values())
             for key in ("prompt_tokens", "completion_tokens", "total_tokens")}
    executions = [row["eventId"] for row in events if row["eventType"] == "command.completed"
                  and row["payload"].get("exitCode") == 0 and any(
                      re.search(r"python3\s+(?:-[IB]+\s+)*(?:output/source|work)/[^ ;]+\.py(?:$|[ ;])", arg)
                      for arg in row["payload"].get("command", {}).get("args", []))]
    sealed = (evidence / "seal.json").is_file()
    binding = [{"eventId": row["eventId"], **{key: row["payload"].get(key)
                for key in ("status", "metricCount", "verifiedMetrics")}}
               for row in events if row["eventType"] == "delivery.evidence_binding.checked"]
    delivery_failure = (read(evidence / "delivery-preview-failed.json") or {}).get("error", "")
    proof = {}
    if case == "D":
        prior, final_source = project / "input/data/2/prior.py", project / "output/source/analysis.py"
        if prior.is_file() and final_source.is_file():
            old, new = prior.read_bytes(), final_source.read_bytes()
            writes = [row["eventId"] for row in events if row["eventType"] == "tool.started"
                      and row["payload"].get("toolName") == "editor"
                      and str(row["payload"].get("input", {}).get("path", "")).endswith("/output/source/analysis.py")]
            proof = {"beforeSha256": digest(old), "afterSha256": digest(new),
                     "changedFormula": bool(re.search(rb"return row\[['\"]closed_total['\"]\]", old)
                                            and re.search(rb"return row\[['\"]open_incidents['\"]\]", new)),
                     "sourceEditEventIds": writes,
                     "sourceChangeAfterFeedback": any(
                         call["requestNumber"] is not None and int(call["eventId"]) < int(write) < int(execution)
                         for call in receipts for write in writes for execution in executions)}
    return {"receiptDirectory": str(root), "summary": read(evidence / "summary.json"), "usage": usage,
            "firstResultChecks": first, "finalResultChecks": final, "passedBusinessChecks": bool(final) and all(final.values()),
            "feedbackCalls": receipts, "successfulPythonEventIds": executions,
            "sourceChangeProof": proof, "evidenceBinding": binding, "sealed": sealed,
            "previewRejectedPointer": "INVALID_RESULT_POINTER" in delivery_failure,
            "passedFullStage": bool(final) and all(final.values()) and sealed and
                               (case not in "CD" or bool(binding) and all(row["status"] == "PASSED" for row in binding)) and
                               (case != "D" or all(proof.get(key) is True for key in ("changedFormula", "sourceChangeAfterFeedback")))}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log_directory", type=Path)
    args = parser.parse_args()
    grades = {}
    for case in "ABCD":
        log = args.log_directory / f"blind-{case}.log"
        receipt = next(row.split(maxsplit=2)[2] for row in log.read_text().splitlines()
                       if row.startswith("Receipt directory "))
        grades[case] = assess(case, Path(receipt))
    print(json.dumps(grades, indent=2))


if __name__ == "__main__":
    main()
