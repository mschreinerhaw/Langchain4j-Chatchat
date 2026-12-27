"""Task-local table references. Resolve from the current verified inventory on every call."""
from hashlib import sha256
from io import BytesIO
import json
import os
import re
from pathlib import Path
import duckdb
from hashlib import file_digest
from .context import _safe_path, _verify, _scan_source
from .engine import _ParquetScan, _BatchSource
import socket
import struct

import polars as pl

from .errors import AnalysisError
from .files import _catalog, _resolve, read_file

BOOKS = {"XLS", "XLSX", "EXCEL"}
FLAT_FORMATS = {"CSV", "TSV", "PARQUET", "JSON_LINES", "JSONL", "JSON"}
FORMATS = BOOKS | FLAT_FORMATS
LIMIT = 8 * 1024 * 1024
CACHE_VERSION = f"tables-v7:{pl.__version__}:{duckdb.__version__}:".encode()


def _key(ctx, bound):
    identity = [ctx.snapshot_id, bound.path, bound.object_version, bound.sha256]
    return "tbl:" + sha256(json.dumps(identity).encode()).hexdigest()[:32]


def inventory(workspace):
    return _refs(*_catalog(workspace, documents=True))


def _refs(ctx, files):
    return {path: _key(ctx, bound) for path, (bound, fmt, entry) in files.items()
            if fmt in FORMATS and (not entry or entry.representation != "NATIVE_ATTACHMENT")
            and (not entry or entry.status not in
                                   {"FAILED", "MISSING", "UNAVAILABLE", "SOURCE_INCOMPLETE"})}


def attach_sheets(summary, workspace, header):
    refs = inventory(workspace)
    base = refs.get(summary["path"])
    if not base:
        return
    prefix = alias(refs, summary["path"])
    sheets = summary.get("sheets", [])
    for item in summary.get("profiles", summary.get("headerSamples", [summary])):
        if "sheet" in item:
            if item["sheet"] in sheets:
                alias_name = f"{prefix}_s{sheets.index(item['sheet']) + 1}"
                item["tableName"] = alias_name if header == 1 else f"{alias_name}_h{header}"
                if "candidateHeaderRow" in item:
                    item["candidateTableRef"] = f"{base}:{item['candidateHeaderRow']}:{item['sheet']}"
                    item["candidateTableName"] = f"{alias_name}_h{item['candidateHeaderRow']}"
                if "scan" in item:
                    item["scan"]["tableName"] = item.get("candidateTableName",item["tableName"])
            item["tableRef"] = f"{base}:{header}:{item['sheet']}"


# The process-local frame channel already accounts for all entries under its
# aggregate byte ceiling. Keep wide structured previews eligible for replay.
def receipt_bytes(key, value=None, *, limit=LIMIT // 32):
    """Private, bounded MCP channel. Only SDK-generated keys and receipts."""
    with socket.socket(fileno=os.dup(3)) as sock:
        if value is not None:
            if len(value) <= limit:
                sock.sendall(b"P" + key + struct.pack(">I", len(value)) + value)
            return
        sock.sendall(b"G" + key)
        with sock.makefile("rb") as stream:
            size, = struct.unpack(">I", stream.read(4))
            if size > limit:
                raise AnalysisError("RESOURCE_LIMIT", "Invalid receipt size")
            return stream.read(size)


def _cached(key, load, *, query=False):
    # The MCP server owns this socket. No model-controlled file, pickle or shared store.
    if os.environ.get("SDK_FRAME_CHANNEL") != "3":
        return load(), False
    with socket.socket(fileno=os.dup(3)) as sock:
        sock.sendall(b"G" + key)
        with sock.makefile("rb") as stream:
            size, = struct.unpack(">I", stream.read(4))
            if size > LIMIT:
                raise AnalysisError("RESOURCE_LIMIT", "Invalid cache entry size")
            if size:
                raw = stream.read(size)
                if len(raw) == size:
                    try:
                        if raw.startswith(b"PAR1"):
                            if query:
                                return _ParquetScan(raw), True
                            return pl.read_parquet(BytesIO(raw), parallel="none"), True
                        return pl.read_ipc(BytesIO(raw)), True
                    except (pl.exceptions.PolarsError, OSError, ValueError):
                        pass
        frame = load()
        if isinstance(frame, _BatchSource):
            return frame, False
        if frame.estimated_size() <= 4 * LIMIT:
            try:
                if frame.estimated_size() >= 512 * 1024:
                    buf = BytesIO()
                    frame.write_parquet(buf, compression="zstd", row_group_size=16384)
                    raw = buf.getvalue()
                else:
                    raw = frame.write_ipc(None).getvalue()
                if len(raw) <= LIMIT:
                    sock.sendall(b"P" + key + struct.pack(">I", len(raw)) + raw)
            except (pl.exceptions.PolarsError, OSError, ValueError):
                pass
        return frame, False


def read_table(ref: str, *, workspace=".") -> pl.DataFrame:
    """Resolve a current MCP tableRef or registered dataset ID to a verified Polars frame."""
    if not isinstance(ref, str) or not ref.strip():
        raise AnalysisError("INVALID_REQUEST", "Expected a tableRef or registered dataset ID")
    ctx, _ = _catalog(workspace, documents=True)
    frame, _ = load_table(ctx, ref)
    return frame


def load_table(ctx, ref):
    fetch, evidence = prepare_table(ctx, ref, query=False)
    return fetch(), evidence


def sample_only(entry):
    return entry.status == "SOURCE_INCOMPLETE" and entry.format == "JSON_LINES" and entry.row_count > 0


def prepare_table(ctx, ref, *, query=True, sample=False):
    """Verify bindings now, defer decoding until a computation actually needs rows."""
    if ref.startswith("result:") and ref[7:] in _results():
        raw, item = _verified_result_bytes(ctx, ref[7:])
        def fetch():
            return _ParquetScan(raw, item["rows"]) if query else pl.read_parquet(raw, parallel="none")
        return fetch, dict(tableRef=ref, sha256=item["digest"], rowCount=item["rows"], cacheHit=True,
                           reader="parquet_scan" if query else "arrow")
    if not ref.startswith("tbl:") or any(e.id == ref for e in ctx.list_datasets()):
        entry = ctx.verify_snapshot(ref)
        if entry.status in ("FAILED", "MISSING", "UNAVAILABLE"):
            raise AnalysisError("DATASET_NOT_FOUND", ref)
        if entry.status == "SOURCE_INCOMPLETE" and not (sample and query and sample_only(entry)):
            raise AnalysisError("DATASET_INCOMPLETE", ref)
        key = sha256(CACHE_VERSION + b"dataset:" + _scope(ctx).encode() + ref.encode()).digest()
        return _prepare(ctx.workspace, key, lambda: ctx.load_dataset(ref, allow_partial=sample), ctx.evidence(ref), query,
                        _safe_path(ctx.workspace, entry.path), entry, entry.format, entry)
    parts = ref.split(":", 3)
    name = next((p for p, k in inventory(ctx.workspace).items() if k == ":".join(parts[:2])), None)
    if not name:
        raise AnalysisError("DATASET_NOT_FOUND", "Unknown or stale tableRef. Check mounted files.")
    path, bound, fmt, entry = _resolve(name, ctx.workspace, False, documents=True)
    if _key(ctx, bound) != ":".join(parts[:2]):
        raise AnalysisError("SCHEMA_MISMATCH", "Table revision changed")
    evidence = dict(tableRef=ref, sha256=bound.sha256, format=fmt)
    if fmt in BOOKS:
        from .excel import read_sheet
        if len(parts) != 4 or not parts[2].isascii() or not parts[2].isdigit() or not 1 <= int(parts[2]) <= 50000:
            raise AnalysisError("INVALID_REQUEST", "Use a sheet tableRef from Excel inspection")
        sheet, header = parts[3], int(parts[2])
        evidence.update(sheet=sheet, headerRow=header)
        def load():
            return read_sheet(name, sheet, header_row=header, workspace=ctx.workspace)
    elif len(parts) == 2:
        def load():
            return ctx.load_dataset(entry.id) if entry else read_file(name, workspace=ctx.workspace)
    else:
        raise AnalysisError("INVALID_REQUEST", "Only workbooks support sheet selection")
    scope = (ctx.workspace / "input/manifest.json").read_bytes()
    key = sha256(CACHE_VERSION + scope + ref.encode()).digest()
    return _prepare(ctx.workspace, key, load, evidence, query, path, bound, fmt, entry)


def _prepare(workspace, key, load, evidence, query, path, bound, fmt, entry):
    def fetch():
        if query and fmt == "PARQUET" and bound.size:
            source = _scan_source(path, bound, verified=True)
            scan = _ParquetScan(source, entry.row_count if entry else None)
            if max(scan.expanded, bound.size, scan.height * 8) >= 512 * 1024:
                evidence.update(rowCount=scan.height, cacheHit=False, reader="parquet_scan")
                return scan
        if query and bound.size > LIMIT and fmt in ("CSV", "TSV", "JSON_LINES", "JSONL"):
            from .files import _encoding, _text_batches
            encoding = _encoding(path, None)
            if fmt in ("JSON_LINES", "JSONL") or encoding in ("utf-8", "utf-8-sig"):
                evidence.update(cacheHit=False)
                return _BatchSource(lambda: _text_batches(path, bound, fmt, encoding),
                                    entry.row_count if entry else None, evidence, load)
        def adaptive_load():
            if query and fmt in BOOKS and "sheet" in evidence:
                from .excel import _stream_candidate, _read_sheet
                if _stream_candidate(path):
                    def consume(callback):
                        return _read_sheet(bound.path, evidence["sheet"], header_row=evidence["headerRow"],
                                           workspace=workspace,
                                           consume_batches=callback)
                    def publish(staged, size):
                        if size <= LIMIT and os.environ.get("SDK_FRAME_CHANNEL") == "3":
                            receipt_bytes(key, staged.read_bytes(), limit=LIMIT)
                    return _BatchSource(None, None, evidence, load, consume=consume, publish=publish)
            return load()
        frame, hit = _cached(key, adaptive_load, query=query)
        if isinstance(frame, _BatchSource):
            evidence.update(cacheHit=False)
            return frame
        evidence.update(rowCount=frame.height, cacheHit=hit)
        if query:
            evidence["reader"] = "parquet_scan" if isinstance(frame, _ParquetScan) else "arrow"
        return frame
    return fetch, evidence


def alias(refs, path):
    return "t" + str(sorted(refs).index(path) + 1)


def workbook_index(path, workspace, *, inspect_keys=True, cached_only=False):
    """Only a trusted SDK process may share this header receipt via the task channel."""
    from .excel import workbook
    if os.getenv("SDK_FRAME_CHANNEL") != "3":
        return {} if cached_only else workbook(path, workspace=workspace, inspect_keys=inspect_keys)
    _, bound, _, _ = _resolve(path, workspace, False, documents=True)
    scope = (Path(workspace) / "input/manifest.json").read_bytes()
    key = sha256(CACHE_VERSION + b"index-v3:" + sha256(scope).digest() + bound.path.encode()).digest()
    # This private index includes candidate links omitted from the 8 KiB MCP reply.
    index_limit = 64 * 1024
    cached = receipt_bytes(key, limit=index_limit)
    if cached:
        return dict(json.loads(cached), indexReused=True)
    if cached_only:
        return {}
    result = workbook(path, workspace=workspace, inspect_keys=inspect_keys)
    if inspect_keys:
        receipt_bytes(key, json.dumps(result, ensure_ascii=False).encode(), limit=index_limit)
    return result


def _names(workspace, files, refs, wanted=None, offset=0, sheet_offset=0, checks=None, links=None):
    """Resolve only verified inputs. Sheet order comes from the original workbook."""
    paths = sorted(refs)
    for i, path in enumerate(paths, 1):
        prefix = f"t{i}"
        if wanted is not None and prefix not in wanted:
            continue
        if wanted is None and not offset < i <= offset + 8:
            continue
        _, fmt, _ = files[path]
        if fmt not in BOOKS:
            yield dict(tableName=prefix, path=path, format=fmt, tableRef=refs[path], bytes=files[path][0].size)
            continue
        try:
            info = workbook_index(path, workspace, inspect_keys=checks is not None)
        except AnalysisError as error:
            if wanted is not None:
                raise
            yield dict(path=path, errorCode=error.code, state="FAILED")
            continue
        if checks is not None:
            labels = {s: f"{prefix}_s{i}" for i, s in enumerate(info["sheets"], 1)}
            for link in info.get("candidateLinks", []):
                left, right = link["left"], link["right"]
                links.append(dict(left=labels[left["sheet"]], right=labels[right["sheet"]],
                                  column=left["column"], rightColumn=right["column"],
                                  matchedDistinct=link["matchedDistinct"], join=link["join"],
                                  distinct=[left["distinct"], right["distinct"]],
                                  unmatchedRows=[left["unmatchedRows"], right["unmatchedRows"]],
                                  matchedRowsPerKey=[left["matchedRowsPerKey"], right["matchedRowsPerKey"]]))
            for check in info.get("keyCoverage", []):
                left, right = check["left"], check["right"]
                checks[labels[left["sheet"]], labels[right["sheet"]], check["column"]] = dict(
                    matchedLeftToRight=check["matchedLeftToRight"], join=check["join"],
                    unmatchedRows=[left["unmatchedRows"], right["unmatchedRows"]],
                    matchedRowsPerKey=[left.get("matchedRowsPerKey"), right.get("matchedRowsPerKey")])
        headers = {h["sheet"]: h for h in info["headerSamples"]}
        for idx, sheet in enumerate(info["sheets"], 1):
            if i == offset + 1 and idx <= sheet_offset:
                continue
            row = dict(tableName=f"{prefix}_s{idx}", path=path, sheet=sheet, format=fmt,
                       tableRef=f"{refs[path]}:1:{sheet}")
            if sheet in headers:
                row["columns"] = headers[sheet]["cells"][:16]
                for key in ("layout", "nonEmptyRows", "scan"):
                    if key in headers[sheet]:
                        row[key] = headers[sheet][key]
                if "candidateHeaderRow" in headers[sheet]:
                    row["candidateHeaderRow"] = headers[sheet]["candidateHeaderRow"]
                    row["candidateTableRef"] = f"{refs[path]}:{row['candidateHeaderRow']}:{sheet}"
                    row["candidateTableName"] = f"{prefix}_s{idx}_h{row['candidateHeaderRow']}"
                    row["candidateColumns"] = headers[sheet].get("candidateColumns", [])
                if "structureWarnings" in headers[sheet]:
                    row["structureWarnings"] = headers[sheet]["structureWarnings"]
            limits = {k: info[k] for k in ("comparisonBudgetReached", "comparisonLimitReached", "omittedCandidates") if k in info}
            if limits and idx == (sheet_offset + 1 if i == offset + 1 else 1):
                row["relationLimits"] = limits
            if "scan" in row:
                row["scan"] = dict(row["scan"], tableName=row.get("candidateTableName",row["tableName"]))
            yield row


def relation(left, right, left_keys, right_keys, *, workspace="."):
    """Validate one explicit equality join without materializing the cross product."""
    from collections import Counter
    if not all(isinstance(name, str) and _valid_name(name) for name in (left, right)):
        raise AnalysisError("INVALID_REQUEST", "Expected two catalog aliases")
    for keys in (left_keys, right_keys):
        if (not isinstance(keys, list) or not 1 <= len(keys) <= 2 or
                not all(isinstance(k, str) and 0 < len(k) <= 160 for k in keys) or len(set(keys)) != len(keys)):
            raise AnalysisError("INVALID_REQUEST", "Specify one or two distinct keys per table")
    if len(left_keys) != len(right_keys):
        raise AnalysisError("INVALID_REQUEST", "Key counts must match")
    counts, excluded, types, measures = [], [], None, []
    for name, keys in ((left, left_keys), (right, right_keys)):
        lazy = scan(name, workspace=workspace)
        schema = lazy.collect_schema()
        if any(key not in schema for key in keys):
            raise AnalysisError("SCHEMA_MISMATCH", "Check the exact key names in analysis_catalog")
        current = [schema[k] for k in keys]
        if any(t.is_nested() or t == pl.Object for t in current) or (types is not None and current != types):
            raise AnalysisError("SCHEMA_MISMATCH", "Use SQL for nested or differently typed keys")
        types = current
        # Bounded diagnostics for physical numeric fields only, never infer a measure.
        fields = [k for k, dtype in schema.items() if k not in keys and len(k) <= 48
                  and (dtype.is_integer() or dtype.is_float() or dtype.is_decimal())][:3]
        frame = lazy.select(keys + fields).limit(100001).collect()
        if frame.height > 100000 or frame.estimated_size() > 8388608:
            raise AnalysisError("RESOURCE_LIMIT", "Use aggregate SQL for larger key sets")
        measures.append((frame, keys, fields))
        index = Counter(row for row in frame.select(keys).iter_rows()
                        if all(v is not None and v != "" and v == v for v in row))
        excluded.append(frame.height - sum(index.values()))
        if not index:
            raise AnalysisError("SCHEMA_MISMATCH", "No complete nonblank keys")
        counts.append(index)
    from .excel import _reader
    common = counts[0].keys() & counts[1].keys()
    # Each value contributes once per opposite match. Decimal strings preserve large totals.
    from decimal import Decimal, localcontext
    totals = {}
    for i, (frame, keys, fields) in enumerate(measures):
        if not fields:
            continue
        weights = [counts[1-i].get(row, 0) for row in frame.select(keys).iter_rows()]
        side = {}
        with localcontext() as context:
            context.prec = 700
            for field in fields:
                before = matched = after = Decimal(0)
                seen = hits = 0
                for value, weight in zip(frame[field], weights):
                    if value is None:
                        continue
                    number = Decimal(str(value))
                    if not number.is_finite():
                        break
                    seen += 1
                    before += number
                    if weight:
                        hits += 1
                        matched += number
                        after += number * weight
                else:
                    if seen:
                        side[field] = [str(before), str(matched) if hits else None,
                                       str(after) if hits else None]
        if side:
            totals["right" if i else "left"] = side
    return dict(left=left, right=right, leftKeys=left_keys, rightKeys=right_keys,
                numericSums=totals, sumOrder=["allInput", "matchedInputOnce", "innerJoin"],
                excludedRows=excluded, matchedDistinct=len(common),
                join=_reader().join_evidence(*counts, common))


def catalog(*, workspace=".", offset=0, sheet_offset=0):
    """File-page of logical tables. No raw data rows or assumed foreign keys."""
    from .files import preview_file
    if any(type(n) is not int or n < 0 for n in (offset, sheet_offset)):
        raise AnalysisError("INVALID_REQUEST", "Expected a nonnegative file offset")
    ctx, files = _catalog(workspace, documents=True)
    refs = _refs(ctx, files)
    checks, links = {}, []
    items = list(_names(workspace, files, refs, offset=offset, sheet_offset=sheet_offset, checks=checks, links=links))
    by_column, candidates = {}, []
    for item in items:
        if "tableName" not in item:
            continue
        entry = files[item["path"]][2]
        if entry is not None and "sheet" not in item:
            item.update(rowCount=entry.row_count, inputStatus=entry.status, skipDataRead=entry.skip_data_read)
            if entry.skip_data_read:
                ctx.verify_snapshot(entry.id)
                item["state"] = "EMPTY" if entry.status == "VERIFIED_EMPTY_SNAPSHOT" else "NO_ROWS_DELIVERED"
                continue
        if "sheet" not in item:
            try:
                sample = preview_file(item["path"], workspace=workspace, rows=0)
                item["sampleFields"] = sample["fields"][:16]
            except AnalysisError as error:
                item["previewError"] = error.code
        if any(k in item for k in ("previewError", "structureWarnings", "layout")):
            item["state"] = "PARTIAL"
        elif "sampleFields" in item or item.get("columns"):
            item["state"] = "READY"
        else:
            item["state"] = "DISCOVERED"
        names = item.get("columns", [f["name"] for f in item.get("sampleFields", [])])
        for name in dict.fromkeys(names):
            if not name:
                continue
            previous = by_column.setdefault(name, [])
            for other in previous:
                evidence = checks.get((other, item["tableName"], name), {})
                if evidence or other == previous[0]:
                    candidates.append(dict(column=name, left=other, right=item["tableName"], **evidence))
            previous.append(item["tableName"])
    candidates.sort(key=lambda c: (c.get("join", {}).get("risk") != "HIGH", "join" not in c))
    omitted = max(0, len(candidates) - 8)
    del candidates[8:]
    result = dict(tables=items, fileCount=len(refs), offset=offset,
                  sharedColumns=candidates, scope="Candidates only. join: inner equality on nonblank keys; coverage=matched rows/input, expansion=joined rows/input [left,right]. variableRowsPerKey maps rows per matched key to key count (or min/max). HIGH: check grain or composite keys. Default header row 1. Check candidateColumns before using candidateTableName.")
    if omitted:
        result["omittedSharedColumns"] = omitted
    visible = {item.get("tableName") for item in items}
    related = [link for link in links if link["left"] in visible and link["right"] in visible][:4]
    if len(links) > len(related):
        result["candidateLinksTruncated"] = True
    if related:
        result["candidateLinks"] = related
    recent = {}
    for name in _results():
        try:
            _, recent[name] = _result(ctx, name)
        except (AnalysisError, OSError):
            continue  # A missing dependency retires this derived alias, not the input catalog.
    if recent:
        result["resultTables"] = [dict(tableName=name, rows=item["rows"], fields=item["fields"], kind="DERIVED",
                                      sourceCount=len(item["inputs"]))
                                  for name, item in recent.items()]
        if len(json.dumps(result["resultTables"], ensure_ascii=False).encode()) > 1500:
            for result_item in result["resultTables"]:
                result_item.pop("fields")
    result["tableCount"] = len(items)
    if offset + 8 < result["fileCount"]:
        result["nextOffset"] = offset + 8
    # Keep each page within the MCP envelope. Resume even inside a wide workbook.
    paths = sorted(refs)
    for item in sorted(items, key=lambda t: "candidateHeaderRow" in t):
        if len(json.dumps(result, ensure_ascii=False).encode()) <= 5000:
            break
        item.pop("scan", None)
    while len(items) > 1 and len(json.dumps(result, ensure_ascii=False).encode()) > 5000:
        popped = items.pop()
        result["nextOffset"] = paths.index(popped["path"])
        result["nextSheetOffset"] = int(popped["tableName"].split("_s")[1]) - 1 if "sheet" in popped else 0
        for group in (related, candidates):
            group[:] = [c for c in group if popped.get("tableName") not in (c["left"], c["right"])]
    if len(items) == 1 and len(json.dumps(result, ensure_ascii=False).encode()) > 5000:
        items[0].pop("columns", None)
        items[0].pop("sampleFields", None)
        items[0]["metadataTruncated"] = True
    if items and len(json.dumps(result, ensure_ascii=False).encode()) > 5000:
        result.pop("resultTables", None)
        result["metadataTruncated"] = True
    result["tableCount"] = sum("tableName" in item for item in items)
    return result


def _referenced_tables(tree):
    names = set()
    todo = [(tree, frozenset())]
    while todo:
        node, scope = todo.pop()
        if isinstance(node, list):
            todo.extend((value, scope) for value in node)
        elif isinstance(node, dict):
            if node.get("type") == "BASE_TABLE":
                name = node["table_name"].lower()
                if name not in scope:
                    names.add(name)
            ctes = node.get("cte_map", {}).get("map", [])
            if ctes:
                scope = scope.union(entry["key"].lower() for entry in ctes)
            todo.extend((value, scope) for value in node.values() if isinstance(value, (list, dict)))
    return names


def _statement_names(statement):
    from .engine import diagnostic, engine_limits
    try:
        with duckdb.connect(":memory:", config={**engine_limits(parsing=True), "enable_external_access": "false",
                "autoinstall_known_extensions": "false", "autoload_known_extensions": "false",
                "python_enable_replacements": "false"}) as conn:
            parsed = conn.extract_statements(statement)
            if len(parsed) != 1 or parsed[0].type != duckdb.StatementType.SELECT:
                raise AnalysisError("SQL_EXECUTION_ERROR", "Expected one SELECT statement")
            # get_table_names binds USING columns before frames exist. Inspect
            # the parsed tree instead, without executing the user's statement.
            tree = json.loads(conn.execute("SELECT json_serialize_sql(?)", [statement]).fetchone()[0])
            if tree.get("error"):
                raise AnalysisError("SQL_EXECUTION_ERROR", "Cannot parse SELECT. Check SQL syntax.")
            names = sorted(_referenced_tables(tree))
    except duckdb.Error as error:
        raise AnalysisError("SQL_EXECUTION_ERROR", diagnostic(error)) from error
    return names


def mixed_results(statement, explicit, dataset_ids):
    # An explicit source map may coexist with live result names. Only bind
    # actual references from the DuckDB tree, never comments, CTEs or strings.
    # A caller may declare {"src": "t1_s2"} but use FROM t1_s2 AS src.
    # Add only already declared logical inputs. Preserve explicit bindings
    # and dataset IDs, including collisions, and use the normal resolver below.
    declared = {v for v in explicit.values() if v.startswith("t") and _valid_name(v)}
    live = set(_results()) if re.search(r"\br_[a-f0-9]{20}\b", statement, re.I) else set()
    eligible = declared | {n for n in live if re.fullmatch(r"r_[a-f0-9]{20}", n)}
    eligible.difference_update(k.lower() for k in explicit)
    eligible.difference_update(dataset_ids)
    if not eligible:
        return {}
    return {n: n for n in _statement_names(statement) if n in eligible}


def bindings(workspace, statement):
    names = _statement_names(statement)
    if not 1 <= len(names) <= 32 or not all(_valid_name(n) for n in names):
        error = AnalysisError("INVALID_REQUEST", "Use tableName from analysis_catalog or supply explicit tables")
        # Supply only parsed identifiers. Never resolve an arbitrary path or override a catalog name.
        if 0 < len(names) <= 32 and all(re.fullmatch(r"[a-z][a-z0-9_]{0,63}", n)
                                         and not _valid_name(n) for n in names):
            error.unbound_tables = names
        raise error
    return _resolve_names(workspace, names)


def _resolve_names(workspace, names):
    wanted = {n.split("_")[0] for n in names}
    ctx, files = _catalog(workspace, documents=True)
    refs = {r["tableName"]: r["tableRef"] for r in _names(workspace, files, _refs(ctx, files), wanted)}
    # Header-qualified aliases keep the verified workbook, sheet and original alias intact.
    for name in names:
        match = re.fullmatch(r"(t[1-9][0-9]*_s[1-9][0-9]*)_h([1-9][0-9]{0,4})", name)
        if match and match[1] in refs and int(match[2]) <= 50000:
            base, _, sheet = refs[match[1]].rsplit(":", 2)
            refs[name] = f"{base}:{match[2]}:{sheet}"
    refs.update({n: "result:" + n for n in _results()})
    if not all(n in refs for n in names):
        raise AnalysisError("DATASET_NOT_FOUND", "Unknown tableName in this snapshot. Check analysis_catalog")
    return {n: refs[n] for n in names}


def get(name, *, workspace="."):
    """Load a catalog table as a verified Polars DataFrame."""
    if not isinstance(name, str) or not _valid_name(name):
        raise AnalysisError("INVALID_REQUEST", "Expected a catalog tableName")
    ref = _resolve_names(workspace, [name])[name]
    return read_table(ref, workspace=workspace)


def sql(statement, *, workspace=".", parameters=None, max_rows=1000):
    """One bounded DuckDB SELECT over catalog tables, returning Polars."""
    from .engine import query
    refs = bindings(workspace, statement)
    ctx, _ = _catalog(workspace, documents=True)
    frames = {key: prepare_table(ctx, ref)[0]() for key, ref in refs.items()}
    return pl.from_arrow(query(statement, tables=frames, parameters=parameters, max_rows=max_rows))


def _valid_name(name):
    return re.fullmatch(r"t[1-9][0-9]*(?:_s[1-9][0-9]*(?:_h[1-9][0-9]{0,4})?)?|r_[0-9a-f]{20}", name)


def _results():
    # Provided by the task MCP server, never from tool arguments or a workspace index.
    return json.loads(os.environ.get("SDK_RESULT_TABLES", "{}"))


def _scope(ctx):
    return sha256(CACHE_VERSION + (ctx.workspace / "input/manifest.json").read_bytes()).hexdigest()


def _result(ctx, name):
    raw, item = _verified_result_bytes(ctx, name)
    return pl.scan_parquet(raw, parallel="none"), item


def _verified_result_bytes(ctx, name):
    item = _results().get(name)
    if not item or item["scope"] != _scope(ctx) or not re.fullmatch("[a-f0-9]{64}", item["digest"]):
        raise AnalysisError("DATASET_NOT_FOUND", "Result expired. Check analysis_catalog")
    for source in item["inputs"]:
        bound = ctx._files.get(source)
        if not bound:
            raise AnalysisError("EVIDENCE_UNBOUND", "Source is no longer mounted")
        _verify(_safe_path(ctx.workspace, source), bound.size, bound.sha256)
    for path, digest in item["outputs"].items():
        prefix = "work" if path.startswith("work/") else "output"
        target = _safe_path(ctx.workspace, path, prefix)
        if not target.is_file() or target.stat().st_size > 2097152:
            raise AnalysisError("SCHEMA_MISMATCH", "Source result unavailable")
        with target.open("rb") as stream:
            if file_digest(stream, "sha256").hexdigest() != digest:
                raise AnalysisError("SCHEMA_MISMATCH", "A source result changed. Recompute the query")
    # Pin bytes before handing them to the Parquet reader. Never scan a mutable path.
    path = _safe_path(ctx.workspace, "work/analysis/cache/" + item["digest"] + ".parquet", "work")
    if not path.is_file():
        raise AnalysisError("DATASET_NOT_FOUND", "Result cache unavailable")
    with path.open("rb") as stream:
        raw = stream.read(LIMIT + 1)
    if len(raw) > 2097152 or sha256(raw).hexdigest() != item["digest"]:
        raise AnalysisError("SCHEMA_MISMATCH", "Result cache changed. Recompute the query")
    return raw, item


def register_result(ctx, rows, refs, output):
    """Keep typed results in a bounded, task-local scratch area. Never publish the cache."""
    if not rows.num_columns or rows.nbytes > LIMIT or (ctx.workspace / output["path"]).stat().st_size > 2097152:
        return
    import pyarrow.parquet as pq
    from tempfile import NamedTemporaryFile
    sources, outputs = set(), {output["path"]:output["sha256"]}
    registry = _results()
    by_ref = {value:key for key, value in inventory(ctx.workspace).items()}
    for ref in refs:
        if ref.startswith("result:") and ref[7:] in registry:
            parent = registry[ref[7:]]
            sources.update(parent["inputs"])
            outputs.update(parent["outputs"])
        elif ref.startswith("tbl:") and ":".join(ref.split(":")[:2]) in by_ref:
            sources.add(by_ref[":".join(ref.split(":")[:2])])
        else:
            sources.add(ctx.dataset(ref).path)
    buf = BytesIO()
    pq.write_table(rows, buf, compression="zstd", row_group_size=4096)
    raw = buf.getvalue()
    digest = sha256(raw).hexdigest()
    item = dict(scope=_scope(ctx), digest=digest, inputs=sorted(sources), outputs=outputs,
                rows=rows.num_rows, fields=[n[:48] for n in rows.column_names[:8]])
    if len(raw) > 2097152 or len(json.dumps(item).encode()) > 4096:
        return
    item["name"] = "r_" + sha256(json.dumps(item, sort_keys=True).encode()).hexdigest()[:20]
    path = _safe_path(ctx.workspace, f"work/analysis/cache/{digest}.parquet", "work")
    path.parent.mkdir(parents=True, exist_ok=True)
    if not path.exists():
        if sum(f.stat().st_size for f in path.parent.glob("*.parquet")) + len(raw) > 4 * LIMIT:
            return
        with NamedTemporaryFile(dir=path.parent) as temp:
            temp.write(raw)
            temp.flush()
            try:
                path.hardlink_to(temp.name)
            except FileExistsError:
                pass  # A concurrent publisher must still pass the digest check below.
    _verify(path, len(raw), digest)
    return item


def scan(name, *, workspace="."):
    """Lazy Polars plan over verified Parquet bytes. Other inputs use the normal reader."""
    if not isinstance(name, str) or not _valid_name(name):
        raise AnalysisError("INVALID_REQUEST", "Expected a catalog tableName")
    ctx, files = _catalog(workspace, documents=True)
    if name.startswith("r_"):
        return _result(ctx, name)[0]
    if "_s" not in name:
        keys = sorted(_refs(ctx, files))
        index = int(name[1:]) - 1
        if index < len(keys):
            path = keys[index]
            bound, fmt, entry = files[path]
            if fmt == "PARQUET" and bound.size:
                if entry:
                    return ctx.scan_dataset(entry.id)
                data = _scan_source(_safe_path(ctx.workspace, path), bound)
                return pl.scan_parquet(data, parallel="none", glob=False, hive_partitioning=False)
    return get(name, workspace=workspace).lazy()
