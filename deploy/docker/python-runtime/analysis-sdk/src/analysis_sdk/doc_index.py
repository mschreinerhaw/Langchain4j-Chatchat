"""Compile the immutable reference at image build time, outside any user workspace."""
import hashlib
import importlib.util
import inspect
import json
import re
import sqlite3
from contextlib import chdir, closing
from pathlib import Path
from tempfile import TemporaryDirectory
from textwrap import dedent

from .docs import TOPICS, excerpt

ROOT = Path(__file__).parent / "analysis-docs"


def members(engine, lib, spec):
    for prefix in spec["scopes"]:
        scope = lib
        for part in prefix.split(".") if prefix else ():
            if inspect.ismodule(scope) and not hasattr(scope, part):
                importlib.import_module(scope.__name__ + "." + part)
            scope = getattr(scope, part)
        names = lib.__all__ if engine == "analysis-sdk" and not prefix else dir(scope)
        for key in sorted(names):
            if key.startswith("_"):
                continue
            item = inspect.getattr_static(scope, key, None)
            if isinstance(item, (classmethod, staticmethod)):
                item = item.__func__
            if not callable(item) and not isinstance(item, property):
                continue
            if engine == "analysis-sdk" and inspect.ismodule(scope) and not getattr(item, "__module__", "").startswith("analysis_sdk"):
                continue
            try:
                signature = str(inspect.signature(item))
            except (TypeError, ValueError):
                signature = ""
            name = (prefix + "." + key).strip(".")
            yield name, excerpt(signature, 750), excerpt(inspect.getdoc(item), 950)


def examples(db, versions):
    from .doc_examples import CASES
    with TemporaryDirectory() as tmp, chdir(tmp):
        path = Path("input/data/0/sample.csv")
        path.parent.mkdir(parents=True)
        data = b"k,v\na,1\nb,2\n"
        path.write_bytes(data)
        Path("input/manifest.json").write_text(json.dumps(dict(
            schemaVersion="coding_node_input.v1", inputSnapshotVersion="v1",
            files=[dict(path=str(path), size=len(data), sha256=hashlib.sha256(data).hexdigest(), objectVersion="v1")])))
        for engine, name, tags, fn in CASES:
            if not versions.get(engine):
                continue
            if engine in ("openpyxl","xlsxwriter") and not (versions.get("openpyxl") and versions.get("xlsxwriter")):
                continue
            fn()
            source = dedent(inspect.getsource(fn).split("\n", 1)[1]).strip()
            db.execute("INSERT INTO docs VALUES(?,?,?,?,?,?)", (name, "", tags, source, engine, "example"))


def build(dest=ROOT / "index.sqlite"):
    if not __debug__:
        raise RuntimeError("Example verification requires assertions")
    manifest = json.loads((ROOT / "manifest.json").read_text(encoding="utf-8"))
    versions = {}
    temp = dest.with_suffix(".building")
    temp.unlink(missing_ok=True)
    with closing(sqlite3.connect(temp)) as db:
        db.execute("CREATE VIRTUAL TABLE docs USING fts5(name,params,tags,body,engine UNINDEXED,kind UNINDEXED)")
        db.execute("CREATE TABLE versions(engine TEXT PRIMARY KEY,version TEXT)")
        for engine,spec in manifest.items():
            module = spec.get("module",engine)
            if importlib.util.find_spec(module) is None:
                versions[engine] = None
                continue
            lib = importlib.import_module(module)
            versions[engine] = lib.__version__
            def add(name, params, tags, body, kind):
                db.execute("INSERT INTO docs VALUES(?,?,?,?,?,?)",(name,params,tags,body,engine,kind))
            for name,params,body in members(engine,lib,spec):
                add(name,params,"",body,"api")
            if engine == "analysis-sdk":
                add("frontend_generate_report", "(title, sections, summary?, sourceNote?, metrics?, theme?, fileName?)",
                    "frontend_report sections charts tableRef metrics",
                    "MCP tool. Use SQL reportBinding.section directly or {tableRef,chartType,x,y} for automatic ranges. "
                    "One SELECT can serve series (x,y) and snapshots (row:1, columns:[fieldA,fieldB], 1-based row). Default financial-light. Replace chartType with intent: trend, comparison, ranking, composition (parts only), change, relationship (numeric x). Keep source order and set options.unit. Path alone runs registered checks via runtime_browser_test. Custom sections: [{title, conclusion, charts:[{chartType,tableRef,x,y}]}]. "
                    "Use a registered resultTable, x:1 and y:[2]. Narrative: {{cell:r_...:1:2}} "
                    "(1-based row and column) or {{metric:id}} with metrics:{id:{tableRef,field,where}}. "
                    "Optional minusWhere subtracts a cell; percentOf:{field,where} divides and formats %. "
                    "Updates use base + changes. Returns report and browserBatch.", "api")
            if engine == "duckdb":
                with lib.connect(":memory:",config={"threads":"1","enable_external_access":"false"}) as conn:
                    for name,params,body in conn.execute("""
                        SELECT function_name, '(' || array_to_string(parameter_types, ', ') || ') -> ' || return_type,
                               description FROM duckdb_functions()
                        WHERE internal AND function_type IN ('scalar','aggregate','window')
                        QUALIFY row_number() OVER(PARTITION BY function_name ORDER BY len(parameters),parameter_types)=1
                    """).fetchall():
                        add(name,params or "","",excerpt(body,600),"api")
            for topic,(text,example) in TOPICS.get(engine,{}).items():
                add(topic,"","",text+" "+example,"error" if topic.endswith("error") else "guide")
            md = ROOT / (engine + ".md")
            if md.is_file():
                for block in re.split(r"^## ",md.read_text(encoding="utf-8"),flags=re.M)[1:]:
                    header,body = block.split("\n",1)
                    kind,name,tags = header.split(" | ")
                    if kind not in ("guide","error"):
                        raise ValueError("Unsupported reference type")
                    add(name,"",tags,body.strip(),kind)
        examples(db,versions)
        db.executemany("INSERT INTO versions VALUES (?,?)",versions.items())
        db.commit()
        print("Indexed",db.execute("SELECT count(*) FROM docs").fetchone()[0],versions)
    temp.replace(dest)


if __name__ == "__main__":
    build()
