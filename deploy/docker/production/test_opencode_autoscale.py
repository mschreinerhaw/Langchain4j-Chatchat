import importlib.util
from pathlib import Path, PurePosixPath
import tempfile
import unittest
from unittest.mock import patch

path = Path(__file__).with_name("opencode-autoscale.py")
spec = importlib.util.spec_from_file_location("autoscale", path)
autoscale = importlib.util.module_from_spec(spec)
spec.loader.exec_module(autoscale)


class StandbyTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.node = autoscale.Standby({
            "demandFile": str(root/"demand"), "drainFile": str(root/"drain"),
            "composeFile": "owned.json", "project": "elastic-studio",
        })
        self.node.requested = lambda now: False
        self.node.available = lambda: True
        self.node.broker_id = lambda: "container-1"
        self.node.active_allocations = lambda: ""
        self.node.capacity = lambda: {
            "activeWorkers": 0, "settling": 0, "draining": self.node.drain.exists(),
        }
        self.calls = []
        self.node.command = lambda *args: self.calls.append(args)

    def test_start_requires_recent_temporal_demand_and_resources(self):
        self.node.broker_id = lambda: ""
        self.node.tick(100)
        self.assertEqual(self.calls, [])
        self.node.requested = lambda now: True
        self.node.available = lambda: False
        self.node.tick(100)
        self.assertEqual(self.calls, [])
        self.node.available = lambda: True
        self.node.tick(100)
        self.assertIn("up", self.calls[0])

    def test_drain_after_one_hour_and_only_with_stop_proof(self):
        self.node.tick(100)
        self.node.tick(3699)
        self.assertEqual(self.calls, [])
        with patch.object(autoscale.time, "time", return_value=3700):
            self.node.tick(3700)
        self.assertIn("rm", self.calls[0])
        self.assertFalse(self.node.drain.exists())

    def test_running_or_unsettled_work_resets_idle_clock(self):
        self.node.tick(100)
        self.node.capacity = lambda: {"activeWorkers": 0, "settling": 1, "draining": False}
        self.node.tick(4000)
        self.assertEqual(self.calls, [])
        self.assertFalse(self.node.state.exists())

    def test_standalone_shell_container_prevents_reaping(self):
        self.node.policy.update({"workerDaemon": "unix:///run/dedicated.sock", "executorId": "test-standby"})
        del self.node.active_allocations
        with patch.object(self.node, "command", side_effect=["", "shell-container"]) as command:
            self.assertEqual(self.node.active_allocations(), "shell-container")
        self.assertIn("label=runtime.oci-shell.executor=test-standby", command.call_args.args)

    def test_standby_can_start_and_remove_through_bash_without_compose(self):
        self.node.script = PurePosixPath("/private/start-standby.sh")
        self.node.requested = lambda now: True
        self.node.broker_id = lambda: ""
        with patch.object(self.node, "command") as command:
            self.node.tick(100)
            command.assert_called_once_with("bash", "/private/start-standby.sh", "start", timeout=120)
        self.node.requested = lambda now: False
        self.node.broker_id = lambda: "container-1"
        self.node.idle_since = lambda broker, now: now - 3600
        with patch.object(self.node, "command") as command:
            self.node.tick(4000)
            command.assert_called_once_with("bash", "/private/start-standby.sh", "remove", timeout=90)
