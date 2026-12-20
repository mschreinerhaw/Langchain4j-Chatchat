"""Offline visual smoke test. Usage: python verify_offline_browser.py file.html ..."""
from pathlib import Path
import os
import sys

from playwright.sync_api import sync_playwright


def verify(browser, path):
    errors = []
    page = browser.new_page(offline=True)
    page.on("pageerror", lambda exc: errors.append(str(exc)))
    page.on("request", lambda req: errors.append(req.url[:128])
            if req.url.startswith(("http:", "https:")) else None)
    try:
        page.goto(path.resolve().as_uri())
        for width in (1280, 390):
            page.set_viewport_size({"width": width, "height": 850})
            # Inspect each SDK pane at its visible width, including lazy charts.
            for tab in page.locator('.tabs [role="tab"]').all():
                tab.click()
                page.wait_for_timeout(100)
            page.wait_for_timeout(400)
            result = page.evaluate("""() => {
                const nodes = [...document.querySelectorAll('[_echarts_instance_]')];
                const drawn = nodes.filter(node => {
                    const c = window.echarts?.getInstanceByDom(node);
                    return c && c.getWidth() > 0 && c.getHeight() > 0 &&
                        (node.closest('[hidden]') || Math.abs(c.getWidth() - node.clientWidth) < 2) &&
                        c.getZr().storage.getDisplayList().length > 0;
                });
                return {
                    charts: nodes.length, drawn: drawn.length,
                    expected: document.querySelector('#options[type="application/json"]')
                        ? JSON.parse(document.getElementById('options').textContent).length : nodes.length,
                    external: [...document.querySelectorAll('script[src],link[rel=stylesheet]')]
                        .some(n => !String(n.src || n.href).startsWith('data:')),
                    overflow: document.documentElement.scrollWidth - innerWidth
                };
            }""")
            print(path.name, width, result)
            if (not result["drawn"] or result["charts"] != result["drawn"]
                    or result["charts"] != result["expected"] or result["external"]
                    or result["overflow"] > 1 or errors):
                raise AssertionError((result, errors[:3]))
    finally:
        page.close()


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit("Provide at least one trusted local HTML fixture")
    with sync_playwright() as playwright:
        chrome = playwright.chromium.launch(channel=os.environ.get("BROWSER_CHANNEL"))
        try:
            for filename in sys.argv[1:]:
                verify(chrome, Path(filename))
        finally:
            chrome.close()
