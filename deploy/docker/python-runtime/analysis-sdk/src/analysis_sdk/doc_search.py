"""Read only the image's versioned FTS index. No workspace, network or dynamic imports."""
import re
import sqlite3
from contextlib import closing
from pathlib import Path

from .docs import ALIASES

INDEX = Path(__file__).with_name("analysis-docs") / "index.sqlite"
KINDS = {"get_api": "api", "search_docs": None, "search_error": "error", "get_examples": "example"}
TERMS = {"聚合": "agg", "分组": "group_by", "关联": "join", "窗口": "window", "读取": "read",
         "图表": "charts", "快照": "snapshot", "类型转换": "cast", "表引用": "tableref"}


def search(operation, engine, query):
    if not INDEX.is_file():
        import json
        manifest = json.loads(INDEX.with_name("manifest.json").read_text(encoding="utf-8"))
        if engine is not None and engine not in manifest:
            raise ValueError()
        return {"status": "INDEX_UNAVAILABLE"}
    with closing(sqlite3.connect(INDEX.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        versions = dict(db.execute("SELECT engine,version FROM versions"))
        if engine is not None:
            if engine not in versions:
                raise ValueError()
            if not versions[engine]:
                return {"engine": engine, "status": "NOT_INSTALLED"}
        key = query.strip().lower().removesuffix("()")
        if engine:
            key = key.removeprefix(engine.replace("-", "_") + ".")
        key = re.sub(r"^(?:pl\.)?df\.", "dataframe.", key)
        kind = KINDS[operation]
        if engine == "analysis-sdk" and kind == "api" and key in {"report", "charts", "tables", "analysiscontext"}:
            # Names come only from the installed image index, never user-selected imports.
            rows = db.execute(
                "SELECT name,params FROM docs WHERE engine=? AND kind='api' AND lower(name) GLOB ? ORDER BY name LIMIT 48",
                (engine, key + ".*")).fetchall()
            methods = [name for name, _ in rows]
            if methods:
                scope = methods[0].split(".")[0]
                item = dict(engine=engine, version=versions[engine], kind="api", name=scope, methods=methods)
                if key in {"report", "charts"}:
                    # Preserve methods for old clients. Avoid one lookup per method in code fallback.
                    item["parameters"] = {name: params for name, params in rows if params and len(params) <= 200}
                constructor = db.execute("SELECT params,body FROM docs WHERE engine=? AND kind='api' AND name=?",
                                         (engine,scope)).fetchone()
                if constructor:
                    item.update(signature=scope+constructor[0],documentation=constructor[1][:300])
                return {"status":"OK", "matches":[item]}
        if engine == "analysis-sdk" and kind == "api" and (" " in key or key.startswith("runtime_python_")):
            # Match MCP identifiers across separators and word order; require
            # every name component so broad queries cannot invent an API hit.
            parts = set(re.findall(r"[a-z0-9]+", key.removeprefix("runtime_python_")))
            candidates = [name for (name,) in db.execute(
                "SELECT name FROM docs WHERE engine=? AND kind='api' AND instr(name,'_')>0", (engine,))
                if set(re.findall(r"[a-z0-9]+", name.lower())) <= parts]
            if len(candidates) == 1:
                key = candidates[0].lower()
        terms = re.findall(r"[a-z0-9_]+|[\u4e00-\u9fff]+", key)
        aliases = {v for k, v in TERMS.items() if k in key}
        if engine in (None, "analysis-sdk"):
            aliases.update(term for term in ("数据集", "逻辑表", "成果输出", "报告", "快照", "工作表") if term in key)
        for library, mapping in ALIASES.items():
            if not engine or engine == library:
                aliases.update(v for k, v in mapping.items() if k == key)
        words = list(dict.fromkeys(t for t in terms if len(t.strip("_")) > 1))
        if kind == "error":
            # Prioritize the exception class even at the end of a diagnostic.
            words.sort(key=lambda t: not t.endswith(("error", "exception")))
        words = words[:16]
        words += sorted(aliases - set(words))
        if not words:
            return {"status": "NO_MATCH", "matches": []}
        # FTS operators are generated here. Even error messages are always literal tokens.
        expr = " OR ".join('"' + word.replace('"', '""') + '"' for word in words)
        rows = db.execute("""
            SELECT engine,kind,name,params,body FROM docs WHERE docs MATCH :expr
            AND (:engine IS NULL OR engine=:engine) AND (:kind IS NULL OR kind=:kind)
            AND (:kind IS NOT 'error' OR instr(:key, lower(name))>0 OR
                 instr(lower(name),:key)>0 OR instr(lower(tags),:key)>0 OR
                 (length(tags)>0 AND instr(:key,lower(tags))>0) OR lower(name)=:alias)
            AND (:kind IS NOT 'api' OR lower(name)=:key OR
                 substr(lower(name),-length(:key)-1)='.'||:key)
            ORDER BY CASE
                WHEN lower(name)=:key THEN 0
                WHEN substr(lower(name),-length(:key)-1)='.'||:key THEN 1
                WHEN kind IN ('guide','example') AND length(name)>=5
                     AND instr(' '||:key||' ',' '||lower(name)||' ')>0 THEN 2
                WHEN kind='api' AND instr(:key,lower(name)||' ')>0
                     AND instr(lower(params),:parameter)>0 THEN 2
                WHEN kind='error' AND instr(:key,lower(name))>0 THEN 3
                ELSE 4 END, bm25(docs,12,4,6,1), name LIMIT 3
        """, dict(expr=expr, engine=engine, kind=kind, key=key,
                  parameter=key.split()[-1], alias=ALIASES.get(engine or "polars", {}).get(key, ""))).fetchall()
    matches = []
    for lib, category, name, params, body in rows:
        item = dict(engine=lib, version=versions[lib], kind=category, name=name)
        if category == "example":
            item.update(verified=True, code=body)
            if lib == "analysis-sdk" and name == "read_file":
                item["fixture"] = "Mounted sample.csv with k,v headers and two rows (a,1), (b,2)"
        else:
            if params:
                item["signature"] = name + params if params.startswith("(") else params
            item["documentation"] = body if kind else body[:300]
        matches.append(item)
        if kind in ("api", "example") or category == "example":
            break
    return {"status": "OK" if matches else "NO_MATCH", "matches": matches}
