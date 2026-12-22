from collections.abc import Mapping, Sequence
from tempfile import TemporaryDirectory
import os

import duckdb
import polars as pl
import pyarrow as pa

from .errors import AnalysisError


def engine_limits(*, parsing=False):
    """Read the process allocation before opening each SDK connection."""
    def read(key, default, maximum):
        value = os.environ.get("ANALYSIS_DUCK_" + key, str(default))
        if not value.isascii() or not value.isdigit() or len(value) > 5 or not 1 <= int(value) <= maximum:
            raise AnalysisError("RESOURCE_LIMIT", "Invalid DuckDB allocation: " + key)
        return int(value)

    return {"threads": "1" if parsing else str(read("THREADS", 2, 64)),
            "memory_limit": str(read("MEMORY_MIB", 128, 65536)) + "MiB",
            "max_temp_directory_size": "0B" if parsing else str(read("TEMP_MIB", 128, 128)) + "MiB"}


def reusable_select(sql, aliases, facts=None, *, fingerprint=None):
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
        with duckdb.connect(":memory:", config={**engine_limits(parsing=True), "enable_external_access": "false",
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
                # Descriptive only. These labels never decide equivalence or cache hits.
                source = node.get("from_table") or {}
                if source.get("type") == "BASE_TABLE" and source.get("table_name") in aliases:
                    facts["source"] = source["table_name"]
                elif source.get("type") == "JOIN":
                    facts["joined"] = True
                groups = node.get("group_expressions") or []
                if groups and all(e.get("class") == "COLUMN_REF" for e in groups):
                    facts["groupKeys"] = [".".join(e["column_names"]) for e in groups]
                aggregates = {}
                operands = {}
                for i, expr in enumerate(node.get("select_list", [])[:12]):
                    fn = expr.get("function_name")
                    if fn in {"count", "count_star", "sum", "avg", "min", "max", "median", "stddev", "variance"}:
                        label = fn
                        if expr.get("distinct"):
                            label += "_distinct"
                        if expr.get("filter"):
                            label += "_filtered"
                        aggregates[str(i)] = label
                        children = expr.get("children") or [a.get("expression") or {}
                                                            for a in expr.get("arguments") or []]
                        if len(children) == 1 and children[0].get("class") == "COLUMN_REF":
                            operands[str(i)] = ".".join(children[0]["column_names"])
                if aggregates and not any(e.get("class") == "STAR" for e in node.get("select_list", [])):
                    facts["functionsByIndex"] = aggregates
                    if operands:
                        facts["operandsByIndex"] = operands
        if not stable(tree):
            return False
        if fingerprint is not None:
            from hashlib import sha256

            def without_locations(node):
                if isinstance(node, list):
                    return [without_locations(v) for v in node]
                if isinstance(node, dict):
                    return {k: without_locations(v) for k, v in node.items()
                            if not (k in ("query_location", "query_location_length") and type(v) is int)}
                return node

            # Preserve aliases, literal values, projection order, filters and parameter slots.
            parsed = json.dumps(without_locations(tree), separators=(",", ":"))
            fingerprint["sql"] = sha256(parsed.encode()).hexdigest()
        return True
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


def query(sql: str, *, tables: Mapping[str, pl.DataFrame | pa.Table],
          parameters: Sequence | Mapping | None = None, max_rows: int | None = None) -> pa.Table:
    """Run one SELECT over explicitly registered in-memory frames and Arrow tables."""
    try:
        with TemporaryDirectory(prefix="analysis-sql-") as scratch:
            with duckdb.connect(":memory:", config={
                **engine_limits(),
                "temp_directory": scratch,
                "autoinstall_known_extensions": "false",
                "autoload_known_extensions": "false",
                "python_enable_replacements": "false",
                "allow_unsigned_extensions": "false",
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
    except duckdb.InterruptException as error:
        raise AnalysisError("RESOURCE_LIMIT", "Query interrupted. Reduce the join or input range") from error
    except (duckdb.OutOfMemoryException, MemoryError) as error:
        raise AnalysisError("RESOURCE_LIMIT", str(error)) from error
    except duckdb.Error as error:
        raise AnalysisError("SQL_EXECUTION_ERROR", diagnostic(error)) from error
