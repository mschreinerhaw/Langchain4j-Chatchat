import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import update


class OfflineUpgradeTest(unittest.TestCase):
    def test_api_peers_recreated_before_workers_and_stale_namespace_rejected(self):
        stages = {name: i for i, names in enumerate(update.CHANGE_ORDER) for name in names}
        for node in ("node1","node2","recovery1","recovery2","studio"):
            self.assertLess(stages["api"], stages[node])
            self.assertLess(stages[node], stages["worker1"])
        current = object.__new__(update.Update)
        current.raw = {"services":{"node1":{"network_mode":"service:api"}}}
        current.container = lambda name: name
        with patch.object(update,"output",side_effect=["new","container:old"]):
            with self.assertRaises(RuntimeError):
                current.check_api_network("node1")

    def test_python_image_check_uses_mcp_identity_and_warns_on_missing(self):
        current = object.__new__(update.Update)
        current.db_container = "db"
        current.container = lambda name: "mcp-id"
        with patch.object(update, "output", side_effect=["runtime:v1", update.subprocess.TimeoutExpired("docker", 15)]) as out, patch("builtins.print") as log:
            current.python_images()
            self.assertEqual(("docker", "exec", "mcp-id"), out.call_args.args[:3])
            self.assertEqual("runtime:v1", out.call_args.args[-1])
            self.assertIn("WARNING", log.call_args.args[0])

    def test_site_file_stays_within_customer_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "native.json"
            path.write_text("{}")
            service = {"volumes": [
                {"type": "bind", "source": str(root), "target": "/var/native"},
            ]}
            self.assertEqual(update.site_file(service, "/var/native/native.json", root), path)
            path.unlink()
            path.symlink_to("/etc/hosts")
            with self.assertRaisesRegex(RuntimeError, "under"):
                update.site_file(service, "/var/native/native.json", root)

    def test_candidate_preserves_site_settings_and_pins_open_code(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app = update.Update.__new__(update.Update)
            app.root = root
            app.file = root / "compose.json"
            app.raw = {
                "services": {
                    "api": {"image": "old", "ports": ["18100:8080"], "environment": {"SITE": "retained", "CHATCHAT_RUNTIME_CODING_UNIFIED_ENABLED": "true",
                             "SPRING_APPLICATION_JSON": json.dumps({"site.override": "retained"})}},
                    "worker1": {"image": "old", "environment": {"CHATCHAT_RUNTIME_CODING_UNIFIED_ENABLED":"true"}},
                    "worker2": {"image": "old", "environment": {}},
                    "frontend-worker": {"tmpfs": ["/tmp:size=256m", "/app/jobs:uid=1001,gid=1001,size=768m"]},
                    "frontend-resource-hub": {"environment": {"HUB_TOKEN": "fixture-only"}},
                    "gateway": {"volumes": []},
                }
            }
            app.targets = {"api": {"reference": "local:new"}}
            executor, gateway, studio = (root / name for name in ("executor.json", "gateway.json", "studio-executor.json"))
            addresses = {executor: ("socket",), studio: ("socket",)}
            tenants = {
                "analysis": {"tools": ["run_commands", "read_files"]},
                "readonly": {"tools": ["read_files"]},
                "current": {"tools": ["run_commands", "python_execute"]},
            }
            configs = {
                executor: {"workerImage": "previous", "localLimit": 2, "tenants": tenants},
                studio: {"workerImage": "previous", "tenants": tenants},
                gateway: {"workerImage": "previous", "issuerKeys": {"tenant": "fixture"}, "executor": {},
                          "tenants": tenants},
            }
            ids = {(("socket",), "native"): "new-native", (("socket",), "opencode"): "new-opencode"}
            changes = app.changes(addresses, configs, ids)
            services = json.loads(changes[app.file])["services"]
            self.assertEqual(services["api"]["environment"]["SITE"], "retained")
            self.assertEqual(services["api"]["environment"]["CHATCHAT_CODING_WORKSPACE_ENABLED"], "true")
            self.assertEqual(services["api"]["environment"]["CHATCHAT_CODING_WORKSPACE_SQLGLOT_PYTHON"], "/usr/bin/python3")
            self.assertEqual(services["worker1"]["environment"]["CHATCHAT_CODING_WORKSPACE_ENABLED"],"true")
            properties = json.loads(services["api"]["environment"]["SPRING_APPLICATION_JSON"])
            self.assertEqual(properties["site.override"], "retained")
            self.assertIs(properties["chatchat.runtime.coding.unified.open-code-enabled"], True)
            self.assertNotIn("SPRING_APPLICATION_JSON", services["worker2"]["environment"])
            self.assertEqual(services["api"]["ports"], ["18100:8080"])
            self.assertEqual(services["api"]["pull_policy"], "never")
            self.assertEqual(services["frontend-worker"]["tmpfs"][1], "/app/jobs:uid=10001,gid=10001,size=768m")
            self.assertEqual(services["frontend-resource-hub"]["environment"]["WORKER_URL"], "http://frontend-worker:8081")
            self.assertEqual(json.loads(changes[executor])["openCodeWorkerImage"], "new-opencode")
            self.assertEqual(json.loads(changes[executor])["localLimit"], 2)
            self.assertTrue(json.loads(changes[gateway])["enableOpenCode"])
            self.assertNotIn("openCodeWorkerImage", json.loads(changes[studio]))
            for config in (executor, gateway):
                policies = json.loads(changes[config])["tenants"]
                self.assertEqual(policies["analysis"]["tools"], ["run_commands", "read_files", "python_execute"])
                self.assertEqual(policies["readonly"]["tools"], ["read_files"])
                self.assertEqual(policies["current"]["tools"], ["run_commands", "python_execute"])
            self.assertEqual(json.loads(changes[studio])["tenants"], tenants)
            self.assertEqual(tenants["analysis"]["tools"], ["run_commands", "read_files"])
            self.assertEqual(configs[executor]["workerImage"], "previous")

    def test_migration_connection_uses_application_owner(self):
        app = update.Update.__new__(update.Update)
        app.db_container = "fixture-db"
        self.assertEqual(app.db("live_runtime_api", "psql", as_owner=True),
                         ("docker", "exec", "-i", "-e", "PGOPTIONS=-c role=chatchat_api",
                          "fixture-db", "psql", "-U", "postgres", "-d", "live_runtime_api"))

    def test_hash_mismatch_stops_package_and_atomic_write_preserves_mode(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload = root / "payload.tar"
            payload.write_bytes(b"verified")
            payload.chmod(0o640)
            digest = hashlib.sha256(payload.read_bytes()).hexdigest()
            (root / "manifest.json").write_text(json.dumps({"files": {payload.name: digest}}))
            with patch.object(update, "PACKAGE", root):
                update.verify_payload()
                update.atomic_write(payload, b"changed")
                self.assertEqual(payload.stat().st_mode & 0o777, 0o640)
                with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
                    update.verify_payload()


if __name__ == "__main__":
    unittest.main()
