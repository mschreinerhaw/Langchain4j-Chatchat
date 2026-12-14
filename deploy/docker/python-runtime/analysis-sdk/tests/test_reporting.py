from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from matplotlib.backends.backend_agg import FigureCanvasAgg
from matplotlib.figure import Figure
from PIL import Image

from analysis_sdk.reporting import Chart, Section, render_report, save_png


class ReportChartTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def chart(self, name):
        figure = Figure()
        FigureCanvasAgg(figure)
        figure.subplots().bar(["North", "South"], [7, 16])
        save_png(figure, self.root / name)
        return Chart(name, name)

    def test_one_failed_dataset_keeps_other_images_and_findings(self):
        valid = self.chart("charts/sales.png")
        broken = Chart("charts/activity.png", "Activity by region")
        (self.root / broken.path).write_bytes(b"incomplete PNG")
        receipt = render_report(self.root, "Summary", [
            Section("Sales", "Computed sales total: 23", charts=(valid,)),
            Section("Activity", "Computed activity count: 3", charts=(broken,)),
            Section("Comparison", "The two sources measure different units."),
        ], allow_unavailable_charts=True)
        report = (self.root / receipt["entry"]).read_text(encoding="utf-8")
        self.assertEqual([file["path"] for file in receipt["files"]], ["report.md", valid.path])
        self.assertEqual(receipt["unavailableCharts"], [broken.path])
        self.assertIn(f"]({valid.path})", report)
        self.assertNotIn(broken.path, report)
        self.assertIn("Activity by region", report)
        self.assertIn("Computed activity count: 3", report)
        self.assertIn("measure different units", report)

    def test_text_remains_available_when_all_figures_fail_in_each_mode(self):
        for mode in ("MARKDOWN_PNG", "HTML_PNG", "HTML_JS"):
            with self.subTest(mode=mode):
                directory = self.root / mode
                receipt = render_report(directory, "Summary", [
                    Section("Measurements", "Computed total: 23", charts=(Chart("missing.png", "Trend"),)),
                ], mode=mode, allow_unavailable_charts=True)
                self.assertEqual(len(receipt["files"]), 1)
                report = (directory / receipt["entry"]).read_text(encoding="utf-8")
                self.assertIn("Computed total: 23", report)
                self.assertIn("Trend", report)
                self.assertNotIn("missing.png", report)

    def test_valid_independent_charts_are_both_registered(self):
        first = self.chart("charts/sales.png")
        second = self.chart("charts/activity.png")
        receipt = render_report(self.root, "Summary", [
            Section("Sales", charts=(first,)),
            Section("Activity", charts=(second,)),
        ])
        self.assertEqual([file["path"] for file in receipt["files"]],
                         ["report.md", first.path, second.path])

    def test_failed_export_preserves_an_existing_png_and_cleans_temp_file(self):
        chart = self.chart("charts/sales.png")
        path = self.root / chart.path
        original = path.read_bytes()
        figure = Figure()
        figure.subplots().bar(["North"], [7])

        def interrupted_export(stream, **_):
            stream.write(b"partial replacement")
            raise OSError("simulated export interruption")

        figure.savefig = interrupted_export
        with self.assertRaises(OSError):
            save_png(figure, path)
        self.assertEqual(path.read_bytes(), original)
        self.assertEqual(list(path.parent.iterdir()), [path])
        with Image.open(path) as image:
            image.verify()

    def test_fallback_preserves_strict_default_and_path_checks(self):
        with self.assertRaises(FileNotFoundError):
            render_report(self.root, "Summary", [
                Section("Measurements", charts=(Chart("missing.png", "Missing"),)),
            ])
        with self.assertRaises(ValueError):
            render_report(self.root, "Summary", [
                Section("Measurements", charts=(Chart("../outside.png", "Outside"),)),
            ], allow_unavailable_charts=True)
        self.assertFalse((self.root / "report.md").exists())


if __name__ == "__main__":
    unittest.main()
