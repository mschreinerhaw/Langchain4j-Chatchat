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
