#!/usr/bin/env python3
"""Check frozen tool references and produce a separate, explicitly corrected plan."""

import argparse
from collections import Counter
from difflib import get_close_matches
import json
from pathlib import Path


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate JSON key: {key}")
        result[key] = value
    return result


def reject_constant(value):
    raise ValueError(f"Invalid JSON constant: {value}")


def read_object(path):
    with path.open(encoding="utf-8") as source:
        value = json.load(source, object_pairs_hook=unique_object, parse_constant=reject_constant)
    if not isinstance(value, dict):
        raise ValueError(f"Expected a JSON object in {path}")
    return value


def read_array(value, field):
    if not isinstance(value, list):
        raise ValueError(f"{field} must be an array")
    return value


def tool_catalog(context):
    entries = read_array(context.get("authorizedTools"), "authorizedTools")
    authorized = [entry.get("name") if isinstance(entry, dict) else None for entry in entries]
    if any(not isinstance(name, str) or not name for name in authorized):
        raise ValueError("Every authorized tool must have a non-empty name")
    if len(set(authorized)) != len(authorized):
        raise ValueError("Frozen catalog contains duplicate tool names")
    catalog = {"authorizedTools": authorized}
    for field in ("mandatoryTools", "optionalTools"):
        names = read_array(context.get(field, []), field)
        if any(not isinstance(name, str) or name not in authorized for name in names):
            raise ValueError(f"{field} contains a name outside authorizedTools")
        catalog[field] = names
    return catalog


def references(plan):
    body, review = plan.get("plan"), plan.get("review")
    if not isinstance(body, dict) or not isinstance(review, dict):
        raise ValueError("Expected plan and review objects")
    groups = (
        ("plan.steps", body.get("steps")),
        ("review.optional_tool_decisions", review.get("optional_tool_decisions", [])),
    )
    for field, rows in groups:
        for index, row in enumerate(read_array(rows, field)):
            path = f"{field}[{index}].tool_name"
            if not isinstance(row, dict):
                raise ValueError(f"{field}[{index}] must be an object")
            name = row.get("tool_name")
            tool_required = field == "review.optional_tool_decisions" or row.get("action_type") == "mcp_tool"
            if name is None and not tool_required:
                continue
            if not isinstance(name, str):
                raise ValueError(f"{path} must be a string")
            if name or tool_required:
                yield path, row


def check(plan, catalog):
    names = catalog["authorizedTools"]
    known, optional = set(names), set(catalog["optionalTools"])
    issues, decisions, selected_steps, optional_rows = [], Counter(), set(), []
    for path, row in references(plan):
        name = row["tool_name"]
        if name not in known:
            issues.append({"path": path, "code": "UNKNOWN_TOOL", "name": name,
                           "suggestions": get_close_matches(name, names, n=3)})
        if path.startswith("review."):
            optional_rows.append((path, row))
        elif row.get("action_type") == "mcp_tool":
            selected_steps.add(name)
    for path, row in optional_rows:
        name = row["tool_name"]
        decisions[name] += 1
        if name in known and name not in optional:
            issues.append({"path": path, "code": "NOT_AN_OPTIONAL_TOOL", "name": name})
        decision = row.get("decision")
        if decision not in ("SELECT", "SKIP") or (decision == "SELECT") != (name in selected_steps):
            issues.append({"path": path, "code": "OPTIONAL_DECISION_STEP_MISMATCH", "name": name})
    for name, count in decisions.items():
        if count > 1:
            issues.append({"code": "DUPLICATE_OPTIONAL_DECISION", "name": name, "count": count})
    for name in catalog["optionalTools"]:
        if not decisions[name]:
            issues.append({"code": "MISSING_OPTIONAL_DECISION", "name": name})
    return issues


def replace_tools(plan, catalog, replacements):
    names = catalog["authorizedTools"]
    mapping = {}
    for expression in replacements:
        old, separator, new = expression.partition("=")
        if not separator or not old or old in names or new not in names or old in mapping:
            raise ValueError("Each --replace must map a distinct unknown name to an exact authorized name")
        mapping[old] = new
    seen, changes = set(), []
    for path, row in references(plan):
        old = row["tool_name"]
        if old in mapping:
            row["tool_name"] = mapping[old]
            seen.add(old)
            changes.append({"path": path, "from": old, "to": row["tool_name"]})
    if unused := mapping.keys() - seen:
        raise ValueError(f"Replacement names not present in the plan: {', '.join(sorted(unused))}")
    return changes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--context", required=True, type=Path, help="Original frozen planning-context.json")
    parser.add_argument("--plan", type=Path, help="Plan to check. Omit to print the compact frozen tool catalog.")
    parser.add_argument("--replace", action="append", default=[], metavar="OLD=AUTHORIZED")
    parser.add_argument("--output", type=Path, help="New JSON file for a checked correction. Existing files are refused.")
    args = parser.parse_args()
    if bool(args.replace) != bool(args.output) or (args.output and not args.plan):
        parser.error("A correction requires --plan, --replace and --output")
    try:
        catalog = tool_catalog(read_object(args.context))
        if args.plan is None:
            print(json.dumps(catalog, ensure_ascii=False, indent=2))
            return 0
        plan = read_object(args.plan)
        changes = replace_tools(plan, catalog, args.replace)
        issues = check(plan, catalog)
        if args.output and not issues:
            if args.output.name.casefold() == "delivery_manifest.json":
                raise ValueError("The delivery manifest is managed by Runtime")
            text = json.dumps(plan, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
            with args.output.open("x", encoding="utf-8") as output:
                output.write(text)
        print(json.dumps({"toolReferencesValid": not issues, "issues": issues, "changes": changes},
                         ensure_ascii=False, indent=2))
        return 1 if issues else 0
    except (OSError, ValueError, RecursionError) as error:
        parser.exit(2, f"{error}\n")


if __name__ == "__main__":
    raise SystemExit(main())
