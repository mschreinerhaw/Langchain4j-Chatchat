import unittest
from types import SimpleNamespace

import polars as pl
from analysis_sdk import AnalysisError

from mysql_operations import analyze, throughput


class Snapshot:
    snapshot_id = "test-snapshot"

    def __init__(self, datasets):
        self.datasets = datasets

    def list_datasets(self):
        return [SimpleNamespace(id=ref) for ref in self.datasets]

    def source_context(self, ref):
        return {"sourceContext": {"sourceTemplateId": ref}}

    def load_dataset(self, ref):
        rows = self.datasets[ref]
        if rows is None:
            raise AnalysisError("DATASET_INCOMPLETE", ref)
        return pl.DataFrame(rows)

    def evidence(self, ref):
        return {"datasetReference": ref, "inputSnapshotVersion": self.snapshot_id}


class MySqlOperationsTest(unittest.TestCase):
    def test_lock_metrics_and_session_scope(self):
        snapshot = Snapshot({"MYSQL_SHOW_STATUS": [
            {"Variable_name": "Questions", "Value": "8"},
            {"Variable_name": "Innodb_row_lock_current_waits", "Value": "0"},
            {"Variable_name": "Innodb_row_lock_waits", "Value": "110"},
            {"Variable_name": "Innodb_row_lock_time", "Value": "327082"},
            {"Variable_name": "Innodb_row_lock_time_avg", "Value": "2973"},
        ], "MYSQL_INNODB_TRX": []})
        result = analyze(snapshot, status_scope="session")
        modules = result["modules"]
        self.assertIsNone(modules["instance"]["metrics"]["questions"])
        self.assertEqual(modules["transactions"]["metrics"]["active"], 0)
        self.assertEqual(modules["rowLocks"]["metrics"]["currentWaits"], 0)
        self.assertEqual(modules["rowLocks"]["metrics"]["cumulativeWaits"], 110)
        self.assertEqual(modules["rowLocks"]["metrics"]["cumulativeWaitMs"] / 1000, 327.082)
        self.assertIn("HISTORICAL_ROW_LOCK_CONTENTION", [f["code"] for f in result["findings"]])

    def test_a_missing_dataset_does_not_remove_valid_metrics(self):
        snapshot = Snapshot({"MYSQL_INNODB_TRX": None, "MYSQL_CONNECTION_STATUS": [
            {"variable_name": "Threads_connected", "variable_value": "7"},
        ], "MYSQL_STATEMENT_DIGEST_TOP": [{"avg_seconds": "bad"}]})
        result = analyze(snapshot)
        modules = result["modules"]
        self.assertEqual(modules["connections"]["metrics"]["connected"], 7)
        self.assertEqual(modules["transactions"]["state"], "UNDETERMINED")
        self.assertIsNone(modules["transactions"]["metrics"]["active"])
        self.assertIsNone(modules["statements"]["metrics"]["longestAverageSeconds"])

    def test_throughput_requires_matching_instance_and_monotonic_window(self):
        baseline = {"instance": "instance-a", "observedAt": "2026-11-01T12:00:00+00:00",
                    "questions": 90, "uptime": 900, "flushAge": 500}
        current = {**baseline, "observedAt": "2026-11-01T12:00:30+00:00",
                   "questions": 180, "uptime": 930, "flushAge": 530}
        self.assertEqual(throughput(baseline, current), 3.0)
        self.assertIsNone(throughput(baseline, {**current, "instance": "instance-b"}))
        self.assertIsNone(throughput(baseline, {**current, "flushAge": 2}))
        self.assertIsNone(throughput(baseline, {**current, "questions": 10}))

    def test_long_transactions_require_comparable_timestamps(self):
        snapshot = Snapshot({"MYSQL_INNODB_TRX": [
            {"trx_started": "2026-11-01T12:00:00+00:00", "trx_state": "RUNNING"},
            {"trx_started": "2026-11-01T12:01:10+00:00", "trx_state": "LOCK WAIT"},
        ]})
        def metrics(observed_at):
            return analyze(snapshot, observed_at=observed_at)["modules"]["transactions"]["metrics"]

        self.assertEqual(metrics("2026-11-01T12:01:30+00:00")["longRunning"], 1)
        self.assertIsNone(metrics("2026-11-01T12:01:30")["longRunning"])


if __name__ == "__main__":
    unittest.main()
