"""Read only registered task inputs. Samples are not authoritative dataset profiles."""
from decimal import Decimal
import codecs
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


def _catalog(workspace):
    ctx = AnalysisContext._open(Path(workspace).resolve(), None, transport_only=True)
    datasets = {entry.path: entry for entry in ctx.list_datasets()}
    metadata = {entry.context_path for entry in datasets.values()}
    files = {}
    for path, bound in ctx._files.items():
        entry = datasets.get(path)
        fmt = entry.format if entry else _FORMATS.get(PurePosixPath(path).suffix.lower()[1:])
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


def list_files(*, workspace: str | Path = ".") -> list[dict]:
    """List mounted tabular inputs without opening their contents."""
    _, files = _catalog(workspace)
    return [{"path": path, **_version(path), "format": fmt, "bytes": bound.size, "sha256Prefix": bound.sha256[:16],
             "status": entry.status if entry else "MOUNTED"}
            for path, (bound, fmt, entry) in files.items()]


def _resolve(name, workspace, allow_partial):
    ctx, files = _catalog(workspace)
    name = str(name)
    if not name or any(c in name for c in ("\\", ":", "\0")):
        raise AnalysisError("DATASET_NOT_FOUND", "Use a file name or an exact input/ path")
    if "/" not in name:
        matches = [path for path in files if PurePosixPath(path).name == name]
        if len(matches) > 1:
            raise AnalysisError("AMBIGUOUS_FILE", "Multiple matches. Use an exact path from list_files()")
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


def _delimited(text, fmt, overrides, limit, cut, direct):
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
    return pl.read_csv(direct or io.BytesIO(text.encode("utf-8")), separator=separator,
                       schema_overrides=overrides, infer_schema_length=None)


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
              schema_overrides=None, allow_partial: bool = False) -> pl.DataFrame:
    """Return a Polars DataFrame for an exact mounted path or unique basename."""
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
    result = {"path": relative, **_version(relative), "sha256Prefix": digest[:16], "format": fmt, "encoding": encoding, "bytes": size,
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
