"""Task-local analysis of Runtime OS snapshots."""
from .context import AnalysisContext, AnalysisError, Dataset
from .engine import query
from .tables import read_table, sql, catalog
from .excel import workbook, read_sheet
from .files import list_files, resolve_file, preview_file, file_content, read_file, first_row, field_stats, compare_files
from . import charts
from .report import Report

__version__ = "0.1.0"
__all__ = ["AnalysisContext", "AnalysisError", "Dataset", "query", "sql", "catalog", "tables", "read_table", "Report", "charts",
           "list_files", "resolve_file", "preview_file", "workbook", "read_sheet", "file_content", "read_file", "first_row", "field_stats", "compare_files"]
