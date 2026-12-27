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

    # DuckDB 2 sizes the async pool independently from the query thread count.
    return {"async_threads": "1", "threads": "1" if parsing else str(read("THREADS", 2, 64)),
            "memory_limit": str(read("MEMORY_MIB", 128, 65536)) + "MiB",
            "max_temp_directory_size": "0B" if parsing else str(read("TEMP_MIB", 128, 128)) + "MiB"}


def reusable_select(sql, aliases, facts=None, *, fingerprint=None, projection=None, groups=None):
    """Opt in only parsed SELECTs over supplied frames and known stable functions."""
    import json
    allowed = set("sum avg count count_star min max round abs floor ceil coalesce nullif "
                  "median stddev stddev_samp stddev_pop variance length lower upper trim replace "
                  "date_part date_trunc year month day + - * / % // ||".split())

    order_sensitive = False

    def stable(node, visible=frozenset(aliases)):
        nonlocal order_sensitive
        if isinstance(node, list):
            return all(stable(item, visible) for item in node)
        if not isinstance(node, dict):
            return True
        # Resolve CTEs lexically. Each definition can read only validated inputs
        # and preceding definitions. Do not leak nested names to sibling queries.
        if node.get("type") == "RECURSIVE_CTE_NODE":
            return False
        ctes = node.get("cte_map", {}).get("map", [])
        for entry in ctes:
            if not stable(entry["value"], visible):
                return False
            visible = visible | {entry["key"]}
        # A previously sorted reduction may change which rows an outer operation selects.
        if (node.get("class") == "WINDOW" or node.get("ref_type") == "POSITIONAL"
                or node.get("join_type") == "POSITIONAL" or "LIMIT" in node.get("type", "")):
            order_sensitive = True
        if node.get("sample") or node.get("type") in {"TABLE_FUNCTION", "PIVOT", "WINDOW"}:
            return False
        if node.get("type") == "BASE_TABLE" and (node.get("schema_name") or node.get("catalog_name")
                or node.get("table_name") not in visible):
            return False
        if node.get("class") == "COLUMN_REF" and any(
                name.lower().startswith(("current_", "localtime", "session_user", "user"))
                for name in node["column_names"]):
            return False
        if "function_name" in node and (node["function_name"] not in allowed or node.get("schema")):
            return False
        return all(stable(value, visible) for key, value in node.items() if key != "cte_map")

    try:
        with duckdb.connect(":memory:", config={**engine_limits(parsing=True), "enable_external_access": "false",
                            "autoinstall_known_extensions": "false", "autoload_known_extensions": "false"}) as db:
            tree = json.loads(db.execute("SELECT json_serialize_sql(?)", [sql]).fetchone()[0])
        if tree["error"] or len(tree["statements"]) != 1:
            return False
        if facts is not None:
            node = tree["statements"][0]["node"]
            def pattern_join(part, condition=False):
                if isinstance(part,list):
                    return any(pattern_join(x,condition) for x in part)
                if not isinstance(part,dict):
                    return False
                if condition and part.get("function_name") in ("~~","~~*","contains","regexp_matches"):
                    return True
                return any(pattern_join(v,condition or (part.get("type")=="JOIN" and k=="condition"))
                           for k,v in part.items())
            if pattern_join(node):
                facts["patternJoin"]=True
            # A VALUES relation can be a legitimate dimension. Flag numeric inputs
            # for review without treating them as measured data or blocking SQL.
            def numeric_rows(part):
                if isinstance(part, list):
                    return any(map(numeric_rows, part))
                if not isinstance(part, dict):
                    return False
                if part.get("type") == "EXPRESSION_LIST":
                    for row in part.get("values", []):
                        for expr in row:
                            if expr.get("class") == "CONSTANT" and (
                                    (expr.get("literal") or {}).get("kind") in {"INTEGER", "DECIMAL", "FLOAT", "DOUBLE"}
                                    or type((expr.get("value") or {}).get("value")) in (int, float)):
                                return True
                return any(map(numeric_rows, part.values()))
            # Declarations do not prove dependence. Inspect projected expressions,
            # ignoring unused CTEs and supplied table mappings.
            def literal_projection(part):
                if not isinstance(part, dict):
                    return False
                if part.get("type") == "SET_OPERATION_NODE":
                    return any(literal_projection(part.get(k)) for k in ("left", "right")) or any(
                        map(literal_projection, part.get("children") or []))
                if part.get("type") != "SELECT_NODE" or (part.get("from_table") or {}).get("type") not in (None, "EMPTY"):
                    return False
                items = part.get("select_list") or []
                return any(expr.get("class") == "CONSTANT" and (
                    (expr.get("literal") or {}).get("kind") in {"INTEGER", "DECIMAL", "FLOAT", "DOUBLE"}
                    or type((expr.get("value") or {}).get("value")) in (int, float)) for expr in items)
            # A WHERE/JOIN reference cannot establish provenance for a literal SELECT item.
            # This is advisory: numeric codes and scenario parameters can be intentional.
            if any(str(v).startswith("result:") for v in (aliases.values() if isinstance(aliases, Mapping) else aliases)):
                import re
                positions = set()

                def numeric_literal(expr):
                    if expr.get("class") == "CAST":
                        return numeric_literal(expr.get("child") or {})
                    if expr.get("function_name") in ("+", "-"):
                        args = expr.get("children") or [a["expression"] for a in expr.get("arguments") or []]
                        return len(args) == 1 and numeric_literal(args[0])
                    if expr.get("class") != "CONSTANT":
                        return False
                    raw = (expr.get("literal") or {}).get("text", (expr.get("value") or {}).get("value"))
                    return raw is not None and re.fullmatch(
                        r"[+-]?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:[.][0-9]+)?(?:[eE][+-]?[0-9]+)?%?", str(raw).strip())

                def projections(part):
                    if isinstance(part, list):
                        for row in part:
                            projections(row)
                    elif isinstance(part, dict):
                        if part.get("type") == "SELECT_NODE":
                            for index, expr in enumerate(part.get("select_list", []), 1):
                                if numeric_literal(expr):
                                    positions.add(index)
                        for child in part.values():
                            projections(child)
                projections(node)
                if positions:
                    facts["resultLiteralPositions"] = sorted(positions)[:8]
            def constant_rows(part):
                if not isinstance(part, dict):
                    return False
                if part.get("type") == "SET_OPERATION_NODE":
                    branches = part.get("children") or [part.get("left"), part.get("right")]
                    return all(constant_rows(child) for child in branches)
                def literal(expr):
                    if expr.get("class") == "CAST":
                        return literal(expr.get("child") or {})
                    return expr.get("class") == "CONSTANT"
                items = part.get("select_list")
                return bool(items) and all(literal(expr) for expr in items)
            # Literal denominators may be unit factors or user parameters. Never rewrite them.
            def literal_divisor(expr):
                if isinstance(expr,list):
                    return any(map(literal_divisor,expr))
                if not isinstance(expr,dict):
                    return False
                if expr.get("function_name")=="/":
                    args = expr.get("children") or [a.get("expression") for a in expr.get("arguments") or []]
                    if len(args)==2 and isinstance(args[1],dict) and args[1].get("class")=="CONSTANT":
                        return True
                return any(map(literal_divisor,expr.values()))
            divisors = [i for i,expr in enumerate(node.get("select_list") or [],1) if literal_divisor(expr)]
            if divisors:
                facts["literalDivisors"] = divisors[:8]
            if constant_rows(node):
                facts["constantRows"] = True
            if literal_projection(node):
                facts["literalProjection"] = True
            if numeric_rows(node):
                facts["numericValues"] = True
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
                group_exprs = node.get("group_expressions") or []
                # Resolve positive SQL ordinals for descriptive receipts only.
                selected = node.get("select_list", [])
                if not any(e.get("class")=="STAR" for e in selected):
                    group_exprs = [_resolve_position(e, selected) for e in group_exprs]
                if group_exprs and all(e.get("class") == "COLUMN_REF" for e in group_exprs):
                    facts["groupKeys"] = [".".join(e["column_names"]) for e in group_exprs]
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
                        if label=="sum" and len(children)==1 and children[0].get("class")=="CASE":
                            aggregates[str(i)] = "sum_case"
                        if len(children) == 1 and children[0].get("class") == "COLUMN_REF":
                            operands[str(i)] = ".".join(children[0]["column_names"])
                if aggregates and not any(e.get("class") == "STAR" for e in node.get("select_list", [])):
                    facts["functionsByIndex"] = aggregates
                    if operands:
                        facts["operandsByIndex"] = operands
        if not stable(tree):
            return False
        if facts is not None and node.get("type") == "SELECT_NODE" and not order_sensitive:
            pairs = _extrema_pairs(node)
            if pairs:
                facts["extremaPairs"] = pairs
        if fingerprint is not None:
            from hashlib import sha256

            # Preserve aliases, literal values, projection order, filters and parameter slots.
            parsed = json.dumps(_without_locations(tree), separators=(",", ":"))
            fingerprint["sql"] = sha256(parsed.encode()).hexdigest()
            if projection is not None:
                node = json.loads(parsed)["statements"][0]["node"]
                projection.update(_aggregate_projection(node))
                if not projection and not order_sensitive and node.get("modifiers"):
                    projection.update(_distinct_keys(node) or _ordered_projection(node))
            if groups is not None:
                node = json.loads(parsed)["statements"][0]["node"]
                entries = node.get("cte_map", {}).get("map", [])
                if entries and node.get("type") in {"SELECT_NODE", "SET_OPERATION_NODE"}:
                    if not order_sensitive:
                        groups.update(_cte_groups(node, entries))
                elif shape := _group_source(node, producer=True):
                    groups["produce"] = shape
                    if not order_sensitive and (order := _reorder_plan(node, shape)):
                        groups["reorder"] = order
        return True
    except (duckdb.Error, KeyError, ValueError, RecursionError, TypeError):
        return False


def _without_locations(node):
    if isinstance(node, list):
        return [_without_locations(v) for v in node]
    if isinstance(node, dict):
        return {k: _without_locations(v) for k, v in node.items()
                if not (k in ("query_location", "query_location_length") and type(v) is int)}
    return node


def _extrema_pairs(node):
    """Prove MIN/MAX pairs over identical arguments, filters and scalar-subquery scopes."""
    import json
    by_scope = {}
    for expr in node.get("select_list", [])[:32]:
        alias = expr.get("alias")
        if not alias or len(alias) > 64:
            continue
        scope = None
        if expr.get("subquery_type") == "SCALAR":
            scope = expr["subquery"]["node"]
            if (scope.get("type") != "SELECT_NODE" or len(scope["select_list"]) != 1
                    or scope.get("group_expressions") or scope.get("having") or scope.get("modifiers")):
                continue
            expr = scope["select_list"][0]
            scope = dict(scope, select_list=[])
        fn = expr.get("function_name")
        args = expr.get("children") or [a.get("expression") or {} for a in expr.get("arguments", [])]
        if (fn not in {"min", "max"} or len(args) != 1 or args[0].get("class") != "COLUMN_REF"
                or expr.get("class") != "FUNCTION"):
            continue
        signature = json.dumps(_without_locations([scope, dict(expr, alias="", function_name="", qualified_name={})]))
        by_scope.setdefault(signature, {}).setdefault(fn, []).append(alias)
    return [[pair["min"][0], pair["max"][0]] for pair in by_scope.values()
            if len(pair.get("min", [])) == len(pair.get("max", [])) == 1][:4]


def _resolve_position(expr, columns):
    literal = expr.get("literal", {})
    if expr.get("class") == "CONSTANT" and literal.get("kind") == "INTEGER":
        index = int(literal["text"])
        if 1 <= index <= len(columns):
            return columns[index-1]
    return expr


def _distinct_keys(node):
    """An ordinary DISTINCT over plain keys has the same grain as grouping on all of them."""
    mods = node.get("modifiers", [])
    keys = node.get("select_list") or []
    if (not mods or mods[0] != {"type":"DISTINCT_MODIFIER","distinct_on_targets":[]}
            or node.get("group_expressions") or node.get("group_sets") or not keys
            or any(k.get("class")!="COLUMN_REF" or k.get("alias") for k in keys)
            or any(m.get("type")!="ORDER_MODIFIER" for m in mods[1:])):
        return {}
    normalized = dict(node, modifiers=mods[1:], group_expressions=keys, group_sets=[list(range(len(keys)))])
    return (_aggregate_projection(normalized, keys_only=True)
            or _ordered_projection(normalized, keys_only=True))


def _group_source(node, *, producer, keys_only=False):
    """Index complete groups independently of presentation order, never of filters."""
    groups = node.get("group_expressions") or []
    if not groups:
        return {}
    cols = node["select_list"]
    resolved = []
    for expr in groups:
        literal = expr.get("literal", {})
        if expr.get("class") == "CONSTANT" and literal.get("kind") == "INTEGER":
            n = int(literal["text"])
            if not 1 <= n <= len(cols):
                return {}
            expr = cols[n-1]
        resolved.append(expr)
    # A cached producer may be sorted, but never limited, distinct or sampled.
    # An ordered consumer must keep its own ordering.
    if any(not producer or m.get("type") != "ORDER_MODIFIER" for m in node.get("modifiers", [])):
        return {}
    return _aggregate_projection(dict(node, group_expressions=resolved, modifiers=[]), expressions=True, keys_only=keys_only)


def _reorder_plan(node, shape):
    """Same complete grouped SELECT, with only its top-level sort changed."""
    import json
    from hashlib import sha256
    mods = node.get("modifiers") or []
    names = list(shape["fields"])
    if (len(mods) != 1 or mods[0]["type"] != "ORDER_MODIFIER" or
            len(set(k.lower() for k in names)) != len(node["select_list"])):
        return None
    terms = []
    for item in mods[0]["orders"]:
        expr = item["expression"]
        cols = expr.get("column_names") or []
        direction = {"ASCENDING":"ASC", "DESCENDING":"DESC", "ORDER_DEFAULT":""}.get(item["type"])
        nulls = {"NULLS FIRST":"NULLS FIRST", "NULLS LAST":"NULLS LAST", "ORDER_DEFAULT":""}.get(item["null_order"])
        if (expr.get("class") != "COLUMN_REF" or len(cols) != 1 or cols[0] not in names
                or direction is None or nulls is None):
            return None
        terms.append(f"v{names.index(cols[0])} {direction} {nulls}")
    if terms:
        return dict(scope=sha256(json.dumps(dict(node, modifiers=[])).encode()).hexdigest(),
                    fields=names, order=", ".join(terms))


def reorder_rows(rows, plan):
    """Sort row indices in DuckDB. Keep every original Arrow type and value."""
    if rows is None or rows.column_names != plan["fields"]:
        return None
    try:
        frame = rows.rename_columns([f"v{i}" for i in range(rows.num_columns)])
        frame = frame.append_column("seq", pa.array(range(rows.num_rows), type=pa.int64()))
        indices = query("SELECT seq FROM prior ORDER BY " + plan["order"], tables={"prior": frame})
        return rows.take(indices.column("seq"))
    except (AnalysisError, pa.ArrowException, ValueError, TypeError):
        return None


def _ordered_projection(node, *, keys_only=False):
    """Match ORDER BY to selected expressions before reusing a verified grouped projection."""
    import json
    from hashlib import sha256

    shape = _group_source(node, producer=True, keys_only=keys_only)
    if not shape:
        return {}
    fields = list(shape["fields"].values())
    order = []
    for modifier in node["modifiers"]:
        for item in modifier.get("orders", []):
            expr = item.get("expression") or {}
            literal = expr.get("literal", {})
            if expr.get("class") == "COLUMN_REF":
                # Only an exact, unqualified output name. The shape builder already
                # rejects ambiguous aliases. Bind the expression, not its spelling:
                # ORDER BY total means different things for sum(x) and max(x).
                names = expr.get("column_names") or []
                if len(names) != 1 or names[0] not in shape["fields"]:
                    return {}
                if node.get("where_clause"):
                    # A predicate may reference a projection alias.
                    return {}
                digest = shape["fields"][names[0]]
            elif expr.get("class") == "CONSTANT" and literal.get("kind") == "INTEGER":
                index = int(literal["text"])
                if not 1 <= index <= len(fields):
                    return {}
                digest = fields[index-1]
            else:
                return {}
            order.append(dict(item, expression=digest))
    if not order:
        return {}
    shape["scope"] = sha256(json.dumps([shape["scope"], order]).encode()).hexdigest()
    return shape


def _cte_groups(node, entries):
    """A plain SELECT * wrapper can publish a reduction, including its full upstream scope."""
    import json
    from hashlib import sha256

    source = node.get("from_table") or {}
    columns = node.get("select_list") or []
    star = columns[0] if len(columns) == 1 else {}
    passthrough = (source.get("type") == "BASE_TABLE" and not source.get("column_name_alias")
                   and not source.get("at_clause") and star.get("class") == "STAR"
                   and not any(v for k, v in star.items() if k not in {"class", "type"})
                   and not any(node.get(k) for k in ("where_clause", "group_expressions", "group_sets",
                                                    "having", "qualify", "sample"))
                   and all(m["type"] == "ORDER_MODIFIER" for m in node.get("modifiers", [])))
    for index, entry in enumerate(entries):
        value = entry["value"]
        if value.get("aliases") or value.get("key_targets") or value.get("payload_aggregates"):
            continue
        publish = passthrough and source["table_name"] == entry["key"] and index == len(entries)-1
        shape = _group_source(value.get("query_node", {}), producer=publish)
        if not shape:
            continue
        if index:
            shape["scope"] = sha256(json.dumps([entries[:index], shape["scope"]]).encode()).hexdigest()
        shape["index"] = index
        if node["type"] == "SET_OPERATION_NODE":
            mixed = _mixed_projection(node, entries, entry["key"], shape["fields"])
            if mixed:
                shape["mixed"] = mixed
                publish = True
        return {"produce" if publish else "consume": shape}
    return {}


def _mixed_projection(node, entries, name, fields):
    """Find a complete grouped arm. Never infer a subtotal from a label or row order."""
    arms = node.get("children", [])
    if (node.get("setop_type") != "UNION" or not node.get("setop_all")
            or node.get("modifiers") or len(arms) != 2):
        return
    for i, arm in enumerate(arms):
        if (arm.get("type") != "SELECT_NODE" or arm.get("cte_map", {}).get("map")
                or any(arm.get(k) for k in ("modifiers", "where_clause", "group_expressions",
                                            "group_sets", "having", "qualify", "sample"))):
            continue
        source = arm.get("from_table") or {}
        if source.get("type") == "JOIN":
            # Only a Cartesian product with a guaranteed single aggregate row preserves groups.
            right = source.get("right") or {}
            totals = next((e["value"]["query_node"] for e in entries if e["key"] == right.get("table_name")), {})
            if (source.get("ref_type") != "CROSS" or source.get("condition")
                    or right.get("type") != "BASE_TABLE" or totals.get("type") != "SELECT_NODE"
                    or totals.get("aggregate_handling") != "STANDARD_HANDLING"
                    or any(totals.get(k) for k in ("modifiers", "group_sets", "group_expressions",
                                                   "qualify", "having", "sample"))
                    or not any(expr.get("function_name") in {"count", "count_star", "sum", "min", "max", "avg"}
                               for expr in totals.get("select_list", []))):
                continue
            source = source["left"]
        if (source.get("type") != "BASE_TABLE" or source.get("table_name") != name
                or source.get("column_name_alias") or source.get("at_clause")):
            continue
        alias = source.get("alias") or name
        direct = {}
        for pos, expr in enumerate(arm["select_list"]):
            path = expr.get("column_names", [])
            if (expr.get("class") == "COLUMN_REF" and path and path[-1] in fields
                    and (path == [alias, path[-1]] or len(path) == 1)):
                direct[pos] = path[-1]
        if direct:
            return dict(arm=i, direct=direct)


def _reuse_group(connection, sql, original, candidate):
    """Bind the original query first. Substitute only a verified, type-identical grouped CTE."""
    import json
    from uuid import uuid4

    def parse(text):
        return json.loads(connection.execute("SELECT json_serialize_sql(?)", [text]).fetchall()[0][0])

    def render(tree):
        return connection.execute("SELECT json_deserialize_sql(?)", [json.dumps(tree)]).fetchall()[0][0]

    try:
        tree = parse(sql)
        entries = tree["statements"][0]["node"]["cte_map"]["map"]
        index = candidate["index"]
        entry = entries[index]["value"]
        source = dict(entry["query_node"], cte_map={"map": entries[:index]})
        rel = connection.sql(render({"error": False, "statements": [{"node": source}]}))
        if "mixed" in candidate:
            # Add a private provenance column to both arms, then remove it before delivery.
            # Keep only untransformed fields whose DuckDB types survived UNION coercion.
            node = tree["statements"][0]["node"]
            mixed = candidate["mixed"]
            if any(len(a.get("select_list", [])) != len(original.columns) for a in node["children"]):
                return original
            columns = [None] * len(original.columns)
            for pos, name in mixed["direct"].items():
                if rel.types[rel.columns.index(name)] == original.types[pos]:
                    columns[pos] = candidate["fields"][name]
            if not any(columns):
                return original
            marker = "branch_" + uuid4().hex
            for i, arm in enumerate(node["children"]):
                tag = parse(f"SELECT {int(i == mixed['arm'])} AS {marker}")
                arm["select_list"].append(tag["statements"][0]["node"]["select_list"][0])
            updated = render(tree)
            if _without_locations(parse(updated)) != _without_locations(tree):
                return original
            tagged = connection.sql(updated)
            if tagged.columns != original.columns + [marker] or tagged.types[:-1] != original.types:
                return original
            candidate["tagged"] = columns
            return tagged
        frame = candidate["rows"]
        if rel.columns != frame.column_names:
            return original
        table = "cached_" + uuid4().hex
        connection.register(table, frame)
        cached = connection.sql("SELECT * FROM " + table)
        projections = []
        for name, expected, actual in zip(rel.columns, rel.types, cached.types, strict=True):
            quoted = '"' + name.replace('"', '""') + '"'
            if str(expected) == "HUGEINT" and str(actual) == "DECIMAL(38,0)":
                projections.append(f"CAST({quoted} AS HUGEINT) AS {quoted}")
            elif actual == expected and str(expected) in {
                    "VARCHAR", "BOOLEAN", "DATE", "TIMESTAMP", "INTEGER", "BIGINT", "SMALLINT",
                    "TINYINT", "UINTEGER", "UBIGINT", "FLOAT", "DOUBLE"}:
                projections.append(quoted)
            elif actual == expected and str(expected).startswith("DECIMAL("):
                projections.append(quoted)
            else:
                return original
        replacement = parse("SELECT " + ", ".join(projections) + " FROM " + table)
        entry["query_node"] = replacement["statements"][0]["node"]
        updated = render(tree)
        # DuckDB may normalize syntax when printing. Refuse any other AST change.
        if _without_locations(parse(updated)) != _without_locations(tree):
            return original
        result = connection.sql(updated)
        if result.columns != original.columns or result.types != original.types:
            return original
        candidate["used"] = True
        return result
    except (duckdb.Error, ValueError, KeyError, TypeError, RecursionError, IndexError):
        return original


def _aggregate_projection(node, *, expressions=False, keys_only=False):
    """Identify a scalar or key-preserving grouped reduction over exactly the same source and predicate.

    Only direct, explicitly named aggregates can be independently projected.
    Leave predicate, source, DISTINCT, operands and all other AST details intact.
    """
    from hashlib import sha256
    import json
    groups = node.get("group_expressions") or []
    keys = [e["column_names"][0] for e in groups if e.get("class")=="COLUMN_REF"
            and len(e.get("column_names", []))==1]
    if len(set(keys)) != len(groups):
        return {}
    if groups:
        # GROUP BY ALL, grouping sets, positional references, LIMIT, ordering by
        # renamed measures and joins are not eligible for projection reuse.
        if node.get("group_sets") != [list(range(len(groups)))]:
            return {}
        for mod in node.get("modifiers") or []:
            if mod.get("type")!="ORDER_MODIFIER":
                return {}
            for item in mod.get("orders",[]):
                expr=item.get("expression") or {}
                if expr.get("class")!="COLUMN_REF" or expr.get("column_names") not in [[k] for k in keys]:
                    return {}
    elif node.get("modifiers") or node.get("group_sets"):
        return {}
    if (node.get("type") != "SELECT_NODE" or (node.get("from_table") or {}).get("type") != "BASE_TABLE"
            or any(node.get(k) for k in ("having","qualify","sample"))
            or node.get("aggregate_handling") == "FORCE_AGGREGATES" or node.get("cte_map", {}).get("map")):
        return {}
    fields = {}
    selected_keys = set()
    for expr in node.get("select_list", []):
        if expr.get("class")=="COLUMN_REF" and len(expr.get("column_names",[]))==1:
            key = expr["column_names"][0]
            output = expr.get("alias") or key
            # Positional GROUP BY resolves to the selected expression itself, including
            # its alias. Keep it in both the scope and the registered column mapping.
            if (key not in keys or key in selected_keys
                    or (expr.get("alias") and (not expressions or expr not in groups))
                    or output.casefold() in {k.casefold() for k in fields}):
                return {}
            selected_keys.add(key)
            fields[output] = sha256(json.dumps(expr).encode()).hexdigest()
            continue
        alias = expr.get("alias")
        args = expr.get("children") or [a.get("expression") or {} for a in expr.get("arguments") or []]
        if (not alias or alias.casefold() in {k.casefold() for k in keys} or alias.casefold() in {k.casefold() for k in fields}
                or expr.get("class") != "FUNCTION"
                or expr.get("function_name") not in {"count_star", "count", "min", "max", "sum", "avg"}
                or expr.get("filter") or expr.get("export_state") or (expr.get("order_bys") or {}).get("orders")
                or (not expressions and any(a.get("class") != "COLUMN_REF"
                        or len(a.get("column_names", [])) != 1 for a in args))):
            return {}
        fields[alias] = sha256(json.dumps(dict(expr, alias="")).encode()).hexdigest()
    if selected_keys != set(keys) or len(fields)>32 or (len(fields)<=len(keys) and not keys_only):
        return {}
    scope = sha256(json.dumps(dict(node, select_list=[])).encode()).hexdigest()
    return dict(scope=scope, fields=fields, grouped=bool(groups))


def diagnostic(error):
    detail = str(error).split('Use "SET scalar_subquery_error_on_multiple_rows')[0].strip()
    if "scalar subquer" in detail.lower():
        return "Scalar subquery returned multiple rows. Check grouping and join keys. Use an aggregate for one value or IN/EXISTS for a set."
    hint = ""
    if "tbl:" in detail and isinstance(error, (duckdb.ParserException, duckdb.CatalogException)):
        return ('Use tableName in FROM. For an opaque tableRef pass tables={"src":"<tableRef>"} '
                'and SQL SELECT * FROM src LIMIT 1. Do not paste tbl: into SQL.')
    if isinstance(error, duckdb.BinderException):
        hint = "Check the named column against input fields and qualify ambiguous names with table aliases."
        if 'Referenced column "rowid" not found' in detail:
            hint = "Mounted relations have no implicit rowid. Use verified ordering fields and tie breakers for first/last; ROW_NUMBER() OVER () only numbers scan order."
        if "does not have a column named" in detail:
            hint = ("Use the columns projected by this alias. A CTE alias is visible only through "
                    "that CTE, not through the original table.")
    elif isinstance(error, duckdb.ParserException):
        if any(f'near "{op}"' in detail.splitlines()[0] for op in ("UNION", "EXCEPT", "INTERSECT")):
            hint = ("Check the preceding SELECT. Put ORDER BY/LIMIT after the entire set operation "
                    "or parenthesize each locally sorted or limited SELECT.")
        else:
            hint = "Check syntax near the caret. Double-quote reserved identifiers and single-quote string literals."
    elif isinstance(error, duckdb.ConversionException):
        hint = "Check source types and invalid values before casting."
    # Keep DuckDB's location and caret even after a long list of candidate columns.
    if len(detail) > 780:
        detail = detail[:360] + " ... " + detail[-410:]
    return (detail + " " + hint).strip()


class _ParquetScan:
    """One verified file, no directory discovery or SQL filesystem access."""

    def __init__(self, source, expected=None):
        from pathlib import Path
        import pyarrow.dataset as ds
        import pyarrow.fs as fs
        class ProjectedDataset(ds.FileSystemDataset):
            # DuckDB supplies projection and predicates here. A prebuilt Scanner loses pushdown.
            def scanner(self, *args, **kwargs):
                kwargs.update(batch_size=16384, batch_readahead=1,
                              fragment_readahead=1, use_threads=False)
                return super().scanner(*args, **kwargs)

        fmt = ds.ParquetFileFormat()
        fmt.default_fragment_scan_options.pre_buffer = False
        try:
            fragment = (fmt.make_fragment(str(source), filesystem=fs.LocalFileSystem())
                        if isinstance(source, Path) else fmt.make_fragment(pa.py_buffer(source)))
            meta = fragment.metadata
            self.height = meta.num_rows
            if expected is not None and expected != self.height:
                raise AnalysisError("SCHEMA_MISMATCH", "Original row count mismatch")
            self.expanded = sum(meta.row_group(i).total_byte_size for i in range(meta.num_row_groups))
            self.dataset = ProjectedDataset([fragment], fragment.physical_schema, fmt)
        except (pa.ArrowInvalid, OSError, ValueError) as exc:
            raise AnalysisError("SCHEMA_MISMATCH", "Cannot scan verified Parquet") from exc


class _BatchSource:
    """Stage large text inputs in the query's private spill directory, charged before writes."""

    def __init__(self, batches, expected, evidence, fallback, *, consume=None, publish=None):
        self.consume, self.publish = consume, publish
        self.batches, self.expected = batches, expected
        self.evidence, self.fallback = evidence, fallback

    def stage(self, path, available):
        if self.consume:
            result = self.consume(lambda chunks: self._stage(path, available, chunks))
        else:
            result = self._stage(path, available, self.batches())
        if result is None:
            frame = self.fallback()
            self.evidence.update(rowCount=frame.height, reader="arrow_compat")
            return frame, 0
        if self.publish and result[1]:
            self.publish(path, result[1])
        return result

    def _stage(self, path, available, batches):
        import pyarrow.parquet as pq

        class Sink:
            closed = False

            def write(self, data):
                if stream.tell() + len(data) > available:
                    raise AnalysisError("RESOURCE_LIMIT", "Table conversion exceeds temporary storage budget")
                return stream.write(data)

        try:
            with path.open("xb") as stream:
                chunks = iter(batches)
                first = next(chunks, None)
                if first is not None:
                    with pq.ParquetWriter(Sink(), first.schema, compression="zstd") as writer:
                        writer.write_table(first)
                        for chunk in chunks:
                            if self.consume and chunk.schema != first.schema and all(
                                    a.type == b.type or pa.types.is_null(a.type)
                                    for a, b in zip(chunk.schema, first.schema, strict=True)):
                                chunk = chunk.cast(first.schema)
                            if chunk.schema != first.schema:
                                # Never coerce a later decimal or silently drop a late JSON field.
                                break
                            writer.write_table(chunk)
                        else:
                            writer.close()
                            stream.flush()
                            scan = _ParquetScan(path, self.expected)
                            self.evidence.update(rowCount=scan.height, reader="excel_stream" if self.consume else "batched_parquet")
                            return scan, stream.tell()
        except (OSError, ValueError, pl.exceptions.PolarsError) as exc:
            raise AnalysisError("SCHEMA_MISMATCH", "Cannot convert tabular input in batches") from exc
        path.unlink()
        return None


def _stage_inputs(tables, scratch, limits):
    from pathlib import Path
    remaining = int(limits["max_temp_directory_size"].removesuffix("MiB")) * 1024**2
    staged = {}
    inputs = {}
    for name, value in tables.items():
        if isinstance(value, _BatchSource):
            if value not in staged:
                target = Path(scratch) / f"input-{len(staged)}.parquet"
                staged[value], size = value.stage(target, remaining)
                remaining -= size
                limits["max_temp_directory_size"] = f"{remaining}B"
            value = staged[value]
        inputs[name] = value
    return inputs


def query(sql: str, *, tables: Mapping[str, pl.DataFrame | pa.Table],
          parameters: Sequence | Mapping | None = None, max_rows: int | None = None, _group=None) -> pa.Table:
    """Run one SELECT over registered frames, verified scans and bounded staging files."""
    try:
        with TemporaryDirectory(prefix="analysis-sql-") as scratch:
            limits = engine_limits()
            tables = _stage_inputs(tables, scratch, limits)
            with duckdb.connect(":memory:", config={
                **limits,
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
                    if isinstance(table, _ParquetScan):
                        connection.register(name, table.dataset)
                        continue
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
                if _group is not None and parameters is None:
                    result = _reuse_group(connection, sql, result, _group)
                if max_rows is not None:
                    if not 1 <= max_rows <= 10_000:
                        raise AnalysisError("RESOURCE_LIMIT", "Expected an output limit between 1 and 10000 rows")
                    rows = result.limit(max_rows + 1).to_arrow_table()
                    if rows.num_rows > max_rows:
                        raise AnalysisError(
                            "RESOURCE_LIMIT", f"Query output exceeds {max_rows} rows. Check join multiplicity. "
                            "Independent scalar subqueries need no outer FROM. "
                            "Aggregate for totals or use LIMIT for a sample only.")
                else:
                    rows = result.to_arrow_table()
                if _group and _group.get("tagged"):
                    tags = rows.column(-1).to_pylist()
                    rows = rows.remove_column(rows.num_columns - 1)
                    if tags.count(0) == 1 and len(tags) > 1:
                        _group["excluded"] = tags.index(0)
                return rows
    except duckdb.InterruptException as error:
        raise AnalysisError("RESOURCE_LIMIT", "Query interrupted. Reduce the join or input range") from error
    except (duckdb.OutOfMemoryException, MemoryError) as error:
        raise AnalysisError("RESOURCE_LIMIT", str(error)) from error
    except duckdb.Error as error:
        detail = diagnostic(error)
        if isinstance(error, duckdb.BinderException) and "column" in str(error).lower():
            import json
            # Show only schema from already authorized frames. Never re-read a dataset.
            schemas = {}
            for alias, frame in list(tables.items())[:6]:
                columns = (frame.dataset.schema.names if isinstance(frame, _ParquetScan)
                           else frame.column_names if isinstance(frame, pa.Table) else frame.columns)
                schemas[alias] = columns[:12]
            detail = detail[:400] + " Input fields: " + json.dumps(schemas, ensure_ascii=False)[:480]
        raise AnalysisError("SQL_EXECUTION_ERROR", detail) from error
