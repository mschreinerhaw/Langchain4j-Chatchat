import json
from pathlib import Path

import polars as pl
import pytest
from analysis_sdk import frontend_report as reports


def test_multi_chart_bindings(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    reads = []

    def frame(ref):
        reads.append(ref)
        return pl.DataFrame({"x":["a", "b"], "v":[1, 2 if ref=="first" else 4]})

    monkeypatch.setattr(reports, "read_table", frame)
    chart = dict(chartType="line", x="x", y=["v"])
    title = "<script>throw 1</script>"
    spec = dict(title=title, summary=title, tableRef="first", sections=[
        dict(title="Overview", conclusion=title, charts=[chart, dict(chart, chartType="bar")]),
        dict(title="Details", tableRef="second", charts=[chart, dict(chart, tableRef="first")])])
    receipt = reports.generate(spec)
    assert reads == ["first", "second"]
    assert len(receipt["browserSteps"]) == 16
    assert receipt["validation"]["render"] == "pending"
    page = Path(receipt["path"]).read_text(encoding="utf-8")
    assert title not in page
    models = json.loads(page.split('id="models">')[1].split("</script>")[0])
    assert [m["values"][0][-1] for m in models] == [2,2,4,2]
    assert page.count('id="echarts-license"') == 1
    assert reports.generate(spec)["sha256"] == receipt["sha256"]
    assert len(reads) == 4


def test_bad_section_publishes_nothing(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    chart = dict(chartType="bar", data=dict(categories=["a"],series=[dict(name="v",data=[4])]))
    sections = [dict(title="A", charts=[chart]), dict(title="B",charts=[dict(chart,chartType="unknown")])]
    with pytest.raises(ValueError,match="Section 2 chart 1"):
        reports.generate(dict(title="Test", sections=sections))
    assert not Path("output").exists()
    with pytest.raises(ValueError, match="12 charts"):
        reports.generate(dict(title="Test",sections=[dict(title="A",charts=[chart]*13)]))
    assert not Path("output").exists()


def test_revision_and_exact_field_bindings(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    frame = pl.DataFrame({"月份": ["01", "02"], "金额": [10, 20], "数量": [1, 2]})
    monkeypatch.setattr(reports, "read_table", lambda ref: frame)
    chart = dict(chartType="line", x=1, y=[2])
    initial = reports.generate(dict(title="T", tableRef="r", fileName="main.html",
        sections=[dict(title="A", charts=[chart, chart]), dict(title="B", conclusion="Keep")]))
    original = Path(initial["path"]).read_bytes()
    patch = dict(base=initial["revision"], changes=[
        dict(section=1, set=dict(conclusion="Updated")),
        dict(section=1, chart=2, set=dict(y=[3]))])
    result = reports.generate(patch)
    assert result == reports.generate(patch)
    html = Path(result["path"]).read_text(encoding="utf8")
    assert "Updated" in html and "Keep" in html
    models = json.loads(html.split('id="models">')[1].split("</script>")[0])
    assert models[0]["categories"] == ["01", "02"]
    assert [m["values"] for m in models] == [[[10, 20]], [[1, 2]]]
    for change in [dict(section=0, set=dict(title="bad")), dict(section=1, chart=3, set=dict(y=[1])),
                   dict(section=1, chart=1, set=dict(x="month")), dict(section=1, chart=1, set=dict(x=0))]:
        with pytest.raises(ValueError):
            reports.generate(dict(patch, changes=[change]))
    with pytest.raises(ValueError):
        reports.generate(dict(patch, base="../bad"))
    Path("work/report-" + patch["base"] + ".json").write_bytes(b"{}")
    with pytest.raises(ValueError, match="changed"):
        reports.generate(patch)
    assert Path(initial["path"]).read_bytes() == original


@pytest.mark.parametrize("label", [None, " ", "undefined", float("nan")])
def test_missing_categories_do_not_publish(tmp_path, monkeypatch, label):
    monkeypatch.chdir(tmp_path)
    chart = dict(chartType="line", data=dict(categories=[label], series=[dict(name="y", data=[1])]))
    with pytest.raises(ValueError):
        reports.generate(dict(title="T", sections=[dict(title="A", charts=[chart])]))
    assert not Path("output").exists()


def test_bound_metrics(tmp_path, monkeypatch):
    from decimal import Decimal
    monkeypatch.chdir(tmp_path)
    name = "r_" + "a"*20
    reads = []

    def load(ref):
        reads.append(ref)
        return pl.DataFrame({"key": ["a", "b"], "value": [Decimal("1234.565"), Decimal("475.565")]})

    monkeypatch.setattr(reports, "read_table", load)
    monkeypatch.setattr("analysis_sdk.tables._results", lambda: {name: {}})
    amount = dict(field="value", where={"key":"a"})
    gap = dict(amount, minusWhere={"key":"b"}, decimals=2)
    spec = dict(title="T", tableRef=name, metrics=dict(value=amount, delta=gap),
                summary="Gross {{metric:value}}", sections=[dict(title="A",
                conclusion="Difference {{metric:delta}}", charts=[dict(chartType="bar", x=1, y=[2])])])
    result = reports.generate(spec)
    html = Path(result["path"]).read_text(encoding="utf8")
    assert "Gross 1,234.565" in html and "Difference 759.00" in html
    assert reads == ["result:" + name]
    ratio = dict(gap, percentOf={"where":{"key":"b"}}, decimals=1)
    linked = reports.generate(dict(spec, summary="Cell {{cell:"+name+":2:2}} / {{metric:ratio}}",
                                   metrics=dict(delta=gap, ratio=ratio)))
    assert "Cell 475.565 / 159.6%" in Path(linked["path"]).read_text(encoding="utf8")
    assert linked["metrics"] == 3
    unused = reports.generate(dict(spec, summary="Scope only"))
    assert unused["evidence"]["boundNumbers"] == 1
    for coordinates in [":3:2", ":1:1", ":0:2", ":1:99", ":3"]:
        with pytest.raises(ValueError):
            reports.generate(dict(spec, summary="{{cell:"+name+coordinates+"}}"))
    assert result["browserSteps"][-2]["selector"] == "#values-0 summary"
    assert result["browserSteps"][-1]["selector"].startswith("#rows-0 table")
    for bad in [dict(amount, field="bad"), dict(amount, where={}), dict(amount, where={"key":"missing"}),
                dict(amount, field="key"), dict(amount, decimals=-1), dict(amount, tableRef="../fake")]:
        with pytest.raises(ValueError):
            reports.generate(dict(spec, metrics=dict(value=bad, delta=gap)))
    with pytest.raises(ValueError, match="Unknown metric"):
        reports.generate(dict(spec, summary="{{metric:other}}"))


def test_sections_from_registered_results(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    scalar, series = ("r_" + c*20 for c in "ab")
    frames = {"result:"+scalar: pl.DataFrame({"total":[8], "avg":[4.0]}),
              "result:"+series: pl.DataFrame({"group":["b","a"], "count":[5,3]})}
    monkeypatch.setattr(reports,"read_table",frames.__getitem__)
    monkeypatch.setattr("analysis_sdk.tables._results",lambda: {scalar:{},series:{}})
    grouped = dict(title="Measures", tableRef=scalar, columns=["avg","total"])
    projected = reports.generate(dict(title="Snapshot",sections=[grouped,dict(grouped,columns=["total"])]))
    assert projected["charts"] == 2
    assert '"values":[[4.0,8]]' in Path(projected["path"]).read_text(encoding="utf8")
    assert reports.generate(dict(base=projected["revision"],changes=[dict(section=1,set=dict(title="Changed"))]))["charts"] == 2
    for bad in [dict(columns=["missing"]),dict(columns=["avg","avg"]),dict(tableRef=series,columns=["count"]),dict(x=1)]:
        with pytest.raises(ValueError):
            reports.generate(dict(title="Bad",sections=[dict(grouped,**bad)]))
    custom = dict(tableRef=series, chartType="line", x=1, y=[2],
                  conclusion="First value {{cell:"+series+":1:2}}")
    bound = reports.generate(dict(title="Custom",sections=[custom]))
    assert bound["charts"] == 1
    assert "First value 5" in Path(bound["path"]).read_text(encoding="utf8")
    with pytest.raises(ValueError):
        reports.generate(dict(title="Custom",sections=[dict(custom,y=[99])]))
    result = reports.generate(dict(title="Report",sections=[dict(tableRef=scalar),dict(tableRef=series)]))
    html = Path(result["path"]).read_text(encoding="utf8")
    assert "total 8" in html and "count 3 \u2013 5" in html and "{{cell:" not in html
    assert result["metrics"] == 4
    frame = pl.DataFrame({"group":["a","b"],"x":[1,2],"v":[5,3],"w":[None,8]})
    funnel = reports.suggested_section(frame,series,chart_type="funnel",x="group",y=["v"],intent="ranking")
    assert funnel["charts"][0]["chartType"] == "funnel"
    section = reports.suggested_section(frame,series,x="group",y=["v",4])
    assert section["charts"][0]["y"] == ["v",4]
    assert ":2:3}}" in section["conclusion"] and ":2:4}}" in section["conclusion"]
    with pytest.raises(ValueError):
        reports.suggested_section(frame,series,x=2,y=[2])
    revised = reports.generate(dict(base=result["revision"],changes=[dict(section=2,chart=1,set=dict(chartType="line"))]))
    assert revised["chartTypes"] == ["line"]
    for frame in [pl.DataFrame({"k":["a","a"],"v":[1,2]}), pl.DataFrame({"k":[1,2]}),
                  pl.DataFrame({"k":["a","b"],"v":[1.0,float("inf")]}),
                  pl.DataFrame({"k":["a","b"],"{{cell:invalid}}":[1,2]})]:
        with pytest.raises(ValueError):
            reports.suggested_section(frame,series)
    with pytest.raises(ValueError):
        reports.generate(dict(title="Bad",sections=[dict(tableRef="../a")]))


def test_narrative_report_without_charts(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    spec = dict(title="Scope", sections=[dict(title="Evidence", conclusion="<script>0 rows</script>")])
    result = reports.generate(spec)
    page = Path(result["path"]).read_text(encoding="utf8")
    assert result["charts"] == 0 and result["browserSteps"][0]["action"] == "click"
    assert "<script" not in page and "&lt;script&gt;0 rows" in page
    assert reports.generate(dict(base=result["revision"], changes=[
        dict(section=1, set=dict(conclusion="Updated"))]))["sha256"] != result["sha256"]
    with pytest.raises(ValueError, match="Empty section"):
        reports.generate(dict(title="Scope", sections=[dict(title="Evidence")]))


def test_financial_intent_and_safe_auto_selection(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    def chart(xs, ys, **kw):
        return dict(data=dict(categories=xs, series=[dict(name="Value",data=ys)]), **kw)
    cats = ["A","B","C"]
    values = [3,2,1]
    items = [
        chart(["2026-01","2026-02","2026-03"],values),
        chart(cats,values,intent="ranking"),
        chart(cats,values,intent="composition"),
        chart(cats,[3,-2,1],intent="composition"),
        chart(cats,[0,0,0],intent="composition"),
        chart([1,2,3],values,intent="relationship"),
        chart(cats,values,intent="trend",chartType="area"),
        chart(cats,values,options=dict(unit="万元")),
        chart(["2026-02","2026-01"],[4,8]),
    ]
    spec = dict(title="Test", sections=[dict(title="Overview",charts=items)])
    result = reports.generate(spec)
    assert result["chartTypes"] == ["line","horizontal_bar","donut","bar","bar","scatter","area","bar","bar"]
    page = Path(result["path"]).read_text(encoding="utf8")
    assert 'class="financial-light"' in page and "<small>万元</small>" in page
    assert reports.generate(dict(spec,theme="dashboard-dark"))["chartTypes"] == result["chartTypes"]
    items[0]["intent"] = "unknown"
    with pytest.raises(ValueError):
        reports.generate(spec)


def test_intent_on_bound_sections(tmp_path,monkeypatch):
    monkeypatch.chdir(tmp_path)
    scalar, series = ("r_"+c*20 for c in "cd")
    frames = {"result:"+scalar:pl.DataFrame({"one":[4],"two":[6]}),
              "result:"+series:pl.DataFrame({"date":["2026-01","2026-02"],"v":[2,9]})}
    monkeypatch.setattr(reports,"read_table",frames.__getitem__)
    monkeypatch.setattr("analysis_sdk.tables._results",lambda: {scalar:{},series:{}})
    spec = dict(title="Test",sections=[dict(title="Weights",tableRef=scalar,columns=["one","two"],intent="composition"),
        dict(title="Series",tableRef=series,x="date",y=["v"],options=dict(unit="USD"))])
    result = reports.generate(spec)
    assert result["chartTypes"] == ["donut","line"]
    changed = reports.generate(dict(base=result["revision"],changes=[dict(section=2,chart=1,set=dict(intent="ranking"))]))
    assert changed["chartTypes"] == ["donut","horizontal_bar"]


def test_one_ordered_result_for_series_snapshot_and_changes(tmp_path,monkeypatch):
    monkeypatch.chdir(tmp_path)
    ref = "r_"+"e"*20
    frame = pl.DataFrame({"month":["2026-01","2026-02"],"a":[1,4],"b":[2,5],"total":[3,9],"flow":[3,-2]})
    reads = []
    def load(name):
        assert name=="result:"+ref
        reads.append(name)
        return frame
    monkeypatch.setattr(reports,"read_table",load)
    monkeypatch.setattr("analysis_sdk.tables._results",lambda:{ref:{}})
    snapshot = dict(title="Mix",tableRef=ref,row=2,columns=["a","b"],intent="composition")
    spec = dict(title="Report",sections=[
        dict(title="Trend",tableRef=ref,x="month",y=["total"]),snapshot,
        dict(title="Flow",tableRef=ref,x="month",y=["flow"],intent="change")])
    result = reports.generate(spec)
    assert len(reads)==1
    assert result["chartTypes"]==["line","donut","bar"]
    page = Path(result["path"]).read_text(encoding="utf8")
    models = json.loads(page.split('id="models">')[1].split("</script>")[0])
    assert models[1]["values"]==[[4,5]]
    shared = dict(spec,tableRef=ref,sections=[{k:v for k,v in s.items() if k!="tableRef"} for s in spec["sections"]])
    assert reports.generate(shared)["chartTypes"] == result["chartTypes"]
    shared["sections"][1] = dict(title="Mix", intent="composition", x="month",y=["a","b"])
    with pytest.raises(ValueError,match="replace x,y with row"):
        reports.generate(shared)
    for bad in [0,3,True,None,1.5]:
        snapshot["row"]=bad
        with pytest.raises(ValueError,match="1-based"):
            reports.generate(spec)


def test_report_source_note_is_included_before_preview(tmp_path,monkeypatch):
    monkeypatch.chdir(tmp_path)
    spec=dict(title="Survey",sections=[dict(title="Scope",conclusion="Sample")])
    plain=reports.generate(spec)
    assert 'class="source-note"' not in Path(plain["path"]).read_text(encoding="utf8")
    revised=reports.generate(dict(base=plain["revision"],changes=[dict(set=dict(sourceNote="File <input>"))]))
    page=Path(revised["path"]).read_text(encoding="utf8")
    assert 'class="source-note"' in page and "File &lt;input&gt;" in page


def test_scoped_statistics(tmp_path, monkeypatch):
    from decimal import Decimal
    monkeypatch.chdir(tmp_path)
    a, b = "r_" + "a"*20, "r_" + "b"*20
    frames = {a: pl.DataFrame({"v": [Decimal("1.25"), None, Decimal("-0.25")]}),
              b: pl.DataFrame({"v": [7, 9]})}
    monkeypatch.setattr(reports, "read_table", lambda ref: frames[ref.removeprefix("result:")])
    spec = dict(title="T", tableRef=a, summary="{{stat:first:v}} / {{stat:last:1}} / {{stat:delta:v}}",
                sections=[dict(title="A", conclusion="{{stat:min:v}} {{stat:max:v}} {{stat:sum:v}}"),
                          dict(title="B", tableRef=b, conclusion="{{stat:sum:v}} {{cell:2:1}}")])
    result = reports.generate(spec)
    page = Path(result["path"]).read_text(encoding="utf8")
    assert "1.25 / -0.25 / -1.50" in page and "-0.25 1.25 1.00" in page
    assert "16 9" in page and result["metrics"] == 8
    for token in ("mean:v", "min:0", "max:2", "sum:bad", "sum:1:1"):
        with pytest.raises(ValueError):
            reports.generate(dict(spec, summary="{{stat:" + token + "}}"))
    for series in ([None, 2], [float("nan"), 2.0], [True, False], ["3","1"], []):
        frames[a] = pl.DataFrame({"v": series})
        with pytest.raises(ValueError):
            reports.generate(spec)
    with pytest.raises(ValueError):
        reports.generate(dict(spec, tableRef="../fake"))


def test_extreme_labels(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    frame = pl.DataFrame({"key":["<A>", "B", "C", "D"], "v":[7, None, -3, 7]})
    monkeypatch.setattr(reports, "read_table", lambda ref: frame)
    spec = dict(title="T", tableRef="r_" + "b"*20, sections=[dict(title="S",
                conclusion="{{stat:max:v}} at {{stat:argmax:v:key}} low {{stat:argmin:2:1}}")])
    tied_result = reports.generate(spec)
    assert tied_result["evidence"]["tiedExtrema"] == [dict(resultTable=spec["tableRef"], operation="max", field="v", rows=2)]
    assert tied_result["evidence"]["boundNumbers"] == 1
    assert tied_result["evidence"]["boundLabels"] == 2
    without_label = reports.generate(dict(spec, sections=[dict(title="T", conclusion="{{stat:max:v}}")]))
    assert without_label["evidence"]["tiedExtrema"] == tied_result["evidence"]["tiedExtrema"]
    html = Path(tied_result["path"]).read_text(encoding="utf8")
    assert "7 at &lt;A&gt;, D low C" in html
    for token in ("argmin:v", "argmax:v:bad", "max:v:key", "argmin:key:v"):
        with pytest.raises(ValueError):
            reports.generate(dict(spec, summary="{{stat:" + token + "}}"))
    frame = pl.DataFrame({"key":["{{metric:fake}}"], "v":[1]})
    with pytest.raises(ValueError):
        reports.generate(spec)


def test_units_and_evidence(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    name = "r_" + "b"*20
    frame = pl.DataFrame({"key":["a","b","c","d"], "v":[1,2,3,4], "u":["m","kg","m","s"]})
    monkeypatch.setattr(reports, "read_table", lambda ref: frame)
    monkeypatch.setattr("analysis_sdk.tables._results", lambda: {name:{}})
    section = dict(title="A", x="key", y=["v"], unitField="u", conclusion="In 2025, {{cell:1:2}}")
    spec = dict(title="T", tableRef=name, sections=[section])
    result = reports.generate(spec)
    html = Path(result["path"]).read_text(encoding="utf8")
    models = json.loads(html.split('id="models">')[1].split('</script>')[0])
    assert [(m["options"]["unit"], m["values"][0]) for m in models] == [
        ("m",[1,3]), ("kg",[2]), ("s",[4])]
    assert result["evidence"]["literalNumberSections"] == [1]
    assert result["evidence"]["boundNumbers"] == 1
    revised = reports.generate(dict(base=result["revision"], changes=[dict(section=1,set={"conclusion":"{{cell:2:2}}"})]))
    assert revised["charts"] == 3 and not revised["evidence"]["literalNumberSections"]
    for bad in [dict(unitField="missing"),dict(unitField="v"),dict(options={"unit":"kg"})]:
        with pytest.raises(ValueError):
            reports.generate(dict(spec,sections=[dict(section, **bad)]))
    frame = frame.with_columns(pl.Series("u",["m",None,"m","s"]))
    with pytest.raises(ValueError, match="unit on every row"):
        reports.generate(spec)


def test_chart_ties_in_display_order():
    rows = reports.chart_ties([dict(values=[[1.3, 1.2, 1.1, 1.05], [7, None, 7], [4, 6, 6]])])
    assert rows[0] == dict(chart=1, series=1, kind="adjacentDelta", operation="min",
                           value="-0.1", count=2, endRows=[2, 3])
    assert rows[1]["series"] == 3 and rows[1]["endRows"] == [2, 3]
    assert len(rows) == 2


def test_ordered_series_units(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    name = "r_" + "c"*20
    frame = pl.DataFrame({"key":["a","b"], "n":[2,1], "r":[100,50]})
    monkeypatch.setattr(reports, "read_table", lambda ref: frame)
    monkeypatch.setattr("analysis_sdk.tables._results", lambda: {name:{}})
    section = dict(title="Counts", x="key", y=["n","r"])
    def render(opts):
        result = reports.generate(dict(title="Report", tableRef=name, sections=[
            dict(section, options=opts),
            dict(title="Rate", x="key", y=["r"], options=dict(format="percent",unit="%"))]))
        page = Path(result["path"]).read_text(encoding="utf8")
        return json.loads(page.split('id="models">')[1].split('</script>')[0])
    for unit in ("pcs / %", ["pcs","%"]):
        models = render(dict(unit=unit))
        assert [(m["names"],m["options"].get("unit")) for m in models] == [
            (["n"],"pcs"),(["r"],"%"),(["r"],None)]
        assert models[-1]["options"]["format"] == "percent"
    assert len(render(dict(unit="km / h"))) == 2
    with pytest.raises(ValueError):
        render(dict(unit=["pcs"]))


def test_second_distinct_binding(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    frame = pl.DataFrame({"k":list("abcdef"),"v":[None,1,1,2,2,3]})
    monkeypatch.setattr(reports, "read_table", lambda ref: frame)
    spec = dict(tableRef="r_"+"d"*20, title="T", sections=[dict(title="R",
        conclusion="{{stat:argmin2:v:k}} at {{stat:min2:v}} and {{stat:max2:v}}")])
    out = reports.generate(spec)
    assert "d, e at 2 and 2" in Path(out["path"]).read_text("utf8")
    assert out["evidence"]["tiedExtrema"][0]["rows"] == 2
    assert reports.chart_ranks([dict(values=[frame["v"].to_list()])])[0]["min2"] == [2,2,[4,5]]
    frame = frame.head(3)
    with pytest.raises(ValueError, match="Second rank"):
        reports.generate(spec)


def test_rank_conflicts_are_advisory_and_scoped():
    models = [dict(values=[[None, 75, 85, 95, 95], [2,4,1,1]])]
    issues = reports.rank_conflicts("Lowest 95%.", models, 2)
    assert issues == [dict(section=2,chartInSection=1,series=1,rank="min",statedPercent="95",chartPercent="75")]
    assert not reports.rank_conflicts("Highest 95%", models, 2)
    assert not reports.rank_conflicts("not the lowest 95%", models, 2)
    assert not reports.rank_conflicts("Lowest 95%", models*2, 2)
    assert not reports.rank_conflicts("Highest 95%", [dict(values=[[.75,.95]],options=dict(format="fraction"))], 1)
