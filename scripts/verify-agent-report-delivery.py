#!/usr/bin/env python3
"""Audit an existing formal Agent task and download its owner-scoped report artifacts."""
import argparse
import getpass
import hashlib
import json
import os
from pathlib import Path
from urllib.parse import quote, urlencode
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *_args, **_kwargs):
        return None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base_url")
    parser.add_argument("task_id")
    parser.add_argument("--username", default="admin")
    parser.add_argument("--expect-text", action="append", default=[],
                        help="Expected text from a synthetic fixture and its calculation")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    opener = build_opener(ProxyHandler({}), NoRedirect())
    token = ""

    def call(path, body=None, binary=False):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        request = Request(args.base_url.rstrip("/") + "/api/v1" + path,
                          None if body is None else json.dumps(body).encode(), headers)
        with opener.open(request, timeout=30) as response:
            if binary:
                return response.read(16 * 1024 * 1024 + 1)
            payload = json.load(response)
        if payload.get("code") != 200:
            raise RuntimeError(f"API rejected {path.split('?')[0]} with code {payload.get('code')}")
        return payload["data"]

    auth = call("/enterprise/auth/login", {
        "username": args.username,
        "password": os.environ.get("RUNTIME_VERIFY_PASSWORD") or getpass.getpass(),
    })
    token = auth["token"]
    tenant = call("/enterprise/auth/me")["tenantId"]
    task_path = "/agent/tasks/" + quote(args.task_id, safe="")
    task = call(task_path + "?" + urlencode({"tenantId": tenant}))
    run = quote(task["attemptId"], safe="")
    native = call(f"/agent/runtime/runs/{run}/coding/status").get("tasks", [])
    reports = []
    for item in native:
        native_task = quote(item["taskId"], safe="")
        root = f"/coding-monitor/tasks/{run}/{native_task}/artifacts"
        files = call(root).get("files", [])
        for report in files:
            if report.get("kind") != "ARTIFACT" or not report["fileName"].lower().endswith((".html", ".md")):
                continue
            size = report.get("size")
            content = call(root + "/" + quote(report["id"], safe="") + "/content", binary=True)
            digest = hashlib.sha256(content).hexdigest()
            document = content.decode("utf-8", errors="replace")
            reports.append({
                "name": report["fileName"], "nativeStatus": item["status"],
                "nativeValidation": item.get("validationStatus"), "bytes": len(content),
                "sha256": digest, "verified": size == len(content) and report.get("sha256") == digest
                and report.get("state") == "AVAILABLE" and 0 < len(content) <= 16 * 1024 * 1024,
                "matchesSyntheticExpectedContent": bool(args.expect_text)
                and all(expected in document for expected in args.expect_text),
            })
    business_verified = bool(args.expect_text) and any(
        report["matchesSyntheticExpectedContent"] and report["verified"] for report in reports) and all(
            expected in (task.get("answerSummary") or "") for expected in args.expect_text)
    status = task["status"]
    structurally_delivered = status in {"SUCCESS", "COMPLETED"} and bool(reports) and all(
        report["verified"] and report["nativeStatus"] == "COMPLETED" for report in reports)
    result = {
        "taskId": task["taskId"], "attemptId": task["attemptId"], "taskStatus": status,
        "nativeOutcomes": [{"status": item["status"], "validation": item.get("validationStatus"),
                            "consumed": item.get("consumed")} for item in native],
        "reports": reports, "structurallyDelivered": structurally_delivered,
        "syntheticExpectedContent": "PASS" if business_verified else "FAIL" if args.expect_text else "UNVERIFIED",
        "status": "PASS" if structurally_delivered and business_verified else
                  "INCOMPLETE" if structurally_delivered and not args.expect_text else "FAIL",
    }
    output = json.dumps(result, ensure_ascii=False, indent=2)
    if args.output:
        with args.output.open("x", encoding="utf-8") as file:
            file.write(output + "\n")
    print(output)
    return 0 if result["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
