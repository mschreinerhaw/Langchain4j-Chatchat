import json
from pathlib import Path
import polars as pl
import pytest
from analysis_sdk import frontend_report as reports, report_spec, tables, docs

@pytest.fixture
def fixture(tmp_path,monkeypatch):
    monkeypatch.chdir(tmp_path)
    ref="r_"+"c"*20
    frame=pl.DataFrame(dict(k=["x","</script>"],n=[2,3],amount=[99,103],hidden=["SECRET","HIDDEN"]))
    monkeypatch.setattr(tables,"_results",lambda:{ref:{}})
    monkeypatch.setattr(reports,"read_table",lambda name:frame)
    return dict(title="Portfolio",version=2,tableRef=ref,sections=[
        dict(title="Balances",component="reconcile",fields=["k","n","amount"],compare=["amount","n"]),
        dict(title="Groups",x="k",y=["n","amount"],units={"n":"ct","amount":"$"})])

def test_projections_and_axes(fixture):
    result=reports.generate(fixture)
    page=Path(result["path"]).read_text("utf8")
    assert "SECRET" not in page and "HIDDEN" not in page
    assert result["charts"]==2
    assert result["evidence"]["reportSpec"]["repairs"]
    plan=json.loads(page.split('id="report-spec" type="application/json">')[1].split('</script>')[0])
    assert plan["sections"][0]["rows"][1][0]=="</script>"
    changed=reports.generate(dict(base=result["revision"],changes=[dict(section=1,set={"span":"full"})]))
    assert changed["revision"]!=result["revision"]

def test_unknown_projection(fixture):
    fixture["sections"][0]["fields"]=["bad"]
    with pytest.raises(ValueError,match="check result field"):
        reports.generate(fixture)

def test_docs(fixture,monkeypatch):
    monkeypatch.setattr(report_spec,"mode",lambda:"quality")
    doc=docs.lookup(dict(operation="get_api",query="ReportSpec"))
    assert doc["source"]=="frontend-resource-hub" and len(doc["assets"])==3

def test_v1(fixture):
    old=dict(fixture,version=1,sections=[dict(title="A",x="k",y=["n"])])
    assert 'id="report-spec"' not in Path(reports.generate(old)["path"]).read_text('utf8')



def test_empty_nested_charts_preserve_projection(fixture):
    fixture["sections"][1]["charts"]=[]
    result=reports.generate(fixture)
    assert result["charts"]==2

def test_bound_extreme_counts_and_table_ties(fixture,monkeypatch):
    frame=pl.DataFrame(dict(k=list("abcd"),n=[9,7,5,5]))
    monkeypatch.setattr(reports,"read_table",lambda name:frame)
    fixture["sections"]=[dict(title="Ranks",component="table",fields=["k","n"],
        conclusion="Lowest {{stat:countmin:n}} rows: {{stat:argmin:n:k}}, highest {{stat:countmax:n}} row")]
    result=reports.generate(fixture)
    assert "Lowest 2 rows: c, d, highest 1 row" in Path(result["path"]).read_text("utf8")
    assert any(t["kind"]=="adjacentDelta" and t["endRows"]==[2,3]
               for t in result["evidence"]["tableTies"])

def test_possible_tie_conflict():
    ties=[dict(value="-7",count=3)]
    check=reports.possible_tie_conflicts
    assert check("下降 7，两个项目并列。",ties)["observed"]==3
    assert not check("下降 7，三个项目并列。",ties)
    assert not check("下降 7，两个项目并列。",ties+[dict(value="7",count=2)])
    assert not check("下降 8，两个项目并列。",ties)

def test_revision_metadata(fixture):
    first=reports.generate(fixture)
    patch=dict(version=2,base=first["revision"],summary="Corrected",scene="briefing",
               changes=[dict(section=1,set=dict(conclusion="Checked"))])
    fixed=reports.generate(patch)
    html=Path(fixed["path"]).read_text("utf8")
    assert "Corrected" in html and "Checked" in html
    with pytest.raises(ValueError,match="Conflicting"):
        reports.generate(dict(patch,changes=[dict(set=dict(summary="Other"))]))
    with pytest.raises(ValueError,match="version"):
        reports.generate(dict(patch,version=1))

def test_smart_fields(fixture,monkeypatch):
    monkeypatch.setattr(report_spec,"mode",lambda:"smart")
    fixture["sections"]=[dict(title="Compare",fields=["k","n"])]
    assert reports.generate(fixture)["charts"]==1
    fixture["sections"][0]["component"]="table"
    assert reports.generate(fixture)["charts"]==0
    fixture["sections"][0]["component"]="auto"
    monkeypatch.setattr(reports,"read_table",lambda name:pl.DataFrame(dict(k=["x","x"],n=[5,6])))
    assert reports.generate(fixture)["charts"]==0

def test_tie_binding_repair(fixture,monkeypatch):
    monkeypatch.setattr(report_spec,"mode",lambda:"quality")
    frame=pl.DataFrame(dict(label=list("abcd"),n=[50,43,36,29],delta=[None,7,7,7]))
    monkeypatch.setattr(reports,"read_table",lambda name:frame)
    fixture["sections"]=[dict(title="Ranks",component="table",fields=["label","n","delta"],
        conclusion="下降 7，两个项目并列（第 2–3 行）。")]
    result=reports.generate(fixture)
    hint=result["evidence"]["possibleTieConflict"]["bindingSuggestion"]
    changed=reports.generate(dict(base=result["revision"], changes=[
        dict(section=hint["section"],set=dict(conclusion=hint["count"]+" rows "+hint["labels"]))]))
    assert "possibleTieConflict" not in changed["evidence"]
    assert "3 rows b, c, d" in Path(changed["path"]).read_text("utf8")

def test_chart_theme_contract(fixture):
    from analysis_sdk.frontend_chart import prepare
    spec=dict(chartType="funnel",data=dict(categories=["a","b"],series=[dict(name="size",data=[3,1])]))
    assert prepare(spec)[0]["kind"]=="funnel"
    for invalid in ({"semantic":"change"},{"roles":{"size":"unknown"}},{"colors":{"size":"url(x)"}}):
        with pytest.raises(ValueError):
            prepare(dict(spec,options=invalid))
    spec["data"]["series"][0]["data"]=[1,-1]
    with pytest.raises(ValueError):
        prepare(spec)
    opts=dict(semantic="profitLoss",roles={"base":"benchmark"},colors={"size":"#224466"})
    assert prepare(dict(spec,chartType="line",options=opts))[0]["options"]==opts

def test_grouped_projection_scope():
    from analysis_sdk.engine import reusable_select
    def key(sql):
        info={}
        reusable_select(sql,{"t"},fingerprint={},projection=info)
        return info
    a=key("select k, sum(v) as total, count(*) as n from t group by k order by k")
    b=key("select k, sum(v) as amount from t group by k order by k")
    assert a["grouped"] and a["scope"]==b["scope"]
    assert a["fields"]["total"]==b["fields"]["amount"]
    assert key("select k, sum(v) as amount from t where v>0 group by k order by k")["scope"]!=b["scope"]
    assert key("select k,sum(v) as n from t group by k order by n")["scope"] != b["scope"]
    for q in ("select k,sum(v) as n from t group by k limit 2",
              "select k,sum(v) as n from t group by k order by n+1",
              "select sum(v) as n from t group by k"):
        assert not key(q)

def test_shared_chart_facts(fixture,monkeypatch):
    monkeypatch.setattr(report_spec,"mode",lambda:"quality")
    frame=pl.DataFrame(dict(label=list("abcde"),n=[32,25,18,11,9]))
    monkeypatch.setattr(reports,"read_table",lambda name:frame)
    fixture["sections"]=[dict(title="Samples",x="label",y=["n"])]
    fixture["summary"]="前两步每步减少 7（并列最大），后两步减少 2。"
    conflict=reports.generate(fixture)["evidence"]["possibleTieConflict"]
    assert conflict["observed"]==3 and conflict["claimed"]==2
    ref=conflict["chartBindings"]
    text=ref["count"]+" rows "+ref["labels"]+" at "+ref["value"]
    fixture["summary"]=text
    fixture["sections"][0]["conclusion"]=text
    result=reports.generate(fixture)
    assert Path(result["path"]).read_text("utf8").count("3 rows b, c, d at -7")==2
    assert "possibleTieConflict" not in result["evidence"]
    fixture["summary"]="{{chart:2:first:1}}"
    with pytest.raises(ValueError,match="existing chart"):
        reports.generate(fixture)

def test_mixed_category_units(fixture,monkeypatch):
    monkeypatch.setattr(report_spec,"mode",lambda:"quality")
    frame=pl.DataFrame(dict(k=["A (kg)","B (m)"],n=[10,15]))
    monkeypatch.setattr(reports,"read_table",lambda name:frame)
    fixture["sections"]=[dict(title="Mixed",x="k",y=["n"])]
    assert reports.generate(fixture)["charts"]==0
    fixture["sections"][0]["chartType"]="bar"
    assert reports.generate(fixture)["evidence"]["unconfirmedSharedAxes"]==[1]

def test_explicit_row_units(fixture,monkeypatch):
    monkeypatch.setattr(report_spec,"mode",lambda:"quality")
    frame=pl.DataFrame(dict(k=["weight_kg","length_m"],n=[40,12]))
    item=dict(title="Test",x="k",y=["n"],units={"n":"kg/m"})
    plan,_=report_spec.normalize(dict(fixture,sections=[item]),lambda _:frame,[])
    assert plan["sections"][0]["rowUnits"]==["kg","m"]
    assert plan["sections"][0]["kind"]=="table"
    rates=pl.DataFrame(dict(k=["a","b"],n=[40,12]))
    plan,_=report_spec.normalize(dict(fixture,sections=[item]),lambda _:rates,[])
    assert "rowUnits" not in plan["sections"][0]

def test_pattern_join_warning():
    from analysis_sdk.engine import reusable_select
    facts={}
    reusable_select("select a.k from a join b on a.k like b.id",{"a","b"},facts)
    assert facts["patternJoin"]
    facts={}
    reusable_select("select a.k from a join b on a.k=b.id",{"a","b"},facts)
    assert "patternJoin" not in facts


def test_section_text_repair(fixture):
    fixture["sections"].append(dict(title="Note",markdown="<em>plain</em>"))
    result=reports.generate(fixture)
    assert "&lt;em&gt;plain" in Path(result["path"]).read_text("utf8")
    assert result["evidence"]["reportSpec"]["repairs"][0]["section"]==3
    fixture["sections"][-1]["conclusion"]="Conflict"
    with pytest.raises(ValueError,match="Section 3: conflicting"):
        reports.generate(fixture)
    fixture["sections"][-1]=dict(title="Note",customKey="oops")
    with pytest.raises(ValueError,match="Section 3.*customKey"):
        reports.generate(fixture)


def test_evidence_label_review(fixture,monkeypatch):
    monkeypatch.setattr(report_spec,"mode",lambda:"quality")
    monkeypatch.setattr(reports,"read_table",lambda name:pl.DataFrame(dict(item=["Alpha","Beta"],v=[1111,2222])))
    fixture.update(summary="Alpha: 1,112",sections=[dict(title="Rows",component="table",fields=["item","v"],conclusion="Beta: 2,222")])
    issues=reports.generate(fixture)["evidence"]["possibleValueConflicts"]
    assert len(issues)==1 and issues[0]["textSection"]==0 and issues[0]["displayed"]=="1111"
    assert reports.possible_tie_conflicts("前四步每步减少12个，为并列最大，之后减少6个。",
        [dict(value="-12",count=5),dict(value="-6",count=2)])["observed"]==5


def test_result_literals():
    from analysis_sdk.engine import reusable_select
    def check(sql):
        facts={}
        reusable_select(sql,{"a":"result:r_"+"a"*20},facts)
        return facts.get("resultLiteralPositions")
    assert check("select 'A', 1.23 from a where n>0 union all select 'B', n from a")==[2]
    assert check("with t as (select '1,230', -4::double from a) select * from t")==[1,2]
    assert not check("select 'group', round(n*100,2), sum(n) over () from a where n>2 limit 1")


def test_compatible_units_only():
    views=[dict(fields=["label","value"],numeric=["value"],rows=[["Alpha",2]],units={"value":"kg"})]
    assert not reports.claim_conflicts(["Alpha 98m"],views)
    assert reports.claim_conflicts(["Alpha 98kg"],views)
    assert reports.equation_conflicts(["甲 1,000元 + 乙3笔 = 合计1,003元。"])[0]["check"]=="check units"
    assert not reports.equation_conflicts(["甲 1,000元 + 乙3元 = 合计1,003元。"])
    assert reports.equation_conflicts(["55 - 2 = 52"])[0]["check"]=="check total or rounding"
    assert not reports.equation_conflicts(["4 + 6 = 10 条记录按类别汇总"])
    assert reports.equation_conflicts(["4 + 6 = 11 条记录"])[0]["check"]=="check total or rounding"

def test_reader_labels_preserve_bindings_and_revision(fixture, monkeypatch):
    monkeypatch.setattr(reports, "read_table", lambda _: pl.DataFrame({"v1":[12], "v2":[4]}))
    spec = dict(fixture, sections=[dict(title="Summary", component="kpi", fields=["v1","v2"])])
    first = reports.generate(spec)
    assert first["evidence"]["missingLabels"] == [dict(section=1, fields=["v1","v2"])]
    labels = {"v1":"销售额","v2":"订单数"}
    result = reports.generate(dict(base=first["revision"], changes=[dict(section=1, set=dict(labels=labels))]))
    assert "missingLabels" not in result["evidence"]
    page = Path(result["path"]).read_text("utf8")
    view = json.loads(page.split('id="report-spec" type="application/json">')[1].split('</script>')[0])["sections"][0]
    assert view["labels"] == labels and view["fields"] == ["v1","v2"] and view["rows"] == [[12,4]]
    assert json.loads(Path(result["source"]["bindingsFile"]).read_text())[0]["columns"] == ["v1","v2"]


def test_auto_range_uses_display_label_without_changing_binding(fixture):
    fixture["sections"] = [dict(title="Totals",x="k",y=["amount"],labels={"amount":"成交金额"})]
    page = Path(reports.generate(fixture)["path"]).read_text("utf8")
    assert "成交金额 99" in page and "amount 99" not in page


def test_chart_and_metric_labels(fixture):
    fixture["sections"][1]["labels"] = {"n":"数量", "amount":"金额"}
    fixture["metrics"] = {"m1":dict(label="首项金额", field="amount", where={"k":"x"})}
    page = Path(reports.generate(fixture)["path"]).read_text("utf8")
    assert '"metricLabels":{"m1":"首项金额"}' in page
    models = json.loads(page.split('id="models">')[1].split('</script>')[0])
    assert [m["names"] for m in models] == [["数量"],["金额"]]


@pytest.mark.parametrize("labels", [{"hidden":"Secret"}, {"n":" "}, {"n":"amount"}])
def test_invalid_labels(fixture, labels):
    fixture["sections"][0]["labels"] = labels
    with pytest.raises(ValueError, match="labels"):
        reports.generate(fixture)

def test_multi_category_labels_and_shared_unit_repair(fixture):
    section = fixture["sections"][1]
    section.pop("units")
    section.update(intent="composition", options=dict(unit="kg", labels={"n":"输入","amount":"输出"}))
    report = reports.generate(fixture)
    page = Path(report["path"]).read_text("utf8")
    model = json.loads(page.split('id="models">')[1].split('</script>')[0])[0]
    assert model["names"] == ["输入","输出"] and model["values"] == [[2,3],[99,103]]
    assert model["intent"] == "comparison"
    assert len(report["evidence"]["reportSpec"]["repairs"]) >= 2
    section["labels"] = {"n":"other"}
    with pytest.raises(ValueError, match="conflicting labels"):
        reports.generate(fixture)

def test_local_multi_measure_claim_and_bound_equation(fixture, monkeypatch):
    monkeypatch.setattr(report_spec, "mode", lambda:"quality")
    monkeypatch.setattr(reports, "read_table", lambda _: pl.DataFrame(
        {"k":["Alpha","Beta"], "balance":[10,20], "delta":[-20,-10]}))
    fixture["sections"] = [dict(title="Balance", x="k", y=["balance"]),
        dict(title="Delta", component="table", fields=["k","balance","delta"],
             conclusion="Alpha -20，Beta -10，二者合计为 -30。")]
    evidence = reports.generate(fixture)["evidence"]
    assert "possibleValueConflicts" not in evidence
    assert "possibleEquationConflicts" not in evidence
    fixture["sections"][1]["conclusion"]="Alpha {{cell:1:3}}，Beta {{cell:2:3}}，二者合计为 0。"
    issue = reports.generate(fixture)["evidence"]["possibleEquationConflicts"][0]
    assert issue["expected"]=="-30" and issue["textSection"]==2


def test_reduction_reuse_skips_order_sensitive_consumers():
    from analysis_sdk.engine import reusable_select
    cte = "with g as (select k, sum(v) as total from t group by k) "
    for suffix, eligible in [("select total from g", True),
                             ("select * from g limit 1", False),
                             ("select * from g offset 2", False),
                             ("select row_number() over (), * from g", False),
                             ("select * from g positional join t", False)]:
        groups = {}
        reusable_select(cte + suffix, {"t"}, fingerprint={}, groups=groups)
        assert ("consume" in groups) == eligible, suffix


def test_only_complete_passthrough_can_publish_a_group():
    from analysis_sdk.engine import reusable_select
    cte = "with b as (select k, v from t), g as (select k, sum(v) as total from b group by k) "
    for suffix, eligible in [("select * from g order by total", True),
                             ("select * from g where total > 0", False),
                             ("select * from g limit 2", False),
                             ("select distinct * from g", False),
                             ("select * replace (0 as total) from g", False),
                             ("select * from b", False)]:
        groups = {}
        reusable_select(cte + suffix, {"t"}, fingerprint={}, groups=groups)
        assert ("produce" in groups) == eligible, suffix


def test_bind_named_cells_in_first_assembly(fixture):
    fixture["summary"] = "Amount {{cell:2:amount}}"
    fixture["sections"][0]["conclusion"] = "Count {{cell:1:n}}"
    fixture["sections"][1]["conclusion"] = "Same {{cell:" + fixture["tableRef"] + ":2:amount}}"
    result = reports.generate(fixture)
    page = Path(result["path"]).read_text("utf8")
    assert "Amount 103" in page and "Count 2" in page and "Same 103" in page
    assert result["evidence"]["boundNumbers"] == 2
    assert not result["evidence"]["literalNumberSections"]
    for bad in ("{{cell:1:missing}}", "{{cell:1:k}}", "{{cell:3:n}}"):
        with pytest.raises(ValueError):
            reports.generate(dict(fixture, summary=bad))


def test_mixed_reduction_provenance_and_type_safety():
    from analysis_sdk.engine import reusable_select, query
    prefix = "with g as (select k, sum(v) as x from t group by k) "
    data = pl.DataFrame({"k":["Z","B","Z"], "v":[1,2,3]})
    for arms, excluded in [(("select k,x from g", "select 'Z',6"), 2),
                            (("select 'Z',6", "select k,x from g"), 0)]:
        sql = prefix + " union all ".join(arms)
        groups = {}
        assert reusable_select(sql, {"t"}, fingerprint={}, groups=groups)
        candidate = groups["produce"]
        tagged = query(sql, tables={"t":data}, _group=candidate)
        assert tagged.equals(query(sql, tables={"t":data}))
        assert candidate["excluded"] == excluded
        assert tagged.num_columns == 2
    for suffix in ("select k,x from g where x>2 union all select 'X',0",
                   "select k,x from g union select 'X',0",
                   "select k,x from g union all select 'X',0 limit 2",
                   "select k,x from g cross join t union all select 'X',0"):
        groups = {}
        reusable_select(prefix+suffix, {"t"}, fingerprint={}, groups=groups)
        assert "produce" not in groups
    sql = prefix + "select k,x from g union all select 'X',1::double"
    groups = {}
    assert reusable_select(sql, {"t"}, fingerprint={}, groups=groups)
    candidate = groups["produce"]
    query(sql, tables={"t":data}, _group=candidate)
    assert candidate["tagged"][1] is None


def test_projection_binds_order_position_to_expression():
    from analysis_sdk.engine import reusable_select
    def scope(columns, order):
        info = {}
        sql = f"select k,{columns} from t group by 1 order by {order}"
        assert reusable_select(sql, {"t"}, fingerprint={}, projection=info)
        return info["scope"]
    wide = scope("count(*) as n, sum(v+v) as x, max(v) as m", "2 desc")
    assert wide == scope("sum(v+v) as x, count(*) as cnt", "3 desc")
    assert wide != scope("sum(v+v) as x, count(*) as cnt", "2 desc")
    assert wide != scope("count(*) as cnt", "2 asc")
    assert wide != scope("count(*) as cnt", "2 desc nulls first")


def test_single_row_range_uses_only_proven_pairs(fixture, monkeypatch):
    from analysis_sdk.engine import reusable_select
    facts = {}
    sql = "select (select min(v) from t) as lo,(select max(v) from t) as hi"
    assert reusable_select(sql, {"t"}, facts)
    assert facts["extremaPairs"] == [["lo", "hi"]]
    different = {}
    assert reusable_select(sql.replace("max(v) from t", "max(v) from t where v>0"), {"t"}, different)
    assert "extremaPairs" not in different
    ref = fixture["tableRef"]
    monkeypatch.setattr(tables, "_results", lambda:{ref: facts})
    monkeypatch.setattr(reports, "read_table", lambda _:pl.DataFrame(dict(lo=[2],hi=[31])))
    fixture["sections"] = [dict(title="Range", component="kpi", fields=["lo","hi"],
                                conclusion="Range {{stat:min:2}}–{{stat:max:2}}")]
    result = reports.generate(fixture)
    assert "Range 2–31" in Path(result["path"]).read_text("utf8")
    assert result["evidence"]["appliedRangeRepairs"][0]["fields"] == ["lo","hi"]
    monkeypatch.setattr(tables, "_results", lambda:{ref:{}})
    untouched = reports.generate(dict(fixture, title="Other"))
    assert "Range 31–31" in Path(untouched["path"]).read_text("utf8")


def test_positional_group_alias_preserves_source_identity():
    from analysis_sdk.engine import reusable_select
    def shape(sql):
        groups = {}
        assert reusable_select(sql, {"t"}, fingerprint={}, groups=groups)
        return groups
    wide = shape("select k as dim,count(*) as n,sum(v) as z from t group by 1 order by 2 desc")["produce"]
    narrow = "with s as (select k as dim,count(*) as cnt from t group by 1) select sum(cnt) from s"
    use = shape(narrow)["consume"]
    assert use["scope"] == wide["scope"]
    assert use["fields"]["dim"] == wide["fields"]["dim"]
    assert use["fields"]["cnt"] == wide["fields"]["n"]
    assert shape(narrow.replace("k as", "other as"))["consume"]["scope"] != wide["scope"]
    assert not shape("select k as dim,sum(v) as dim from t group by 1")


def test_first_pass_named_reconciliation_and_bound_difference(fixture):
    fixture["sections"] = [dict(title="Diff", component="reconcile", compare=["amount","n"],
        labels={"k":"ID"}, detail=["n"], conclusion="{{cell:2:n}}−{{cell:1:n}}={{cell:2:n}}")]
    result = reports.generate(fixture)
    page = Path(result["path"]).read_text("utf8")
    assert "3−2=1" in page and "HIDDEN" not in page and "SECRET" not in page
    assert result["evidence"]["appliedArithmeticRepairs"][0]["displayed"] == "1"
    fixture["sections"][0]["detail"] = ["unknown"]
    with pytest.raises(ValueError, match="Section 1"):
        reports.generate(fixture)


@pytest.mark.parametrize("fmt,scale", [("percent",100), ("fraction",1)])
def test_multi_share_keeps_both_measures(fixture, monkeypatch, fmt, scale):
    monkeypatch.setattr(reports,"read_table",lambda _:pl.DataFrame(
        dict(k=["a","b"],m=[.2*scale,.8*scale],n=[.6*scale,.4*scale])))
    fixture["sections"]=[dict(title="Shares",x="k",y=["m","n"],intent="composition",options=dict(format=fmt))]
    result=reports.generate(fixture)
    page=Path(result["path"]).read_text("utf8")
    plan=json.loads(page.split('id="report-spec" type="application/json">')[1].split('</script>')[0])
    assert plan["sections"][0]["fields"] == ["k","m","n"]
    assert len(result["evidence"]["reportSpec"]["repairs"]) == 1
    assert result["charts"]==1


def test_decimal_text_roles_and_layout(fixture,monkeypatch):
    frame = pl.DataFrame(dict(code=["007","010"],amount=["-10.25","12.00"]))
    monkeypatch.setattr(reports,"read_table",lambda name:frame)
    spec = dict(fixture,title="<b>${title}</b>",sections=[
        dict(title="Totals",row=1,columns=["amount"],conclusion="{{cell:1:amount}}"),
        dict(title="By code",x="code",y=["amount"],chartType="bar",
             conclusion="Peak {{stat:max:amount}} at {{stat:argmax:amount:code}}"),
        dict(title="Details",component="table",fields=["code","amount"],totals=["amount"])])
    result = reports.generate(spec)
    page = Path(result["path"]).read_text("utf8")
    assert "&lt;b&gt;${title}&lt;/b&gt;" in page
    assert "Peak 12.00 at 010" in page
    plan = json.loads(page.split('id="report-spec" type="application/json">')[1].split('</script>')[0])
    assert plan["sections"][1]["rows"] == [["007",-10.25],["010",12]]
    assert plan["sections"][0]["numeric"] == ["amount"]
    assert plan["sections"][2]["numeric"] == ["amount"]
    assert result["charts"] == 1


@pytest.mark.parametrize("raw",["007","nan","1e6","1,200","1%","1元","",None])
def test_invalid_decimal_diagnostic(fixture,monkeypatch,raw):
    monkeypatch.setattr(reports,"read_table",lambda name:pl.DataFrame({"v":[raw]}))
    with pytest.raises(ValueError,match="row 1, field v"):
        reports.generate(dict(fixture,sections=[dict(title="A",component="table",
            fields=["v"],conclusion="{{cell:1:v}}")]))


def test_display_total_is_not_a_source_row(fixture):
    with pytest.raises(ValueError,match="cell:.*:3:n.*summary.*2 SQL rows"):
        reports.generate(dict(fixture,summary="{{cell:3:n}}"))


def test_stat_position_outside_display_is_ambiguous(fixture):
    spec = dict(fixture,sections=[dict(title="Amounts",x="k",y=["amount"],
                                      conclusion="{{stat:max:2}}")])
    with pytest.raises(ValueError, match="selects SQL field n outside the display"):
        reports.generate(spec)
    spec["sections"][0]["conclusion"] = "{{stat:max:amount}}"
    assert reports.generate(spec)["charts"] == 1


def test_preflight_collects_and_publishes_nothing(fixture):
    spec = dict(fixture, fileName="../bad", summary="{{cell:3:n}}",sections=[
        dict(title="A", x="missing", y=["other"], span="wide"),
        dict(title="B", fields=["absent"],row=0,component="table")])
    with pytest.raises(report_spec.PreflightError) as caught:
        reports.generate(spec)
    diagnostic = str(caught.value)
    for term in ["filename","summary","missing","other","span","Section 2","absent","selected row"]:
        assert term in diagnostic
    assert not Path("output").exists()


def test_merge_shared_scope_and_ignore_only_known_unselected_labels(fixture):
    ref=fixture["tableRef"]
    section=dict(title="Volume",tableRef=ref,x="k",y=["n"],labels={"k":"Group","n":"Count","hidden":"NOT_A_SELECTED_CAPTION"})
    spec=dict(version=2,title="T",sections=[section],summary="{{cell:1:n}}")
    result=reports.generate(spec)
    repairs=result["evidence"]["reportSpec"]["repairs"]
    assert {r["action"] for r in repairs} >= {"bind unique report table","ignore unselected labels"}
    assert "NOT_A_SELECTED_CAPTION" not in Path(result["path"]).read_text("utf8")
    with pytest.raises(ValueError,match="Set tableRef"):
        reports.generate(dict(spec,sections=[section,dict(section,tableRef="r_"+"e"*20)]))
    with pytest.raises(ValueError,match="labels"):
        reports.generate(dict(spec,sections=[dict(section,labels={"k":"K","typo":"X"})]))


def test_append_and_version_without_overwrite(fixture):
    base=reports.generate(dict(fixture,fileName="example.html"))
    original=Path(base["path"]).read_bytes()
    change=dict(section=3,set=dict(title="More",component="table",fields=["k","n"]))
    request=dict(base=base["revision"],fileName="example.html",changes=[change])
    appended=reports.generate(request)
    assert appended["sections"]==3
    assert appended["path"]=="output/example-"+appended["sha256"][:16]+".html"
    assert reports.generate(request)["path"]==appended["path"]
    assert Path(base["path"]).read_bytes()==original
    assert len(list(Path("output").glob("*.html")))==2
    for bad in [dict(change,section=4),dict(change,set={"conclusion":"partial"})]:
        with pytest.raises(ValueError,match="position"):
            reports.generate(dict(request,changes=[bad]))


def test_shared_labels_require_same_source_and_compatible_units(fixture):
    chart=dict(title="Chart",x="k",y=["amount"],options={"unit":"元"})
    table=dict(title="Rows",component="table",fields=["k","amount"],labels={"amount":"金额（元）"})
    for details, expected in [(table,"金额（元）"),(dict(table,tableRef="r_"+"d"*20),"amount"),
                              (dict(table,units={"amount":"件"}),"amount")]:
        result=reports.generate(dict(fixture,sections=[chart,details]))
        page=Path(result["path"]).read_text("utf8")
        models=json.loads(page.split('id="models">')[1].split("</script>")[0])
        assert models[0]["names"] == [expected]


def test_bundle_identity_and_drift(fixture,monkeypatch,tmp_path):
    import shutil
    monkeypatch.setattr(report_spec,"mode",lambda:"quality")
    catalog=docs.lookup(dict(operation="get_api",query="ReportSpec.components"))
    report=reports.generate(fixture)
    plan=json.loads(Path(report["path"]).read_text("utf8").split('id="report-spec" type="application/json">')[1].split('</script>')[0])
    assert catalog["resourceVersion"]==report["evidence"]["reportSpec"]["resourceVersion"]==plan["resourceVersion"]
    for component in catalog["parameters"]:
        detail=docs.lookup(dict(operation="get_api",query="ReportSpec."+component))
        assert detail["parameters"]==catalog["parameters"][component]
        assert detail["example"]
    assets=tmp_path/"changed"
    shutil.copytree(report_spec.ASSETS,assets)
    monkeypatch.setattr(report_spec,"ASSETS",assets)
    (assets/"report.js").write_text("changed")
    with pytest.raises(ValueError,match="asset mismatch"):
        reports.generate(fixture)
    with pytest.raises(ValueError,match="asset mismatch"):
        docs.lookup(dict(operation="get_api",query="ReportSpec"))


def test_compare_requires_independent_columns_and_checks_zero(fixture):
    section=fixture["sections"][0]
    section["compare"]=["amount","amount"]
    with pytest.raises(ValueError,match="distinct fields"):
        reports.generate(fixture)
    section.update(compare=["amount","n"],conclusion="核对完成，无差异。")
    with pytest.raises(ValueError,match="zero difference"):
        reports.generate(fixture)
    section["conclusion"]="差异为0.5，待核实"
    assert reports.generate(fixture)["sections"]==2

def test_dashboard_benchmark_ledger(fixture):
    fixture.update(summary="成本上升导致差额扩大。",sections=[
        dict(title="Trend",component="dashboard",fields=["k","n","amount"],labels={"n":"数量"},conclusion="数量持续下降。"),
        dict(title="Reference",component="benchmark",x="k",y=["n","amount"],units={"n":"元","amount":"元"}),
        dict(title="Detail",component="ledger",fields=["k","n","amount"],compare=["n","amount"],
             labels={"n":"实际","amount":"目标"},conclusion="实际均高于目标。")])
    result=reports.generate(fixture)
    assert result["charts"]==1
    page=Path(result["path"]).read_text("utf8")
    model=json.loads(page.split('id="models">')[1].split('</script>')[0])[0]
    assert model["options"]["roles"][model["names"][1]]=="benchmark" and "SECRET" not in page
    issues=result["evidence"]["possibleInterpretationConflicts"]
    assert [i["textSection"] for i in issues]==[0,1,3]
    assert issues[1]["rows"]==[1,2] and issues[2]["row"]==1
    assert not reports.interpretation_conflicts(["无法归因于成本。"],[])
    fixture["sections"][1]["units"]["n"]="笔"
    with pytest.raises(ValueError,match="common unit"):
        reports.generate(fixture)

def test_explicit_component_contract(fixture,monkeypatch):
    monkeypatch.setattr(reports,"read_table",lambda name:pl.DataFrame(dict(k=["Q1"],n=[2],amount=[99])))
    fixture["sections"]=[dict(title="A",component="dashboard",fields=["k","n"],row=1)]
    fixture["sections"].append(dict(title="B",component="benchmark",x="k",y=["n","amount"],
                                    units={"n":"元","amount":"元"}))
    result=reports.generate(fixture)
    assert result["evidence"]["reportSpec"]["components"]==["kpi","benchmark"]
    page=Path(result["path"]).read_text("utf8")
    assert json.loads(page.split('id="models">')[1].split('</script>')[0])[0]["kind"]=="bar"

def test_distinct_key_projection():
    from analysis_sdk.engine import reusable_select
    def key(sql):
        info, facts = {}, {}
        reusable_select(sql,{"t"},facts,fingerprint={},projection=info)
        return info,facts
    shape,facts=key("select k, count(*) as n from t group by 1 order by 1")
    assert facts["groupKeys"]==["k"]
    distinct,_=key("select distinct k from t order by 1")
    assert distinct["scope"]==shape["scope"] and distinct["fields"]["k"]==shape["fields"]["k"]
    for sql in ("select distinct k from t where k > 1 order by 1",
                "select distinct k from t order by 1 desc", "select distinct k from t limit 1",
                "select distinct on(k) k from t order by 1","select distinct k+1 from t order by 1"):
        assert key(sql)[0].get("scope")!=shape["scope"]


def test_duplicate_categories_preserve_projection(fixture,monkeypatch):
    monkeypatch.setattr(report_spec,"mode",lambda:"quality")
    frame=pl.DataFrame(dict(k=["A","A","B"],n=[10,15,12],other=["x","y","z"]))
    item=dict(title="Test",x="k",y=["n"],intent="ranking")
    plan,_=report_spec.normalize(dict(fixture,sections=[item]),lambda _:frame,[])
    view=plan["sections"][0]
    assert view["kind"]=="table" and view["rows"]==[["A",10],["A",15],["B",12]]
    plan,_=report_spec.normalize(dict(fixture,sections=[dict(item,chartType="bar")]),lambda _:frame,[])
    assert plan["sections"][0]["kind"]=="chart"


def test_stat_label_uses_only_explicit_axis_without_collision(fixture):
    for collision in (False,True):
        frame=pl.DataFrame(dict(k=["A","B"],n=[10,15]))
        if collision:
            frame=frame.with_columns(pl.lit("original").alias("label"))
        item=dict(title="Test",x="k",y=["n"],conclusion="{{stat:argmax:n:label}}")
        report_spec.preflight(dict(fixture,sections=[item]),lambda _:frame,[])
        assert item["conclusion"]==("{{stat:argmax:n:label}}" if collision else "{{stat:argmax:n:k}}")


def test_live_result_next_to_explicit_dataset(monkeypatch):
    ref = "r_" + "b"*20
    monkeypatch.setattr(tables,"_results",lambda:{ref:{}})
    sql=f"WITH prior AS (SELECT * FROM {ref}) SELECT * FROM prior CROSS JOIN src"
    assert tables.mixed_results(sql,{"src":"source"},set())=={ref:ref}
    assert not tables.mixed_results(sql,{ref.upper():"source"},set())
    assert not tables.mixed_results(sql,{"src":"source"},{ref})
    assert not tables.mixed_results(f"SELECT '{ref}' FROM src -- {ref}",{},set())
    assert not tables.mixed_results(f"WITH {ref} AS (SELECT 1) SELECT * FROM {ref}",{},set())


def test_explicit_bar_with_repeated_categories_keeps_both_rows():
    from analysis_sdk.frontend_chart import prepare
    frame=pl.DataFrame(dict(k=["A","A","B"],n=[10,15,12]))
    spec=dict(chartType="horizontal_bar",data=dict(tableRef="result:r_"+"a"*20,x="k",y=["n"]))
    model,source=prepare(spec,reader=lambda _:frame,report_intent="ranking")
    assert model["categories"]==["A [#1]","A [#2]","B"]
    assert source["categorySuffix"]=="1-based projected row"
    with pytest.raises(ValueError,match="Duplicate categories"):
        prepare(spec,reader=lambda _:frame)


def test_clock_cell_is_label_not_numeric(fixture,monkeypatch):
    monkeypatch.setattr(report_spec,"mode",lambda:"quality")
    frame=pl.DataFrame(dict(k=["09:15:23","23:75:42"],n=[10,15]))
    monkeypatch.setattr(reports,"read_table",lambda name:frame)
    fixture["sections"]=[dict(title="Time",component="table",fields=["k","n"],conclusion="Start {{cell:1:k}}")]
    evidence=reports.generate(fixture)["evidence"]
    assert evidence["boundLabels"]==1 and evidence["boundNumbers"]==0
    fixture["sections"][0]["conclusion"]="Start {{cell:2:k}}"
    with pytest.raises(ValueError,match="finite number"):
        reports.generate(fixture)


def test_display_catalog(fixture):
    spec = dict(fixture, title="经营分析", sections=[dict(title="明细", component="table",
                fields=["n","amount"], labels={"n":"记录数"})])
    path=Path("work/catalog.json")
    path.parent.mkdir(exist_ok=True)
    def render(caption):
        fields={"amount":caption,"n":"其他名称","hidden":"不应显示"}
        path.write_text(json.dumps(dict(version=1,tables={spec["tableRef"]:dict(fields=fields)})))
        result=reports.generate(spec)
        page=Path(result["path"]).read_text("utf8")
        view=json.loads(page.split('id="report-spec" type="application/json">')[1].split('</script>')[0])["sections"][0]
        assert view["labels"]=={"n":"记录数","amount":caption}
        assert view["fields"]==["n","amount"] and "SECRET" not in page
        return result["revision"]
    assert render("金额")!=render("金额合计")
    path.write_text('{"version":1,"tables":{},"tables":{}}')
    assert reports.generate(spec)["evidence"]["unlabeledFields"][0]["fields"]==["amount"]
    path.unlink()
    path.symlink_to("../other")
    assert report_spec.field_catalog()==({}, "invalid")
    path.unlink()
    assert report_spec.field_catalog()==({}, None)


def test_generalization_review():
    assert reports.interpretation_conflicts(["长期偏好高频操作"],[])
    assert not reports.interpretation_conflicts(["单日观察不足以判断长期偏好"],[])


def test_native_fallback_can_use_sdk_frames():
    from analysis_sdk import Report, charts
    frame = pl.DataFrame({"k":["<first>", "next"], "v":[2,3]})
    report = Report("Evidence").table(frame).dashboard(
        frame, "k", [charts.bar(frame,"k","v")], live_metrics=[dict(label="Volume",field="v",op="sum")])
    assert report.render().count("&lt;first&gt;") >= 2


def test_lookup_is_keyed_not_positional(fixture, monkeypatch):
    fixture["summary"] = "Selected {{lookup:" + fixture["tableRef"] + ":amount:k=001}}"
    df = pl.DataFrame({"k":["1","001"],"n":[1,2],"amount":[8,12]})
    for rows in [df, df.reverse()]:
        monkeypatch.setattr(reports,"read_table",lambda _: rows)
        result = reports.generate(fixture)
        assert "Selected 12" in Path(result["path"]).read_text("utf8")
    fixture["sections"] = [dict(title="Items",component="table",fields=["k","amount"])]
    for keys in [["001","001"],["0010","1"],[1,2]]:
        monkeypatch.setattr(reports,"read_table",lambda _: df.with_columns(pl.Series("k",keys)))
        with pytest.raises(ValueError,match="exactly one string key"):
            reports.generate(fixture)


def test_grouped_projection_orders_use_bound_expression_identity():
    from analysis_sdk.engine import reusable_select
    def shape(order, extra="", where=""):
        result = {}
        sql = f"SELECT k, sum(v) AS total, max(v) AS high{extra} FROM t {where} GROUP BY k ORDER BY {order}"
        reusable_select(sql, ["t"], fingerprint={}, projection=result)
        return result.get("scope")
    scope = shape("total DESC", ", count(*) AS n")
    assert scope and shape("total DESC") == scope
    assert shape("high DESC") != scope
    assert shape("total ASC") != scope
    assert shape("total DESC NULLS FIRST") != scope
    assert shape("total DESC LIMIT 1") != scope
    assert shape("total DESC", where="WHERE v>0") != scope
    assert shape("unknown") is None


def test_keyed_iso_date_label_is_not_a_measure(fixture, monkeypatch):
    fixture["sections"] = [dict(title="Scope",component="table",fields=["k","v"])]
    fixture["summary"] = "Period {{lookup:" + fixture["tableRef"] + ":v:k=start}}"
    monkeypatch.setattr(reports,"read_table",lambda _:pl.DataFrame({"k":["start"],"v":["2026-02-28"]}))
    result = reports.generate(fixture)
    assert "Period 2026-02-28" in Path(result["path"]).read_text("utf8")
    assert result["evidence"]["boundLabels"] == 1

def test_summary_named_statistic_unique_source_only(fixture):
    a, b = fixture.pop("tableRef"), "r_"+"b"*20
    fixture.update(summary="{{stat:sum:n}}", sections=[
        dict(title="A", tableRef=a, fields=["n"], component="table"),
        dict(title="B", tableRef=b, fields=["k"], component="table")])
    frames = {"result:"+a: pl.DataFrame({"n":[5]}), "result:"+b: pl.DataFrame({"k":["a"]})}
    report_spec.preflight(fixture, frames.__getitem__, [])
    assert fixture.pop("tableRef") == a
    frames["result:"+b] = pl.DataFrame({"k":["a"],"n":[3]})
    with pytest.raises(ValueError, match="Matching sources"):
        report_spec.preflight(fixture, frames.__getitem__, [])
    assert "tableRef" not in fixture

def test_unindexed_new_data_sections_preserve_existing_sections(fixture):
    base = reports.generate(fixture)
    changes = [dict(set=dict(title=t, tableRef=fixture["tableRef"], component="table", fields=["k","n"]))
               for t in ("Overview","More")]
    request = dict(base=base["revision"], changes=changes)
    assert reports.generate(request)["sections"] == 4
    changes[0]["set"]["title"] = "Balances"
    with pytest.raises(ValueError, match="section"):
        reports.generate(request)

def test_explicit_logical_sources_may_also_use_their_mounted_names():
    aliases = {"o":"t1_s2", "d":"t1_s1"}
    sql = ("SELECT o.k FROM t1_s2 o LEFT JOIN "
           "(SELECT k, count(*) AS n FROM t1_s1 GROUP BY k) d USING(k) WHERE d.k IS NULL")
    assert tables.mixed_results(sql,aliases,set()) == {"t1_s2":"t1_s2","t1_s1":"t1_s1"}
    assert tables.mixed_results(sql,aliases,{"t1_s2"}) == {"t1_s1":"t1_s1"}
    assert not tables.mixed_results(sql,{"o":"t1_s2","T1_S2":"another"},set())
    assert not tables.mixed_results("WITH t1_s1 AS (SELECT 1) SELECT 't1_s2' FROM t1_s1",aliases,set())
    assert not tables.mixed_results("SELECT * FROM t1_s3",aliases,set())

def test_sort_only_group_reuse_preserves_filters_types_and_requested_order():
    from analysis_sdk.engine import reusable_select, reorder_rows, query
    import pyarrow as pa
    table = pa.table({"k":["z","a",None],"v":[3,1,2]})
    def plan(order,where=""):
        groups = {}
        sql = f"SELECT k, count(*) AS n, sum(v) AS s FROM t {where} GROUP BY k ORDER BY {order}"
        reusable_select(sql,["t"],fingerprint={},projection={},groups=groups)
        return sql, groups.get("reorder")
    sql, old = plan("s DESC")
    target, new = plan("k NULLS FIRST")
    assert old and new and old["scope"] == new["scope"]
    assert plan("k", "WHERE v > 0")[1]["scope"] != old["scope"]
    assert plan("k LIMIT 1")[1] is None
    assert plan("missing")[1] is None
    rows = query(sql,tables={"t":table})
    assert reorder_rows(rows,new).equals(query(target,tables={"t":table}))
    assert reorder_rows(rows,old).equals(rows)
    assert reorder_rows(rows.select(["k"]),new) is None


def test_independent_issues_and_commentary(fixture,monkeypatch):
    spec=dict(title="Review",version=2,sections=[
        dict(title="A",tableRef="missing",fields=["v"]),
        dict(title="B",component="risk",rows=[{"bad":1}]),
        dict(title="C",component="text",conclusion="hello")])
    with pytest.raises(report_spec.PreflightError) as err:
        reports.generate(spec)
    assert all(any("Section "+i in issue for issue in err.value.issues) for i in ("1","2"))
    spec["sections"][0]=dict(title="A",component="text",text="No inference")
    spec["sections"][1]["conclusion"]="Review scope"
    spec["sections"][1]["rows"]=[dict(item="Coverage",detail="<script>limited</script>")]
    result=reports.generate(spec)
    page=Path(result["path"]).read_text()
    assert "Review scope" in page and "No inference" in page and "Coverage" in page and "<script>limited</script>" not in page
    assert result["charts"]==0 and 'data-evidence="commentary"' in page
    monkeypatch.setattr(tables,"_results",lambda:{fixture["tableRef"]:{"constantRows":True}})
    with pytest.raises(report_spec.PreflightError,match="only SQL constants"):
        reports.generate(fixture)


def test_constant_projection_with_source():
    from analysis_sdk.engine import reusable_select
    facts={}
    reusable_select("select 'message' as item,'opinion' as detail from s union all select 'x','y'",{"s"},facts)
    assert facts.get("constantRows")
    facts={}
    reusable_select("select 'total' as item,sum(value) as detail from s",{"s"},facts)
    assert not facts.get("constantRows")


def test_preflight_across_charts_and_metrics(fixture):
    ref=fixture["tableRef"]
    spec=dict(version=2,title="Check",tableRef=ref,summary="{{metric:absent}} {{stat:sum:not_here}} {{stat:abs:bad}}",
              metrics={"bad":dict(field="no_such_measure")},
              sections=[dict(title="Chart",charts=[dict(x="missing_key",y=["missing_value"])]),
                        dict(title="Table",component="table",tableRef="wrong")])
    with pytest.raises(report_spec.PreflightError) as err:
        reports.generate(spec)
    missing, field = err.value.binding_issues
    assert missing["code"] == "REPORT_METRIC_UNDEFINED" and missing["declared"] == ["bad"]
    assert field["code"] == "REPORT_FIELD_MISSING" and field["tableRef"] == ref and field["available"]
    for expected in ("Unknown metric absent","not_here","unsupported statistic","Metric bad","missing_key","missing_value","set fields","registered resultTable"):
        assert expected in str(err.value)


def test_literal_divisor_is_advisory():
    from analysis_sdk.engine import reusable_select
    facts={}
    reusable_select("select id,round(value/123.45*100,2),value/sum(value) over() from s",{"s"},facts)
    assert facts.get("literalDivisors")==[2] and not facts.get("constantRows")
