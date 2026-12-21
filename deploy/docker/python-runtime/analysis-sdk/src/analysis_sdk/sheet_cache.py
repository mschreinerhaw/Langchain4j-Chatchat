"""One process, one immutable input scope. No filesystem cache shared with scripts."""
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from threading import Lock
from time import perf_counter_ns
from zipfile import ZipFile

import openpyxl
import polars as pl

from .files import _resolve
from .errors import AnalysisError

_LOCK = Lock()
_CACHE = {}
_LIMIT = 8 * 1024 * 1024


def _identity(name, sheet, header, workspace):
    path, bound, fmt, _ = _resolve(name, workspace, False, documents=True)
    root = Path(workspace).resolve()
    scope = sha256((root / "input/manifest.json").read_bytes()).hexdigest()
    return (root, scope, bound.path, bound.object_version, bound.sha256, sheet, header,
            "whole-sheet-v1", openpyxl.__version__, pl.__version__), path


def read_cached(name, sheet, header, workspace, read, metrics=None):
    if type(header) is not int or not 1 <= header <= 50000 or not isinstance(sheet, str) or not sheet:
        raise AnalysisError("INVALID_REQUEST", "Expected sheet and one-based header row")
    stats = metrics if metrics is not None else {}
    with _LOCK:
        t = perf_counter_ns()
        key, path = _identity(name, sheet, header, workspace)
        stats.update(verifyNs=perf_counter_ns()-t, hit=False)
        if key in _CACHE:
            data, digest, schema, count = _CACHE[key]
            if sha256(data).hexdigest() == digest:
                t = perf_counter_ns()
                frame = pl.read_parquet(BytesIO(data), parallel="none")
                if frame.schema == schema and frame.height == count:
                    stats.update(hit=True, readNs=perf_counter_ns()-t, bytes=len(data), sha256=digest)
                    return frame
            del _CACHE[key]
        eligible = {}
        t = perf_counter_ns()
        frame = read(name, sheet, header_row=header, workspace=workspace, eligibility=eligible)
        stats["parseNs"] = perf_counter_ns()-t
        if (not eligible.get("ok") or path.suffix.lower() != ".xlsx" or not frame.height
                or frame.estimated_size() > _LIMIT):
            stats["fallback"] = "unsupported_or_ambiguous"
            return frame
        with ZipFile(path) as archive:
            # Conservative across the workbook. Never rely on cached formula values.
            for part in archive.namelist():
                if part.startswith("xl/worksheets/") and part.endswith(".xml"):
                    if b"mergeCell" in archive.read(part):
                        stats["fallback"] = "merged"
                        return frame
        t = perf_counter_ns()
        buf = BytesIO()
        frame.write_parquet(buf)
        data = buf.getvalue()
        if len(data) > _LIMIT or not pl.read_parquet(BytesIO(data)).equals(frame):
            stats["fallback"] = "roundtrip_or_size"
            return frame
        if _identity(name, sheet, header, workspace)[0] != key:
            raise AnalysisError("SCHEMA_MISMATCH", "Input changed during conversion")
        digest = sha256(data).hexdigest()
        while _CACHE and (len(_CACHE) >= 4 or sum(len(v[0]) for v in _CACHE.values()) + len(data) > _LIMIT):
            del _CACHE[next(iter(_CACHE))]
        _CACHE[key] = data, digest, frame.schema, frame.height
        stats.update(convertNs=perf_counter_ns()-t, bytes=len(data), sha256=digest,
                     rows=frame.height, columns=frame.width)
        return frame
