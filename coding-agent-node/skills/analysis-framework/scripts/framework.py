"""Execute the task-owned business extension using the image's analysis lifecycle."""

import argparse
import hashlib
import importlib.util
import json
import os
import sys
import traceback
from pathlib import Path
from tempfile import NamedTemporaryFile, TemporaryDirectory
from time import monotonic

from analysis_sdk import AnalysisContext
from kedro.io import AbstractDataset, DataCatalog, MemoryDataset
from kedro.pipeline import node, pipeline
from kedro.runner import SequentialRunner


SKILL = Path(__file__).resolve().parents[1]
PROJECT = Path("work/analysis")
BUSINESS = "business/metrics.py"
LEGACY_BUSINESS = "business/analysis.py"
EXAMPLE = "examples/analysis.py"

sys.path.insert(0, str(Path(__file__).resolve().parent))
from dataset_catalog import describe_dataset
from metric_evidence import MetricContractError, evidence_rows, metric_table
from quarto_report import place_charts, render_quarto


class AuthorizedSnapshot(AbstractDataset):
    def __init__(self, context, reference, loaded):
        self.context = context
        self.reference = reference
        self.loaded = loaded

    def _load(self):
        frame = self.context.load_dataset(self.reference)
        self.loaded.append(self.reference)
        return frame

    def _save(self, data):
        raise ValueError("Authorized snapshots are read-only")

    def _describe(self):
        return {"reference": self.reference}


def task_path(workspace, relative):
    path = workspace / relative
    if path.resolve() != path:
        raise ValueError("FRAMEWORK_PATH_NOT_ADMITTED")
    return path


def check(workspace):
    import ibis
    import shutil

    context = AnalysisContext.from_task(workspace)
    engine = ibis.duckdb.connect(threads=2, enable_external_access=False)
    try:
        if engine.execute(ibis.literal(1)) != 1:
            raise ValueError("FRAMEWORK_DUCKDB_CHECK_FAILED")
    finally:
        engine.disconnect()
    catalog = DataCatalog({"sample": MemoryDataset(1)})
    SequentialRunner().run(pipeline([node(lambda n: n, "sample", "checked", name="framework_smoke")]), catalog)
    if catalog.load("checked") != 1 or not shutil.which("quarto"):
        raise ValueError("FRAMEWORK_CHECK_FAILED")
    return {"snapshot": context.snapshot_id, "catalogDatasets": len(context.list_datasets())}


def analyze(workspace, *, require_business=False, example=None):
    context = AnalysisContext.from_task(workspace)
    project = task_path(workspace, PROJECT)
    source = task_path(project, LEGACY_BUSINESS)
    if not source.is_file():
        source = task_path(project, BUSINESS)
    if example:
        source = task_path(project, f"examples/{example}.py")
    elif not source.is_file():
        if require_business:
            raise ValueError("Implement analyze(datasets) in business/metrics.py")
        source = task_path(project, EXAMPLE)

    sys.path.insert(0, str(source.parent))
    try:
        spec = importlib.util.spec_from_file_location("task_business_analysis", source)
        extension = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(extension)
        started = monotonic()
        available = {entry.id: describe_dataset(context, entry) for entry in context.list_datasets()}
        authorized = frozenset(available)
        select = getattr(extension, "select_datasets", None)
        selected = tuple(dict.fromkeys(select(available) if select else available))
        if not selected or any(ref not in authorized for ref in selected):
            raise ValueError("AUTHORIZED_DATASET_SELECTION_REQUIRED")
        loaded = []
        names = [f"authorized_snapshot_{index}" for index in range(len(selected))]
        catalog = DataCatalog({name: AuthorizedSnapshot(context, ref, loaded) for name, ref in zip(names, selected)}
                              | {"business_result": MemoryDataset(copy_mode="assign")})

        def business_node(*frames):
            return extension.analyze(dict(zip(selected, frames)))

        SequentialRunner().run(pipeline([node(business_node, names, "business_result", name="business_analysis")]), catalog)
        result = catalog.load("business_result")
    finally:
        sys.path.pop(0)
    if not isinstance(result, dict):
        raise ValueError("BUSINESS_RESULT_REQUIRED")
    report_markdown = result.get("reportMarkdown", "")
    if not isinstance(report_markdown, str):
        raise ValueError("INVALID_BUSINESS_REPORT_MARKDOWN")
    if result.get("analysisStatus", "COMPLETE") not in ("COMPLETE", "PARTIAL", "INPUT_REQUIRED"):
        raise ValueError("INVALID_BUSINESS_ANALYSIS_STATUS")
    limits = result.get("limitations", [])
    charts = result.get("charts", [])
    if not isinstance(limits, list) or any(not isinstance(limit, str) for limit in limits):
        raise ValueError("INVALID_BUSINESS_LIMITATIONS")
    if not isinstance(charts, list) or len(charts) > 12 or any(not isinstance(chart, dict) for chart in charts):
        raise ValueError("INVALID_BUSINESS_CHARTS")
    evidence = [{**context.evidence(ref), **{key: available[ref].get(key) for key in
                 ("queryStartedAt", "queryFinishedAt", "snapshotPersistedAt")}} for ref in loaded]
    metrics = evidence_rows(result.get("metrics", []), loaded, available)
    return {
        "result": {
            "reportMarkdown": report_markdown + metric_table(metrics),
            "analysisStatus": result.get("analysisStatus", "COMPLETE"),
            "limitations": limits,
            "evidenceReferences": loaded,
            "fieldProvenance": result.get("fieldProvenance", []),
        },
        "metrics": metrics,
        "findingsMarkdown": report_markdown,
        "hasReportContent": bool(report_markdown.strip()),
        "charts": charts,
        "evidence": evidence,
        "snapshot": context.snapshot_id,
        "analysisMs": round((monotonic() - started) * 1000),
        "runtime": {"catalog": "Kedro DataCatalog", "runner": "Kedro SequentialRunner",
                    "loadedDatasets": len(loaded), "businessSha256": hashlib.sha256(source.read_bytes()).hexdigest()},
    }


def report_content(workspace, bundle, *, require_content=False):
    extra = task_path(workspace, PROJECT / "reports/content.md")
    markdown = bundle.get("findingsMarkdown")
    if markdown is None:
        table = metric_table(bundle.get("metrics", []))
        markdown = bundle["result"]["reportMarkdown"].removesuffix(table) if table else bundle["result"]["reportMarkdown"]
    extra_content = extra.read_text(encoding="utf-8") if extra.is_file() else ""
    if require_content and not (bundle.get("hasReportContent", bool(markdown.strip())) or extra_content.strip()):
        raise ValueError("Complete the business report in reportMarkdown or reports/content.md before submitting")
    return "\n\n".join(text for text in (markdown, extra_content) if text.strip())


def render(bundle, findings, destination, output_format):
    metrics = bundle.get("metrics", [])
    source_labels = {item["datasetReference"]: f"E{index}" for index, item in enumerate(bundle["evidence"], 1)}
    appendix = "\n\n## 指标与证据"
    if metrics:
        appendix += "\n\n### 指标明细" + metric_table(metrics, source_labels)
    limits = bundle["result"]["limitations"]
    if limits:
        appendix += "\n\n### 分析限制\n\n" + "\n".join(f"- {limit}" for limit in limits)
    appendix += "\n\n### 数据来源\n\n"
    for item in bundle["evidence"]:
        start, end = item.get("queryStartedAt"), item.get("queryFinishedAt")
        timing = f"{start or '未知'} 至 {end or '未知'}" if start or end else "未知"
        persisted = item.get("snapshotPersistedAt") or "未知"
        reference = item["datasetReference"]
        appendix += (f"- **{source_labels[reference]}** {reference}\n"
                     f"  - 查询采样区间 {timing}\n"
                     f"  - 快照入库时间 {persisted}\n"
                     f"  - SHA-256 `{item['sha256']}`\n")
    return render_quarto(findings, bundle["charts"], destination, output_format, appendix=appendix)


def write_json(path, value):
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as output:
        name = output.name
        try:
            json.dump(value, output, ensure_ascii=False, allow_nan=False)
            output.write("\n")
        except (TypeError, ValueError):
            output.close()
            Path(name).unlink()
            raise
    Path(name).replace(path)


def business_digest(project):
    folder = task_path(project, "business")
    entries = []
    for path in sorted(folder.rglob("*.py")):
        path = task_path(project, path.relative_to(project))
        entries.append((path.relative_to(folder).as_posix(), hashlib.sha256(path.read_bytes()).hexdigest()))
    return hashlib.sha256(json.dumps(entries).encode()).hexdigest()


def prepared_bundle(workspace, digest):
    project = task_path(workspace, PROJECT)
    path = task_path(project, ".framework-prepared.json")
    if not digest or not path.is_file():
        return None
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != digest:
        return None
    bundle = json.loads(data)
    return bundle if bundle["businessDigest"] == business_digest(project) else None


def prepare(workspace, digest):
    if prepared_bundle(workspace, digest) is not None:
        return {"sha256": digest, "reused": True}
    project = task_path(workspace, PROJECT)
    before = business_digest(project)
    bundle = analyze(workspace, require_business=True)
    if business_digest(project) != before:
        raise ValueError("FRAMEWORK_BUSINESS_CHANGED_DURING_EXECUTION")
    bundle["businessDigest"] = before
    path = task_path(project, ".framework-prepared.json")
    write_json(path, bundle)
    return {"sha256": hashlib.sha256(path.read_bytes()).hexdigest(), "reused": False}


def finish(workspace, prepared=None):
    project = task_path(workspace, PROJECT)
    if prepared is None:
        prepared = prepare(workspace, None)["sha256"]
    bundle = prepared_bundle(workspace, prepared)
    if bundle is None:
        raise ValueError("FRAMEWORK_PREPARATION_CHANGED")
    findings = report_content(workspace, bundle, require_content=True)
    with TemporaryDirectory(prefix=".framework-", dir=project) as tmp:
        report, duration = render(bundle, findings, Path(tmp), "html")
        output = task_path(workspace, Path("output/report/report.html"))
        result = task_path(workspace, Path("output/result/result.json"))
        for entry in (output, result):
            entry.parent.mkdir(parents=True, exist_ok=True)
        write_json(result, {**bundle["result"], "reportMarkdown":
                           place_charts(findings, []) + metric_table(bundle.get("metrics", []))})
        os.replace(report, output)
    return {"status": "SUCCEEDED", "snapshot": bundle["snapshot"], "analysisMs": bundle["analysisMs"],
            "renderMs": duration, "execution": bundle["runtime"], "renderer": "Quarto",
            "charts": len(bundle["charts"]), "artifacts": [
                {"path": item.relative_to(workspace).as_posix(), "sha256": hashlib.sha256(item.read_bytes()).hexdigest()}
                for item in (result, output)
            ]}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("operation", choices=("check", "analyze", "render", "prepare", "finish"))
    parser.add_argument("--to", choices=("html", "typst"), default="html")
    parser.add_argument("--prepared")
    parser.add_argument("--example", choices=("analysis", "relationship", "time_series", "risk"))
    args = parser.parse_args()
    if args.example and args.operation != "analyze":
        parser.error("--example applies to analyze")
    workspace = Path.cwd().resolve()
    if args.operation == "check":
        receipt = check(workspace)
    elif args.operation == "analyze":
        project = task_path(workspace, PROJECT)
        bundle = analyze(workspace, example=args.example)
        write_json(task_path(project, "analysis-preview.json"), bundle)
        receipt = {"status": "SUCCEEDED", **bundle["runtime"], "analysisMs": bundle["analysisMs"],
                   "metricsCount": len(bundle["metrics"]), "chartsCount": len(bundle["charts"]),
                   "reportReady": bool(report_content(workspace, bundle)),
                   "metricValues": [{key: row[key] for key in ("value", "status")} for row in bundle["metrics"][:8]]}
    elif args.operation == "render":
        project = task_path(workspace, PROJECT)
        bundle = json.loads(task_path(project, "analysis-preview.json").read_text(encoding="utf-8"))
        with TemporaryDirectory(prefix=".framework-", dir=project) as tmp:
            report, duration = render(bundle, report_content(workspace, bundle), Path(tmp), args.to)
            os.replace(report, task_path(project, "preview." + report.suffix.removeprefix(".")))
        receipt = {"status": "SUCCEEDED", "renderer": "Quarto", "renderMs": duration}
    elif args.operation == "prepare":
        receipt = prepare(workspace, args.prepared)
    else:
        receipt = finish(workspace, args.prepared)
    print(json.dumps(receipt, ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    try:
        main()
    except MetricContractError as error:
        print(json.dumps({"status": "INVALID_METRICS", **error.diagnostic}))
        sys.exit(2)
    except Exception:
        traceback.print_exc()
        sys.exit(1)
