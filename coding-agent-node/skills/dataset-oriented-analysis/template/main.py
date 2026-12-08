import argparse
from dataclasses import asdict
from datetime import datetime, timezone
from hashlib import sha256
from importlib import import_module
import json
from pathlib import Path
from tempfile import NamedTemporaryFile

from aggregation.results import aggregate
from core.analysis_result import ModuleResult
from reporting.render import render, write_report


def load_callable(spec, package):
    module, member = spec.split(":")
    if not module.startswith(package + ".") or not all(s.isidentifier() for s in module.split(".")):
        raise ValueError(f"Expected a callable in {package}")
    return getattr(import_module(module), member)


def execute(source_id, operation):
    try:
        result = operation()
        if not isinstance(result, ModuleResult) or result.source_id != source_id:
            raise ValueError("Module returned a different source ID or result type")
        json.dumps(asdict(result), allow_nan=False)
        return result
    except Exception as error:
        return ModuleResult(source_id, status="FAILED", error=f"{type(error).__name__}: {error}")


def save_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False)
    with NamedTemporaryFile(dir=path.parent, delete=False) as handle:
        temporary = Path(handle.name)
    try:
        temporary.write_text(payload, encoding="utf-8")
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def saved_result(path, entry, spec):
    if not path.is_file():
        return None
    record = json.loads(path.read_text(encoding="utf-8"))
    if (record["snapshotSha256"], record["module"]) != (entry["sha256"], spec):
        return None
    result = ModuleResult(**record["result"])
    if result.source_id != entry["datasetReference"]:
        raise ValueError("Checkpoint dataset ID does not match Catalog")
    return result


def checkpoint_path(key):
    return Path("work/module-results") / (sha256(key.encode()).hexdigest() + ".json")


def collect_results(modules, catalog):
    return {key: saved_result(checkpoint_path(key), catalog[key], spec)
            or ModuleResult(key, status="PENDING", error="No matching saved result")
            for key, spec in modules.items()}


def publish_progress(modules, catalog, presentation):
    results = collect_results(modules, catalog)
    progress = aggregate(results.values())
    progress["analysisStatus"] = "IN_PROGRESS"
    save_json(Path("work/progress.json"), progress)
    if presentation == "html":
        Path("work/progress.html").write_text(render(progress), encoding="utf-8")


def main():
    parser = argparse.ArgumentParser()
    catalog_path = Path(__file__).with_name("catalog-path.txt")
    presentation_file = Path(__file__).with_name("presentation.txt")
    presentation = presentation_file.read_text(encoding="utf-8").strip() if presentation_file.is_file() else "html"
    default_catalog = catalog_path.read_text(encoding="utf-8").strip() if catalog_path.is_file() else "catalog.json"
    parser.add_argument("--catalog", type=Path, default=Path(default_catalog))
    parser.add_argument("--plan", type=Path, default=Path(__file__).with_name("analysis_plan.json"))
    operation = parser.add_mutually_exclusive_group()
    operation.add_argument("--only", help="Execute and persist one dataset independently")
    parser.add_argument("--refresh", action="store_true", help="Recompute the dataset selected with --only")
    operation.add_argument("--submit", action="store_true", help="Publish a single completed module using the fixed result contract")
    args = parser.parse_args()

    plan = json.loads(args.plan.read_text(encoding="utf-8-sig"))
    entries = json.loads(args.catalog.read_text(encoding="utf-8-sig"))["datasets"]
    catalog = {entry["datasetReference"]: entry for entry in entries}
    modules = {row["datasetId"]: row["module"] for row in plan["datasets"]}
    if len(catalog) != len(entries) or len(modules) != len(plan["datasets"]):
        parser.error("Duplicate dataset IDs in plan or Catalog")
    if not modules or (args.only and args.only not in modules):
        parser.error("Select a dataset module from the populated analysis plan")
    if args.refresh and not args.only:
        parser.error("--refresh requires --only")
    if missing := modules.keys() - catalog.keys():
        parser.error(f"Unknown Catalog dataset: {sorted(missing)[0]}")
    workspace = Path.cwd()
    if args.only:
        key = args.only
        spec = modules[key]
        entry = catalog[key]
        checkpoint = checkpoint_path(key)
        saved = saved_result(checkpoint, entry, spec)
        if args.refresh or saved is None or saved.status != "SUCCEEDED":
            result = execute(key, lambda: load_callable(spec, "datasets")(workspace, entry).run())
            save_json(checkpoint, {"snapshotSha256": entry["sha256"], "module": spec,
                                   "savedAt": datetime.now(timezone.utc).isoformat(), "result": asdict(result)})
            publish_progress(modules, catalog, presentation)
        else:
            result = saved
        print(json.dumps({"checkpoint": checkpoint.as_posix(), "result": asdict(result)},
                         ensure_ascii=False, indent=2, allow_nan=False))
        return int(result.status != "SUCCEEDED")
    results = collect_results(modules, catalog)
    if args.submit:
        if len(results) != 1 or plan["relations"]:
            parser.error("--submit expects one dataset without a relation module")
        source_id, result = next(iter(results.items()))
        if result.status != "SUCCEEDED":
            parser.error("Execute the single module successfully first")
        from core.submit_result import submit
        metrics = {}
        for metric in result.metrics:
            key = metric["metricId"]
            if key in metrics:
                parser.error("Duplicate metric ID")
            metrics[key] = {**metric, "scope": metric.get("scope", metric.get("timeScope"))}
        receipt = submit(metrics, catalog[source_id], findings=result.findings,
                         limitations=result.limitations, dimensions=result.dimensions)
        print(json.dumps(receipt, ensure_ascii=False))
        return 0
    for relation in plan["relations"]:
        key = relation["id"]
        if key in results:
            parser.error("Duplicate relation or dataset ID")
        dependencies = relation["dependsOn"]
        join_keys = relation["joinKeys"]
        if (not dependencies or len(set(dependencies)) < 2 or not join_keys
                or set(join_keys) != set(dependencies) or not all(join_keys.values())):
            parser.error("Relations require at least two dataset dependencies and a join key for each")
        if any(source not in modules or results[source].status != "SUCCEEDED" for source in dependencies):
            results[key] = ModuleResult(key, status="SKIPPED", error="Dependency unavailable")
            continue
        results[key] = execute(key, lambda: load_callable(relation["module"], "aggregation")(
            {source: results[source] for source in dependencies}, join_keys, key))
    document = aggregate(results.values())
    document["analysisStatus"] = "PARTIAL" if any(row.status != "SUCCEEDED" for row in results.values()) else "COMPLETED"
    if projection := plan.get("resultProjection"):
        document.update(load_callable(projection, "aggregation")(results))
    save_json(Path("output/result/result.json"), document)
    if presentation == "png":
        from reporting.plot import write_charts
        write_charts(document, Path("output/charts"))
    else:
        write_report(document, Path("output/report/report.html"))
    return int(any(row.status != "SUCCEEDED" for row in results.values()))


if __name__ == "__main__":
    raise SystemExit(main())
