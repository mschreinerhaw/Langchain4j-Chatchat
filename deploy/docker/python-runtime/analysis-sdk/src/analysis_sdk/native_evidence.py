"""Worker-only adapter for the installed Evidence SDK."""

import argparse
from hashlib import sha256
import json
from pathlib import Path
import sys

from .context import AnalysisContext, _decode
from .catalog_discovery import search_catalog
from .errors import AnalysisError
from .evidence import Question, combine, inspect_evidence


def summarize(report, question=None):
    candidates = []
    for index, entry in enumerate(report["candidateSources"]):
        status = entry["evidenceStatus"]
        diagnostics = entry["diagnostics"]
        if "EVIDENCE_REFERENCE_NOT_BOUND" in diagnostics:
            reason = "REFERENCE_REJECTED"
        elif "SOURCE_NOT_VERIFIED" in diagnostics:
            reason = "SOURCE_NOT_VERIFIED"
        elif any(code.startswith("UNCHANGED_UNRESOLVED_EVIDENCE:") for code in diagnostics):
            reason = "UNCHANGED_UNRESOLVED_EVIDENCE"
        elif entry["sourceCompleteness"] in ("UNAVAILABLE", "INCOMPLETE"):
            reason = "SOURCE_" + entry["sourceCompleteness"]
        elif entry["nullState"] == "FIELD_NOT_IN_CATALOG":
            reason = "FIELD_NOT_IN_CATALOG"
        elif "SOURCE_COVERAGE_NOT_ESTABLISHED" in diagnostics:
            reason = "SOURCE_COVERAGE_NOT_ESTABLISHED"
        else:
            reason = {"MATCH": "CONSTRAINTS_COMPATIBLE", "MISMATCH": "CANDIDATE_CONFLICT",
                      "UNKNOWN": "DECLARATIONS_INSUFFICIENT"}[status]
        action = {"MATCH": "VERIFY_BUSINESS_COVERAGE", "MISMATCH": "SELECT_OTHER_SOURCE",
                  "UNKNOWN": "FIND_DECLARATION_OR_REPORT_INSUFFICIENCY"}[status]
        if reason == "UNCHANGED_UNRESOLVED_EVIDENCE":
            action = "CHANGE_SOURCE_OR_REPORT_INSUFFICIENCY"
        elif reason == "REFERENCE_REJECTED":
            action = "OMIT_UNRECOGNIZED_REFERENCE_AND_RECHECK"
        receipt = {"candidate": index + 1, "status": status, "evidenceId": entry["evidenceReference"],
                           "reasonCode": reason, "sourceCompleteness": entry["sourceCompleteness"],
                           "nullState": entry["nullState"],
                           "verifiedConstraints": [key for key, value in entry["checks"].items() if value == "MATCH"],
                           "unresolvedConstraints": {key: value for key, value in entry["checks"].items() if value != "MATCH"},
                           "nextAction": action}
        if entry["evidenceReference"] is not None and status != "MATCH":
            # Report which metadata is available without echoing source values or declarations.
            receipt["metadataAvailable"] = [
                key for key in ("physicalType", "declaredSemantic", "sampleTime")
                if entry.get(key)
            ]
        candidates.append(receipt)
    result = {"schemaVersion": "analysis.evidence-tool.v1", "status": combine([c["status"] for c in candidates]),
              "candidates": candidates}
    if question is not None and candidates and not any(c["status"] == "MATCH" for c in candidates):
        # A candidate's opaque field name need not overlap with the requested analytical meaning.
        scope = [part for part in (question.targetStatisticType, question.targetTimeScope) if part]
        query = " ".join(scope) or question.targetVersionKind
        result["alternateSearch"] = {"tool": "analysis__search_catalog", "query": query or "*"}
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest-sha256", required=True)
    parser.add_argument("--catalog", required=True)
    parser.add_argument("--search", action="store_true")
    args = parser.parse_args()
    try:
        raw = sys.stdin.buffer.read(131073)
        if len(raw) > 131072:
            return 2
        payload = _decode(raw)
        if not args.search:
            request = Question.model_validate(payload["request"])
            previous = Question.model_validate(payload["previous"]) if payload.get("previous") is not None else None
    except (KeyError, TypeError, ValueError):
        return 2
    try:
        transport = Path("input/manifest.json").read_bytes()
        if sha256(transport).hexdigest() != args.manifest_sha256:
            return 3
        context = AnalysisContext.from_manifest(args.catalog)
        if args.search:
            query = payload["request"]
            result = search_catalog(context, query["query"], query.get("offset", 0))
        else:
            result = summarize(inspect_evidence(context, request, previous), request)
    except (AnalysisError, OSError, ValueError, KeyError, TypeError):
        return 3
    print(json.dumps(result, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
