from collections.abc import Mapping, Sequence
from tempfile import TemporaryDirectory
from contextlib import contextmanager
from threading import Timer

import duckdb
import polars as pl
import pyarrow as pa

from .errors import AnalysisError


def reusable_select(sql, aliases, facts=None):
    """Opt in only parsed SELECTs over supplied frames and known stable functions."""
    import json
    allowed = set("sum avg count count_star min max round abs floor ceil coalesce nullif "
                  "median stddev stddev_samp stddev_pop variance length lower upper trim "
                  "date_part date_trunc year month day + - * / % //".split())

    def stable(node):
        if isinstance(node, list):
            return all(map(stable, node))
        if not isinstance(node, dict):
            return True
        if node.get("sample") or node.get("type") in {"TABLE_FUNCTION", "PIVOT", "WINDOW"}:
            return False
        if node.get("type") == "BASE_TABLE" and (node.get("schema_name") or node.get("catalog_name")
                or node.get("table_name") not in aliases):
            return False
        if node.get("class") == "COLUMN_REF" and any(
                name.lower().startswith(("current_", "localtime", "session_user", "user"))
                for name in node["column_names"]):
            return False
        if "function_name" in node and (node["function_name"] not in allowed or node.get("schema")):
            return False
        return all(map(stable, node.values()))

    try:
        with duckdb.connect(":memory:", config={"threads": "1", "enable_external_access": "false",
                            "autoinstall_known_extensions": "false", "autoload_known_extensions": "false"}) as db:
            tree = json.loads(db.execute("SELECT json_serialize_sql(?)", [sql]).fetchone()[0])
        if tree["error"] or len(tree["statements"]) != 1:
            return False
        if facts is not None:
            node = tree["statements"][0]["node"]
            if node.get("type") == "SELECT_NODE":
                facts.update(grouped=bool(node.get("group_expressions") or node.get("group_sets")
                                          or node.get("aggregate_handling") == "FORCE_AGGREGATES"))
                # Describe outer expressions only. Do not copy predicates, literals or SQL.
                for key in ("where_clause", "having", "qualify"):
                    if node.get(key):
                        facts["outerFilter"] = True
                if any("LIMIT" in m["type"] for m in node.get("modifiers", [])):
                    facts["limited"] = True
                aggregates = {}
                for i, expr in enumerate(node.get("select_list", [])[:12]):
                    fn = expr.get("function_name")
                    if fn in {"count", "count_star", "sum", "avg", "min", "max", "median", "stddev", "variance"}:
                        aggregates[str(i)] = fn
                if aggregates and not any(e.get("class") == "STAR" for e in node.get("select_list", [])):
                    facts["functionsByIndex"] = aggregates
        return stable(tree)
    except (duckdb.Error, KeyError, ValueError, RecursionError, TypeError):
        return False


def diagnostic(error):
    detail = str(error).split('Use "SET scalar_subquery_error_on_multiple_rows')[0].strip()
    if "scalar subquer" in detail.lower():
        return "Scalar subquery returned multiple rows. Check grouping and join keys. Use an aggregate for one value or IN/EXISTS for a set."
    hint = ""
    if isinstance(error, duckdb.BinderException):
        hint = "Check the named column against input fields and qualify ambiguous names with table aliases."
    elif isinstance(error, duckdb.ParserException):
        hint = "Check syntax near the caret. Double-quote reserved identifiers and single-quote string literals."
    elif isinstance(error, duckdb.ConversionException):
        hint = "Check source types and invalid values before casting."
    # Keep DuckDB's location and caret even after a long list of candidate columns.
    if len(detail) > 780:
        detail = detail[:360] + " ... " + detail[-410:]
    return (detail + " " + hint).strip()


@contextmanager
def _deadline(connection):
    timer = Timer(30, connection.interrupt)
    timer.daemon = True
    timer.start()
    try:
        yield
    finally:
        timer.cancel()
        timer.join()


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
                "allow_unsigned_extensions": "false",
            }) as connection, _deadline(connection):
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
    except duckdb.InterruptException as error:
        raise AnalysisError("RESOURCE_LIMIT", "Query interrupted. Reduce the join or input range") from error
    except (duckdb.OutOfMemoryException, MemoryError) as error:
        raise AnalysisError("RESOURCE_LIMIT", str(error)) from error
    except duckdb.Error as error:
        raise AnalysisError("SQL_EXECUTION_ERROR", diagnostic(error)) from error
