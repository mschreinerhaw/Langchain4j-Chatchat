import unittest
import pandas as pd
from analysis_sdk import Report, charts


class DashboardTest(unittest.TestCase):
    def setUp(self):
        self.df = pd.DataFrame({"x": ["<a>", "b"], "y": [1, 2], "region": ["A", "B"]})
        self.chart = charts.line(self.df, "x", "y")

    def test_metric_hierarchy(self):
        html = Report("Summary", theme="financial").metrics([
            dict(label="Matched", value="105 (67.3%)"),
            dict(label="Amount", value=-2, unit="<units>"),
            dict(label="PnL", value=-2),
        ]).render()
        self.assertIn('>105</strong></span><em>(67.3%)</em>', html)
        self.assertIn('class="">-2</strong><small>&lt;units&gt;</small>', html)
        self.assertIn('class="loss">-2</strong>', html)

    def test_signed_summary_and_table(self):
        report = Report("Overview", theme="financial")
        report.table(pd.DataFrame({"差异值": [3, -2, 0], "差异笔数": [3, 2, 1]}))
        report.metrics([dict(label="涨跌幅", value=12.36, unit="%")])
        html = report.summary("**净盈亏**，盈亏 -2 元，增减额 0.00，差异值 3。<x>").render()
        self.assertLess(html.index("<strong>净盈亏"), html.index('class="metrics"'))
        self.assertLess(html.index("+12.36%"), html.index("<table>"))
        self.assertIn('class="flat">0.00</strong>', html)
        self.assertIn('class="loss">-2</strong>', html)
        self.assertIn('data-raw="3">+3</td><td>3</td>', html)
        self.assertIn("&lt;x&gt;", html)

    def test_inline_library(self):
        self.assertEqual(charts.echarts_script(), "<script>" + charts.echarts_js() + "</script>")

    def test_board(self):
        page = Report("A").dashboard(self.df, "x", [self.chart], filters="region")
        doc = page.render()
        self.assertEqual(doc, page.render())
        self.assertIn('data-column="2"', doc)
        self.assertIn('&lt;a&gt;', doc)
        self.assertNotIn('<a>', doc)
        self.assertEqual(doc.count('role="tabpanel"'), 2)

    def test_invalid_bindings(self):
        for bad in [charts.bar(self.df[::-1], "x", "y"), charts.pie(self.df, "x", "y"),
                    charts.waterfall(self.df, "x", "y")]:
            with self.assertRaises(ValueError):
                Report("A").dashboard(self.df, "x", [bad])
        for args in [dict(filters=["missing"]), dict(columns=5), dict(columns=True)]:
            with self.assertRaises(ValueError):
                Report("A").dashboard(self.df, "x", [self.chart], **args)

    def test_sparse_alignment(self):
        bar = charts.bar(self.df.iloc[1:], "x", "y")
        page = Report("A").dashboard(self.df, "x", [self.chart, bar])
        self.assertEqual(page._options[1]["series"][0]["data"], [None, 2])
        self.assertEqual(bar.option["series"][0]["data"], [2])
        with self.assertRaises(ValueError):
            Report("A").dashboard(self.df.assign(x="b"), "x", [bar])
        with self.assertRaises(ValueError):
            Report("A").dashboard(self.df.assign(x="a"), "x", [bar])

    def test_table_only_tabs(self):
        html = Report("A").tabs({"<script>": self.df, "Other": self.df}).render()
        self.assertIn('&lt;script&gt;', html)
        self.assertIn('role="tablist"', html)
        self.assertNotIn('echarts-license', html)


if __name__ == "__main__":
    a = DashboardTest()
    a.setUp()
    page = Report("Test").dashboard(a.df, "x", [a.chart], filters=["region"], tabs=False)
    page.tabs({"Rows": a.df, "Trend": a.chart})
    page.dashboard(a.df, "x", [a.chart], filters="region")
    page.save("output/multiple.html")
