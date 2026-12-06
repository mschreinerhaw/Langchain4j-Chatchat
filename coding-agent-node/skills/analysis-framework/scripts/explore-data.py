"""Inspect verified task data and save a private structured exploration result."""

import argparse
from itertools import combinations
import json

import polars as pl
from analysis_sdk import AnalysisContext, AnalysisError
from analysis_sdk.catalog_discovery import search_catalog

STATISTIC_KINDS = ("GAUGE", "COUNTER", "INTERVAL", "SNAPSHOT", "HISTOGRAM")
VERSION_KINDS = ("INSTANCE_RUNTIME", "DATABASE_PRODUCT", "DATA_STRUCTURE", "SCHEMA", "ASSET", "SNAPSHOT", "TEMPLATE")


def check_semantics(entry, field, statistic_kind, version_kind):
    catalog_field = entry.semantics.get("fields", {}).get(field, {})
    declaration = catalog_field.get("declaration", {})
    checks = {}
    for key, expected, allowed in (("statisticKind", statistic_kind, STATISTIC_KINDS),
                                   ("versionKind", version_kind, VERSION_KINDS)):
        if expected is None:
            continue
        declared = declaration.get(key) if catalog_field.get("semanticStatus") == "DECLARED" else None
        if declared not in allowed:
            checks[key] = {"status": "UNKNOWN", "expected": expected, "declared": "UNKNOWN"}
        else:
            status = "MATCH" if declared == expected else "MISMATCH"
            checks[key] = {"status": status, "expected": expected, "declared": declared}
    return {"datasetReference": entry.id, "field": field, "checks": checks,
            "evidence": f"dataset://{entry.sha256}#snapshot"}


def field_structure(dtype, depth=0):
    if depth >= 6:
        return {"type": str(dtype.base_type()), "depthLimited": True}
    if isinstance(dtype, pl.Struct):
        return {"type": "Struct", "fields": [
            {"name": field.name, **field_structure(field.dtype, depth + 1)} for field in dtype.fields
        ]}
    if isinstance(dtype, (pl.List, pl.Array)):
        return {"type": str(dtype.base_type()), "elements": field_structure(dtype.inner, depth + 1)}
    return {"type": str(dtype)}


def profile(ctx, entry, selected_fields, sample_size):
    frame = ctx.load_dataset(entry.id)
    absent = sorted(set(selected_fields) - set(frame.columns))
    columns = selected_fields or frame.columns[:256]
    fields = []
    for name in columns:
        if name not in frame:
            continue
        values = frame[name]
        dtype = values.dtype
        nulls = values.null_count()
        field = {"name": name, **field_structure(dtype), "nullCount": nulls}
        if dtype.is_numeric():
            finite = values.filter(values.is_finite()) if dtype.is_float() else values.drop_nulls()
            if dtype.is_float():
                field["nonFiniteCount"] = frame.height - nulls - len(finite)
            if len(finite):
                field["range"] = {"min": finite.min(), "max": finite.max()}
                field["quantiles"] = {str(p): finite.quantile(p) for p in (0.25, 0.5, 0.75)}
        elif dtype in (pl.Date, pl.Time) or isinstance(dtype, pl.Datetime):
            field["timeRange"] = {"start": values.min(), "end": values.max(), "timezone": getattr(dtype, "time_zone", None)}
        fields.append(field)
    return {"status": "PROFILED", "catalog": entry.model_dump(mode="json"), "rowCount": frame.height,
            "columnCount": frame.width, "fields": fields, "absentRequestedFields": absent,
            "columnListTruncated": not selected_fields and frame.width > len(columns),
            "sample": frame.select([name for name in columns if name in frame]).head(sample_size).to_dicts()
            if sample_size else []}


def names(item):
    return {field["name"] for field in item.get("fields", ())} or set(item["catalog"]["fields"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--catalog", action="store_true", help="List signed declarations without running a profile")
    parser.add_argument("--find", help="Search signed catalog metadata without reading rows")
    parser.add_argument("--offset", type=int, default=0, help="Continue a catalog search at nextOffset")
    parser.add_argument("--dataset", action="append", default=[], help="Dataset reference, repeat to compare files")
    parser.add_argument("--field", action="append", default=[], help="Select fields for the private profile")
    parser.add_argument("--sample", type=int, default=0, choices=range(0, 21))
    parser.add_argument("--require-statistic-kind", choices=STATISTIC_KINDS)
    parser.add_argument("--require-version-kind", choices=VERSION_KINDS)
    parser.add_argument("--output", default="work/data-exploration.json")
    args = parser.parse_args()
    check_requested = args.require_statistic_kind or args.require_version_kind
    if check_requested and (not args.catalog or len(args.dataset) != 1 or len(args.field) != 1 or args.sample):
        parser.error("Semantic checks require --catalog, one --dataset, one --field and no sample")
    try:
        ctx = AnalysisContext.from_task()
        if args.find is not None:
            if args.catalog or args.dataset or args.field or args.sample or check_requested:
                parser.error("--find cannot be combined with a profile or semantic check")
            found = search_catalog(ctx, args.find, args.offset)
            ctx.write_result(found, path=args.output, exploration=True)
            print(json.dumps({"status": "SAVED_PRIVATE", "candidateCount": len(found["candidates"])}))
            return 0
        available = ctx.list_datasets()
        chosen = tuple(ctx.dataset(key) for key in dict.fromkeys(args.dataset)) if args.dataset else available
        if len(chosen) > 24 or len(args.field) > 256:
            parser.error("Select at most 24 datasets and 256 fields")
        datasets = []
        for entry in chosen:
            try:
                datasets.append({"status": "CATALOG", "catalog": entry.model_dump(mode="json")} if args.catalog
                                else profile(ctx, entry, list(dict.fromkeys(args.field)), args.sample))
            except AnalysisError as error:
                datasets.append({"status": "UNAVAILABLE", "catalog": entry.model_dump(mode="json"), "code": error.code})
        hints = []
        for left, right in combinations(datasets, 2):
            shared = sorted(names(left) & names(right))
            if shared:
                hints.append({"datasets": [left["catalog"]["id"], right["catalog"]["id"]],
                              "sharedFieldNames": shared[:64], "meaning": "UNVERIFIED_RELATIONSHIP"})
        result = {"schemaVersion": "analysis.exploration.v1", "datasets": datasets, "relationshipHints": hints}
        if check_requested:
            result["semanticCheck"] = check_semantics(chosen[0], args.field[0], args.require_statistic_kind,
                                                       args.require_version_kind)
        ctx.write_result(result, path=args.output, exploration=True)
    except (AnalysisError, ValueError, OSError, pl.exceptions.PolarsError) as error:
        print(json.dumps({"status": "FAILED", "code": getattr(error, "code", "EXPLORATION_FAILED")}))
        return 1
    print(json.dumps({"status": "SAVED_PRIVATE", "datasetCount": len(datasets)}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
