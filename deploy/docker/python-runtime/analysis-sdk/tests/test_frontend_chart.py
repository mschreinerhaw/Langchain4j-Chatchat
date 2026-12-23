import json
from pathlib import Path

import pytest
from analysis_sdk.frontend_chart import generate, prepare, TYPES


def sample(kind):
    cats = ["A", "B", "C"]
    data = [[1, 2, 3]]
    options = {}
    if kind == "line":
        data = [[0.15, None, 0.3]]
        options = dict(format="fraction")
    if kind == "mixed":
        data.append([3, 2, 1])
    if kind == "scatter":
        cats = [2, 1, 2]
    if kind in ("radar", "gauge"):
        options = dict(min=0, max=4)
    if kind == "gauge":
        cats, data = ["A"], [[1]]
    if kind == "waterfall":
        data = [[[0, 2], [2, -1], [-1, 2]]]
    if kind == "candlestick":
        data = [[[2, 3, 1, 4]] * 3]
    series = [dict(name=f"v{i}", data=row) for i,row in enumerate(data)]
    return dict(chartType=kind, data=dict(categories=cats, series=series), options=options)


@pytest.mark.parametrize("kind", TYPES)
def test_generation(kind, tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    spec = sample(kind)
    receipt = generate(spec)
    result = json.loads(Path(receipt["artifacts"]["data"]).read_bytes())
    assert result["values"] == [item["data"] for item in spec["data"]["series"]]
    assert result["categories"] == spec["data"]["categories"]
    assert receipt["validation"]["render"] == "pending"
    assert generate(spec)["sha256"] == receipt["sha256"]


def test_no_script_injection_or_overwrite(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    attack = "</script><script>throw 1</script>"
    spec = sample("line")
    spec.update(fileName="safe.html", title=attack)
    spec["data"]["categories"][0] = attack
    file = Path(generate(spec)["path"])
    assert attack.encode() not in file.read_bytes()
    before = file.read_bytes()
    with pytest.raises(ValueError, match="conflict"):
        generate(dict(spec, title="changed"))
    assert file.read_bytes() == before


@pytest.mark.parametrize("kind,row", [
    ("line", [1, 2]), ("pie", [0, -1, 2]), ("line", [1, True, 3]),
    ("bar", [None]*3), ("bar", [1, float("inf"), 2]), ("candlestick", [[2,3,4,1]]*3),
    ("bar", [2**53, 0, 1]), ("gauge", [10]),
])
def test_invalid_data(kind, row):
    spec = sample(kind)
    spec["data"]["series"][0]["data"] = row
    with pytest.raises(ValueError):
        prepare(spec)
