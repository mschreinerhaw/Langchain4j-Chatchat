import shutil
import sys
from pathlib import Path
import pytest
from analysis_sdk.dashboard import Dashboard, render


def fixture():
    values = [30, 45, 36, 54, 63, 60]
    rows = [{"month": str(i + 1), "group": "A" if i < 3 else "B", "count": value,
             "delta": round((value / values[i - 1] - 1) * 100, 2) if i else None}
            for i, value in enumerate(values)]
    return dict(title="Activity", rows=rows, filters=["group"], x="month",
                metrics=[dict(label="Total", value=sum(values))],
                charts=[dict(type="line", y="count"), dict(type="bar", y="delta")])


@pytest.mark.parametrize("patch", [
    dict(x="other"), dict(filters=["other"]), dict(columns=True), dict(rows=[]),
    dict(charts=[dict(type="combo", y="count")]),
    dict(charts=[dict(type="combo", y=["count", "count"])]),
    dict(liveMetrics=[dict(label="x", field="group", op="sum")]),
    dict(liveMetrics=[dict(label="x", field="count", op="mean", digits=7)]),
    dict(liveMetrics=[dict(label="x", field="count", op="eval")]),
    dict(charts=[dict(type="scatter", y="count")]), dict(js="alert(1)"),
    dict(metrics=[dict(label="N", value="3", format="percent")]),
])
def test_invalid_spec(patch):
    with pytest.raises(ValueError):
        Dashboard.model_validate({**fixture(), **patch}).report()


@pytest.mark.skipif(sys.platform != "linux", reason="worker uses Linux directory descriptors")
def test_conflict(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    target = Path(render(fixture())["path"])
    target.write_bytes(b"modified")
    with pytest.raises(ValueError, match="conflict"):
        render(fixture())
    assert target.read_bytes() == b"modified"


def linked():
    return dict(fixture(), charts=[dict(type="combo", y=["count", "delta"])],
                liveMetrics=[dict(label=op, field="delta" if op == "count" else "count", op=op)
                             for op in ["sum", "mean", "min", "max", "count"]])


def test_linked():
    page = Dashboard.model_validate(linked()).report()
    assert page.render().count("data-aggregate=") == 5
    series = page._options[0]["series"]
    assert [s["type"] for s in series] == ["bar", "line"]
    assert series[1]["yAxisIndex"] == 1
    assert series[1]["data"][0] is None


if __name__ == "__main__":
    shutil.copyfile(render(linked())["path"], "output/linked.html")
    shutil.copyfile(render(fixture())["path"], "output/dashboard.html")
