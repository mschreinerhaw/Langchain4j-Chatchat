"""Run with unittest, or pass a directory to create offline browser fixtures."""
from pathlib import Path
import json
import sys
import tempfile
import unittest

import pandas as pd
from analysis_sdk import Report, charts
from analysis_sdk.report import THEMES

df = pd.DataFrame({"month": ["Jan", "Feb", "Mar"], "a": [10, 16, 12], "b": [5, 8, 7]})


def example(theme):
    report = Report("Monthly overview", theme, "January – March")
    report.summary("Quarterly observations").metrics([
        {"label": "Total", "value": 38}, {"label": "Ratio", "value": .25, "format": "percent"}])
    report.columns(charts.line(df, "month", ["a", "b"], "Trend"), charts.bar(df, "month", "a", "Volume"))
    report.section("Composition").columns(
        charts.area(df, "month", "a"), charts.stacked_bar(df, "month", ["a", "b"]),
        charts.scatter(df, "a", "b"), charts.pie(df, "month", "a"),
        charts.combo(df, "month", "a", "b"), charts.heatmap(df, "month", "b", "a"),
        charts.boxplot(df, "month", "b", "b", "b", "a", "a"),
        charts.candlestick(df, "month", "a", "b", "b", "a"),
        charts.waterfall(df.assign(delta=[3, -7, 6]), "month", "delta"),
        charts.tree({"name": "root", "children": [{"name": "A"}, {"name": "B"}]}),
        charts.sankey([{"name": "A"}, {"name": "B"}], [{"source": "A", "target": "B", "value": 3}]),
        charts.radar([{"name": k, "max": 10} for k in "abc"], [{"value": [3, 5, 7]}]),
        charts.custom({"series": [{"type": "gauge", "data": [{"value": 70}]}]}))
    return report.table(df).notice("Sample data").markdown("**End**")


class VisualReportTest(unittest.TestCase):
    def test_themes(self):
        for name in THEMES:
            page = example(name).render()
            self.assertEqual(page.count('class="chart"'), 15)
            self.assertIn("25.00%", page)
            self.assertLess(len(page.encode()), 2097152)
        with self.assertRaises(ValueError):
            Report("test", "unknown")

    def test_escaping(self):
        attack = "</script><script>alert(1)</script>"
        frame = pd.DataFrame({"x": [attack], "y": [float("nan")]})
        page = Report(attack).table(frame).markdown(attack).add(charts.line(frame, "x", "y")).render()
        self.assertNotIn(attack, page)
        options = json.loads(page.split('id="options">')[1].split("</script>")[0])
        self.assertEqual(options[0]["xAxis"]["data"], [attack])
        self.assertEqual(options[0]["series"][0]["data"], [None])

    def test_limit_preserves_file(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "report.html"
            Report("ok").save(path)
            original = path.read_bytes()
            with self.assertRaises(ValueError):
                Report("large").summary("x" * 2097152).save(path)
            self.assertEqual(original, path.read_bytes())


if __name__ == "__main__":
    if len(sys.argv) == 2:
        for theme in THEMES:
            example(theme).save(Path(sys.argv[1]) / (theme + ".html"))
    else:
        unittest.main()
