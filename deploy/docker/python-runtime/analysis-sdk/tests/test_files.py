from hashlib import sha256
from io import BytesIO
import json
import subprocess
import sys

import polars as pl
import pytest

from analysis_sdk import AnalysisContext, AnalysisError, list_files, preview_file, read_file, resolve_file


def mount(root, files):
    entries = []
    for path, data in files.items():
        output = root / path
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes(data)
        entries.append(dict(path=path, size=len(data), sha256=sha256(data).hexdigest(), objectVersion="v1"))
    (root / "input/manifest.json").write_text(json.dumps(dict(
        schemaVersion="coding_node_input.v1", inputSnapshotVersion="v1", files=entries)))


@pytest.mark.parametrize("codec", ["utf-8", "utf-8-sig", "gb18030", "utf-16", "utf-32"])
def test_chinese_header(tmp_path, codec):
    mount(tmp_path, {"input/data/1/汇总.csv": '组别,值\r\n甲,12\r\n乙,13\r\n'.encode(codec)})
    assert list_files(workspace=tmp_path)[0]["path"] == "input/data/1/汇总.csv"
    sample = preview_file("汇总.csv", workspace=tmp_path, rows=1)
    assert sample["encoding"] == codec
    assert sample["fields"] == [{"name": "组别", "type": "String"}, {"name": "值", "type": "Int64"}]
    assert sample["rows"] == [["甲", 12]]
    assert read_file("汇总.csv", workspace=tmp_path)["值"].sum() == 25
    assert resolve_file("汇总.csv", workspace=tmp_path).is_absolute()
    with pytest.raises(AnalysisError):
        AnalysisContext.from_task(tmp_path)


def test_ambiguous_and_unmounted(tmp_path):
    mount(tmp_path, {"input/a/x.csv": b"x\n1", "input/b/x.csv": b"x\n2"})
    (tmp_path / "input/private.csv").write_bytes(b"private")
    for name in ["x.csv", "input/private.csv", "../x.csv", "/etc/passwd", "input/../x.csv", "input/manifest.json"]:
        with pytest.raises(AnalysisError):
            read_file(name, workspace=tmp_path)
    assert read_file("input/a/x.csv", workspace=tmp_path).item() == 1
    path = tmp_path / "input/a/x.csv"
    path.write_bytes(b"x\n9")
    with pytest.raises(AnalysisError, match="integrity"):
        preview_file("input/a/x.csv", workspace=tmp_path)
    path.unlink()
    path.symlink_to(tmp_path / "input/b/x.csv")
    with pytest.raises(AnalysisError, match="Symbolic"):
        list_files(workspace=tmp_path)


def test_tabular(tmp_path):
    mount(tmp_path, {"input/a.tsv": b"code\tvalue\n001\t2.5",
                     "input/b.csv": b'code;value\n"a;b";1',
                     "input/c.csv": b"x,x\n1,2"})
    assert read_file("a.tsv", workspace=tmp_path, schema_overrides={"code": pl.String}).row(0) == ("001", 2.5)
    assert preview_file("b.csv", workspace=tmp_path)["rows"] == [["a;b", 1]]
    with pytest.raises(AnalysisError):
        read_file("c.csv", workspace=tmp_path)


@pytest.mark.parametrize("fmt", ["json", "jsonl", "parquet", "arrow", "xlsx"])
def test_formats(tmp_path, fmt):
    buf = BytesIO()
    df = pl.DataFrame({"a": [1, 2]})
    if fmt == "xlsx":
        import openpyxl
        wb = openpyxl.Workbook()
        wb.active.append(["a"])
        wb.active.append([1])
        wb.active.append([2])
        wb.save(buf)
    else:
        getattr(df, "write_"+{"arrow":"ipc", "jsonl":"ndjson"}.get(fmt, fmt))(buf)
    name = "table." + fmt
    mount(tmp_path, {"input/" + name: buf.getvalue()})
    assert preview_file(name, workspace=tmp_path)["rows"] == [[1], [2]]
    assert read_file(name, workspace=tmp_path).to_dicts() == df.to_dicts()


def test_preview_bounds_and_cli(tmp_path):
    data = b'{"x":"' + b'a'*4000 + b'"}'
    mount(tmp_path, {"input/data/0/x.json": b'[' + b','.join([data]*400) + b']'})
    result = preview_file("x.json", workspace=tmp_path)
    assert result["sampleRows"] == 32 and len(result["rows"][0][0]) == 120
    with pytest.raises(AnalysisError):
        preview_file("x.json", rows=100, workspace=tmp_path)
    for args in (["--files"], ["--preview", "x.json"]):
        out = subprocess.check_output([sys.executable,"-m","analysis_sdk",*args], cwd=tmp_path)
        assert json.loads(out)["status"] == "SUCCEEDED" and len(out) < 7000


def test_inventory_validation(tmp_path):
    data = b"id\n1"
    dataset = dict(datasetReference="a",path="input/data/x.csv",format="CSV",bytes=len(data),
                   sha256=sha256(data).hexdigest(),rowCount=2,inputStatus="SOURCE_INCOMPLETE")
    supply = dict(schemaVersion="native-data-supply-inventory.v1",datasets=[dataset])
    mount(tmp_path, {dataset["path"]: data,"input/data-supply-manifest.json":json.dumps(supply).encode()})
    with pytest.raises(AnalysisError, match="DATASET_INCOMPLETE"):
        preview_file("x.csv", workspace=tmp_path)
    with pytest.raises(AnalysisError, match="row count"):
        read_file("x.csv", workspace=tmp_path, allow_partial=True)


def test_preview_reuse_is_bounded_and_verified(tmp_path, monkeypatch):
    from analysis_sdk import files
    calls = []
    original = files._read

    def counted(*args, **kwargs):
        calls.append(args[0])
        return original(*args, **kwargs)

    monkeypatch.setattr(files, "_read", counted)
    path = "input/data/1/test.csv"
    mount(tmp_path, {path: b"n\n1"})
    first = preview_file("test.csv", workspace=tmp_path)
    first["rows"].clear()
    assert preview_file(path, workspace=tmp_path)["rows"] == [[1]]
    assert len(calls) == 1
    assert preview_file(path, rows=0, workspace=tmp_path)["rows"] == []
    preview_file(path, encoding="utf-8", workspace=tmp_path)
    assert len(calls) == 3
    (tmp_path / path).write_bytes(b"n\n2")
    with pytest.raises(AnalysisError, match="integrity"):
        preview_file(path, workspace=tmp_path)
    mount(tmp_path, {path: b"n\n2"})
    assert preview_file(path, workspace=tmp_path)["rows"] == [[2]]
    assert len(calls) == 4


def test_content_identity_and_read_diagnostics(tmp_path):
    data = "列\n甲".encode("utf-8-sig")
    mount(tmp_path, {"input/1/a.csv": data, "input/2/a.csv": b"x\n1",
                     "input/3/data.json": b'{"private": '})
    listing = {item["path"]: item for item in list_files(workspace=tmp_path)}
    sample = preview_file("input/1/a.csv", workspace=tmp_path)
    assert sample["sha256Prefix"] == listing["input/1/a.csv"]["sha256Prefix"] == sha256(data).hexdigest()[:16]
    assert sample["sha256Prefix"] != listing["input/2/a.csv"]["sha256Prefix"]
    with pytest.raises(AnalysisError, match="AMBIGUOUS_FILE"):
        preview_file("a.csv", workspace=tmp_path)
    with pytest.raises(AnalysisError, match="Invalid JSON record") as ex:
        read_file("data.json", workspace=tmp_path)
    assert "private" not in str(ex.value)
    mount(tmp_path, {"input/1/a.csv": b"x\n\xff"})
    with pytest.raises(AnalysisError, match="UNSUPPORTED_ENCODING"):
        read_file("a.csv", workspace=tmp_path, encoding="utf-8")


def test_version_uses_platform_parent_not_mount_index(tmp_path):
    path = "input/data/0/selected-v2-of-2-created-2026-12-21T05-12-08.932Z/sample.csv"
    mount(tmp_path, {path: b"x\n1"})
    for item in [preview_file("sample.csv", workspace=tmp_path), list_files(workspace=tmp_path)[0]]:
        assert item["selectedVersion"] == item["selectedCount"] == 2
        assert item["createdUtc"] == "2026-12-21T05:12:08.932Z"


def test_file_tools(tmp_path):
    from analysis_sdk import first_row, field_stats, compare_files
    a, b = "input/data/0/a.csv", "input/data/1/a.csv"
    mount(tmp_path, {a: b"key,x,y\na,1,2\na,1,3\nb,,4", b: b"key,x,z\na,test,4"})
    frame = read_file(a, workspace=tmp_path)
    assert first_row(frame) == first_row(a, workspace=tmp_path) == dict(key="a", x=1, y=2)
    assert first_row(frame.clear()) is None
    assert field_stats(frame, columns="x")["fields"]["x"] == dict(
        type="Int64", nulls=1, distinct=1, min=1, max=1, mean=1)
    assert field_stats(a, workspace=tmp_path)["fields"]["key"]["distinct"] == 2
    diff = compare_files(a, b, workspace=tmp_path)
    assert diff["typeChanges"] == {"x": ["Int64", "String"]}
    assert diff["added"] == ["z"] and diff["removed"] == ["y"]
    assert diff["rowCountDelta"] == -2 and not diff["identicalContent"]
    with pytest.raises(AnalysisError):
        compare_files(a, a, workspace=tmp_path)
    with pytest.raises(AnalysisError):
        first_row("a.csv", workspace=tmp_path)
    (tmp_path / b).write_bytes(b"key,x,z\na,edit,4")
    with pytest.raises(AnalysisError):
        compare_files(a, b, workspace=tmp_path)


def test_compare_selected_pair(tmp_path):
    from analysis_sdk import compare_files
    old = "input/data/1/selected-v1-of-2-created-2026-12-21T03-01-01Z/table.csv"
    new = "input/data/0/selected-v2-of-2-created-2026-12-21T05-01-01Z/table.csv"
    mount(tmp_path, {new: b"a\n2\n3", old: b"a\n1"})
    with pytest.raises(AnalysisError) as ambiguous:
        preview_file("table.csv", workspace=tmp_path)
    assert ambiguous.value.code == "AMBIGUOUS_FILE"
    assert '"operation": "compare"' in ambiguous.value.detail
    assert old in ambiguous.value.detail and new in ambiguous.value.detail
    diff = compare_files(workspace=tmp_path)
    assert diff["left"]["path"] == old and diff["right"]["path"] == new
    assert diff["rowCountDelta"] == 1
    assert compare_files(new, old, workspace=tmp_path)["rowCountDelta"] == -1
    assert preview_file(old, workspace=tmp_path)["sha256"] == diff["left"]["sha256"]
    for bad in [new.replace("table", "other"), new.replace("of-2", "of-3"), new.replace("v2-", "v1-")]:
        mount(tmp_path, {old: b"a\n1", bad: b"a\n2"})
        with pytest.raises(AnalysisError, match="unique mounted version pair"):
            compare_files(workspace=tmp_path)


def test_inventory_content_requires_exact_verified_task_path(tmp_path):
    from analysis_sdk.files import file_content
    name = "input/data/2/data-supply-manifest.json"
    source = b'{"schemaVersion":"native-data-supply-inventory.v1","datasets":[]}'
    mount(tmp_path, {name: source})
    assert file_content(name, workspace=tmp_path)["text"] == source.decode()
    assert not list_files(workspace=tmp_path)
    for wrong in ("data-supply-manifest.json", name.replace("/2/", "/3/"), "input/manifest.json"):
        with pytest.raises(AnalysisError):
            file_content(wrong, workspace=tmp_path)
    (tmp_path / name).write_bytes(source + b" ")
    with pytest.raises(AnalysisError, match="Snapshot"):
        file_content(name, workspace=tmp_path)
    mount(tmp_path, {name: source + b" " * 6200})
    with pytest.raises(AnalysisError, match="Large supply inventory"):
        file_content(name, workspace=tmp_path)


def test_content_preserves_nested_values_without_widening_table_discovery(tmp_path):
    from analysis_sdk import file_content
    text = '{"nested":[{"n":1.2300,"id":9007199254740993}]}'
    mount(tmp_path, {"input/a/report.json": text.encode(), "input/b/notes.md": b"# Notes"})
    assert file_content("report.json", workspace=tmp_path)["text"] == text
    assert file_content("notes.md", workspace=tmp_path)["complete"]
    assert len(list_files(workspace=tmp_path)) == 1
    assert len(list_files(workspace=tmp_path, documents=True)) == 2
    mount(tmp_path, {"input/b/notes.md": b"# Notes"})
    with pytest.raises(AnalysisError, match="Unknown input"):
        file_content("report.json", workspace=tmp_path)


@pytest.mark.parametrize("data", [b"X" * 6145, b"\xff"])
def test_content_never_returns_silent_partial_text(tmp_path, data):
    from analysis_sdk import file_content
    mount(tmp_path, {"input/a/notes.txt": data})
    with pytest.raises(AnalysisError):
        file_content("notes.txt", workspace=tmp_path)


def test_excel_inventory_named_sheet_profile_and_frame(tmp_path):
    import openpyxl
    from analysis_sdk import workbook, read_sheet
    book = openpyxl.Workbook()
    book.active.append(["cover"])
    data = book.create_sheet("明细")
    data.append(["title"])
    data.append(["code", "value"])
    data.append(["001", 4])
    data.append(["002", "=2+2"])
    buf = BytesIO()
    book.save(buf)
    mount(tmp_path, {"input/a/report.xlsx": buf.getvalue()})
    assert workbook("report.xlsx", workspace=tmp_path)["sheets"] == ["Sheet", "明细"]
    profile = workbook("report.xlsx", sheet="明细", header_row=2, workspace=tmp_path)
    assert profile["columns"][1]["numeric"]["sum"] == "4"
    assert profile["columns"][1]["types"]["formula"] == 1
    df = read_sheet("report.xlsx", "明细", header_row=2, workspace=tmp_path)
    assert df.rows() == [("001", 4), ("002", None)]
    assert read_file("report.xlsx", sheet="明细", header_row=2, workspace=tmp_path).equals(df)
    with pytest.raises(AnalysisError):
        read_file("report.xlsx", sheet="明细", allow_partial=True, workspace=tmp_path)
    with pytest.raises(AnalysisError):
        read_sheet("report.xlsx", "unknown", workspace=tmp_path)
    (tmp_path / "input/a/report.xlsx").write_bytes(b"changed")
    with pytest.raises(AnalysisError):
        read_file("report.xlsx", sheet="明细", header_row=2, workspace=tmp_path)
    with pytest.raises(AnalysisError):
        workbook("report.xlsx", workspace=tmp_path)


def test_empty_catalog_keeps_identity_without_preview_or_join_candidates(tmp_path, monkeypatch):
    from analysis_sdk import tables, files
    from analysis_sdk.catalog_discovery import search_catalog
    values = [("VERIFIED_EMPTY_SNAPSHOT", b""), ("SOURCE_UNKNOWN", b""),
              ("DELIVERED_SNAPSHOT", b'{"id":1}\n'), ("SOURCE_INCOMPLETE", b"")]
    datasets = [dict(datasetReference=f"src{i}", path=f"input/data/{i}.jsonl", format="JSON_LINES",
                     bytes=len(data), sha256=sha256(data).hexdigest(), rowCount=int(bool(data)),
                     observedFields=["id"], inputStatus=status) for i, (status, data) in enumerate(values)]
    supply = dict(schemaVersion="native-data-supply-inventory.v1", datasets=datasets)
    mount(tmp_path, {**{d["path"]: values[i][1] for i, d in enumerate(datasets)},
                     "input/data-supply-manifest.json": json.dumps(supply).encode()})
    original = files.preview_file
    visited = []

    def preview(name, **kwargs):
        visited.append(name)
        return original(name, **kwargs)

    monkeypatch.setattr(files, "preview_file", preview)
    page = tables.catalog(workspace=tmp_path)
    assert visited == ["input/data/2.jsonl"]
    assert [t["state"] for t in page["tables"]] == ["EMPTY", "NO_ROWS_DELIVERED", "READY"]
    assert [t["rowCount"] for t in page["tables"]] == [0, 0, 1]
    assert not page["sharedColumns"]
    ctx = AnalysisContext.from_task(tmp_path)
    assert ctx.dataset_profile("src0")["state"] == "EMPTY"
    assert search_catalog(ctx, "src0")["candidates"][0]["skipDataRead"]
    assert all("rowCount" in item for item in list_files(workspace=tmp_path))
    with pytest.raises(AnalysisError, match="DATASET_INCOMPLETE"):
        ctx.dataset_profile("src3")
    (tmp_path / datasets[0]["path"]).write_bytes(b"x")
    with pytest.raises(AnalysisError, match="integrity"):
        tables.catalog(workspace=tmp_path)
