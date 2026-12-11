"""Check recorded evidence before releasing a Runtime OS analysis candidate."""

import argparse
import hashlib
import json
import re
from pathlib import Path


REGRESSIONS = (
    "native_loop", "cross_worker_follow_up", "workspace_restore",
    "historical_artifacts", "live_terminal", "terminal_replay", "python_reuse",
    "offline_html", "authorized_pdf", "asset_revocation", "cross_account",
    "duplicate_submission", "concurrent_follow_up", "worker_recovery",
    "turn_archives", "published_follow_up",
)
CONDITIONS = ("promptSha256", "snapshotsSha256", "graderSha256", "model", "effectiveBudget")
GROUPS = ("A", "B", "C", "D")
AVAILABILITY_CASES = tuple(f"T{number:02d}" for number in range(1, 26))
SIXTY_MINUTES_MS = 60 * 60 * 1000


def digest(value):
    return isinstance(value, str) and re.fullmatch("[0-9a-f]{64}", value) is not None


def verified_record(row, directory):
    path, expected = row.get("evidencePath"), row.get("evidenceSha256")
    if not isinstance(path, str) or not digest(expected):
        return False
    try:
        file = (directory / path).resolve(strict=True)
        if not file.is_relative_to(directory) or not file.is_file():
            return False
        with file.open("rb") as source:
            return hashlib.file_digest(source, "sha256").hexdigest() == expected
    except (OSError, ValueError):
        return False


def issues(report, directory):
    conditions = report.get("conditions", {})
    for key in CONDITIONS[:3]:
        if not digest(conditions.get(key)):
            yield f"Missing verified {key}"
    if not conditions.get("model") or not conditions.get("effectiveBudget"):
        yield "Model identity and effective budgets must be recorded"
    checks = report.get("regressions", {})
    for name in REGRESSIONS:
        check = checks.get(name, {})
        if check.get("passed") is not True or not verified_record(check, directory):
            yield f"Missing passing regression evidence for {name}"

    runs = report.get("runs", [])
    identities = set()
    for group in GROUPS:
        group_runs = [run for run in runs if run.get("group") == group]
        if len(group_runs) < 3:
            yield f"Group {group} has {len(group_runs)} independent runs, expected at least 3"
        for run in group_runs:
            label = f"Group {group} {run.get('runId', '(unknown)')}"
            identity = run.get("runId")
            if not identity or identity in identities:
                yield f"{label} has no unique run ID"
            identities.add(identity)
            if any(run.get(key) != conditions.get(key) for key in CONDITIONS):
                yield f"{label} does not match the frozen conditions"
            if not verified_record(run, directory) or not run.get("version") or run.get("status") not in (
                "COMPLETED", "FAILED", "CANCELLED", "TIMED_OUT",
            ):
                yield f"{label} lacks a version, terminal status or evidence digest"
            measurements = ("modelRequests", "durationMs", "inputTokens", "outputTokens", "totalTokens")
            if any(type(run.get(key)) is not int or run[key] < 0 for key in measurements):
                yield f"{label} lacks actual provider and duration measurements"
            if type(run.get("independentGradePassed")) is not bool:
                yield f"{label} lacks an independent grading result"
        if group in ("C", "D") and not any(
            run.get("nativeCompleted") is True
            and run.get("reportDelivered") is True
            and run.get("independentGradePassed") is True
            for run in group_runs
        ):
            yield f"Group {group} has no independently accepted native report delivery"


def availability_issues(report, directory, candidate):
    if report.get("candidateRevision") != candidate:
        yield "Availability evidence does not identify the candidate being released"
    cases = report.get("cases")
    cases = cases if isinstance(cases, dict) else {}
    for name in AVAILABILITY_CASES:
        row = cases.get(name)
        if not isinstance(row, dict) or row.get("passed") is not True or not verified_record(row, directory):
            yield f"Missing passing availability evidence for {name}"

    run = report.get("realOpenCodeTimeout")
    if not isinstance(run, dict) or not verified_record(run, directory):
        yield "Missing verified real OpenCode timeout evidence"
        return
    if run.get("environment") != "isolated" or run.get("engine") != "OPENCODE" or not run.get("taskId"):
        yield "Long timeout must be a real OpenCode task in the isolated candidate environment"
    if (run.get("analysisBudgetMs") != SIXTY_MINUTES_MS
            or type(run.get("analysisElapsedMs")) is not int
            or run["analysisElapsedMs"] < SIXTY_MINUTES_MS):
        yield "Long timeout must exercise the full 60-minute analysis limit"
    if run.get("originalReason") not in ("ANALYSIS_TIMEOUT", "DEADLINE_EXCEEDED"):
        yield "Long timeout must retain the original technical reason"
    if any(run.get(key) is not True for key in (
        "nativeStopConfirmed", "legalArtifactsPreserved", "markdownDelivered", "conversationReloadVerified",
    )):
        yield "Long timeout lacks stop, artifact preservation, Markdown, or conversation evidence"
    if any(type(run.get(key)) is not int or run[key] != expected for key, expected in (
        ("originalModelRequestsAfterStop", 0), ("mcpReplays", 0), ("replacementWorkerStarts", 0),
        ("finalAnswerCount", 1),
    )):
        yield "Long timeout must have one final answer and zero model requests after stop, MCP replays, or replacement Workers"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("evidence", type=Path)
    parser.add_argument("--availability", metavar="CANDIDATE_REVISION",
                        help="Verify the P0 availability evidence for this exact candidate revision")
    args = parser.parse_args()
    report = json.loads(args.evidence.read_text(encoding="utf-8-sig"))
    directory = args.evidence.resolve().parent
    missing = list(availability_issues(report, directory, args.availability)
                   if args.availability else issues(report, directory))
    print(json.dumps({"passed": not missing, "issues": missing}, indent=2))
    return bool(missing)


if __name__ == "__main__":
    raise SystemExit(main())
