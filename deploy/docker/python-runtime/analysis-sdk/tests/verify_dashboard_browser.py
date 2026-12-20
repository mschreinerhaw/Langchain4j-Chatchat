"""Run on the two SDK fixtures, dashboard.html and multiple.html."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright


def verify(page, directory):
    for width in (1280, 390):
        page.set_viewport_size({"width": width, "height": 900})
        page.goto((directory / "dashboard.html").as_uri())
        page.wait_for_selector("#chart-1 canvas")
        assert page.evaluate("document.body.scrollWidth <= innerWidth")
        data = """() => Array.from(document.querySelectorAll('.chart'),
          n => echarts.getInstanceByDom(n).getOption().series[0].data)"""
        page.select_option("[data-column]", index=2)
        assert page.evaluate(data)[0] == [54, 63, 60]
        page.select_option("[data-end]", index=1)
        assert page.evaluate(data) == [[], []]
        page.click("[data-reset]")
        page.select_option("[data-start]", index=2)
        page.select_option("[data-end]", index=4)
        assert page.evaluate(data)[0] == [36, 54, 63]
        page.click("[role=tab]:last-child")
        assert page.locator("tbody tr:visible").count() == 3
        page.select_option("[data-column]", index=2)
        page.locator("[role=tab]:last-child").press("ArrowLeft")
        page.wait_for_selector("#chart-0 canvas")
        assert page.evaluate(data)[0] == [54, 63]
        page.evaluate("""() => {
          const [a,b] = [...document.querySelectorAll('.chart')].map(n=>echarts.getInstanceByDom(n));
          if(!a.group || a.group!==b.group) throw Error('unlinked');
          window.seen = false;
          b.on('showTip', () => {window.seen=true});
          a.dispatchAction({type:'showTip',seriesIndex:0,dataIndex:0});
        }""")
        page.wait_for_function("window.seen")
        point = page.eval_on_selector("#chart-1", """n=>{
          const chart=echarts.getInstanceByDom(n);
          const [x,y]=chart.convertToPixel({seriesIndex:0},[1,8]);
          return {x,y};
        }""")
        page.locator("#chart-1 canvas").first.click(position=point)
        assert page.evaluate(data)[0] == [63]
        page.click("[data-reset]")
        assert len(page.evaluate(data)[0]) == 6
        print(width, "linked selection, range, empty set, reset and tabs passed")
    if (directory / "scoped.html").exists():
        for width in (390, 1280):
            page.set_viewport_size({"width": width, "height": 900})
            page.goto((directory / "scoped.html").as_uri())
            page.wait_for_selector(".chart canvas")
            page.select_option("[data-column]", value="A")
            assert page.locator(".board output").inner_text().startswith("3 / 6")
            assert page.locator("[data-scope=all]").inner_text() == "288"
            assert page.locator("[data-scope=visible]").inner_text() == "111"
            page.click("[role=tab]:last-child")
            page.click("[data-reset]")
            assert page.locator("[data-scope=visible]").inner_text() == "288"
            print(width, "explicit scopes passed")
    if (directory / "linked.html").exists():
        for width in (390, 1280):
            page.set_viewport_size({"width": width, "height": 900})
            page.goto((directory / "linked.html").as_uri())
            page.wait_for_selector(".chart canvas")
            cards = page.locator("[data-aggregate]")
            assert cards.all_text_contents() == ["288", "48", "30", "63", "5"]
            page.select_option("[data-column]", index=2)
            assert cards.all_text_contents() == ["177", "59", "54", "63", "3"]
            assert page.locator("main > .metrics strong").inner_text() == "288"
            page.select_option("[data-end]", index=1)
            assert cards.all_text_contents() == ["—", "—", "—", "—", "0"]
            page.click("[data-reset]")
            page.select_option("[data-end]", index=0)
            assert cards.all_text_contents() == ["30", "30", "30", "30", "0"]
            page.click("[data-reset]")
            assert page.evaluate("document.body.scrollWidth <= innerWidth")
            assert page.eval_on_selector(".chart", """n=>{
              const opt=echarts.getInstanceByDom(n).getOption();
              return opt.yAxis.length===2 && opt.series[1].yAxisIndex===1;
            }""")
            point = page.eval_on_selector(".chart", """n=>{
              const [x,y]=echarts.getInstanceByDom(n).convertToPixel({seriesIndex:0}, [1,20]);
              return {x,y};
            }""")
            page.locator(".chart canvas").first.click(position=point)
            assert cards.all_text_contents() == ["45", "45", "45", "45", "1"]
            page.click("[role=tab]:last-child")
            assert page.locator("tbody tr:visible").count() == 1
            page.click("[data-reset]")
            assert cards.all_text_contents() == ["288", "48", "30", "63", "5"]
            print(width, "live metrics, focus, static total and dual axis passed")
    page.goto((directory / "multiple.html").as_uri())
    page.locator(".board").first.locator("[data-column]").select_option(index=1)
    assert page.locator(".board").first.locator("tbody tr:visible").count() == 1
    assert page.locator(".board").last.locator("output").inner_text().startswith("2 / 2")
    page.locator("main > .tabs [role=tab]").last.click()
    page.wait_for_selector("main > .tabs canvas")
    print("independent boards and lazy chart initialization passed")


if __name__ == "__main__":
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel=os.environ.get("BROWSER_CHANNEL"))
        page = browser.new_page(offline=True)
        page.set_default_timeout(4000)
        errors = []
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        try:
            verify(page, Path(sys.argv[1]).resolve())
        finally:
            browser.close()
        assert not errors, errors
