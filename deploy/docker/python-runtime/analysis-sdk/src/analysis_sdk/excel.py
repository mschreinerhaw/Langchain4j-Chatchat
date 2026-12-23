"""Use the installed Excel skill reader only for verified mounted snapshots."""
from functools import lru_cache
from importlib.util import module_from_spec, spec_from_file_location
from itertools import islice
from pathlib import Path
from types import SimpleNamespace
from zipfile import BadZipFile

import polars as pl

from .errors import AnalysisError
from .files import _resolve, _version


@lru_cache(maxsize=1)
def _reader():
    # Never import an executable helper from the model's writable workspace.
    root = Path("/opt/runtime-os/coding-node")
    source = Path(__file__).resolve()
    if source.as_posix().endswith("/deploy/docker/python-runtime/analysis-sdk/src/analysis_sdk/excel.py"):
        root = source.parents[6]
    script = root / "coding-agent-node/skills/excel-analysis/scripts/profile_excel.py"
    if not script.is_file():
        raise AnalysisError("INVALID_REQUEST", "Excel skill reader unavailable in this runtime")
    spec = spec_from_file_location("_analysis_excel_reader", script)
    reader = module_from_spec(spec)
    spec.loader.exec_module(reader)
    return reader


def _inspect(name, sheet, header_row, workspace, consume=None, all_sheets=False, inspect_keys=False):
    if type(all_sheets) is not bool or (all_sheets and sheet is not None):
        raise AnalysisError("INVALID_REQUEST", "Choose one sheet or all_sheets")
    if type(header_row) is not int or not 1 <= header_row <= 50000:
        raise AnalysisError("INVALID_REQUEST", "Expected a one-based header row up to 50000")
    if sheet is not None and (not isinstance(sheet, str) or not 1 <= len(sheet) <= 31):
        raise AnalysisError("INVALID_REQUEST", "Expected an exact sheet name")
    path, bound, fmt, _ = _resolve(name, workspace, False, documents=True)
    reader = _reader()
    if path.suffix.lower() not in reader.SUPPORTED or fmt not in ("XLS", "XLSX", "EXCEL"):
        raise AnalysisError("INVALID_REQUEST", "Expected a mounted .xlsx or .xls workbook")
    if bound.size > reader.MAX_FILE_BYTES:
        raise AnalysisError("RESOURCE_LIMIT", "Workbook exceeds 16 MiB")
    args = SimpleNamespace(file=path, expect_sha256=bound.sha256, sheet=sheet,
                           header_row=header_row, list_sheets=sheet is None and not all_sheets, all_sheets=all_sheets, max_rows=20000, inspect_keys=inspect_keys)
    try:
        if consume is None:
            return dict(reader.analyze(args), path=bound.path, **_version(bound.path))
        with path.open("rb") as source:
            read = reader.read_xlsx if path.suffix.lower() == ".xlsx" else reader.read_xls
            return read(source, args, consume)
    except (reader.WorkbookError, BadZipFile, OSError, ValueError, pl.exceptions.PolarsError) as exc:
        raise AnalysisError("SCHEMA_MISMATCH", "Check worksheet name, header row and workbook format") from exc


def workbook(name, *, sheet=None, header_row=1, all_sheets=False, workspace=".", inspect_keys=False):
    """Return sheet/header inventory or one sheet's bounded column statistics."""
    return _inspect(name, sheet, header_row, workspace, all_sheets=all_sheets, inspect_keys=inspect_keys)


def _stream_candidate(path):
    from zipfile import ZipFile
    if path.suffix.lower() != ".xlsx":
        return False
    try:
        with ZipFile(path) as book:
            return any(info.filename.startswith("xl/worksheets/") and info.file_size > 1024 * 1024
                       for info in book.infolist())
    except (BadZipFile, OSError):
        return False


def _read_sheet(name, sheet, *, header_row=1, workspace=".", eligibility=None, consume_batches=None):
    """Read one named worksheet as Polars. Exclude XLSX formulas and errors."""
    def frame(book, names, args, rows, policy):
        if sheet not in names:
            raise AnalysisError("SCHEMA_MISMATCH", "Select an exact sheet name from workbook()")
        if eligibility is not None and policy == "excluded":
            eligibility["ok"] = book[sheet].sheet_state == "visible"
        data = rows(book, sheet, header_row)
        try:
            origin = f"sheet {sheet!r}, headerRow={header_row}"
            header = list(next(data, ()))
            while header and header[-1][0] == "blank":
                header.pop()
            if eligibility is not None and any(kind != "text" for kind, _ in header):
                eligibility["ok"] = False
            columns = [str(v) if v is not None else "" for _, v in header]
            if not columns or not all(c.strip() for c in columns) or len(set(columns)) != len(columns):
                raise AnalysisError("SCHEMA_MISMATCH", f"Select a header row with unique nonempty names ({origin})")
            if len(columns) > 256:
                raise AnalysisError("RESOURCE_LIMIT", "Sheet exceeds 256 columns")
            if consume_batches:
                return consume_batches(_sheet_batches(data, columns, origin))
            records = []
            text_size = 0
            for index, row in enumerate(islice(data, 50001)):
                text_size += sum(len(value) for kind, value in row if kind == "text")
                if (index + 1) * len(columns) > 2_000_000 or text_size > 16_777_216:
                    raise AnalysisError("RESOURCE_LIMIT", "Sheet exceeds materialization budget. Read bounded ranges or stream the original snapshot")
                if index >= 50000:
                    raise AnalysisError("RESOURCE_LIMIT", "Sheet exceeds 50000 rows")
                if any(kind != "blank" for kind, _ in row[len(columns):]):
                    raise AnalysisError("SCHEMA_MISMATCH", f"Row exceeds header width ({origin}). Verify candidateColumns in excel_inspect and use candidateTableName or a tableRef with the actual header row.")
                if eligibility is not None and any(kind in ("error", "formula", "date_or_time") for kind, _ in row):
                    eligibility["ok"] = False
                values = [None if kind in ("error", "formula") else v for kind, v in row[:len(columns)]]
                records.append(values + [None] * (len(columns) - len(values)))
            return pl.DataFrame(records, schema=columns, orient="row", infer_schema_length=None)
        finally:
            data.close()
    return _inspect(name, sheet, header_row, workspace, frame)


def _sheet_batches(data, columns, origin):
    pending = []
    size = 0
    limit = min(4096, 65536 // len(columns))
    for row in data:
        if any(kind != "blank" for kind, _ in row[len(columns):]):
            raise AnalysisError("SCHEMA_MISMATCH", f"Row exceeds header width ({origin}). Verify candidateColumns in excel_inspect and use candidateTableName or a tableRef with the actual header row.")
        values = [None if kind in ("error", "formula") else v for kind, v in row[:len(columns)]]
        size += sum(len(v) for v in values if isinstance(v, str))
        pending.append(values + [None] * (len(columns) - len(values)))
        if len(pending) >= limit or size >= 1048576:
            yield _arrow_batch(pending, columns)
            pending.clear()
            size = 0
    if pending:
        yield _arrow_batch(pending, columns)


def _arrow_batch(rows, columns):
    import pyarrow as pa
    frame = pl.DataFrame(rows, schema=columns, orient="row", infer_schema_length=None)
    return pa.Table.from_arrays([col.to_arrow() for col in frame], names=columns)


def workbook_cells(name, options, *, workspace="."):
    """Bounded physical coordinates. Never evaluate workbook formulas."""
    mode, sheet = options["mode"], options.get("sheet")
    allowed = {"mode", "sheet", "headerRow"}
    if mode == "read":
        allowed.update(("startRow", "endRow", "startColumn", "endColumn"))
        if not sheet or any(type(options[k]) is not int for k in options if k not in ("mode", "sheet")):
            raise AnalysisError("INVALID_REQUEST", "Specify sheet and integer coordinates")
        top, left = options.get("startRow", 1), options.get("startColumn", 1)
        bottom = options.get("endRow", min(top + 9, 50000))
        right = options.get("endColumn", min(left + 7, 256))
        if not (1 <= top <= bottom <= 50000 and 1 <= left <= right <= 256
                and (bottom-top+1)*(right-left+1) <= 200):
            raise AnalysisError("INVALID_REQUEST", "Select an ordered range of up to 200 cells")
    elif mode == "search":
        allowed.add("query")
        query = options.get("query")
        if not isinstance(query, str) or not 1 <= len(query) <= 64:
            raise AnalysisError("INVALID_REQUEST", "Expected 1 to 64 characters")
        query = query.casefold()
    else:
        raise AnalysisError("INVALID_REQUEST", "Unknown workbook operation")
    if set(options) - allowed:
        raise AnalysisError("INVALID_REQUEST", "Unexpected cell options")

    def consume(book, names, args, rows, policy):
        from openpyxl.utils import get_column_letter
        if sheet and sheet not in names:
            raise AnalysisError("SCHEMA_MISMATCH", "Select an exact worksheet")
        result = dict(mode=mode, status="SUCCESS", formulaPolicy=policy)
        if mode == "read":
            data = rows(book, sheet, top)
            records = []
            try:
                for row in islice(data, bottom-top+1):
                    values = []
                    for kind, value in row[left-1:right]:
                        if kind in ("blank", "error", "formula"):
                            value = None
                        elif kind == "date_or_time":
                            value = str(value)
                        values.append(value)
                    records.append(values + [None] * (right-left+1-len(values)))
            finally:
                data.close()
            return dict(result, sheet=sheet, startRow=top, startColumn=left, rows=records)
        matches = []
        if not sheet and len(names) > 16:
            result["status"] = "PARTIAL_SUCCESS"
        for title in ([sheet] if sheet else names[:16]):
            data = rows(book, title, 1)
            try:
                for index, row in enumerate(data, 1):
                    if index > 20000 or len(row) > 256:
                        result["status"] = "PARTIAL_SUCCESS"
                    if index > 20000:
                        break
                    for col, (kind, value) in enumerate(row[:256], 1):
                        if kind in ("blank", "formula", "error") or query not in str(value).casefold():
                            continue
                        if len(matches) == 20:
                            result["status"] = "PARTIAL_SUCCESS"
                            return dict(result, matches=matches)
                        matches.append(dict(sheet=title, cell=get_column_letter(col)+str(index)))
            finally:
                data.close()
                if rows is _reader().xls_rows:
                    book.unload_sheet(title)
        return dict(result, matches=matches)

    return _inspect(name, sheet, 1, workspace, consume)

# Cached bytes never leave this interpreter or enter output/, logs or Session archives.
def read_sheet(name, sheet, *, header_row=1, workspace="."):
    """Read a mounted sheet. Reauthorize even on a process-local cache hit."""
    if not Path("/opt/runtime-os/experiments/excel").is_file():
        return _read_sheet(name, sheet, header_row=header_row, workspace=workspace)
    return _cached_sheet(name, sheet, header_row, workspace)


def _cached_sheet(name, sheet, header_row, workspace, metrics=None):
    from .sheet_cache import read_cached
    return read_cached(name, sheet, header_row, workspace, _read_sheet, metrics)
