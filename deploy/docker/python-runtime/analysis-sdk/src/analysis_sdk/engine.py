from collections.abc import Mapping, Sequence
from tempfile import TemporaryDirectory

import duckdb
import polars as pl
import pyarrow as pa

from .errors import AnalysisError


def query(sql: str, *, tables: Mapping[str, pl.DataFrame | pa.Table],
          parameters: Sequence | Mapping | None = None) -> pa.Table:
    """Run one SELECT over explicitly registered in-memory frames and Arrow tables."""
    try:
        with TemporaryDirectory(prefix="analysis-sql-") as scratch:
            with duckdb.connect(":memory:", config={
                "threads": "2",
                "memory_limit": "128MB",
                "temp_directory": scratch,
                "max_temp_directory_size": "128MB",
                "autoinstall_known_extensions": "false",
                "autoload_known_extensions": "false",
                "python_enable_replacements": "false",
            }) as connection:
                connection.execute("SET enable_external_access = false")
                connection.execute("SET lock_configuration = true")
                statements = connection.extract_statements(sql)
                if len(statements) != 1 or statements[0].type != duckdb.StatementType.SELECT:
                    raise AnalysisError("SQL_EXECUTION_ERROR", "Expected one SELECT statement")
                for name, table in tables.items():
                    if isinstance(table, pl.DataFrame):
                        table = table.to_arrow()
                    if not isinstance(table, pa.Table):
                        raise AnalysisError("SCHEMA_MISMATCH", f"Expected an Arrow or Polars table: {name}")
                    connection.register(name, table)
                return connection.sql(sql, params=parameters).to_arrow_table()
    except (duckdb.OutOfMemoryException, MemoryError) as error:
        raise AnalysisError("RESOURCE_LIMIT", str(error)) from error
    except duckdb.Error as error:
        raise AnalysisError("SQL_EXECUTION_ERROR", str(error)) from error
