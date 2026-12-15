import json
from pathlib import Path
import runpy
import tempfile
import unittest


native_config = runpy.run_path(str(Path(__file__).with_name("runtime-docker-run.py")))["native_config"]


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
