"""Offline reference for the installed engines. Never evaluate user expressions."""
import ast
import difflib
import inspect
import json
import re
import sys

TOPICS = {
    "duckdb": {
        "join": ("Join on explicit keys. Pre-aggregate each many-side to the intended grain before summing.",
                 "SELECT a.k, b.n FROM a LEFT JOIN (SELECT k, count(*) n FROM b GROUP BY k) b ON a.k=b.k"),
        "window": ("Window functions preserve row count. QUALIFY filters their results.",
                   "SELECT k, v FROM t QUALIFY row_number() OVER (PARTITION BY k ORDER BY v DESC)=1"),
        "group by": ("Group non-aggregate expressions. WHERE filters rows, HAVING filters groups.",
                     "SELECT k, count(*) AS n FROM t GROUP BY k HAVING count(*) > 1"),
        "try_cast": ("Conversion failures yield NULL. Count those separately from missing inputs.",
                     "SELECT try_cast('42' AS INTEGER)"),
        "binder error": ("Check catalog field names, table aliases and types. Double quotes delimit identifiers, single quotes delimit text.",
                         """SELECT "field" FROM t WHERE "field" = 'value'"""),
        "parser error": ("Pass one SELECT or WITH query to analysis_query. Check reserved names, delimiters and commas.",
                         'WITH s AS (SELECT 1 AS "order") SELECT "order" FROM s'),
    },
    "polars": {
        "columnnotfounderror": ("Check df.schema. Strings in expression positions may name columns. Use pl.lit for literal values. Split dependent aliases across with_columns calls.",
                                'df.with_columns(pl.when(pl.col("n") > 0).then(pl.lit("yes")).otherwise(pl.lit("no")).alias("flag"))'),
        "duplicateerror": ("Use distinct output aliases and check overlapping join names.",
                           'df.select(pl.col("v").min().alias("lo"), pl.col("v").max().alias("hi"))'),
        "schemaerror": ("Check dtypes before joining. Inspect nulls introduced by non-strict casts.",
                        'df.with_columns(pl.col("v").cast(pl.Int64, strict=False))'),
    },
}
ALIASES = {
    "duckdb": {"qualify": "window", "窗口函数": "window", "关联": "join", "分组": "group by",
               "类型转换": "try_cast", "日期截断": "date_trunc", "日期解析": "strptime"},
    "polars": {"关联": "dataframe.join", "分组": "dataframe.group_by", "列不存在": "columnnotfounderror",
               "类型转换": "expr.cast", "条件": "when", "日期解析": "expr.str.strptime",
               "groupby": "dataframe.group_by", "strptime": "expr.str.strptime"},
}


def excerpt(value, size):
    text = " ".join((value or "").split())
    return text if len(text) <= size else text[:size] + "…"


def suggest(names, key):
    hits = sorted((n for n in names if key in n.lower()), key=lambda n: (len(n), n))[:6]
    return {"matches": hits or difflib.get_close_matches(key, names, n=5, cutoff=.48),
            "hint": "Use an exact function, method or error name."}


def example_block(examples):
    # Preserve whole doctest statements. Never execute examples or slice through a call.
    groups = []
    for line in examples.splitlines():
        if line.startswith(">>> "):
            groups.append([line[4:]])
        elif line.startswith("... ") and groups:
            groups[-1].append(line[4:])
    code = ""
    for group in groups:
        candidate = (code + "\n" + "\n".join(group)).strip()
        if len(candidate) > 600:
            break
        try:
            ast.parse(candidate)
        except SyntaxError:
            break
        code = candidate
    return code


def polars_ref(pl, key):
    col = pl.col("x")
    scopes = {"pl": pl, "DataFrame": pl.DataFrame, "LazyFrame": pl.LazyFrame,
              "Expr": pl.Expr, "Series": pl.Series, "Expr.str": type(col.str),
              "Expr.dt": type(col.dt), "Expr.list": type(col.list), "Expr.struct": type(col.struct)}
    key = re.sub(r"^(pl|polars)\.", "", key)
    key = re.sub(r"^df\.", "dataframe.", key)
    key = re.sub(r"^lf\.", "lazyframe.", key)
    names = {f"{prefix}.{attr}": (obj, attr) for prefix, obj in scopes.items()
             for attr in dir(obj) if not attr.startswith("_")}
    choices = [n for n in names if n.lower() == key or n.lower().endswith("." + key)]
    if not choices:
        return suggest(names, key)
    name = choices[0]
    obj, attr = names[name]
    method = inspect.getattr_static(obj, attr, None)
    try:
        signature = str(inspect.signature(method))
    except (ValueError, TypeError):
        signature = ""
    doc = inspect.getdoc(method) or ""
    body, _, examples = doc.partition("Examples\n--------")
    result = {"api": name, "signature": excerpt(signature, 500), "documentation": excerpt(body, 650)}
    example = example_block(examples)
    if example:
        result["example"] = example
    if len(choices)>1:
        result["alternatives"] = choices[1:5]
    return result


def duckdb_ref(duckdb, key):
    # Only built-in scalar, aggregate and window functions in an empty database.
    with duckdb.connect(":memory:", config={"enable_external_access": "false", "threads": "1"}) as db:
        rows = db.execute("""
            SELECT description, parameters, parameter_types, return_type, examples
            FROM duckdb_functions()
            WHERE internal AND function_name=? AND function_type IN ('scalar','aggregate','window')
            ORDER BY len(parameters), parameter_types LIMIT 5
        """, [key]).fetchall()
        if not rows:
            names = db.execute("""
                SELECT DISTINCT function_name FROM duckdb_functions()
                WHERE internal AND function_type IN ('scalar','aggregate','window') ORDER BY 1
            """).fetchall()
            return suggest([r[0] for r in names] + list(TOPICS["duckdb"]), key)
    signatures = []
    for _, params, types, ret, _ in rows:
        args = ", ".join(f"{p} {t}" for p,t in zip(params,types))
        signatures.append(excerpt(f"{key}({args}) -> {ret}", 175))
    return {"api": key, "signatures": signatures[:4], "moreOverloads": len(rows)>4,
            "documentation": excerpt(rows[0][0], 450), "example": next(
                (ex for row in rows for ex in (row[4] or []) if ex and len(ex) <= 320), "")}


def sql_error_note(detail):
    """Only look up known error classes. Never send SQL or values to search."""
    import sqlite3
    topic = next((name for name in ("Binder Error", "Parser Error", "Conversion Error")
                  if name.lower() in detail.lower()), None)
    if not topic:
        return None
    try:
        result = lookup(dict(operation="search_error", engine="duckdb", query=topic))
        for match in result.get("matches", []):
            if match["name"].lower() == topic.lower():
                return dict(topic=topic, source="offline", tip=match["documentation"][:240])
    except (OSError, ValueError, sqlite3.Error, KeyError, TypeError):
        pass
    return None


def lookup(request):
    from .doc_search import KINDS, search
    if not isinstance(request, dict) or set(request) - {"engine", "query", "operation"}:
        raise ValueError()
    operation = request.get("operation", "get_api")
    engine, query = request.get("engine"), request.get("query")
    if engine == "sdk" or (operation == "get_api" and "engine" not in request):
        engine = "analysis-sdk"
    limit = {"get_api": 96, "search_error": 512}.get(operation, 192)
    if operation not in KINDS or not isinstance(query, str) or not query.strip() or len(query) > limit:
        raise ValueError()
    if engine in (None,"analysis-sdk") and "reportspec" in query.lower():
        from .report_spec import ASSETS, mode, bundle
        if mode() == "quality":
            import json
            manifest = bundle()
            items = json.loads((ASSETS/"components.json").read_text("utf8"))
            key = query.strip().lower()
            topic = next((x for x in items if x["id"].lower()==key), None)
            if not topic and operation == "search_error":
                topic = items[-1]
            if not topic:
                topic = next((x for x in items[1:] if any(w in x["scenario"].lower()
                              for w in key.split() if w != "reportspec")),items[0])
            if topic["id"] != "ReportSpec":
                return dict(source="frontend-resource-hub",engine="analysis-sdk",version="2",
                            resourceVersion=manifest["resourceVersion"],manifest="/assets/spec2/manifest.json",
                            docsSha256=manifest["files"]["components.json"], **topic)
            return dict(source="frontend-resource-hub",engine="analysis-sdk",version="2",
                        resourceVersion=manifest["resourceVersion"],manifest="/assets/spec2/manifest.json",
                        docsSha256=manifest["files"]["components.json"],
                        components=[x["id"] for x in items], **topic,
                        assets=[dict(path="/assets/spec2/"+n,sha256=manifest["files"][n])
                                for n in ("report.js","report.css","financial.js")])
    if operation != "get_api":
        return search(operation, engine, query)
    if not engine or not re.fullmatch(r"[\w. ]+(?:\(\))?", query.strip()):
        raise ValueError()
    if engine not in ("duckdb", "polars"):
        return search(operation, engine, query)
    key = query.strip().lower().removesuffix("()")
    if not key or not re.fullmatch(r"[\w. ]+", key):
        raise ValueError()
    if engine == "polars":
        import polars as library
        key = key.removeprefix("polars.exceptions.")
    else:
        import duckdb as library
    key = ALIASES[engine].get(key, key)
    result = {"engine":engine, "version":library.__version__}
    if key in TOPICS[engine]:
        advice, example = TOPICS[engine][key]
        result.update(source="sdk-guide", topic=key, documentation=advice, example=example)
    else:
        fn = polars_ref if engine == "polars" else duckdb_ref
        result.update(source="installed", **fn(library,key))
    return result


if __name__ == "__main__":
    try:
        raw = sys.stdin.buffer.read(2049)
        if len(raw)>2048:
            raise ValueError()
        print(json.dumps(lookup(json.loads(raw)),ensure_ascii=False))
    except (ValueError, TypeError, RecursionError):
        print(json.dumps({"code":"INVALID_REQUEST","detail":"Use engine and a short API name, topic or error class."}))
        sys.exit(1)
