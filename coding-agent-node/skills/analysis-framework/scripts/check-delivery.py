"""Check task report and result files without changing them."""

import argparse
from base64 import b64encode
from decimal import Decimal, InvalidOperation
from hashlib import sha256
from html.parser import HTMLParser
import json
from pathlib import Path
import re
import runpy
import subprocess
from urllib.parse import unquote, urlsplit

import jsonschema


COMPANIONS = {".css", ".js", ".json", ".csv", ".txt", ".png", ".svg", ".jpg", ".jpeg", ".webp", ".gif", ".woff", ".woff2"}
RESOURCES = {"script": "src", "img": "src", "link": "href", "source": "src", "iframe": "src", "object": "data"}


class ReportMarkup(HTMLParser):
    def __init__(self):
        super().__init__()
        self.tags = set()
        self.references = []
        self.scripts = []
        self.pending = None
        self.result_fields = []
        self.result_field = None
        self.invalid_result_markup = False

    def handle_starttag(self, tag, attrs):
        self.tags.add(tag)
        fields = dict(attrs)
        if self.result_field is not None:
            self.invalid_result_markup = True
        elif tag == "data" and "data-result-pointer" in fields:
            self.result_field = (fields["data-result-pointer"], [])
        ref = fields.get(RESOURCES.get(tag))
        if ref:
            self.references.append((tag, ref))
        if tag == "script" and not ref and fields.get("type", "") in ("", "module", "text/javascript", "application/javascript"):
            self.pending = (fields.get("type") == "module", [])

    def handle_data(self, text):
        if self.result_field is not None:
            self.result_field[1].append(text)
        if self.pending is not None:
            self.pending[1].append(text)

    def handle_endtag(self, tag):
        if tag == "data" and self.result_field is not None:
            self.result_fields.append(self.result_field)
            self.result_field = None
        if tag == "script" and self.pending is not None:
            module, parts = self.pending
            self.scripts.append((module, "".join(parts)))
            self.pending = None


def check_javascript(source, module=False):
    command = ["node", "--input-type=" + ("module" if module else "commonjs"), "--check"]
    try:
        return subprocess.run(command, input=source, text=True, capture_output=True, timeout=10).returncode == 0
    except (OSError, subprocess.TimeoutExpired):
        return None


def validator():
    installed = Path("/opt/runtime-os/coding-node/service/src/node-validation.py")
    for path in [installed, *(parent / "cline-agent-server/src/node-validation.py" for parent in Path(__file__).resolve().parents)]:
        if path.is_file():
            return runpy.run_path(str(path))
    raise OSError("Bundled Runtime validator is unavailable")


def pointer_value(document, pointer):
    if not isinstance(pointer, str) or not pointer.startswith("/") or re.search(r"~(?![01])", pointer):
        raise ValueError("Invalid result pointer")
    for part in pointer[1:].split("/"):
        key = part.replace("~1", "/").replace("~0", "~")
        if isinstance(document, dict):
            document = document[key]
        elif isinstance(document, list) and re.fullmatch(r"0|[1-9][0-9]*", key):
            document = document[int(key)]
        else:
            raise ValueError("Result pointer does not identify a value")
    return document


def check_result_references(parsed, result, issue):
    if parsed.invalid_result_markup or parsed.result_field is not None:
        issue("RESULT_REFERENCE_MARKUP_INVALID", "Put only the visible value inside each data result element")
    if not parsed.result_fields:
        return
    if result is None:
        issue("RESULT_REFERENCE_UNAVAILABLE", "Provide a single valid structured result for report references")
        return
    for pointer, parts in parsed.result_fields:
        try:
            value = pointer_value(result, pointer)
        except (KeyError, IndexError, ValueError):
            issue("RESULT_REFERENCE_UNKNOWN", "Point each report value at an existing structured result field")
            continue
        if pointer.endswith("/value"):
            metric = pointer_value(result, pointer[:-len("/value")]) if pointer != "/value" else result
            if isinstance(metric, dict) and metric.get("status") == "missing" and value is not None:
                issue("RESULT_REFERENCE_STATUS_CONFLICT", "Use a null value for a result marked missing")
                value = None
        displayed = "".join(parts).strip()
        if value is None:
            if displayed != "—":
                issue("RESULT_REFERENCE_MISSING_AS_VALUE", "Display missing results as an em dash and explain their status separately")
        elif type(value) in {int, Decimal}:
            try:
                valid = (re.fullmatch(r"[+-]?[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?", displayed)
                         and Decimal(displayed) == value)
            except InvalidOperation:
                valid = False
            if not valid:
                issue("RESULT_REFERENCE_MISMATCH", "Render the linked number directly from the structured result")
        elif type(value) is str or type(value) is bool:
            expected = value if isinstance(value, str) else json.dumps(value)
            if displayed != expected:
                issue("RESULT_REFERENCE_MISMATCH", "Render the linked value directly from the structured result")
        else:
            issue("RESULT_REFERENCE_UNKNOWN", "Point each report value at a scalar structured result field")


def check_report(report, report_files, result, issue):
    try:
        parsed = ReportMarkup()
        parsed.feed(report.read_text(encoding="utf-8"))
        parsed.close()
    except (OSError, UnicodeError, ValueError):
        issue("REPORT_CONTENT_INVALID", "Write a valid UTF-8 HTML document")
        return
    if not {"html", "body"}.issubset(parsed.tags) or parsed.pending is not None:
        issue("REPORT_CONTENT_INVALID", "Include the HTML document body and close all script elements")
    check_result_references(parsed, result, issue)
    for tag, ref in parsed.references:
        try:
            url = urlsplit(ref)
        except ValueError:
            issue("REPORT_REFERENCE_INVALID", "Repair malformed attachment links")
            continue
        if url.scheme == "data" and tag in {"img", "source", "link"}:
            continue
        if url.scheme or url.netloc or url.path.startswith("/"):
            issue("REPORT_DEPENDENCY_EXTERNAL", "Embed required resources or deliver relative local attachments")
            continue
        if url.path and (report.parent / unquote(url.path)).resolve() not in report_files:
            issue("REPORT_ATTACHMENT_MISSING", "Include referenced local resources in the report directory")
    scripts = parsed.scripts[:]
    for path in report_files:
        if path.suffix.lower() == ".js":
            try:
                source = path.read_text(encoding="utf-8")
                scripts.append((bool(re.search(r"^\s*(?:import\s|export\s)", source, flags=re.M)), source))
            except (OSError, UnicodeError):
                issue("JAVASCRIPT_SYNTAX_INVALID", "Write packaged JavaScript as valid UTF-8")
    for module, script in scripts:
        valid = check_javascript(script, module)
        if valid is None:
            issue("JAVASCRIPT_CHECK_UNAVAILABLE", "Use the workspace Node executable to check script syntax")
        elif not valid:
            issue("JAVASCRIPT_SYNTAX_INVALID", "Correct invalid inline or packaged JavaScript")


def check(workspace, browser_receipt=None, report_format="html", require_result=True):
    issues = {}

    def issue(code, hint):
        issues.setdefault(code, hint)

    selection_file = workspace / "delivery_manifest.json"
    selection = None
    if selection_file.exists() or selection_file.is_symlink():
        try:
            if selection_file.is_symlink() or not selection_file.is_file() or selection_file.stat().st_size > 512 * 1024:
                raise ValueError("Invalid selection file")
            document = json.loads(selection_file.read_text(encoding="utf-8"))
            entries = document["artifacts"]
            if document["schemaVersion"] not in {"coding_node_delivery_selection.v1", "coding_node_delivery.v1"}:
                raise ValueError("Unexpected selection schema")
            if not isinstance(entries, list) or not 1 <= len(entries) <= 1000:
                raise ValueError("Invalid selection size")
            selection = set()
            for entry in entries:
                raw = entry["path"]
                if (not isinstance(raw, str) or not raw or "\\" in raw or ":" in raw
                        or any(part in {"", ".", ".."} for part in raw.split("/"))):
                    raise ValueError("Unsafe selection path")
                path = workspace / raw
                if path in selection:
                    raise ValueError("Duplicate selection")
                selection.add(path)
        except (OSError, ValueError, KeyError, TypeError, RecursionError):
            issue("DELIVERY_SELECTION_INVALID", "Declare distinct relative paths in a valid delivery manifest")
            selection = set()

    def inventory(directory):
        if directory.resolve() != directory or not directory.is_dir():
            return set()
        files = set()
        candidates = (directory.rglob("*") if selection is None else
                      sorted(path for path in selection if path.is_relative_to(directory)))
        for path in candidates:
            if path.is_symlink() or path.resolve() != path or (not path.is_file() and not path.is_dir()):
                issue("UNSAFE_ARTIFACT_PATH", "Use ordinary files inside the declared delivery directories")
            elif path.is_file():
                if not 0 < path.stat().st_size <= 12 * 1024 * 1024:
                    issue("ARTIFACT_SIZE_INVALID", "Use nonempty delivery files no larger than 12 MiB")
                else:
                    files.add(path)
        return files

    report_files = inventory(workspace / "output/report")
    result_files = inventory(workspace / "output/result")
    report_extension = ".md" if report_format == "markdown-png" else ".html"
    companions = COMPANIONS if report_format == "html" else {".png"}
    reports = sorted(path for path in report_files if path.suffix.lower() == report_extension)
    results = sorted(path for path in result_files if path.suffix.lower() == ".json")
    if len(reports) != 1:
        issue("REPORT_COUNT_INVALID", f"Put exactly one {report_extension} report in output/report/")
    if len(results) > 1 or require_result and not results:
        issue("RESULT_COUNT_INVALID", "Put exactly one structured JSON result in output/result/")
    if any(p.suffix.lower() not in companions for p in report_files.difference(reports)):
        issue("EXTRA_REPORT_FILES", "Move drafts and unsupported files outside the report directory")
    if result_files.difference(results):
        issue("EXTRA_RESULT_FILES", "Move auxiliary files outside the result directory")

    runtime = validator()
    files = sorted(report_files | result_files)
    artifacts = [{"path": p.relative_to(workspace).as_posix(),
                  "type": "REPORT" if p in reports else "RESULT" if p in results else "AUXILIARY"} for p in files]
    documents = {p.relative_to(workspace).as_posix(): b64encode(p.read_bytes()).decode() for p in reports + results}
    declarations = [p for p in (workspace / "input").rglob("*.json")
                    if p.name in {"result-schema.json", "data-supply-manifest.json"} and p.is_file() and not p.is_symlink()]
    inputs = {p.relative_to(workspace).as_posix(): b64encode(p.read_bytes()).decode() for p in declarations}
    try:
        structural = runtime["validate_analysis"]({"artifacts": artifacts, "documents": documents, "inputs": inputs})
        for error in structural:
            issue(error["code"], error["repairHint"])
        if not results:
            pass
        elif not declarations:
            issue("RESULT_SCHEMA_UNAVAILABLE", "Use the schema in the authorized task inventory")
        else:
            schema_file = next((p for p in declarations if p.name == "result-schema.json"), declarations[0])
            schema = json.loads(schema_file.read_text(encoding="utf-8"))
            if schema_file.name != "result-schema.json":
                schema = schema.get("resultSchema")
            if not isinstance(schema, dict):
                issue("RESULT_SCHEMA_UNAVAILABLE", "Use the schema in the authorized task inventory")
            else:
                for result in results:
                    value = runtime["decode"](documents[result.relative_to(workspace).as_posix()])
                    if not jsonschema.validators.validator_for(schema)(schema).is_valid(value):
                        issue("RESULT_SCHEMA_INVALID", "Match the structure, permitted values and required fields in the inventory schema")
    except (ValueError, RecursionError, UnicodeError):
        issue("INVALID_JSON", "Correct malformed or duplicate JSON fields")
    reference_result = None
    if len(results) == 1 and "INVALID_JSON" not in issues:
        try:
            reference_result = json.loads(results[0].read_text(encoding="utf-8"), parse_float=Decimal)
        except (OSError, ValueError, RecursionError):
            issue("INVALID_JSON", "Correct malformed or duplicate JSON fields")
    if report_extension == ".html":
        for report in reports:
            check_report(report, report_files, reference_result, issue)
    browser = "NOT_RUN"
    if browser_receipt is not None:
        receipt = json.loads(browser_receipt.read_text(encoding="utf-8"))
        if len(reports) != 1 or receipt.get("reportSha256") != sha256(reports[0].read_bytes()).hexdigest():
            issue("BROWSER_RECEIPT_MISMATCH", "Preview the current report file")
        elif not receipt.get("findings"):
            issue("BROWSER_CHECK_UNAVAILABLE", "Run the authorized browser preview")
        else:
            browser = "CHECKED"
            if receipt.get("pageErrors"):
                issue("BROWSER_RUNTIME_ERROR", "Correct JavaScript errors observed by the browser")
            if any(view.get("scrollWidth", 0) > view.get("viewport", 0) + 2 for view in receipt["findings"]):
                issue("REPORT_HORIZONTAL_OVERFLOW", "Constrain wide charts and tables within their panels")
    return {"status": "FAILED" if issues else "PASSED", "codes": list(issues), "diagnostics": list(issues.values()), "browser": browser}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--browser-receipt", type=Path, help="Existing authorized browser evidence for the current HTML hash")
    parser.add_argument("--report-format", choices=("markdown-png", "html-png", "html"), default="html")
    parser.add_argument("--report-only", action="store_true", help="The signed task does not require a structured result")
    args = parser.parse_args()
    receipt = check(Path.cwd().resolve(), args.browser_receipt, args.report_format, not args.report_only)
    print(json.dumps(receipt, ensure_ascii=False))
    raise SystemExit(0 if receipt["status"] == "PASSED" else 1)
