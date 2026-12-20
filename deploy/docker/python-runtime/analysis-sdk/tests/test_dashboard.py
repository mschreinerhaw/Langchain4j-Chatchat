import unittest
import pandas as pd
from analysis_sdk import Report, charts


class DashboardTest(unittest.TestCase):
    def setUp(self):
        self.df = pd.DataFrame({"x": ["<a>", "b"], "y": [1, 2], "region": ["A", "B"]})
        self.chart = charts.line(self.df, "x", "y")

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
