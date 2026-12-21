from collections.abc import Mapping, Sequence
from tempfile import TemporaryDirectory

import duckdb
import polars as pl
import pyarrow as pa

from .errors import AnalysisError


def query(sql: str, *, tables: Mapping[str, pl.DataFrame | pa.Table],
          parameters: Sequence | Mapping | None = None, max_rows: int | None = None) -> pa.Table:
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
                        # The frame export can create a host-sized thread pool inside a PID-limited worker.
                        table = pa.Table.from_arrays([column.to_arrow() for column in table], names=table.columns)
                    if not isinstance(table, pa.Table):
                        raise AnalysisError("SCHEMA_MISMATCH", f"Expected an Arrow or Polars table: {name}")
                    if table.num_columns == 0 and table.num_rows == 0:
                        # A verified empty snapshot may have no observed fields. Preserve its zero rows in SQL.
                        table = pa.table({"__analysis_empty_dataset__": pa.array([], type=pa.int8())})
                    connection.register(name, table)
                result = connection.sql(sql, params=parameters)
                if max_rows is not None:
                    if not 1 <= max_rows <= 10_000:
                        raise AnalysisError("RESOURCE_LIMIT", "Expected an output limit between 1 and 10000 rows")
                    rows = result.limit(max_rows + 1).to_arrow_table()
                    if rows.num_rows > max_rows:
                        raise AnalysisError(
                            "RESOURCE_LIMIT", f"Query output exceeds {max_rows} rows. Check join multiplicity. "
                            "Independent scalar subqueries need no outer FROM. "
                            "Aggregate for totals or use LIMIT for a sample only.")
                    return rows
                return result.to_arrow_table()
    except (duckdb.OutOfMemoryException, MemoryError) as error:
        raise AnalysisError("RESOURCE_LIMIT", str(error)) from error
    except duckdb.Error as error:
        raise AnalysisError("SQL_EXECUTION_ERROR", str(error)) from error
