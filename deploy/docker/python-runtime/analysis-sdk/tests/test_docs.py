import ast
import json
import pytest
from analysis_sdk.docs import lookup


@pytest.mark.parametrize("name", ["df.join", "df.with_columns", "df.group_by", "Expr.str.strptime",
                                  "when", "df.select", "df.filter", "DataFrame.pivot", "DataFrame.unpivot"])
def test_examples_are_complete(name):
    result = lookup({"engine":"polars", "query":name})
    assert result["source"] == "installed"
    assert result["example"]
    ast.parse(result["example"])
    assert len(json.dumps(result).encode()) < 4096


@pytest.mark.parametrize("request_body", [
    {"engine":"duckdb", "query":"date_trunc; SELECT 1"},
    {"engine":"polars", "query":"df.join", "path":"input"},
    {"engine":"polars", "query":"x"*97},
    {"engine":"unknown", "query":"help"},
])
def test_invalid_request(request_body):
    with pytest.raises(ValueError):
        lookup(request_body)


def test_topics_and_lookup_are_separate():
    assert lookup({"engine":"duckdb","query":"关联"})["source"] == "sdk-guide"
    assert lookup({"engine":"duckdb","query":"日期截断"})["api"] == "date_trunc"
    assert "api" not in lookup({"engine":"polars","query":"__class__"})


@pytest.fixture(scope="module")
def reference(tmp_path_factory):
    from analysis_sdk import doc_index, doc_search
    with pytest.MonkeyPatch.context() as patch:
        if not doc_search.INDEX.is_file():
            path = tmp_path_factory.mktemp("reference") / "index.sqlite"
            doc_index.build(path)
            patch.setattr(doc_search, "INDEX", path)
        yield lookup


@pytest.mark.parametrize("operation,engine,query,expected", [
    ("search_docs", "analysis-sdk", "tableRef", "read_table"),
    ("search_docs", "analysis-sdk", "快照", "AnalysisContext.load_dataset"),
    ("search_docs", "polars", "DataFrame.join how", "DataFrame.join"),
    ("search_error", "polars", "polars.exceptions.ColumnNotFoundError: missing", "columnnotfounderror"),
    ("search_error", "analysis-sdk", "DATASET_NOT_FOUND", "DATASET_NOT_FOUND"),
    ("search_error", "duckdb", "Binder Error: invalid field", "binder error"),
    ("get_api", "pyarrow", "Table.cast", "Table.cast"),
    ("get_api", "analysis-sdk", "Report.save", "Report.save"),
    ("get_api", "analysis-sdk", "frontend_report generate sections charts tableRef metrics", "frontend_generate_report"),
    ("get_examples", "duckdb", "窗口函数", "window"),
    ("get_examples", "analysis-sdk", "query", "query"),
    ("get_examples", "analysis-sdk", "frontend_generate_report donut pie section charts", "frontend_generate_report"),
    ("search_docs", "analysis-sdk", "frontend_generate_report sections charts donut chartType inline data", "frontend_generate_report"),
    ("get_examples", "polars", "join", "DataFrame.join"),
])
def test_reference(reference, operation, engine, query, expected):
    result = reference(dict(operation=operation, engine=engine, query=query))
    hit = result["matches"][0]
    assert hit["name"] == expected and hit["version"]
    if operation == "get_examples":
        assert hit["verified"]
        ast.parse(hit["code"])
    assert len(json.dumps(result, ensure_ascii=False).encode()) < 4096


def test_search_bounds(reference):
    assert reference(dict(operation="search_error", query="UnknownError: check the table"))["status"] == "NO_MATCH"
    assert reference(dict(operation="search_docs", query='"*()'))["matches"] == []
    with pytest.raises(ValueError):
        reference(dict(operation="search_docs", query="a"*193))
    with pytest.raises(ValueError):
        reference(dict(operation="execute", query="join"))


def test_sdk_browse(reference):
    for prefix,method in [("Report","Report.dashboard"),("charts","charts.line"),("tables","tables.get")]:
        result = reference(dict(query=prefix))
        assert method in result["matches"][0]["methods"]
        assert method in reference(dict(query=method))["matches"][0]["signature"]
    assert reference(dict(query="__class__"))["status"] == "NO_MATCH"


def test_sql_error_note(reference, monkeypatch, tmp_path):
    from analysis_sdk import docs, doc_search
    note = docs.sql_error_note("Binder Error: unknown private_column")
    assert note["topic"] == "Binder Error" and 0 < len(note["tip"]) <= 240
    assert "private_column" not in str(note)
    assert docs.sql_error_note("unrelated") is None
    monkeypatch.setattr(doc_search, "INDEX", tmp_path / "missing")
    assert docs.sql_error_note("Binder Error") is None


def test_fallback_method_parameters_and_verified_example(reference):
    for name in ("Report.table", "charts.bar"):
        item = reference(dict(query=name.split(".")[0]))["matches"][0]
        assert name in item["methods"] and "df" in item["parameters"][name]

    example = reference(dict(operation="get_examples", query="Report.metrics items list label value unit"))
    assert example["matches"][0]["name"] == "Report.metrics"
    assert example["matches"][0]["verified"]
