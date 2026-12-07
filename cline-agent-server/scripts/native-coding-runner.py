"""Submit and collect a Native Coding task using the authenticated application API."""

import argparse
from collections import Counter
import difflib
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import sys
import time
from urllib.error import HTTPError
from urllib.parse import quote, urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from uuid import uuid4


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def client(origin, token):
    parsed = urlsplit(origin)
    if (parsed.scheme not in {"https", "http"} or not parsed.hostname or
            parsed.username or parsed.password or parsed.path not in {"", "/"} or
            parsed.query or parsed.fragment):
        raise ValueError("Expected an HTTP(S) origin without credentials or a path")
    if not token or any(character.isspace() for character in token):
        raise ValueError("Expected an application bearer token in the token file")
    open_url = build_opener(ProxyHandler({}), NoRedirect()).open

    def request(route, data=None, stream=False):
        body = None if data is None else json.dumps(data).encode("utf-8")
        headers = {"Authorization": "Bearer " + token}
        if body is not None:
            headers["Content-Type"] = "application/json"
        response = open_url(Request(origin.rstrip("/") + route, body, headers), timeout=30)
        if stream:
            return response
        with response:
            envelope = json.load(response)
        if envelope.get("code") != 200:
            raise RuntimeError(f"Application rejected {route} (code {envelope.get('code')})")
        return envelope["data"]

    return request


def save(root, name, data):
    (root / name).write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def relative_path(value):
    parts = value.split("/")
    if any(not part or part in {".", ".."} or re.search(r'[:\\\x00-\x1f]', part)
           or part.endswith((" ", ".")) for part in parts):
        raise ValueError("Unsafe delivery path")
    return PurePosixPath(value)


def download(request, route, entry, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256()
    size = 0
    with request(route + "/delivery/" + quote(entry["assetId"], safe="") + "/content",
                 stream=True) as response:
        with destination.open("xb") as output:
            try:
                while chunk := response.read(65536):
                    size += len(chunk)
                    if size > entry["size"]:
                        raise ValueError("Artifact exceeds its registered size")
                    digest.update(chunk)
                    output.write(chunk)
                if size != entry["size"] or digest.hexdigest() != entry["sha256"]:
                    raise ValueError("Artifact differs from its registered size or SHA-256")
            except BaseException:
                output.close()
                destination.unlink()
                raise


def collect(request, route, root, receipt, baseline):
    registered = {file["id"]: file for file in receipt["artifacts"]}
    downloaded = []
    differences = []
    # Without a result schema, Runtime returns the sealed path/type/asset inventory.
    entries = [entry for row in receipt.get("results", []) for entry in row.get("artifacts", [])]
    for entry in entries:
        asset = registered[entry["assetId"]]
        if (entry["size"], entry["sha256"]) != (asset["size"], asset["sha256"]):
            raise ValueError("Delivery inventory disagrees with the registered asset")
        path = relative_path(entry["path"])
        saved = root / "artifacts" / path
        try:
            download(request, route, entry, saved)
        except HTTPError as error:
            downloaded.append({**entry, "status": "UNAVAILABLE", "httpStatus": error.code})
            continue
        downloaded.append({**entry, "status": "VERIFIED"})
        if baseline is None or entry["type"] not in {"SOURCE", "TEST"}:
            continue
        original = (baseline / path).resolve()
        if not original.is_relative_to(baseline):
            raise ValueError("Baseline path crosses the authorized reference directory")
        try:
            before = original.read_bytes().decode("utf-8").splitlines(keepends=True) if original.is_file() else []
            after = saved.read_bytes().decode("utf-8").splitlines(keepends=True)
        except UnicodeDecodeError:
            continue
        for line in difflib.unified_diff(before, after, fromfile=f"a/{path}", tofile=f"b/{path}"):
            differences.append(line if line.endswith("\n") else line + "\n\\ No newline at end of file\n")
    save(root, "downloads.json", downloaded)
    if baseline is not None:
        (root / "delivered-source.diff").write_bytes("".join(differences).encode("utf-8"))
    return bool(entries) and all(row["status"] == "VERIFIED" for row in downloaded)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--origin", required=True)
    parser.add_argument("--token-file", type=Path, required=True)
    parser.add_argument("--instruction", type=Path)
    parser.add_argument("--model")
    parser.add_argument("--task", metavar="RUN_ID/TASK_ID", help="Collect an existing task without submitting work")
    parser.add_argument("--agent-id", help="Existing agent whose explicitly authorized Skills are granted")
    parser.add_argument("--input-asset", action="append", default=[])
    parser.add_argument("--deliverable", action="append",
                        choices=("SOURCE", "TEST", "REPORT", "RESULT", "CHART", "AUXILIARY"))
    parser.add_argument("--max-duration-seconds", type=int, default=300, choices=range(1, 3601), metavar="1..3600")
    parser.add_argument("--request-id", default=None, help="Supply the same value to reconnect to an accepted request")
    parser.add_argument("--baseline", type=Path, help="Read-only local reference for diffs of returned text source files")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    baseline = args.baseline.resolve() if args.baseline else None
    if baseline is not None and not baseline.is_dir():
        parser.error("--baseline must be an existing directory")
    if len(args.input_asset) > 8:
        parser.error("The authenticated task API permits at most eight input assets")
    if args.task and not re.fullmatch(r"[A-Za-z0-9_-]{1,128}/[A-Za-z0-9_-]{1,96}", args.task):
        parser.error("--task must contain RUN_ID/TASK_ID")
    if not args.task and (not args.instruction or not args.model):
        parser.error("--instruction and --model are required to submit a new task")
    request = client(args.origin, args.token_file.read_text(encoding="utf-8").strip())
    root = args.output
    root.mkdir(parents=True, mode=0o700)
    started = time.monotonic()
    if args.task:
        run_id, task_id = args.task.split("/")
        accepted = {"runId": run_id, "taskId": task_id}
    else:
        submission = {"requestId": args.request_id or uuid4().hex, "fileIds": args.input_asset,
                      "instruction": args.instruction.read_text(encoding="utf-8"),
                      "modelName": args.model, "artifactTypes": args.deliverable or ["SOURCE"],
                      "maxDurationSeconds": args.max_duration_seconds}
        if args.agent_id:
            submission["agentId"] = args.agent_id
        save(root, "request.json", submission)
        accepted = request("/api/v1/coding/tasks", submission)
    save(root, "accepted.json", accepted)
    print(json.dumps({key: accepted[key] for key in ("taskId", "runId")}), flush=True)
    key = "/".join(quote(accepted[field], safe="") for field in ("runId", "taskId"))
    route = "/api/v1/coding/tasks/runs/" + key
    monitor = "/api/v1/coding-monitor/tasks/" + key
    while True:
        state = request(route)
        save(root, "outcome.json", state)
        if state["status"] not in {"CREATED", "RUNNING"}:
            break
        if time.monotonic() - started > args.max_duration_seconds + 60:
            raise TimeoutError("The client has not observed a terminal state. Check the saved task ID.")
        time.sleep(1)
    elapsed = round(time.monotonic() - started, 3)
    receipt = request(route + "/delivery")
    save(root, "delivery.json", receipt)
    verified = collect(request, route, root, receipt, baseline)
    detail = request(monitor)
    save(root, "monitor.json", detail)
    tool_calls = Counter()
    tool_failures = Counter()
    milestones = {}
    with (root / "events.jsonl").open("x", encoding="utf-8") as events:
        cursor = 0
        while True:
            page = request(f"{monitor}/events?afterSequence={cursor}&limit=128")
            for event in page["events"]:
                events.write(json.dumps(event, ensure_ascii=False) + "\n")
                event_type = event.get("type")
                native = event.get("nativeEventType")
                if native == "tool.started":
                    tool_calls[event["summary"]] += 1
                elif native == "tool.failed":
                    tool_failures[event["summary"]] += 1
                if native == "turn.completed" or event_type in {
                    "TASK_STARTED", "MODEL_REQUEST_STARTED", "FILE_CHANGED", "ARTIFACT_UPLOADED",
                } or native == "command.completed" and event.get("exitCode") == 0:
                    milestones.setdefault(native or event_type, event.get("occurredAt"))
            if not page["events"] or page["nextSequence"] <= cursor:
                break
            cursor = page["nextSequence"]
    save(root, "run.json", {"status": state["status"], "secondsToTerminal": None if args.task else elapsed,
                           "sessionId": detail.get("sessionId"), "milestones": milestones,
                           "toolCalls": dict(tool_calls), "toolFailures": dict(tool_failures),
                           "allRegisteredArtifactsDownloaded": verified})
    return 0 if state["status"] == "COMPLETED" and verified else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except HTTPError as error:
        sys.exit(f"Application HTTP {error.code}")
