"""Offline desktop smoke test for a trusted v2 report. Pass an HTML file and optional browser channel."""
from pathlib import Path
import json
import sys

from playwright.sync_api import sync_playwright

report = Path(sys.argv[1]).resolve(strict=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(channel=sys.argv[2] if len(sys.argv) > 2 else None)
    for width in (1200, 1440):
        page = browser.new_page(viewport={"width":width,"height":900}, offline=True)
        errors = []
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        page.goto(report.as_uri())
        page.wait_for_function("window.reportQuality !== undefined", timeout=5000)
        page.evaluate("document.fonts.ready")
        page.wait_for_timeout(500)
        plan = json.loads(page.locator("script#report-spec").text_content())
        quality = page.evaluate("window.reportQuality")
        assert quality["resourceVersion"] == plan["resourceVersion"] and plan["version"] == 2
        assert not errors and not quality["errors"], (errors, quality)
        assert page.locator("article section").count() == len(plan["sections"])
        assert page.locator("canvas").count() >= sum(len(s["charts"]) for s in plan["sections"])
        assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
        for i, view in enumerate(plan["sections"]):
            section = page.locator("article section").nth(i)
            if view["kind"] == "dashboard":
                assert section.locator(".metrics svg polyline").count() == len(view["fields"])-1
            if view["kind"] == "ledger" and view.get("rows"):
                section.locator("select").select_option("0")
                section.locator("input").fill("__no_match_479acb8f__")
                assert section.locator("tbody tr").count() == 0
                section.get_by_text("重置",exact=True).click()
                assert section.locator("tbody tr").count() == len(view["rows"])
        print(width, quality)
        # Probe obstruction without changing the published artifact.
        if page.locator("header + .instruments .measure").count():
            page.evaluate("""() => {
                const cover=document.createElement("div");
                cover.style.cssText="position:fixed;z-index:9999;background:white;inset:0";
                document.body.append(cover);
                window.dispatchEvent(new Event("resize"));
            }""")
            page.wait_for_function("window.reportQuality.warnings.some(x=>x.includes('obstructed'))",timeout=3000)
        page.close()
    browser.close()
