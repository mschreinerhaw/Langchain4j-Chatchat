"""Task-local analysis of Runtime OS snapshots."""
from .context import AnalysisContext, AnalysisError, Dataset
from .engine import query

__version__ = "0.1.0"
__all__ = ["AnalysisContext", "AnalysisError", "Dataset", "query"]
