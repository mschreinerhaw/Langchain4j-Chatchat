#!/usr/bin/env python3
"""Render a submitted report description from verified Native Runtime snapshots."""

import argparse
from base64 import b64encode
from hashlib import sha256
from html import escape
import importlib.util
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.error import URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

from jsonschema import Draft202012Validator


ROOT = Path(__file__).resolve().parents[1]
DESCRIPTOR_VERSION = "runtime-report-descriptor.v1"
EVIDENCE_KEYS = ("datasetReference", "inputStatus", "deliveryStatus", "rowCount", "verifiedEmpty",
                 "sha256", "filePath", "objectVersion", "reportCitation")


def skill_module(name, script):
    builtin_hash = sha256(f"builtin:{name}".encode()).hexdigest()[:12]
    staged = ROOT.parent / f"runtime-image-{builtin_hash}-{name}" / "scripts" / script
    source = ROOT.parent / name / "scripts" / script
    path = staged if staged.is_file() else source
    if not path.is_file():
        raise ValueError(f"Required Runtime Skill is unavailable: {name}")
    spec = importlib.util.spec_from_file_location(path.stem, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def data_helper():
    return skill_module("data-acquisition", "runtime_jsonl.py")


def to_json(value):
    return json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False).encode("utf-8") + b"\n"


def bind_report(workspace, description_bytes):
    helper = data_helper()
    description = helper.parse_object(description_bytes.decode("utf-8"))
    composed = description.get("schemaVersion") == DESCRIPTOR_VERSION
    schema_name = "report-descriptor.json" if composed else "report.json"
    schema = json.loads((ROOT / "schemas" / schema_name).read_text(encoding="utf-8"))
    error = next(Draft202012Validator(schema).iter_errors(description), None)
    if error:
        path = "/".join(str(part) for part in error.absolute_path)
        raise ValueError(f"Invalid report description at /{path}: {error.validator}")
    if composed:
        registry = skill_module("report-generation", "component_registry.py").builtins()
        return bind_descriptor(workspace, description, helper, registry)
    metrics = description.get("metrics", [])
    references = list(dict.fromkeys(
        [name for section in description["sections"] for name in section["evidence_references"]]
        + [metric["dataset_reference"] for metric in metrics]))
    fields = list(dict.fromkeys(metric["field"] for metric in metrics if "field" in metric))
    inventory = helper.summarize(workspace, references, fields)
    datasets = {entry["datasetReference"]: entry for entry in inventory["datasets"]}
    for reference in references:
        item = datasets[reference]
        if item["deliveryStatus"] == "FAILED":
            raise ValueError(f"Unavailable report evidence: {reference} ({item.get('error', 'FAILED')})")
    if inventory["deliveryStatus"] == "FAILED":
        raise ValueError("Runtime did not supply usable business data")
    limitations = description.get("limitations", [])
    if inventory["deliveryStatus"] == "PARTIAL_SUCCESS" and not limitations:
        raise ValueError("Partial Runtime data requires an explicit report limitation")

    computed = []
    for metric in metrics:
        item = datasets[metric["dataset_reference"]]
        if item["rowCount"] == 0 and not item["verifiedEmpty"]:
            raise ValueError(f"Zero is unverified for {item['datasetReference']}")
        measure = metric["measure"]
        if measure == "row_count":
            value = item["rowCount"]
        else:
            counts = item["fieldCounts"][metric["field"]]
            if measure == "null_count" and item["rowCount"] > 0 and counts.get("missing") == item["rowCount"]:
                raise ValueError(f"Cannot count nulls in an absent field: {metric['field']}")
            value = counts.get({"null_count": "null", "missing_count": "missing"}[measure], 0)
        computed.append({**metric, "value": value, "coverage": item["deliveryStatus"]})
    by_name = {metric["name"]: metric for metric in computed}
    if len(by_name) != len(computed):
        raise ValueError("Report metric names must be unique")
    chart_names = description.get("bar_chart", [])
    if any(name not in by_name for name in chart_names):
        raise ValueError("Bar chart refers to an unknown metric")
    if chart_names and len({by_name[name]["measure"] for name in chart_names}) != 1:
        raise ValueError("Bar chart metrics must use the same measure")

    return {**description, "schemaVersion": "runtime-deterministic-report.v1",
            "status": inventory["deliveryStatus"], "metrics": computed, "limitations": limitations,
            "taskId": inventory["taskId"], "runId": inventory["runId"],
            "inputSnapshotVersion": inventory["inputSnapshotVersion"],
            "evidence": [{key: item[key] for key in EVIDENCE_KEYS} for item in datasets.values()]}


def bind_descriptor(workspace, descriptor, helper, registry):
    components = [part for section in descriptor["sections"] for part in section["components"]]
    charts = [part for part in components if part["type"] == "chart"]
    groups = {}
    for chart in charts:
        categories, series = chart["categories"], chart["series"]
        if any(len(line["points"]) != len(categories) for line in series):
            raise ValueError("CHART_POINT_COUNT_MISMATCH")
        if len({line["label"] for line in series}) != len(series):
            raise ValueError("CHART_DUPLICATE_SERIES")
        if chart["kind"] == "donut" and len(series) != 1:
            raise ValueError("CHART_DONUT_REQUIRES_ONE_SERIES")
        if label := chart.get("link_group"):
            if chart["kind"] == "donut" or groups.setdefault(label, categories) != categories:
                raise ValueError("CHART_LINKED_CATEGORIES_MISMATCH")
    selectors = [selector for part in components for selector in registry[part["type"]].selectors(part)]
    references = list(dict.fromkeys(
        [ref for part in components for ref in part.get("evidence_references", ())]
        + [selector["data_ref"] for selector in selectors]
        + [part["data_ref"] for part in components if "data_ref" in part]))
    fields = list(dict.fromkeys(selector["field"] for selector in selectors if "field" in selector))
    inventory = helper.summarize(workspace, references, fields)
    datasets = {item["datasetReference"]: item for item in inventory["datasets"]}
    for item in datasets.values():
        if item["deliveryStatus"] == "FAILED":
            raise ValueError(f"Unavailable report evidence: {item['datasetReference']} ({item['error']})")
    if inventory["deliveryStatus"] == "FAILED":
        raise ValueError("Runtime did not supply usable business data")
    if inventory["deliveryStatus"] == "PARTIAL_SUCCESS" and not descriptor.get("limitations"):
        raise ValueError("Partial Runtime data requires an explicit report limitation")

    def metric(selector):
        source = datasets[selector["data_ref"]]
        measure = selector["measure"]
        if source["verifiedEmpty"]:
            return {**selector, "value": 0, "status": "VERIFIED_EMPTY"}
        if source["deliveryStatus"] != "SUCCESS":
            return {**selector, "value": None, "status": "UNKNOWN"}
        if measure == "row_count":
            return {**selector, "value": source["rowCount"], "status": "VERIFIED"}
        counts = source["fieldCounts"][selector["field"]]
        if measure == "null_count" and counts.get("missing") == source["rowCount"]:
            return {**selector, "value": None, "status": "MISSING"}
        count = counts.get("null" if measure == "null_count" else "missing", 0)
        return {**selector, "value": count, "status": "VERIFIED"}

    projection_entries = None

    def projection(reference, projection_kind):
        nonlocal projection_entries
        if projection_entries is None:
            _, _, supply = helper.input_inventory(workspace)
            projection_entries = {item["datasetReference"]: item for item in supply["datasets"]}
        entry = projection_entries[reference]
        item = datasets[reference]
        # The frozen supply Catalog must expressly permit this exact projection format.
        if entry.get("reportProjection") != projection_kind or item["deliveryStatus"] != "SUCCESS":
            return None
        if item["rowCount"] > 128 or entry["bytes"] > 65536:
            raise ValueError("REPORT_PROJECTION_LIMIT")
        raw = helper.input_file(workspace, item["filePath"]).read_bytes()
        if len(raw) != entry["bytes"] or sha256(raw).hexdigest() != item["sha256"]:
            raise ValueError("REPORT_PROJECTION_INTEGRITY_MISMATCH")
        return [helper.parse_object(line) for line in raw.splitlines()]

    def bind(component):
        return registry[component["type"]].bind(component, metric, projection)

    return {**descriptor, "schemaVersion": "runtime-bound-report.v1",
            "theme": descriptor.get("theme", "corporate-blue"),
            "layout": descriptor.get("layout", "stacked"),
            "sections": [{**section, "components": [bind(part) for part in section["components"]]}
                         for section in descriptor["sections"]],
            "limitations": descriptor.get("limitations", []), "status": inventory["deliveryStatus"],
            "taskId": inventory["taskId"], "runId": inventory["runId"],
            "inputSnapshotVersion": inventory["inputSnapshotVersion"],
            "evidence": [{key: item[key] for key in EVIDENCE_KEYS} for item in datasets.values()]}


def render_html(report):
    def text(value):
        return escape(str(value))

    numbers = {entry["datasetReference"]: index for index, entry in enumerate(report["evidence"], 1)}

    def link(reference):
        number = numbers[reference]
        return f'<a href="#source-{number}">[{number}]</a>'

    body = [f'<h1>{text(report["title"])}</h1>']
    if report["status"] == "PARTIAL_SUCCESS":
        body.append('<p class="notice">仅基于已交付数据，整体供给不完整。</p>')
    for section in report["sections"]:
        citations = " ".join(link(reference) for reference in section["evidence_references"])
        body.append(f'<section><h2>{text(section["title"])}</h2>'
                    f'<p>{text(section["content"])} {citations}</p></section>')
    if report["metrics"]:
        body.append('<section><h2>快照指标</h2><p>数值仅统计已交付记录。</p><table>'
                    '<thead><tr><th scope="col">指标</th><th scope="col">数量</th>'
                    '<th scope="col">证据</th></tr></thead><tbody>')
        for metric in report["metrics"]:
            body.append(f'<tr><th scope="row">{text(metric["name"])}</th>'
                        f'<td>{metric["value"]}</td><td>{link(metric["dataset_reference"])}</td></tr>')
        body.append('</tbody></table></section>')
    if report.get("bar_chart"):
        by_name = {metric["name"]: metric for metric in report["metrics"]}
        metrics = [by_name[name] for name in report["bar_chart"]]
        maximum = max(1, max(metric["value"] for metric in metrics))
        body.append('<section><h2>快照比较</h2>')
        for metric in metrics:
            label, value = text(metric["name"]), metric["value"]
            body.append(f'<p>{label} <strong>{value}</strong> {link(metric["dataset_reference"])}'
                        f'<meter min="0" max="{maximum}" value="{value}" aria-label="{label}"></meter></p>')
        body.append('</section>')
    if report["limitations"]:
        body.append('<section><h2>局限</h2><ul>')
        body.extend(f'<li>{text(item)}</li>' for item in report["limitations"])
        body.append('</ul></section>')
    body.append('<section><h2>数据证据</h2><ol>')
    for index, source in enumerate(report["evidence"], 1):
        reference = text(source["datasetReference"])
        citation = source["reportCitation"]
        body.append(f'<li id="source-{index}">{reference} · {text(source["inputStatus"])}'
                    f'<br><code>{source["sha256"]}</code>'
                    + (f'<br><code>{text(citation)}</code>' if citation else '') + '</li>')
    body.append('</ol></section>')
    css = (ROOT / "assets/report.css").read_text(encoding="utf-8")
    return ('<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1">'
            f'<title>{text(report["title"])}</title><style>{css}</style></head>'
            '<body><main>' + "".join(body) + '</main></body></html>\n').encode("utf-8")


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def print_with_hub(html, assets=None):
    base = os.environ.get("HUB_URL", "").rstrip("/")
    token = os.environ.get("HUB_TOKEN")
    url = urlsplit(base)
    if (url.scheme not in {"http", "https"} or not url.hostname or url.username
            or url.path or url.query or url.fragment or not token):
        raise ValueError("PDF output requires the trusted print service in HUB_URL and HUB_TOKEN")
    files = {"report.html": html, **(assets or {})}
    payload = {"entry": "report.html", "files": [
        {"path": name, "size": len(data), "sha256": sha256(data).hexdigest(),
         "content": b64encode(data).decode("ascii")}
        for name, data in files.items() if name.endswith((".html", ".js"))
    ]}
    request = Request(base + "/api/v1/report-pdf", data=to_json(payload),
                      headers={"Content-Type": "application/json", "Authorization": f"Bearer {token}"})
    try:
        with build_opener(ProxyHandler({}), NoRedirect).open(request, timeout=50) as response:
            if response.headers.get_content_type() != "application/pdf":
                raise ValueError("Print service returned a non-PDF response")
            return response.read(12 * 1024 * 1024 + 1)
    except URLError as error:
        raise ValueError("Trusted report print service is unavailable or rejected the report") from error


def build(workspace, description_file, output, *, pdf_renderer=None):
    workspace, output = workspace.resolve(), output.resolve()
    if workspace / "output" not in output.parents:
        raise ValueError("Use a new report directory below the task output folder")
    if output.exists():
        raise ValueError("Report output directory already exists. Choose a fresh directory below output/")
    description = description_file.read_bytes()
    report = bind_report(workspace, description)
    assets = {}
    if report["schemaVersion"] == "runtime-bound-report.v1":
        renderer = skill_module("report-designer", "reportkit.py")
        if any(part.get("ready") for section in report["sections"] for part in section["components"]):
            delivery = skill_module("report-designer", "prepare_report_assets.py")
            output_root = workspace / "output"
            output_root.mkdir(exist_ok=True)
            with TemporaryDirectory(dir=output_root) as temporary:
                resource_root = Path(temporary)
                delivery.prepare(resource_root, workspace)
                assets = {
                    "assets/echarts.min.js": (resource_root / "echarts.min.js").read_bytes(),
                    "assets/LICENSE.echarts.txt": (resource_root / "LICENSE.echarts").read_bytes(),
                    "assets/report-charts.js": (renderer.ASSETS / "report-charts.js").read_bytes(),
                }
        registry = skill_module("report-generation", "component_registry.py").builtins()
        html = renderer.render_bound_report(report, registry)
    else:
        html = render_html(report)
    files = {"report.html": html, "report.json": to_json(report), **assets}
    if pdf_renderer is not None:
        pdf = pdf_renderer(html, assets) if assets else pdf_renderer(html)
        if not (pdf.startswith(b"%PDF-") and pdf.rstrip().endswith(b"%%EOF") and len(pdf) <= 12 * 1024 * 1024):
            raise ValueError("Print service returned invalid or oversized PDF bytes")
        files["report.pdf"] = pdf
    receipt = {"schemaVersion": "runtime-report-build-receipt.v1",
               "inputSnapshotVersion": report["inputSnapshotVersion"],
               "descriptionSha256": sha256(description).hexdigest(),
               "entry": "report.html",
               "files": {name: sha256(content).hexdigest() for name, content in files.items()}}
    if report["schemaVersion"] == "runtime-bound-report.v1":
        used = {part["type"] for section in report["sections"] for part in section["components"]}
        receipt["componentVersions"] = {name: registry[name].component_version for name in sorted(used)}
        receipt["theme"] = {"id": report["theme"], "version": renderer.COMPOSABLE_THEME_VERSION}
    output.mkdir(parents=True)
    for name, content in files.items():
        destination = output / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(content)
    (output / "build_receipt.json").write_bytes(to_json(receipt))
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path, default=Path("."))
    parser.add_argument("--description", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--pdf", action="store_true", help="Also render the same HTML with the trusted Hub print service")
    args = parser.parse_args()
    try:
        print(to_json(build(args.workspace, args.description, args.output,
                           pdf_renderer=print_with_hub if args.pdf else None)).decode("utf-8"), end="")
    except (OSError, ValueError, RecursionError) as error:
        parser.exit(2, f"{error}\n")


if __name__ == "__main__":
    main()
