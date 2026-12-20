import runpy
import unittest
from pathlib import Path

cost = runpy.run_path(str(Path(__file__).resolve().parents[1] / "audit-opencode-run.py"))["browser_cost"]


def event(key, at, kind="TOOL_STARTED", **extra):
    return dict(tool="runtime_browser_test", toolCallId=key, atMs=at, type=kind, **extra)


class BrowserCostTest(unittest.TestCase):
    def test_batch_adoption_ignores_delivery_and_page_content(self):
        read = runpy.run_path(str(Path(__file__).resolve().parents[1] / "audit-opencode-run.py"))["browser_receipt"]
        report = {"entry": "output/a.html", "reports": [
            {"viewport": "phone", "reused": True, "executed": False, "checkedEntry": "work/b.html"},
            {"viewport": "desktop", "logs": ["private"]}]}
        stats = read(report, "a")
        self.assertEqual(stats, dict(browserViews=2, reusedViews=1, copiedViews=1))
        self.assertEqual(read(report, "delivery-browser-b"), {})
        self.assertEqual(read("truncated", "c"), {})
        cost_result = cost([event("a", 2), event("a", 3, "TOOL_COMPLETED", **stats)], 500)
        self.assertEqual(cost_result["multiViewportCalls"], 1)
        self.assertEqual(cost_result["copiedViews"], 1)

    def test_parallel_calls_and_delivery(self):
        result = cost([event("a", 10), event("b", 20), event("b", 30, "ERROR_OCCURRED", nativeEventType="tool.failed"),
                       event("a", 45, "TOOL_COMPLETED"),
                       event("delivery-browser-c", 160, "TOOL_COMPLETED", browserElapsedMs=10)], 1000)
        self.assertEqual(result["browserWaitMs"], 45)
        self.assertEqual(result["failures"], 1)
        self.assertEqual(result["observedWindowPct"], 15)
        self.assertFalse(result["under15Pct"])

    def test_partial_history_is_not_success(self):
        self.assertIsNone(cost([], 100)["under15Pct"])
        self.assertIsNone(cost([event("a", 0), event("a", 5, "TOOL_COMPLETED"),
                                event("delivery-browser-b", 8, "TOOL_COMPLETED")], 100)["under15Pct"])
        self.assertTrue(cost([event("a", 0), event("a", 5, "TOOL_COMPLETED")], 100)["under15Pct"])

    def test_after_first_preview(self):
        after = runpy.run_path(str(Path(__file__).resolve().parents[1] / "audit-opencode-run.py"))["after_first_preview"]
        rows = [event("a", 10, "TOOL_FAILED"), event("delivery-browser-final", 20, "TOOL_COMPLETED")]
        self.assertIsNone(after(rows, [], 100))
        rows.extend([event("b", 30, "TOOL_COMPLETED"), event("c", 31)])
        rounds = [{"startMs": 29, "usage": {"totalTokens": 100}},
                  {"startMs": 31, "usage": {"totalTokens": 20}}, {"startMs": 42, "usage": {}}]
        self.assertEqual(after(rows, rounds, 100), dict(firstPassMs=30, remainingMs=70,
                         modelRequests=2, observedTokens=20, unmetered=1, toolStarts={"runtime_browser_test": 1}))
