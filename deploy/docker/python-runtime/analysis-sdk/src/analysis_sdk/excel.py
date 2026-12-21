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


def _inspect(name, sheet, header_row, workspace, consume=None):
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
                           header_row=header_row, list_sheets=sheet is None, all_sheets=False, max_rows=20000)
    try:
        if consume is None:
            return dict(reader.analyze(args), path=bound.path, **_version(bound.path))
        with path.open("rb") as source:
            read = reader.read_xlsx if path.suffix.lower() == ".xlsx" else reader.read_xls
            return read(source, args, consume)
    except (reader.WorkbookError, BadZipFile, OSError, ValueError, pl.exceptions.PolarsError) as exc:
        raise AnalysisError("SCHEMA_MISMATCH", "Check worksheet name, header row and workbook format") from exc


def workbook(name, *, sheet=None, header_row=1, workspace="."):
    """Return sheet/header inventory or one sheet's bounded column statistics."""
    return _inspect(name, sheet, header_row, workspace)


def read_sheet(name, sheet, *, header_row=1, workspace="."):
    """Read one named worksheet as Polars. Exclude XLSX formulas and errors."""
    def frame(book, names, args, rows, policy):
        if sheet not in names:
            raise AnalysisError("SCHEMA_MISMATCH", "Select an exact sheet name from workbook()")
        data = rows(book, sheet, header_row)
        try:
            header = list(next(data, ()))
            while header and header[-1][0] == "blank":
                header.pop()
            columns = [str(v) if v is not None else "" for _, v in header]
            if not columns or not all(c.strip() for c in columns) or len(set(columns)) != len(columns):
                raise AnalysisError("SCHEMA_MISMATCH", "Select a header row with unique nonempty names")
            if len(columns) > 256:
                raise AnalysisError("RESOURCE_LIMIT", "Sheet exceeds 256 columns")
            records = []
            for index, row in enumerate(islice(data, 50001)):
                if index >= 50000:
                    raise AnalysisError("RESOURCE_LIMIT", "Sheet exceeds 50000 rows")
                if any(kind != "blank" for kind, _ in row[len(columns):]):
                    raise AnalysisError("SCHEMA_MISMATCH", "Row exceeds header width")
                values = [None if kind in ("error", "formula") else v for kind, v in row[:len(columns)]]
                records.append(values + [None] * (len(columns) - len(values)))
            return pl.DataFrame(records, schema=columns, orient="row", infer_schema_length=None)
        finally:
            data.close()
    return _inspect(name, sheet, header_row, workspace, frame)
