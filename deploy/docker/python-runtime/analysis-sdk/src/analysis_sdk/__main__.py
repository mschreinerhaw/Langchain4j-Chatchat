import argparse
import os
from pathlib import Path
from . import tables

DIRECT = os.environ.get("SDK_TABLE_REFS") == "1"
import sys
from uuid import uuid4
from hashlib import file_digest, sha256
import json
import platform
from time import perf_counter_ns
from typing import Annotated

from pydantic import BaseModel, ConfigDict, Field, StringConstraints, ValidationError

from . import AnalysisContext, AnalysisError, __version__
from .context import _decode, _safe_path, _json_value


class QueryRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    sql: Annotated[str, StringConstraints(min_length=1, max_length=16_384)]
    tables: Annotated[dict[Annotated[str, StringConstraints(pattern=r"^[A-Za-z][A-Za-z0-9_]{0,62}$")],
                           Annotated[str, StringConstraints(min_length=1, max_length=240)]], Field(min_length=1, max_length=32)]
    parameters: list | dict | None = None
    resultFormat: Annotated[str, StringConstraints(pattern=r"^(records|arrays)$")] = "records"
    resultPath: str | None = None
    reportPath: str | None = None
    title: Annotated[str, StringConstraints(min_length=1, max_length=200)] = "Query results"
    maxRows: int = Field(default=1000, ge=1, le=10_000)


def run_query(ctx, path, *, exploration=False):
    request_file = _safe_path(ctx.workspace, path, prefix="work")
    with request_file.open("rb") as stream:
        raw = stream.read(65_537)
    if len(raw) > 65_536:
        raise AnalysisError("RESOURCE_LIMIT", "Query request exceeds 64 KiB")
    return execute_query(ctx, _decode(raw), exploration=exploration)


def _alias_delivery(ctx, key, target, fmt, loaded, refs):
    """Republish exact bytes for a verified same-format calculation without Arrow conversion."""
    saved = tables.receipt_bytes(key)
    if not saved:
        return
    prior = json.loads(saved)
    ref = prior.get("resultRef", {})
    name = prior.get("resultTable")
    if (not name or prior.get("scratch") or prior.get("sampleScope") or prior.get("resultFormat") != fmt
            or prior.get("outputs") != [ref] or ref.get("path") == target
            or tables._results().get(name) != prior.get("_registry")):
        return
    try:
        _, registry = tables._verified_result_bytes(ctx, name)
        if target in registry["outputs"]:
            return
        with _safe_path(ctx.workspace, ref["path"], prefix="output").open("rb") as stream:
            raw = stream.read(2097153)
        if len(raw) != prior["resultBytes"] or sha256(raw).hexdigest() != ref["sha256"]:
            return
    except (AnalysisError, OSError):
        return
    output = dict(path=target, sha256=ref["sha256"])
    outputs = dict(registry["outputs"])
    del outputs[ref["path"]]
    outputs[target] = output["sha256"]
    item = {k: v for k, v in registry.items() if k != "name"}
    item["outputs"] = outputs
    if len(json.dumps(item).encode()) > 4096:
        return
    item["name"] = "r_" + sha256(json.dumps(item, sort_keys=True).encode()).hexdigest()[:20]
    for field in ("_section", "dashboardInputs", "reusedExploration"):
        prior.pop(field, None)
    if fmt == "records" and prior["rows"] and len(raw) <= 1048576:
        prior["dashboardInputs"] = dict(rowsFile=target, rowsSha256=output["sha256"])
    prior.update(resultRef=output, outputs=[output], resultTable=item["name"], _registry=item,
                 computation="reused", reuseSource="verifiedBytes")
    evidence = [dict(loaded[r][1], cacheHit=True, reader="result") for r in refs]
    if len(json.dumps([prior, evidence]).encode()) > 7000:
        return
    ctx._write(target, lambda: raw, "RESULT_WRITE_ERROR", exclusive=True)
    tables.receipt_bytes(key, json.dumps(prior, ensure_ascii=False).encode())
    return dict(prior, inputs=evidence)


def _group_match(ctx, key, shape):
    """Search a bounded set of verified deliveries, keeping only the required columns."""
    required = shape["fields"]
    for locator, columns, *excluded in json.loads(tables.receipt_bytes(key) or b"[]"):
        positions = {digest: i for i, digest in enumerate(columns)}
        indices = [positions.get(digest) for digest in required.values()]
        if None in indices:
            continue
        prior = _verified_rows(ctx, bytes.fromhex(locator), scratch=False)
        if prior is not None and prior.num_columns == len(columns):
            if excluded:
                import pyarrow as pa
                i = excluded[0]
                if not 0 <= i < prior.num_rows:
                    continue
                prior = pa.concat_tables([prior.slice(0, i), prior.slice(i+1)])
            return dict(rows=prior.select(indices).rename_columns(list(required)), index=shape["index"])
    return None


def _verified_rows(ctx, key, *, scratch):
    """Reuse only registered typed results after checking their full lineage."""
    import pyarrow as pa
    import pyarrow.parquet as pq
    saved = tables.receipt_bytes(key)
    if not saved:
        return None
    receipt = json.loads(saved)
    name = receipt.get("resultTable")
    if not name or bool(receipt.get("scratch")) != scratch or tables._results().get(name) != receipt.get("_registry"):
        return None
    try:
        raw, _ = tables._verified_result_bytes(ctx, name)
        rows = pq.ParquetFile(pa.BufferReader(raw)).read(use_threads=False)
        if rows.num_rows == receipt["rows"] and rows.column_names == receipt["fields"]:
            return rows
    except (AnalysisError, OSError, ValueError, pa.ArrowException):
        pass
    return None


def execute_query(ctx, payload, *, exploration=False, direct=False):
    if direct and DIRECT and isinstance(payload, dict) and "tables" not in payload:
        statement = payload.get("sql")
        if isinstance(statement, str) and 0 < len(statement) <= 16384:
            payload = dict(payload, tables=tables.bindings(ctx.workspace, statement))
    request = QueryRequest.model_validate(payload)
    if "resultFormat" in payload and (not direct or exploration):
        raise AnalysisError("INVALID_REQUEST", "resultFormat requires direct query")
    if direct and any(value is None for value in payload.values()):
        raise AnalysisError("INVALID_REQUEST", "Omit unused query options")
    if direct and exploration and "title" in payload:
        raise AnalysisError("INVALID_REQUEST", "Exploration has no report options")
    if exploration and (request.resultPath is not None or request.reportPath is not None):
        raise AnalysisError("INVALID_REQUEST", "Exploration uses a fixed scratch result path")
    # Partial coverage is a property of the upstream source, never permission to
    # skip snapshot verification or publish a population result.
    if direct and DIRECT:
        # A dataset ID wins collisions. Logical identifiers are resolved only
        # against the current mount and the task's live result registry.
        dataset_ids = {e.id for e in ctx.list_datasets()}
        extras = tables.mixed_results(request.sql, request.tables, dataset_ids)
        if extras:
            request = QueryRequest.model_validate(dict(payload, tables={**request.tables, **extras}))
        names = {v for v in request.tables.values() if v not in dataset_ids and tables._valid_name(v)}
        if names:
            resolved = tables._resolve_names(ctx.workspace, names)
            request.tables = {k: resolved.get(v, v) for k, v in request.tables.items()}
    sample_ids = {e.id for e in ctx.list_datasets() if tables.sample_only(e)} if direct and DIRECT else set()
    sampled = {alias for alias, ref in request.tables.items() if ref in sample_ids}
    withheld = bool(sampled) and (request.resultPath is not None or request.reportPath is not None)
    scratch = exploration or (direct and os.environ.get("SDK_TEXT_ANALYSIS") == "1"
                              and request.resultPath is None and request.reportPath is None)
    result_path = ("work/analysis/exploration/result.json" if scratch
                   else request.resultPath if request.resultPath is not None else "output/result/query.json")
    if direct:
        if scratch:
            result_path = f"work/analysis/exploration/{uuid4().hex}.json"
        elif request.resultPath is None:
            key = sha256(request.model_dump_json().encode()).hexdigest()
            result_path = f"output/result/query-{key}.json"
        for output in (result_path, request.reportPath):
            if output is not None:
                _safe_path(ctx.workspace, output, prefix="work" if scratch else "output")

    parquet = direct and not scratch and result_path.endswith(".parquet") and request.resultFormat == "records"
    if not (parquet or result_path.endswith(".json")) or (
        request.reportPath is not None and not request.reportPath.endswith((".md", ".html"))
    ):
        raise AnalysisError("INVALID_REQUEST", "Use JSON or direct records Parquet and optional Markdown or HTML paths")
    # Validate requested paths and formats before restricting the computation to scratch.
    if sampled and not scratch:
        scratch = True
        parquet = False
        result_path = f"work/analysis/exploration/{uuid4().hex}.json"
        _safe_path(ctx.workspace, result_path, prefix="work")
    refs = tuple(dict.fromkeys(request.tables.values()))
    loaded = {ref: tables.prepare_table(ctx, ref, sample=ref in sample_ids) if direct or ctx.snapshot_id and any(
                  e.id == ref for e in ctx.list_datasets()) else
              (lambda ref=ref: ctx.load_dataset(ref), ctx.evidence(ref)) for ref in refs}
    cache_key = delivery_key = projection_key = group_key = group = None
    reorder_key = None
    reordered = False
    projection = {}
    groups = {}
    rows = None
    facts = {}
    if direct and os.getenv("SDK_FRAME_CHANNEL") == "3":
        from .engine import reusable_select
        fingerprint = {}
        if reusable_select(request.sql, request.tables, facts, fingerprint=fingerprint, projection=projection, groups=groups) and request.reportPath is None:
            options = request.model_dump(exclude={"sql", "tables", "resultPath", "title"})
            bindings = sorted((alias, ref, loaded[ref][1]["sha256"]) for alias, ref in request.tables.items())
            identity = [fingerprint, options, bindings, ctx.snapshot_id]
            scope = sha256((ctx.workspace / "input/manifest.json").read_bytes()).digest()
            # Title is only rendered for reportPath (excluded above). The typed
            # rows are format-independent, but a delivered receipt is not.
            prefix = tables.CACHE_VERSION + b"parsed-query-v3:" + scope
            base = prefix + json.dumps(identity).encode()
            scratch_key = sha256(base + b":scratch").digest()
            cache_key = scratch_key if scratch else sha256(base + b":output").digest()
            # A named destination must still be written exclusively. Never replay a
            # different path as its receipt. Only share verified Parquet rows.
            if not scratch and not sampled:
                typed = [fingerprint, {k:v for k,v in options.items() if k != "resultFormat"},
                         bindings, ctx.snapshot_id]
                delivery_key = sha256(prefix + b":typed-delivery:" + json.dumps(typed).encode()).digest()
                grouped = groups.get("produce") or groups.get("consume")
                if grouped and request.parameters is None:
                    group_key = sha256(prefix + b":group-source:" +
                                       json.dumps([grouped["scope"], *typed[1:]]).encode()).digest()
                if "reorder" in groups and request.parameters is None:
                    reorder_key = sha256(prefix + b":reorder:" +
                                         json.dumps([groups["reorder"]["scope"], *typed[1:]]).encode()).digest()
                if "scope" in projection and request.parameters is None:
                    shape = [projection["scope"], *typed[1:]]
                    projection_key = sha256(prefix + b":aggregate:" + json.dumps(shape).encode()).digest()
            if request.resultPath is not None:
                cache_key = None
            saved = tables.receipt_bytes(cache_key) if cache_key else None
            if saved:
                receipt = json.loads(saved)
                ref = receipt["resultRef"]
                path = _safe_path(ctx.workspace, ref["path"], prefix="work" if scratch else "output")
                if path.is_file() and path.stat().st_size == receipt["resultBytes"]:
                    with path.open("rb") as stream:
                        if file_digest(stream, "sha256").hexdigest() == ref["sha256"]:
                            registered = receipt.get("_registry")
                            if registered:
                                try:
                                    tables._result(ctx, registered["name"])
                                except (AnalysisError, OSError):
                                    receipt.pop("_registry", None)
                                    receipt.pop("resultTable", None)
                            receipt.pop("reusedExploration", None)
                            return dict(receipt, computation="reused", inputs=[loaded[r][1] for r in refs])
            if delivery_key:
                if request.resultPath and Path(result_path).parent == Path("output/result"):
                    alias = _alias_delivery(ctx, delivery_key, result_path,
                                            "parquet" if parquet else request.resultFormat, loaded, refs)
                    if alias:
                        return alias
                rows = _verified_rows(ctx, scratch_key, scratch=True)
    promoted = rows is not None
    if not promoted and delivery_key:
        rows = _verified_rows(ctx, delivery_key, scratch=False)
    projected = False
    if rows is None and projection_key:
        entry = tables.receipt_bytes(projection_key)
        if entry:
            previous_key, columns = json.loads(entry)
            lookup = {digest: i for i, digest in enumerate(columns)}
            fields = projection["fields"]
            if all(digest in lookup for digest in fields.values()):
                previous = _verified_rows(ctx, bytes.fromhex(previous_key), scratch=False)
                if previous is not None and (projection.get("grouped") or previous.num_rows == 1) and previous.num_columns == len(columns):
                    rows = previous.select([lookup[v] for v in fields.values()]).rename_columns(list(fields))
                    projected = True
    if rows is None and reorder_key:
        previous_key = tables.receipt_bytes(reorder_key)
        if previous_key:
            from .engine import reorder_rows
            rows = reorder_rows(_verified_rows(ctx, bytes.fromhex(previous_key.decode()), scratch=False),
                                groups["reorder"])
            reordered = rows is not None
    reused = rows is not None
    if reused:
        for _, evidence in loaded.values():
            evidence.update(cacheHit=True, reader="exploration" if promoted else "result")
    if rows is None:
        if group_key and "consume" in groups:
            group = _group_match(ctx, group_key, groups["consume"])
        elif group_key and grouped.get("mixed"):
            group = grouped
        frames = {ref: pair[0]() for ref, pair in loaded.items()}
        rows = ctx.query(request.sql, tables={alias: frames[ref] for alias, ref in request.tables.items()},
                         parameters=request.parameters, max_rows=request.maxRows,
                         **({"_group": group} if group else {}))
    if rows.nbytes > 16 * 1024 * 1024:
        raise AnalysisError("RESOURCE_LIMIT", "Query output exceeds the result byte budget")
    if direct and len(set(rows.column_names)) != rows.num_columns:
        raise AnalysisError("INVALID_REQUEST", "Use unique SELECT aliases for result columns")
    data = rows if request.resultFormat == "records" else [list(row.values()) for row in rows.to_pylist()]
    if parquet:
        import pyarrow as pa
        import pyarrow.parquet as pq
        def render():
            buf = pa.BufferOutputStream()
            pq.write_table(rows, buf, compression="zstd", row_group_size=4096)
            raw = buf.getvalue().to_pybytes()
            if len(raw) > 4 * 1024 * 1024:
                raise AnalysisError("RESOURCE_LIMIT", "Parquet delivery exceeds history limit of 4 MiB")
            return raw
        artifacts = [ctx._write(result_path, render, "RESULT_WRITE_ERROR", exclusive=True)]
    else:
        artifacts = [ctx.write_result(data, path=result_path, exploration=scratch, exclusive=direct)]
    if request.reportPath and not scratch:
        artifacts.append(ctx.write_report(request.title, rows.to_pylist(), path=request.reportPath, exclusive=direct))
    outputs = []
    for artifact in artifacts:
        with artifact.open("rb") as stream:
            outputs.append({"path": artifact.relative_to(ctx.workspace).as_posix(),
                            "sha256": file_digest(stream, "sha256").hexdigest()})
    extra = {}
    if direct:
        if sampled:
            extra["sampleScope"] = {
                "capturedRows": {a: loaded[request.tables[a]][1]["rowCount"] for a in sorted(sampled)},
                "warning": "SOURCE_INCOMPLETE: captured rows only. Label findings as partial. Missing matches do not prove absence. previewComplete covers query output only."
            }
            if withheld:
                extra["sampleScope"]["delivery"] = "NOT_WRITTEN: requested outputs withheld. Scratch JSON only; no report or result delivered."
        extra.update(resultRef=outputs[0], resultFormat="parquet" if parquet else request.resultFormat)
        if rows.num_rows != 1 or sampled:
            facts.pop("extremaPairs", None)
        if facts:
            functions = facts.pop("functionsByIndex", {})
            if functions:
                facts["aggregates"] = {rows.column_names[int(i)]: fn for i, fn in functions.items()
                                       if int(i) < rows.num_columns and len(rows.column_names[int(i)]) <= 48}
            operands = facts.pop("operandsByIndex", {})
            if operands:
                facts["measureInputs"] = {rows.column_names[int(i)]: col for i, col in operands.items()
                                          if int(i) < rows.num_columns and len(rows.column_names[int(i)]) <= 48}
            for key in ("measureInputs", "groupKeys", "source"):
                if len(json.dumps(facts, ensure_ascii=False).encode()) > 512:
                    facts.pop(key, None)
            if len(json.dumps(facts, ensure_ascii=False).encode()) <= 512:
                extra["outerSelect"] = facts
            elif facts.get("resultLiteralPositions"):
                extra["outerSelect"] = {"resultLiteralPositions": facts["resultLiteralPositions"]}
        if scratch:
            extra["scratch"] = True
        if (not scratch and not parquet and request.resultFormat == "records" and rows.num_rows
                and Path(result_path).parent == Path("output/result") and artifacts[0].stat().st_size <= 1048576):
            extra["dashboardInputs"] = dict(rowsFile=result_path, rowsSha256=outputs[0]["sha256"])
    def add_preview(target):
        # Register evidence first. Spend only the remaining transport budget on whole rows.
        envelope = [target, [loaded[r][1] for r in refs]]
        remaining = 7200 - len(json.dumps(envelope, ensure_ascii=False).encode()) - 64
        if remaining < 0:
            return
        preview = []
        for index in range(rows.num_rows):
            row = rows.slice(index, 1)
            if row.nbytes > 65536:
                break
            value = row.to_pylist()[0] if request.resultFormat == "records" else data[index]
            encoded = json.dumps(value, default=_json_value, ensure_ascii=False, allow_nan=False)
            remaining -= len(encoded.encode()) + 2
            if remaining < 0:
                break
            preview.append(json.loads(encoded))
        if preview or not rows.num_rows:
            target.update(preview=preview, previewComplete=len(preview) == rows.num_rows)

    if direct:
        receipt = dict(extra, rows=rows.num_rows, fields=rows.column_names, outputs=outputs,
                       resultBytes=artifacts[0].stat().st_size, computation="reused" if reused else "computed")
        if promoted:
            receipt["reusedExploration"] = True
        if not exploration:
            receipt["fieldsCount"] = rows.num_columns
        if not sampled and os.getenv("SDK_FRAME_CHANNEL") == "3" and os.getenv("SDK_REGISTER_RESULTS") == "1":
            try:
                item = tables.register_result(ctx, rows, refs, outputs[0])
                if item and facts.get("constantRows"):
                    item["constantRows"] = True
                if item and facts.get("extremaPairs"):
                    item["extremaPairs"] = facts["extremaPairs"]
                if item and len(json.dumps([receipt, item, [loaded[r][1] for r in refs]]).encode()) < 7000:
                    receipt.update(resultTable=item["name"], _registry=item)
                    if (os.getenv("SDK_REPORT_SECTIONS") == "1" and 0 < rows.num_rows <= 2000
                            and rows.nbytes <= 262144 and rows.num_columns <= 32):
                        import polars as pl
                        from .frontend_report import suggested_section
                        try:
                            section = suggested_section(pl.from_arrow(rows, rechunk=False), item["name"])
                            if len(json.dumps(section, ensure_ascii=False).encode()) <= 640:
                                receipt["_section"] = section
                        except (ValueError, TypeError, OverflowError, pl.exceptions.PolarsError):
                            pass  # An ambiguous or non-chartable table remains a valid query result.
                    # Decimal aggregates may serialize as strings in the JSON preview.
                    # Select a real numeric cell from Arrow before that conversion.
                    if rows.num_rows:
                        import pyarrow.types as types
                        for i, column in enumerate(rows.columns[:32], 1):
                            if (types.is_integer(column.type) or types.is_decimal(column.type)
                                    or types.is_floating(column.type)) and column[0].is_valid:
                                receipt["_numericColumn"] = i
                                break
            except (AnalysisError, OSError, ValueError, TypeError, OverflowError, NotImplementedError):
                # An optional cache must not invalidate an already written artifact.
                pass
        if group and "excluded" in group:
            receipt["outerSelect"] = dict(receipt.get("outerSelect", {}), separateBranchRow=group["excluded"]+1)
        if group and group.get("used"):
            receipt["outerSelect"] = dict(receipt.get("outerSelect", {}), reusedGroupedCTE=True,
                                          reusedFields=len(groups["consume"]["fields"]))
        if reordered:
            receipt["outerSelect"] = dict(facts, reusedGroupedOrder=True)
        if projected:
            receipt["outerSelect"] = dict(facts, reusedProjection=True, grouped=projection.get("grouped",False))
        # Only the trusted query process may authorize an exact delivery replay.
        # Derived deliveries also require live, unchanged parent registrations on every replay.
        if delivery_key and "_registry" in receipt:
            receipt["_stableDelivery"] = True
            parents = [r[7:] for r in refs if r.startswith("result:")]
            if parents:
                receipt["_parents"] = parents
        add_preview(receipt)
        if cache_key or delivery_key:
            content = json.dumps(receipt, ensure_ascii=False).encode()
            if cache_key:
                tables.receipt_bytes(cache_key, content)
            if delivery_key and "_registry" in receipt:
                tables.receipt_bytes(delivery_key, content)
                if reorder_key and rows.column_names == groups["reorder"]["fields"]:
                    tables.receipt_bytes(reorder_key, delivery_key.hex().encode())
                entry = None
                if group_key and "produce" in groups:
                    if group and "excluded" in group:
                        entry = [delivery_key.hex(), group["tagged"], group["excluded"]]
                    elif "mixed" not in grouped and rows.column_names == list(grouped["fields"]):
                        entry = [delivery_key.hex(), list(grouped["fields"].values())]
                if entry:
                    others = json.loads(tables.receipt_bytes(group_key) or b"[]")
                    entries = [entry] + [e for e in others if e[0] != entry[0]][:2]
                    tables.receipt_bytes(group_key, json.dumps(entries).encode())
                if (projection_key and not projected and (projection.get("grouped") or rows.num_rows == 1)
                        and rows.column_names == list(projection["fields"])):
                    entry = [delivery_key.hex(), list(projection["fields"].values())]
                    tables.receipt_bytes(projection_key, json.dumps(entry).encode())
        return dict(receipt, inputs=[loaded[r][1] for r in refs])
    if exploration:
        return {"rows": rows.num_rows, "fieldsCount": rows.num_columns, "outputs": outputs}
    return {**extra, "rows": rows.num_rows, "fieldsCount": rows.num_columns, "fields": rows.column_names, "outputs": outputs,
            "inputs": [loaded[ref][1] for ref in refs]}


def _catalog_operation(args, result):
    ctx = (AnalysisContext._open(Path(args.workspace).resolve(), None, transport_only=True)
           if DIRECT else AnalysisContext.from_task(args.workspace))
    result.update(pythonVersion=platform.python_version(), inputSnapshotVersion=ctx.snapshot_id)
    if isinstance(ctx.analysis_programs, dict) and "taskId" in ctx.analysis_programs:
        result["taskId"] = ctx.analysis_programs["taskId"]
    if DIRECT and getattr(args, "relation", None):
        spec = json.loads(args.relation)
        if not isinstance(spec, dict) or set(spec) != {"left", "right", "leftKeys", "rightKeys"}:
            raise AnalysisError("INVALID_REQUEST", "Expected left, right, leftKeys and rightKeys")
        result.update(tool="analysis.catalog", relation=tables.relation(
            spec["left"], spec["right"], spec["leftKeys"], spec["rightKeys"], workspace=ctx.workspace))
        return
    if args.explore_stdin or args.query_stdin:
        result["tool"] = "analysis.explore" if args.explore_stdin else "analysis.query"
        raw = sys.stdin.buffer.read(65537)
        if len(raw) > 65536:
            raise AnalysisError("RESOURCE_LIMIT", "Query request exceeds 64 KiB")
        result.update(execute_query(ctx, _decode(raw), exploration=args.explore_stdin, direct=True))
    elif args.explore:
        result.update(run_query(ctx, "work/analysis/probe.json", exploration=True))
    elif args.query_request:
        result.update(run_query(ctx, args.query_request))
    elif args.discover:
        result["discovery"] = ctx.analysis_programs
    elif args.dataset_path is not None:
        entry = next((item for item in ctx.list_datasets() if item.path == args.dataset_path), None)
        if entry is None:
            raise AnalysisError("DATASET_NOT_FOUND", "Path is not registered in this task inventory")
        result.update(evidence=ctx.evidence(entry.id), profile=ctx.dataset_profile(entry.id))
    elif args.dataset and DIRECT and args.dataset.startswith("tbl:"):
        frame, evidence = tables.load_table(ctx, args.dataset)
        result.update(evidence=evidence, profile=ctx.profile(frame))
    elif args.dataset:
        result.update(evidence=ctx.evidence(args.dataset),
                      profile=ctx.dataset_profile(args.dataset))
    elif args.profile_all:
        profiles = []
        for entry in ctx.list_datasets():
            summary = ctx.evidence(entry.id)
            try:
                summary["profile"] = ctx.dataset_profile(entry.id)
            except AnalysisError as error:
                summary["errorCode"] = error.code
            profiles.append(summary)
        result["datasets"] = profiles
    else:
        if DIRECT:
            result.update(tables.catalog(workspace=ctx.workspace, offset=args.catalog_offset, sheet_offset=args.sheet_offset))
        datasets = [entry.model_dump(mode="json") for entry in ctx.list_datasets()]
        result["datasets"] = datasets
        if DIRECT:
            # Leave room for the MCP envelope. Wide metadata used to hide all refs in stdoutFile.
            if any(tables.sample_only(e) for e in ctx.list_datasets()):
                result["sampleQuery"] = ("Nonempty SOURCE_INCOMPLETE JSON_LINES: bind tables by dataset id for "
                                         "captured rows only. Omit output paths. Never infer full coverage.")
            result["datasetCount"] = len(datasets)
            if len(json.dumps(result, ensure_ascii=False).encode()) > 7300:
                result["metadataTruncated"] = True
                result["datasets"] = []
                for item in datasets:
                    compact = {k: item[k] for k in ("id", "path", "format", "row_count", "status")}
                    compact["fields"] = item["fields"][:12]
                    result["datasets"].append(compact)
                    if len(json.dumps(result, ensure_ascii=False).encode()) > 7300:
                        result["datasets"].pop()
                        break


def main():
    parser = argparse.ArgumentParser(description="Inspect authorized analysis input")
    parser.add_argument("--workspace", default=".")
    parser.add_argument("--sheet-offset", type=int, default=0)
    parser.add_argument("--relation")
    parser.add_argument("--catalog-offset", type=int, default=0)
    operation = parser.add_mutually_exclusive_group()
    operation.add_argument("--files", action="store_true", help="List mounted analysis files")
    operation.add_argument("--first", help="First named record")
    operation.add_argument("--stats", help="Full-file field statistics")
    operation.add_argument("--compare-selected", action="store_true", help="Compare the unique mounted version pair")
    operation.add_argument("--compare", nargs=2, help="Compare two mounted paths in order")
    operation.add_argument("--workbook", nargs=2, metavar=("FILE", "OPTIONS"))
    operation.add_argument("--content", help="Complete small UTF-8 JSON/MD/TXT result")
    operation.add_argument("--preview", help="Inspect a mounted file by exact path or unique name")
    operation.add_argument("--dataset", help="Profile one exact dataset reference")
    operation.add_argument("--dataset-path", help="Profile an exact registered snapshot path")
    operation.add_argument("--profile-all", action="store_true", help="Profile the authorized catalog without printing rows")
    operation.add_argument("--discover", action="store_true", help="Show the authorized program discovery receipt")
    operation.add_argument("--query-request", help="Execute a JSON query request under work/ on authorized snapshots")
    operation.add_argument("--explore-stdin", action="store_true", help=argparse.SUPPRESS)
    operation.add_argument("--query-stdin", action="store_true", help=argparse.SUPPRESS)
    operation.add_argument("--explore", action="store_true", help="Run work/analysis/probe.json and save a scratch result")
    operation.add_argument("--report-help", action="store_true", help="Offline HTML report components")
    args = parser.parse_args()
    if args.report_help:
        from .report import help_text
        print(help_text())
        return 0
    tool = ("analysis.explore" if args.explore else "analysis.query" if args.query_request else "analysis.discover" if args.discover else
            "analysis.profile" if args.dataset or args.dataset_path or args.profile_all else "analysis.describe")
    # A prelaunched CLI blocks before opening the authorized task snapshot.
    if DIRECT and args.query_stdin:
        sys.stdin.buffer.peek(1)
    started = perf_counter_ns()
    result = {"schemaVersion": "analysis-tool-receipt.v1", "tool": tool, "sdkVersion": __version__}
    try:
        if args.workbook or args.content is not None or args.compare_selected or args.compare or args.first is not None or args.stats is not None:
            from .files import compare_files, field_stats, first_row, _sample
            if args.workbook:
                from .excel import workbook
                name, raw = args.workbook
                options = json.loads(raw)
                if isinstance(options, dict) and "mode" in options:
                    from .excel import workbook_cells
                    op, summary = "workbook", workbook_cells(name, options, workspace=args.workspace)
                    summary.update(path=name)
                    if DIRECT and options["mode"] == "read":
                        # A physical range is a preview. Reuse the previously verified
                        # index for the full SQL alias without opening the sheet again.
                        index = tables.workbook_index(name, args.workspace, cached_only=True)
                        if index:
                            tables.attach_sheets(index, args.workspace, 1)
                            for item in index.get("headerSamples", []):
                                if item["sheet"] == options.get("sheet") and item.get("scan"):
                                    summary["scan"] = item["scan"]
                                    break
                else:
                    if not isinstance(options, dict) or set(options) - {"sheet", "headerRow", "allSheets"}:
                        raise AnalysisError("INVALID_REQUEST", "Expected sheet and headerRow options")
                    op = "workbook"
                    if (DIRECT and options.get("sheet") is None and type(options.get("headerRow", 1)) is int
                            and options.get("headerRow", 1) == 1 and options.get("allSheets", False) is False):
                        summary = tables.workbook_index(name, args.workspace)
                    else:
                        summary = workbook(name, sheet=options.get("sheet"), header_row=options.get("headerRow", 1),
                                           workspace=args.workspace, all_sheets=options.get("allSheets", False),
                                           inspect_keys=DIRECT)
                    if DIRECT:
                        tables.attach_sheets(summary, args.workspace, options.get("headerRow", 1))
                    key = "columns" if "columns" in summary else "headerSamples"
                    links = summary.pop("candidateLinks", [])
                    # Optional metadata must never evict sheet refs, links or coverage.
                    scans = [(item, item.pop("scan")) for item in summary.get("headerSamples", []) if "scan" in item]
                    if "headerSamples" in summary and "keyCoverage" in summary:
                        if len(json.dumps(summary, ensure_ascii=False).encode()) > 6144:
                            summary.pop("keyCoverage")
                    if "profiles" in summary:
                        key = "profiles"
                        for profile in summary[key]:
                            columns = profile["columns"]
                            profile.update(columnCount=len(columns), headers=[c["header"] for c in columns[:12]],
                                           missing=sum(c["missing"] for c in columns),
                                           numericColumns=sum(c["numeric"] is not None for c in columns),
                                           headersTruncated=len(columns) > 12)
                        # Coverage is optional. Never displace a sheet reference or its profile.
                        coverage = summary.pop("keyCoverage", [])
                        # Keep the workbook summary even if individual column details exceed the envelope.
                        profiles = summary["profiles"]
                        details = [p.pop("columns") for p in profiles]
                        for profile, columns in zip(profiles, details):
                            profile["columnStats"] = [
                                {"column": c["column"], "missing": c["missing"], "types": c["types"],
                                 **({"sum": c["numeric"]["sum"]} if c["numeric"] else {})}
                                for c in columns[:12]]
                        if len(json.dumps(summary, ensure_ascii=False).encode()) > 6144:
                            for profile in profiles:
                                profile.pop("columnStats")
                            summary["columnStatsOmitted"] = True
                        if coverage:
                            while coverage and len(json.dumps(dict(summary, keyCoverage=coverage),
                                                              ensure_ascii=False).encode()) > 6144:
                                coverage.pop()
                            if coverage:
                                summary["keyCoverage"] = coverage
                    if len(json.dumps(summary, ensure_ascii=False).encode()) > 6144:
                        summary["sheetCount"] = len(summary.pop("sheets"))
                        summary.pop("unsampledSheets", None)
                        summary["status"] = "PARTIAL_SUCCESS"
                        summary["detailsOmitted"] = True
                        while summary[key] and len(json.dumps(summary, ensure_ascii=False).encode()) > 6144:
                            summary[key].pop()
                    while links and len(json.dumps(dict(summary, candidateLinks=links), ensure_ascii=False).encode()) > 6144:
                        links.pop()
                    if links:
                        summary["candidateLinks"] = links
                    for item, scan in sorted(scans, key=lambda pair: "candidateHeaderRow" not in pair[0]):
                        if item in summary.get("headerSamples", []):
                            item["scan"] = scan
                            if len(json.dumps(summary, ensure_ascii=False).encode()) > 6144:
                                del item["scan"]
            elif args.content is not None:
                from .files import file_content
                op, summary = "content", file_content(args.content, workspace=args.workspace)
            elif args.compare_selected or args.compare:
                op, summary = "compare", compare_files(*(args.compare or []), workspace=args.workspace)
            elif args.first is not None:
                op, summary = "first", _sample(first_row(args.first, workspace=args.workspace))
            else:
                op, summary = "stats", field_stats(args.stats, workspace=args.workspace)
            if len(json.dumps(summary, ensure_ascii=False).encode()) > 6144:
                raise AnalysisError("RESOURCE_LIMIT", "Wide result. Use analysis_sdk in Python and select fields.")
            result.update(tool="analysis." + op, summary=summary)
        elif args.files or args.preview is not None:
            from .files import list_files, preview_file, _version_pair, _content_outline
            if args.files:
                files = list_files(workspace=args.workspace, documents=True)
                refs = tables.inventory(args.workspace) if DIRECT else {}
                for item in files:
                    if item["format"] in tables.FLAT_FORMATS and item["path"] in refs:
                        item["tableRef"] = refs[item["path"]]
                        item["tableName"] = tables.alias(refs, item["path"])
                    if item["format"] in ("XLSX", "EXCEL", "XLS"):
                        item["operation"] = "workbook"
                    if item["format"] in ("JSON", "TEXT") and item["bytes"] <= 6144:
                        item["operation"] = "content"
                if _version_pair([item for item in files if item["format"] not in ("TEXT", "XLS")]):
                    result["comparison"] = {"operation": "compare"}
                page = files[:24]
                for item in [f for f in page if f.get("operation") == "content"][:4]:
                    if item.get("operation") == "content" and item["status"] == "MOUNTED":
                        outline = _content_outline(item, args.workspace)
                        if outline and len(json.dumps(page + [outline], ensure_ascii=False).encode()) < 5900:
                            item["outline"] = outline
                while len(json.dumps(page, ensure_ascii=False).encode()) > 6144:
                    page.pop()
                result.update(tool="analysis.files", files=page, total=len(files), truncated=len(files) > len(page))
                if DIRECT and os.getenv("SDK_FRAME_CHANNEL") == "3":
                    # One small workbook only. Avoid opening unrelated inputs or dropping a file listing.
                    books = [item for item in page if item["format"] in tables.BOOKS and item["path"] in refs]
                    if len(books) == 1 and books[0]["bytes"] <= 128 * 1024:
                        path = books[0]["path"]
                        try:
                            info = tables.workbook_index(path, args.workspace)
                            tables.attach_sheets(info, args.workspace, 1)
                            index = {k:info[k] for k in ("path", "headerSamples", "keyCoverage", "candidateLinks",
                                                         "unsampledSheets", "indexReused") if k in info}
                            for row in index["headerSamples"]:
                                row.pop("tableRef", None)
                            for row in sorted(index["headerSamples"], key=lambda r: "candidateHeaderRow" in r):
                                if len(json.dumps([page, index], ensure_ascii=False).encode()) <= 6100:
                                    break
                                row.pop("scan", None)
                            if len(json.dumps([page, index], ensure_ascii=False).encode()) <= 6100:
                                result["tableIndex"] = index
                        except AnalysisError:
                            pass  # Keep the inventory usable even for a damaged workbook.
            else:
                result.update(tool="analysis.preview", preview=preview_file(args.preview, workspace=args.workspace),
                              python="from analysis_sdk import read_file; import polars as pl; "
                                     "df = read_file(name)  # Polars DataFrame, df.height, df.schema, "
                                     "df.group_by(key).agg(pl.col(value).sum()), df.iter_rows(named=True)")
                preview = result["preview"]
                if DIRECT and preview["format"] in tables.FLAT_FORMATS:
                    ref = tables.inventory(args.workspace).get(preview["path"])
                    if ref:
                        preview["tableRef"] = ref
                        preview["tableName"] = tables.alias(tables.inventory(args.workspace), preview["path"])
        else:
            _catalog_operation(args, result)
    except AnalysisError as error:
        result.update(status="FAILED", code=error.code, detail=error.detail[:1000])
        if getattr(error, "unbound_tables", None):
            result["unboundTables"] = error.unbound_tables
        if args.query_stdin or args.explore_stdin:
            from .docs import sql_error_note
            if note := sql_error_note(error.detail):
                result["reference"] = note
    except (ValidationError, ValueError, OSError, RecursionError):
        result.update(status="FAILED", code="INVALID_REQUEST", detail="Check the query request JSON and workspace path")
    else:
        result["status"] = "SUCCEEDED"
    result["durationMs"] = (perf_counter_ns() - started) // 1_000_000
    print(json.dumps(result, ensure_ascii=False, allow_nan=False))
    return int(result["status"] != "SUCCEEDED")


if __name__ == "__main__":
    raise SystemExit(main())
