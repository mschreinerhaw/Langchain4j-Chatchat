import importlib.util
from pathlib import Path, PurePosixPath
from types import SimpleNamespace
import unittest

spec = importlib.util.spec_from_file_location("standby_install", Path(__file__).with_name("install-opencode-standby.py"))
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)


class InstallStandbyTest(unittest.TestCase):
    def test_relocates_both_sides_of_mounts_without_touching_similar_paths(self):
        original = {"volumes": ["/opt/primary:/opt/primary", "/opt/primary/child:/opt/primary-other:ro"]}
        moved = installer.relocate(original, PurePosixPath("/opt/primary"), PurePosixPath("/opt/standby"))
        self.assertEqual(moved["volumes"], ["/opt/standby:/opt/standby", "/opt/standby/child:/opt/primary-other:ro"])

    def test_preserves_default_and_recovery_bindings_and_can_be_reapplied(self):
        args = SimpleNamespace(project="standby", java_endpoint="http://docker-host:18364", java_demand="/run/demand/standby")
        config = {"endpoint": "http://docker-host:18360", "recoveryNodes": {"default": "http://native-recovery:18362"}}
        updated = installer.java_configuration(config, args)
        self.assertEqual(updated["nodes"]["opencode-primary"]["endpoint"], updated["endpoint"])
        self.assertEqual(updated["nodes"]["opencode-primary"]["recoveryEndpoint"], updated["recoveryNodes"]["default"])
        self.assertEqual(updated["nodes"]["standby"]["recoveryEndpoint"], "http://standby-recovery:18362")
        self.assertEqual(updated["elasticOpenCodeNodes"]["standby"], args.java_demand)
        self.assertEqual(installer.java_configuration(updated, args), updated)

    def test_refuses_to_take_over_a_different_node(self):
        args = SimpleNamespace(project="standby", java_endpoint="http://docker-host:18364", java_demand="/run/demand/standby")
        config = {"openCodeNodeId": "primary", "nodes": {"standby": {"endpoint": "http://other:18364"}}}
        with self.assertRaises(ValueError):
            installer.java_configuration(config, args)

    def test_records_only_the_bounded_workspace_and_reuses_the_same_mount(self):
        manifest = {"services": [{"role": "daemon", "mounts": []}], "native": {}}
        for _ in range(2):
            installer.register_daemon_mount(manifest, PurePosixPath("/opt/standby/worker-mount"))
        self.assertEqual(manifest["native"]["standby_mounts"], ["/opt/standby/worker-mount"])
        mounts = manifest["services"][0]["mounts"]
        self.assertEqual(len(mounts), 1)
        self.assertEqual(mounts[0]["Source"], mounts[0]["Destination"])
