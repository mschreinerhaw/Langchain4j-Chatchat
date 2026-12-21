"""Task-local table references. Resolve from the current verified inventory on every call."""
from hashlib import sha256
from io import BytesIO
import json
import os
import socket
import struct

import polars as pl

from .errors import AnalysisError
from .files import _catalog, _resolve, read_file

BOOKS = {"XLS", "XLSX", "EXCEL"}
FLAT_FORMATS = {"CSV", "PARQUET", "JSON_LINES", "JSONL", "JSON"}
FORMATS = BOOKS | FLAT_FORMATS
LIMIT = 8 * 1024 * 1024


def _key(ctx, bound):
    identity = [ctx.snapshot_id, bound.path, bound.object_version, bound.sha256]
    return "tbl:" + sha256(json.dumps(identity).encode()).hexdigest()[:32]


def inventory(workspace):
    ctx, files = _catalog(workspace, documents=True)
    return {path: _key(ctx, bound) for path, (bound, fmt, entry) in files.items()
            if fmt in FORMATS and (not entry or entry.status not in
                                   {"FAILED", "MISSING", "UNAVAILABLE", "SOURCE_INCOMPLETE"})}


def attach_sheets(summary, workspace, header):
    base = inventory(workspace).get(summary["path"])
    if not base:
        return
    for item in summary.get("profiles", summary.get("headerSamples", [summary])):
        if "sheet" in item:
            item["tableRef"] = f"{base}:{header}:{item['sheet']}"


def receipt_bytes(key, value=None):
    """Private, bounded MCP channel. Only SDK-generated keys and receipts."""
    with socket.socket(fileno=os.dup(3)) as sock:
        if value is not None:
            if len(value) <= 8192:
                sock.sendall(b"P" + key + struct.pack(">I", len(value)) + value)
            return
        sock.sendall(b"G" + key)
        with sock.makefile("rb") as stream:
            size, = struct.unpack(">I", stream.read(4))
            if size > 8192:
                raise AnalysisError("RESOURCE_LIMIT", "Invalid receipt size")
            return stream.read(size)


def _cached(key, load):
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
                        return pl.read_ipc(BytesIO(raw)), True
                    except (pl.exceptions.PolarsError, OSError, ValueError):
                        pass
        frame = load()
        if frame.estimated_size() <= LIMIT:
            try:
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
    if not ref.startswith("tbl:") or any(e.id == ref for e in ctx.list_datasets()):
        ctx.verify_snapshot(ref)
        return ctx.load_dataset(ref), ctx.evidence(ref)
    parts = ref.split(":", 3)
    name = next((p for p, k in inventory(ctx.workspace).items() if k == ":".join(parts[:2])), None)
    if not name:
        raise AnalysisError("DATASET_NOT_FOUND", "Unknown or stale tableRef. Check mounted files.")
    _, bound, fmt, entry = _resolve(name, ctx.workspace, False, documents=True)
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
    key = sha256(scope + ref.encode()).digest()
    frame, hit = _cached(key, load)
    evidence.update(rowCount=frame.height, cacheHit=hit)
    return frame, evidence
