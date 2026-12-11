import hashlib
import runpy
import tempfile
import unittest
from pathlib import Path


CHECK = runpy.run_path(str(Path(__file__).resolve().parents[1] / "verify-runtime-analysis-evidence.py"))


class AvailabilityGateTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.receipt = self.directory / "receipt.json"
        self.receipt.write_bytes(b"synthetic verifier fixture")
        record = {
            "evidencePath": self.receipt.name,
            "evidenceSha256": hashlib.sha256(self.receipt.read_bytes()).hexdigest(),
        }
        self.report = {
            "candidateRevision": "candidate",
            "cases": {name: {**record, "passed": True} for name in CHECK["AVAILABILITY_CASES"]},
            "realOpenCodeTimeout": {
                **record, "environment": "isolated", "engine": "OPENCODE", "taskId": "timeout",
                "analysisBudgetMs": 3600000, "analysisElapsedMs": 3600000,
                "originalReason": "DEADLINE_EXCEEDED", "nativeStopConfirmed": True,
                "legalArtifactsPreserved": True, "markdownDelivered": True,
                "conversationReloadVerified": True, "originalModelRequestsAfterStop": 0,
                "mcpReplays": 0, "replacementWorkerStarts": 0, "finalAnswerCount": 1,
            },
        }

    def issues(self, candidate="candidate"):
        return list(CHECK["availability_issues"](self.report, self.directory, candidate))

    def test_accepts_complete_evidence_for_the_exact_candidate(self):
        self.assertEqual(self.issues(), [])
        self.assertTrue(self.issues("another-candidate"))

    def test_blocks_missing_scenarios_and_modified_evidence(self):
        del self.report["cases"]["T04"]
        self.assertIn("Missing passing availability evidence for T04", self.issues())
        self.receipt.write_bytes(b"modified")
        self.assertIn("Missing verified real OpenCode timeout evidence", self.issues())

    def test_short_probe_and_duplicate_final_answer_cannot_satisfy_long_run(self):
        self.report["realOpenCodeTimeout"].update(analysisElapsedMs=2000, finalAnswerCount=2)
        issues = self.issues()
        self.assertTrue(any("full 60-minute" in issue for issue in issues))
        self.assertTrue(any("one final answer" in issue for issue in issues))
