import runpy
import unittest
from pathlib import Path

cost = runpy.run_path(str(Path(__file__).resolve().parents[1] / "audit-opencode-run.py"))["browser_cost"]


def event(key, at, kind="TOOL_STARTED", **extra):
    return dict(tool="runtime_browser_test", toolCallId=key, atMs=at, type=kind, **extra)


class BrowserCostTest(unittest.TestCase):
    def test_parallel_calls_and_delivery(self):
        result = cost([event("a", 10), event("b", 20), event("b", 30, "TOOL_FAILED"),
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
