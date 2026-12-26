"""Read only registered task inputs. Samples are not authoritative dataset profiles."""
from decimal import Decimal
import codecs
import hashlib
import csv
import io
import math
import re
import json
from itertools import islice
from functools import lru_cache
from pathlib import Path, PurePosixPath

import polars as pl

from .context import AnalysisContext, _decode, _object, _reject_number, _safe_path, _verify
from .errors import AnalysisError

_FORMATS = {"csv": "CSV", "tsv": "TSV", "json": "JSON", "jsonl": "JSONL",
            "ndjson": "JSONL", "parquet": "PARQUET", "arrow": "ARROW", "ipc": "ARROW",
            "feather": "ARROW", "xlsx": "XLSX"}
_SAMPLE_BYTES = 1024 * 1024
_BOMS = ((codecs.BOM_UTF32_LE, "utf-32"), (codecs.BOM_UTF32_BE, "utf-32"),
         (codecs.BOM_UTF8, "utf-8-sig"), (codecs.BOM_UTF16_LE, "utf-16"),
         (codecs.BOM_UTF16_BE, "utf-16"))


def _catalog(workspace, *, documents=False):
    ctx = AnalysisContext._open(Path(workspace).resolve(), None, transport_only=True)
    datasets = {entry.path: entry for entry in ctx.list_datasets()}
    metadata = {entry.context_path for entry in datasets.values()}
    files = {}
    for path, bound in ctx._files.items():
        entry = datasets.get(path)
        fmt = entry.format if entry else _FORMATS.get(PurePosixPath(path).suffix.lower()[1:])
        if documents and not fmt and PurePosixPath(path).suffix.lower() in (".md", ".txt"):
            fmt = "TEXT"
        if documents and not fmt and PurePosixPath(path).suffix.lower() == ".xls":
            fmt = "XLS"
        if fmt and path not in metadata and path != "input/manifest.json" and not path.endswith("/data-supply-manifest.json"):
            files[path] = (bound, fmt, entry)
    return ctx, files


def _version(path):
    # Only the platform-generated parent marker carries ordering metadata.
    match = re.fullmatch(
        r"input/data/\d+/selected-v([1-9]\d?)-of-([1-9]\d?)-created-"
        r"(\d{4}-\d\d-\d\dT\d\d)-(\d\d)-(\d\d(?:\.\d+)?Z)/[^/]+", path)
    if not match or int(match[1]) > int(match[2]):
        return {}
    return {"selectedVersion": int(match[1]), "selectedCount": int(match[2]),
            "createdUtc": f"{match[3]}:{match[4]}:{match[5]}"}


def list_files(*, workspace: str | Path = ".", documents=False) -> list[dict]:
    """List mounted tabular inputs without opening their contents."""
    _, files = _catalog(workspace, documents=documents)
    return [{"path": path, **_version(path), "format": fmt, "bytes": bound.size, "sha256Prefix": bound.sha256[:16],
             **({"rowCount": entry.row_count, "skipDataRead": entry.skip_data_read} if entry else {}),
             "status": entry.status if entry else "MOUNTED"}
            for path, (bound, fmt, entry) in files.items()]


def _resolve(name, workspace, allow_partial, *, documents=False):
    ctx, files = _catalog(workspace, documents=documents)
    name = str(name)
    if not name or any(c in name for c in ("\\", ":", "\0")):
        raise AnalysisError("DATASET_NOT_FOUND", "Use a file name or an exact input/ path")
    if "/" not in name:
        matches = [path for path in files if PurePosixPath(path).name == name]
        if len(matches) > 1:
            # Use only this validated catalog, never a directory scan or an inferred latest file.
            pair = _version_pair([{"path": path, **_version(path)} for path in files])
            options = {"matches": len(matches)}
            if pair and set(pair) == set(matches):
                options["comparison"] = {"operation": "compare"}
            options["paths"] = matches[:3]
            if len(json.dumps(options, ensure_ascii=False).encode()) > 768:
                del options["paths"]
            raise AnalysisError("AMBIGUOUS_FILE", "Use an exact path from list_files(). "
                                + json.dumps(options, ensure_ascii=False))
        if matches:
            name = matches[0]
    if name not in files:
        raise AnalysisError("DATASET_NOT_FOUND", "Unknown input. Use list_files() for authorized paths")
    bound, fmt, entry = files[name]
    if entry and entry.status in ("FAILED", "MISSING", "UNAVAILABLE"):
        raise AnalysisError("DATASET_NOT_FOUND", entry.status)
    if entry and entry.status == "SOURCE_INCOMPLETE" and not allow_partial:
        raise AnalysisError("DATASET_INCOMPLETE", entry.status)
    path = _safe_path(ctx.workspace, name)
    _verify(path, bound.size, bound.sha256)
    return path, bound, fmt, entry


def resolve_file(name: str | Path, *, workspace: str | Path = ".") -> Path:
    """Return a verified Path for custom readers. Ambiguous basenames are refused."""
    return _resolve(name, workspace, False)[0]


def _encoding(path, requested):
    if requested is not None:
        if not isinstance(requested, str) or requested.lower() not in (
                "utf-8", "utf-8-sig", "utf-16", "utf-32", "gbk", "gb18030", "big5"):
            raise AnalysisError("UNSUPPORTED_ENCODING", "Use UTF-8, UTF-16/32 with BOM, GBK, GB18030 or Big5")
        return requested.lower()
    with path.open("rb") as stream:
        sample = stream.read(65536)
    for mark, encoding in _BOMS:
        if sample.startswith(mark):
            return encoding
    if b"\0" not in sample:
        for encoding in ("utf-8", "gb18030"):
            try:
                codecs.getincrementaldecoder(encoding)().decode(sample, final=len(sample) == path.stat().st_size)
                return encoding
            except UnicodeError:
                continue
    raise AnalysisError("UNSUPPORTED_ENCODING", "Cannot identify text encoding. Specify encoding explicitly")


def _prefix(path, encoding, limit):
    if limit is None:
        return path.read_bytes().decode(encoding), False
    with path.open("rb") as stream:
        raw = stream.read(_SAMPLE_BYTES)
    cut = len(raw) < path.stat().st_size
    text = codecs.getincrementaldecoder(encoding)().decode(raw, final=not cut)
    return text, cut


def _delimited(text, fmt, overrides, limit, cut, direct, *, lazy=False):
    if cut:
        text = text[:text.rfind("\n") + 1]
        if not text:
            raise AnalysisError("RESOURCE_LIMIT", "CSV header exceeds preview window")
    separator = "\t" if fmt == "TSV" else ","
    if fmt == "CSV" and any(c in text.partition("\n")[0] for c in ";\t|"):
        try:
            separator = csv.Sniffer().sniff(text[:8192], delimiters=",;\t|").delimiter
        except csv.Error:
            pass
    stream = io.StringIO(text, newline="")
    reader = csv.reader(stream, delimiter=separator, strict=True)
    header = next(reader, [])
    if not header or any(not name for name in header) or len(set(header)) != len(header):
        raise AnalysisError("SCHEMA_MISMATCH", "Missing or duplicate column names")
    if limit is not None:
        end = stream.tell()
        for _ in range(limit):
            try:
                if next(reader, None) is None:
                    break
            except csv.Error:
                if cut:
                    break
                raise
            end = stream.tell()
        text = text[:end]
    if lazy:
        return pl.scan_csv(direct, separator=separator, infer_schema_length=None, glob=False)
    return pl.read_csv(direct or io.BytesIO(text.encode("utf-8")), separator=separator,
                       schema_overrides=overrides, infer_schema_length=None)


def _text_batches(path, bound, fmt, encoding):
    from .context import _scan_source
    import pyarrow as pa
    source = _scan_source(path, bound, verified=True)
    if fmt in ("CSV", "TSV"):
        text, cut = _prefix(path, encoding, 32)
        plan = _delimited(text.removeprefix("\ufeff"), fmt, {}, None, cut, source, lazy=True)
        for batch in plan.collect_batches(chunk_size=16384, engine="streaming"):
            yield pa.Table.from_arrays([col.to_arrow() for col in batch], names=batch.columns)
        return
    stream = source.open("rb") if isinstance(source, Path) else io.BytesIO(source)
    with io.TextIOWrapper(stream, encoding=encoding) as lines:
        while rows := [_decode(line) for line in islice(lines, 4096)]:
            if any(not isinstance(row, dict) for row in rows):
                raise ValueError("Expected object records")
            rows[0] = dict.fromkeys(key for row in rows for key in row) | rows[0]
            frame = pl.from_dicts(rows, infer_schema_length=None)
            yield pa.Table.from_arrays([col.to_arrow() for col in frame], names=frame.columns)


def _json_rows(text, fmt, limit, cut):
    if fmt != "JSON":
        if cut:
            text = text[:text.rfind("\n") + 1]
            if not text.strip():
                raise AnalysisError("RESOURCE_LIMIT", "JSONL record exceeds preview window")
        return [_decode(line) for line in islice(io.StringIO(text), limit)]
    if not cut:
        value = _decode(text)
        if isinstance(value, dict):
            return [value]
        if not isinstance(value, list):
            raise ValueError("Expected a JSON object or array")
        return value[:limit]
    decoder = json.JSONDecoder(object_pairs_hook=_object, parse_constant=_reject_number,
                               parse_float=Decimal)
    rest = text.lstrip()
    rows = []
    if rest.startswith("["):
        rest = rest[1:].lstrip()
        for _ in range(limit):
            try:
                row, end = decoder.raw_decode(rest)
            except json.JSONDecodeError:
                break
            rows.append(row)
            rest = rest[end:].lstrip()
            if not rest.startswith(","):
                break
            rest = rest[1:].lstrip()
    if not rows:
        raise AnalysisError("RESOURCE_LIMIT", "JSON record exceeds preview window")
    return rows


def _read(path, fmt, overrides, *, fields=(), limit=None, encoding=None):
    if fmt in ("CSV", "TSV", "JSON", "JSON_LINES", "JSONL"):
        encoding = _encoding(path, encoding)
        if fmt in ("CSV", "TSV"):
            direct = path if limit is None and encoding in ("utf-8", "utf-8-sig") else None
            text, cut = _prefix(path, encoding, 32 if direct else limit)
            return _delimited(text.removeprefix("\ufeff"), fmt, overrides, limit, cut, direct), encoding
        if fmt != "JSON" and limit is None:
            with path.open(encoding=encoding) as stream:
                rows = [_decode(line) for line in stream]
        else:
            text, cut = _prefix(path, encoding, limit)
            rows = _json_rows(text.removeprefix("\ufeff"), fmt, limit, cut)
        if any(not isinstance(row, dict) for row in rows):
            raise ValueError("Expected object records")
        if not rows:
            return pl.DataFrame(schema={**dict.fromkeys(fields, pl.Null), **overrides}), encoding
        rows[0] = dict.fromkeys(key for row in rows for key in row) | rows[0]
        return pl.from_dicts(rows, schema_overrides=overrides, infer_schema_length=None), encoding
    if encoding is not None:
        raise ValueError("Text encoding is not applicable to this format")
    if fmt == "PARQUET":
        return pl.read_parquet(path, parallel="none", n_rows=limit), None
    if fmt in ("XLSX", "EXCEL"):
        if limit is None:
            return pl.read_excel(path, engine="openpyxl", schema_overrides=overrides), None
        import openpyxl
        book = openpyxl.load_workbook(path, read_only=True, data_only=True, keep_links=False)
        try:
            rows = book.worksheets[0].iter_rows(values_only=True, max_row=limit+1, max_col=256)
            header = list(next(rows, ()))
            while header and header[-1] is None:
                header.pop()
            if not header or None in header or len(set(header)) != len(header):
                raise AnalysisError("SCHEMA_MISMATCH", "Missing or duplicate column names")
            return pl.DataFrame([row[:len(header)] for row in rows], schema=list(map(str, header)), orient="row"), None
        finally:
            book.close()
    if fmt == "ARROW":
        return pl.read_ipc(path, n_rows=limit), None
    raise AnalysisError("UNSUPPORTED_FORMAT", "Unknown input format")


def _load(path, fmt, size, row_count, fields, encoding, overrides, limit):
    try:
        if size == row_count == 0:
            frame = pl.DataFrame(schema={**dict.fromkeys(fields, pl.Null), **overrides})
        else:
            frame, encoding = _read(path, fmt, overrides, fields=fields,
                                    limit=limit, encoding=encoding)
        if row_count is not None and limit is None and row_count != frame.height:
            raise AnalysisError("SCHEMA_MISMATCH", "Dataset row count differs from the inventory")
        if overrides.keys() - set(frame.columns):
            raise AnalysisError("FIELD_NOT_FOUND", "Unknown column in schema_overrides")
        return frame.cast(overrides) if overrides else frame, encoding
    except UnicodeDecodeError as error:
        raise AnalysisError("UNSUPPORTED_ENCODING",
                            f"Invalid {error.encoding} bytes. Check BOM or specify encoding in read_file().") from error
    except json.JSONDecodeError as error:
        raise AnalysisError("SCHEMA_MISMATCH",
                            f"Invalid {fmt} record at column {error.colno}. Check JSON versus JSONL.") from error
    except csv.Error as error:
        raise AnalysisError("SCHEMA_MISMATCH", "Malformed delimited record. Check quoting and delimiter.") from error
    except (ValueError, OSError, pl.exceptions.PolarsError, RecursionError) as error:
        raise AnalysisError("SCHEMA_MISMATCH", f"Cannot read input as {fmt} ({type(error).__name__})") from error


def read_file(name: str | Path, *, workspace: str | Path = ".", encoding: str | None = None,
              schema_overrides=None, allow_partial: bool = False, sheet: str | None = None,
              header_row: int = 1) -> pl.DataFrame:
    """Read a mounted file as Polars. For Excel supply an exact sheet name."""
    if sheet is not None:
        if not isinstance(sheet, str) or not sheet or encoding is not None or schema_overrides is not None or allow_partial:
            raise AnalysisError("INVALID_REQUEST", "For Excel use read_file(name, sheet='...', header_row=1)")
        from .excel import read_sheet
        return read_sheet(name, sheet, header_row=header_row, workspace=workspace)
    if header_row != 1:
        raise AnalysisError("INVALID_REQUEST", "header_row requires a sheet name")
    path, bound, fmt, entry = _resolve(name, workspace, allow_partial)
    return _load(path, fmt, bound.size, entry.row_count if entry else None,
                 entry.fields if entry else (), encoding, dict(schema_overrides or {}), None)[0]


def _cell(value):
    if value is None or isinstance(value, (int, bool)):
        return value
    if isinstance(value, float):
        return value if math.isfinite(value) else str(value)
    if isinstance(value, (dict, list, bytes)):
        return f"<{type(value).__name__}: {len(value)}>"
    return str(value)[:120]


def _content_outline(item, workspace):
    # Only selected, small, transport-bound artifacts. Return shape, never sample values.
    try:
        text = file_content(item["path"], workspace=workspace)["text"]
        if item["format"] == "TEXT":
            return {"lines": len(text.splitlines())}
        value = _decode(text)
        if isinstance(value, dict):
            return {"keyCount": len(value), "keys": [key[:40] for key in islice(value, 8)]}
        if isinstance(value, list):
            outline = {"items": len(value)}
            if value and all(isinstance(row, dict) for row in value):
                fields = [key for key in islice(value[0], 12) if len(key) <= 48 and all(
                    key in row and not isinstance(row[key], (dict, list)) for row in value)]
                if fields:
                    outline["sharedFields"] = fields
            return outline
        return {"scalar": True}
    except (AnalysisError, OSError, ValueError, RecursionError):
        return None


def file_content(name, *, workspace="."):
    """Return complete bounded UTF-8 content, preserving nested JSON and numeric spelling."""
    if re.fullmatch(r"input/data/[0-9]+/data-supply-manifest\.json", str(name)):
        # The inventory is readable metadata only. Keep it out of table discovery.
        root = Path(workspace).resolve()
        ctx = AnalysisContext.from_task(root)
        bound = ctx._files.get(str(name))
        if bound is None:
            raise AnalysisError("DATASET_NOT_FOUND", "Supply inventory is not mounted at this path")
        path, fmt = _safe_path(root, bound.path), "JSON"
        if bound.size > 6144:
            raise AnalysisError("RESOURCE_LIMIT", "Large supply inventory. Use analysis_catalog or read with pagination.")
    else:
        path, bound, fmt, _ = _resolve(name, workspace, False, documents=True)
    if fmt not in ("JSON", "TEXT") or bound.size > 6144:
        raise AnalysisError("RESOURCE_LIMIT", "Content requires JSON, MD or TXT up to 6144 bytes")
    with path.open("rb") as handle:
        raw = handle.read(6145)
    if len(raw) != bound.size or hashlib.sha256(raw).hexdigest() != bound.sha256:
        raise AnalysisError("SCHEMA_MISMATCH", "Snapshot changed")
    try:
        text = raw.decode("utf-8-sig")
    except UnicodeError:
        raise AnalysisError("UNSUPPORTED_ENCODING", "Content requires UTF-8") from None
    return {"path": bound.path, **_version(bound.path), "bytes": bound.size, "sha256": bound.sha256,
            "format": fmt, "complete": True, "text": text}


def preview_file(name: str | Path, *, workspace: str | Path = ".",
                 encoding: str | None = None, rows: int = 3) -> dict:
    """Inspect up to 32 sample records. Inferred types apply only to that sample."""
    if type(rows) is not int or not 0 <= rows <= 10:
        raise AnalysisError("INVALID_REQUEST", "rows must be between 0 and 10")
    path, bound, fmt, entry = _resolve(name, workspace, False)
    if encoding is not None and not isinstance(encoding, str):
        raise AnalysisError("UNSUPPORTED_ENCODING", "Expected a text encoding")
    # Recheck authorization binding and digest even on hits. Keep only bounded
    # serialized previews, never a frame or a caller-mutable result.
    return json.loads(_preview(path, bound.path, bound.object_version, bound.sha256,
                               bound.size, fmt, entry.row_count if entry else None,
                               entry.fields if entry else (), encoding, rows))


@lru_cache(maxsize=16)
def _preview(path, relative, version, digest, size, fmt, row_count, fields, encoding, rows):
    frame, encoding = _load(path, fmt, size, row_count, fields, encoding, {}, 32)
    result = {"path": relative, **_version(relative), "sha256Prefix": digest[:16], "sha256": digest, "format": fmt, "encoding": encoding, "bytes": size,
              "sampleRows": frame.height, "fields": [], "rows": [], "truncated": False}
    for name, dtype in frame.schema.items():
        if len(name) > 120 or len(result["fields"]) >= 32:
            result["truncated"] = True
            break
        result["fields"].append({"name": name, "type": str(dtype)[:64]})
    width = len(result["fields"])
    if width:
        for row in frame.select(frame.columns[:width]).head(rows).iter_rows():
            if any(isinstance(v, (dict, list, bytes)) or len(str(v)) > 120 for v in row):
                result["truncated"] = True
            result["rows"].append([_cell(value) for value in row])
    while len(json.dumps(result, ensure_ascii=False).encode()) > 6144:
        result["truncated"] = True
        if result["rows"]:
            result["rows"].pop()
        elif result["fields"]:
            result["fields"].pop()
        else:
            raise AnalysisError("RESOURCE_LIMIT", "File path exceeds preview limit")
    return json.dumps(result, ensure_ascii=False)


def first_row(file_or_frame, *, workspace=".", encoding=None):
    """First record as a named dict, or None. Reuse a loaded Polars frame if supplied."""
    if isinstance(file_or_frame, pl.DataFrame):
        frame = file_or_frame
    else:
        path, bound, fmt, entry = _resolve(file_or_frame, workspace, False)
        frame, _ = _load(path, fmt, bound.size, entry.row_count if entry else None,
                         entry.fields if entry else (), encoding, {}, 1)
    return frame.row(0, named=True) if frame.height else None


def field_stats(file_or_frame, *, columns=None, workspace=".", encoding=None):
    """Full-frame counts (distinct excludes nulls), plus numeric min, max and mean."""
    frame = (file_or_frame if isinstance(file_or_frame, pl.DataFrame)
             else read_file(file_or_frame, workspace=workspace, encoding=encoding))
    names = frame.columns if columns is None else [columns] if isinstance(columns, str) else list(columns)
    if any(name not in frame.columns for name in names):
        raise AnalysisError("FIELD_NOT_FOUND", "Use column names from the file schema")
    stats = {}
    for name in names:
        col = frame[name]
        item = {"type": str(col.dtype), "nulls": col.null_count()}
        item["distinct"] = None if col.dtype.is_nested() else col.n_unique() - int(item["nulls"] > 0)
        if col.dtype.is_numeric():
            item.update(min=_cell(col.min()), max=_cell(col.max()), mean=_cell(col.mean()))
        stats[name] = item
    return {"rowCount": frame.height, "fields": stats}


def _sample(row):
    truncated = False
    if row is not None:
        truncated = any(isinstance(v, (dict, list, bytes)) or len(str(v)) > 120 for v in row.values())
        row = {k: _cell(v) for k, v in row.items()}
    return {"firstRow": row, "truncated": truncated}


def _summary(name, workspace):
    path, bound, fmt, entry = _resolve(name, workspace, False)
    frame, encoding = _load(path, fmt, bound.size, entry.row_count if entry else None,
                            entry.fields if entry else (), None, {}, None)
    return {"path": bound.path, **_version(bound.path), "sha256": bound.sha256, "bytes": bound.size,
            "encoding": encoding, "rowCount": frame.height, **_sample(first_row(frame)),
            "fields": {k: str(v) for k, v in frame.schema.items()}}


def _version_pair(files):
    """Only the two unambiguous endpoints of one Java-selected version pair."""
    versions = sorted((f for f in files if "selectedVersion" in f), key=lambda f: f["selectedVersion"])
    if len(versions) != 2 or [(v["selectedVersion"], v["selectedCount"]) for v in versions] != [(1, 2), (2, 2)]:
        return None
    a, b = versions
    if PurePosixPath(a["path"]).name != PurePosixPath(b["path"]).name:
        return None
    return a["path"], b["path"]


def compare_files(left=None, right=None, *, workspace="."):
    """Compare exact inputs in argument order. Content equality uses the entire file digest."""
    if left is None and right is None:
        pair = _version_pair(list_files(workspace=workspace))
        if not pair:
            raise AnalysisError("DISTINCT_FILES_REQUIRED", "No unique mounted version pair. Use two exact paths from list_files().")
        left, right = pair
    elif left is None or right is None:
        raise AnalysisError("DISTINCT_FILES_REQUIRED", "Supply both paths or omit both for one mounted version pair.")
    a = _summary(left, workspace)
    b = _summary(right, workspace)
    if a["path"] == b["path"]:
        raise AnalysisError("DISTINCT_FILES_REQUIRED", "Choose two different paths from list_files()")
    old, new = a["fields"], b["fields"]
    return {"left": a, "right": b, "identicalContent": a["sha256"] == b["sha256"],
            "rowCountDelta": b["rowCount"] - a["rowCount"],
            "added": [k for k in new if k not in old], "removed": [k for k in old if k not in new],
            "typeChanges": {k: [old[k], new[k]] for k in old if k in new and old[k] != new[k]}}
