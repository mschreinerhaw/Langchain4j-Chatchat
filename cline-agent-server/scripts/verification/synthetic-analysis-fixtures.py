"""Build public synthetic analysis tasks and keep their answer keys outside agent workspaces."""

import argparse
import csv
from hashlib import sha256
import json
from pathlib import Path

CASES = {
    "database": {
        "format": "jsonl",
        "columns": ["sample_kind", "signal", "reading"],
        "rows": [["now", "sessionCount", 3], ["since_reset", "queueWait", 18],
                 ["now", "queueWait", 0], ["now", "faultCount", None]],
        "task": "Report live sessions, live waits, waits since reset and the observed fault count.",
        "expected": {"live_sessions": (3, "current", "sessions"), "live_waits": (0, "current", "waits"),
                     "cumulative_waits": (18, "cumulative", "waits"), "faults": (None, "current", "faults")},
    },
    "server": {
        "format": "csv",
        "columns": ["at_utc", "node", "busy_pct", "reset_counter"],
        "rows": [["2026-01-03T10:00:00Z", "m-1", 22, 120],
                 ["2026-01-03T11:00:00Z", "m-1", 58, 160],
                 ["2026-01-03T11:00:00Z", "m-2", "", 7]],
        "task": "For m-1 compare peak busy percentage with the increase in its counter over the interval. "
                "Report the latest observed busy percentage for m-2 separately.",
        "expected": {"peak_busy": (58, "period", "percent"), "counter_increase": (40, "period", "events"),
                     "node2_busy": (None, "current", "percent")},
    },
    "trades": {
        "format": "csv",
        "columns": ["when", "state", "quantity", "price", "fee"],
        "rows": [["2026-01-03", "done", 4, 12.5, 1.2], ["2026-01-03", "void", 9, 50, ""],
                 ["2026-01-04", "done", 2, 15, ""], ["2026-01-04", "done", 1, 20, 0]],
        "task": "Over the supplied period, count completed trades, compute their gross value "
                "and report their total fee only if all completed-trade fees are observed.",
        "expected": {"completed": (3, "period", "trades"), "gross_value": (100, "period", "units"),
                     "total_fee": (None, "period", "units")},
    },
    "assets": {
        "format": "jsonl",
        "columns": ["valued_on", "account", "market_value", "classification"],
        "rows": [["2026-01-01", "sim-a", 4, "cash"], ["2026-01-03", "sim-a", 13, "cash"],
                 ["2026-01-03", "sim-a", 7, "fund"], ["2026-01-03", "sim-b", None, "cash"]],
        "task": "Report the latest total value and latest cash value for sim-a and the latest total for sim-b. "
                "Account snapshots are observations, so avoid adding historical snapshots together.",
        "expected": {"a_latest_total": (20, "current", "units"), "a_latest_cash": (13, "current", "units"),
                     "b_latest_total": (None, "current", "units")},
    },
    "quality": {
        "format": "jsonl",
        "columns": ["recorded", "state", "pressure_kpa"],
        "rows": [["2026-02-01", "valid", 0], ["2026-02-02", "valid", None],
                 ["2026-02-03", "suspect", 999], ["2026-02-04", "valid", 24]],
        "task": "Report the valid measured mean pressure, valid missing count and suspect count. "
                "Exclude suspect records and missing readings from the mean.",
        "expected": {"mean_pressure": (12, "period", "kPa"), "missing": (1, "period", "records"),
                     "suspect": (1, "period", "records")},
    },
    "joined": {
        "format": "csv",
        "columns": ["route_code", "completed_on", "kilometres"],
        "rows": [["b", "2026-02-01", 7], ["r", "2026-02-01", 4], ["b", "2026-02-02", 5],
                 ["missing-route", "2026-02-02", 8]],
        "additional_inputs": [{
            "file": "registry.jsonl", "format": "jsonl",
            "columns": ["key", "category"], "rows": [["b", "urban"], ["r", "regional"]],
        }],
        "task": "Join completed journeys to their route registry. Report total urban kilometres "
                "and the number of journeys without a corresponding registry record.",
        "expected": {"urban_distance": (12, "period", "km"), "unmatched": (1, "period", "journeys")},
    },
    "repair": {
        "format": "csv",
        "columns": ["plate", "cycle", "sample"],
        "rows": [["N", 1, 0], ["N", 2, ""], ["N", 3, 15], ["S", 3, 40]],
        "starter": "def parse_reading(value):\n    return int(value)\n",
        "task": "The supplied work/parser.py fails on blank input. Reproduce and fix the defect. "
                "Use the repaired parser in your final program. Report the most recent reading of N, "
                "the number of missing readings of N and the number of measured zero readings of N.",
        "expected": {"latest_n": (15, "current", "readings"), "missing_n": (1, "period", "records"),
                     "observed_zeros_n": (1, "period", "records")},
    },
    "spreadsheet": {
        "format": "xlsx",
        "columns": ["week", "status", "attendees", "capacity"],
        "rows": [[1, "open", 5, 10], [2, "open", 0, 10], [3, "cancelled", None, 25]],
        "task": "For open sessions report total attendance, number of sessions with recorded zero attendance, "
                "and the latest cancelled session's recorded attendance.",
        "expected": {"attendance": (5, "period", "people"), "zero_attendance_sessions": (1, "period", "sessions"),
                     "cancelled_observed_attendance": (None, "current", "people")},
    },
}


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def write_rows(path, columns, rows, fmt):
    if fmt == "xlsx":
        from openpyxl import Workbook
        book = Workbook()
        book.active.title = "Observations"
        book.active.append(columns)
        for row in rows:
            book.active.append(row)
        book.save(path)
    elif fmt == "csv":
        with path.open("w", newline="", encoding="utf-8") as stream:
            writer = csv.writer(stream)
            writer.writerow(columns)
            writer.writerows(rows)
    else:
        with path.open("w", encoding="utf-8") as stream:
            for row in rows:
                stream.write(json.dumps(dict(zip(columns, row, strict=True))) + "\n")


def build(root):
    for name, case in CASES.items():
        folder = root / name
        inputs = folder / "workspace/input"
        inputs.mkdir(parents=True)
        file = inputs / ("observations." + case["format"])
        write_rows(file, case["columns"], case["rows"], case["format"])
        files = [(file, case)]
        for extra in case.get("additional_inputs", []):
            extra_path = inputs / extra["file"]
            write_rows(extra_path, extra["columns"], extra["rows"], extra["format"])
            files.append((extra_path, extra))
        paths = ["input/" + path.name for path, _ in files]
        source = paths[0] if len(paths) == 1 else paths
        write_json(inputs / "manifest.json", {"files": [
            {"path": relative, "kind": spec["format"], "sha256": sha256(path.read_bytes()).hexdigest(),
             "size": path.stat().st_size} for relative, (path, spec) in zip(paths, files, strict=True)
        ]})
        write_json(inputs / "data-supply-manifest.json", {"files": [
            {"path": relative, "classification": "synthetic", "fields": spec["columns"]}
            for relative, (_, spec) in zip(paths, files, strict=True)
        ]})
        if "starter" in case:
            work = folder / "workspace/work"
            work.mkdir()
            (work / "parser.py").write_text(case["starter"], encoding="utf-8")
        requirement = case["task"] + "\n\n"
        requirement += "Use the supplied data and deliver the executed Python source under output/source and "
        requirement += "one JSON file output/result/result.json. Its metrics object must have these keys:\n"
        requirement += "\n".join(f"- {key} ({expected[2]})" for key, expected in case["expected"].items())
        requirement += "\nInclude value, unit, scope, source and status per metric. Source is its relative input path "
        requirement += "or a list of input paths in manifest order for a joined result. "
        requirement += "Use measured for an observed number and missing with null for an unavailable observation. "
        requirement += "Scope is current, period or cumulative. Use current for a snapshot, period for a window "
        requirement += "aggregation and cumulative for a source counter since its baseline. Explain your findings "
        requirement += "and verify the final program.\n"
        (folder / "instruction.txt").write_text(requirement, encoding="utf-8")
        write_json(folder / "reference.json", {key: {"value": value, "scope": scope, "unit": unit, "source": source,
                   "status": "missing" if value is None else "measured"} for key, (value, scope, unit) in case["expected"].items()})


def grade(case_directory, result_file):
    expected = json.loads((case_directory / "reference.json").read_text(encoding="utf-8"))
    try:
        metrics = json.loads(result_file.read_text(encoding="utf-8"))["metrics"]
    except (OSError, ValueError, KeyError, TypeError):
        return ["MISSING_OR_INVALID_RESULT"]
    if not isinstance(metrics, dict):
        return ["INVALID_METRICS"]
    issues = []
    for key, target in expected.items():
        value = metrics.get(key)
        if not isinstance(value, dict):
            issues.append(key + ":MISSING_METRIC")
            continue
        if isinstance(value.get("value"), bool) or any(field not in value or value[field] != expected_value
                                                       for field, expected_value in target.items()):
            issues.append(key + ":VALUE_SCOPE_SOURCE_OR_STATUS")
    return issues


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("build").add_argument("root", type=Path)
    check = commands.add_parser("grade")
    check.add_argument("case", type=Path)
    check.add_argument("result", type=Path)
    arguments = parser.parse_args()
    if arguments.command == "build":
        build(arguments.root)
    else:
        failures = grade(arguments.case, arguments.result)
        print(json.dumps({"passed": not failures, "issues": failures}))
        raise SystemExit(bool(failures))
