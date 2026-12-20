import json
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import Mock, patch


runtime = runpy.run_path(str(Path(__file__).with_name("runtime-docker-run.py")))
native_config = runtime["native_config"]


class WorkerWorkspaceTest(unittest.TestCase):
    def test_system_directory_without_mount_or_quota(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            config = root / "executor.json"
            image = "sha256:" + "a" * 64
            native = {"executor_config": str(config), "standby_mounts": [str(root)]}
            policy = dict(workersRoot=str(root), hostWorkersRoot=str(root), maxWorkers=3,
                          workerImage=image, openCodeWorkerImage=image)
            for extra in ({}, {"workerStorage": {"mountPath": str(root), "maxBytes": 1}}):
                config.write_text(json.dumps(dict(policy, **extra)))
                self.assertEqual(native_config(native), [image, image])
            for invalid in (dict(maxWorkers=0), dict(maxWorkers=True), dict(hostWorkersRoot=str(root.parent))):
                config.write_text(json.dumps(dict(policy, **invalid)))
                with self.assertRaises(ValueError):
                    native_config(native)


    def test_cached_shell_must_support_the_worker_report_library(self):
        seed = runtime["seed_native"]
        def response(digest="", code=0):
            return Mock(returncode=code, stdout=digest)
        for shell, error in [(response("a"*64), None), (response(code=1), "OCI Shell"),
                             (response("b"*64), "different offline")]:
            command = Mock(side_effect=[response() for _ in range(6)] + [response("a"*64), shell])
            with patch.dict(seed.__globals__, docker=command):
                if error:
                    with self.assertRaisesRegex(ValueError, error):
                        seed({"socket": "/test"}, ["legacy", "worker", "shell"])
                else:
                    seed({"socket": "/test"}, ["legacy", "worker", "shell"])
            for call, image in zip(command.call_args_list[-2:], ["worker", "shell"]):
                self.assertIn(image, call.args)
                self.assertEqual(call.kwargs["host"], "unix:///test")
