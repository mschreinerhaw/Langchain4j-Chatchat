"""Run with python check_chart_browser.py [chromium executable]. No SDK install required."""
import json
import sys
from pathlib import Path

from playwright.sync_api import sync_playwright

visual = Path(__file__).resolve().parents[1] / "src/analysis_sdk/visual"
library = (visual/"echarts.min.js").read_text(encoding="utf8")
script = (visual/"generate.js").read_text(encoding="utf8")
kinds = "line bar horizontal_bar stacked_bar pie donut area scatter heatmap radar mixed candlestick waterfall treemap gauge"


def sample(kind):
    x = ["甲", "乙", "丙"]
    v = [[2, 1, 3]]
    if kind in ("stacked_bar", "mixed", "heatmap"):
        v.append([4, 5, 6])
    if kind == "line":
        v = [[0.15, None, 0.3]]
    if kind == "scatter":
        x = [2, 1, 4]
    if kind == "gauge":
        x, v = ["A"], [[3]]
    if kind == "candlestick":
        v = [[[1, 2, 0, 3], [2, 1, 0, 3], [1, 3, 1, 4]]]
    if kind == "waterfall":
        v = [[[0, 2], [2, -1], [-1, 3]]]
    return dict(kind=kind, categories=x, names=["A", "B"][:len(v)], values=v,
                theme="enterprise-blue", color="#206bc4", options=dict(min=0, max=6, format="fraction" if kind=="line" else "number"))


with sync_playwright() as p:
    browser = p.chromium.launch(executable_path=sys.argv[1] if len(sys.argv)>1 else None)
    page = browser.new_page(offline=True)
    errors = []
    page.on("pageerror", lambda err: errors.append(str(err)))
    for width in (1200, 375):
        page.set_viewport_size(dict(width=width, height=800))
        for kind in kinds.split():
            page.set_content('<div id="chart" style="height:400px"></div><output id="validation"></output>')
            page.add_script_tag(content=library)
            page.add_script_tag(content=script+"("+json.dumps(sample(kind))+");")
            assert not errors, (kind, errors)
            assert page.locator("#validation").inner_text() == "数据绑定已核对", kind
            assert page.evaluate("""() => {
                const c=document.querySelector('canvas');
                return c && c.getContext('2d').getImageData(0,0,c.width,c.height).data.some(v=>v)
                  && document.body.scrollWidth<=innerWidth;
            }"""), kind
            if kind == "line":
                assert page.evaluate("""() => {
                    const o=echarts.getInstanceByDom(document.querySelector('#chart')).getOption();
                    return o.series[0].data[1]===null && o.yAxis[0].axisLabel.formatter(0.15)==='15%';
                }""")
        print(width, "passed", len(kinds.split()))
    browser.close()
