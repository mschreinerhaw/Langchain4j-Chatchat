"""Run with Python 3.11+ on Linux."""
from pathlib import Path
import sys
import unittest
from unittest.mock import patch
from tempfile import TemporaryDirectory

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"deploy/ros21"))
import ros21 as ops


class TestOperations(unittest.TestCase):
    def setUp(self):
        self.calls=[]
        self.running="\n".join(s for group in ops.START for s in group)
        for key, value in (("site",lambda: (["dc"],"postgres")),("idle",lambda db: None),("run",self.run_command)):
            change=patch.object(ops,key,value)
            change.start()
            self.addCleanup(change.stop)

    def run_command(self,*args,**kw):
        self.calls.append(" ".join(args))
        return self.running if args[1]=="ps" else ""

    def test_restart_order(self):
        with patch.object(ops,"reconcile") as reconcile:
            ops.lifecycle("restart",lambda step: None)
            reconcile.assert_called_once()
        prefix="dc up -d --no-deps --pull never --wait --wait-timeout 240 "
        self.assertEqual(self.calls[1:-1],[
            "dc stop worker1 worker2",
            "dc stop node1 node2 recovery1 recovery2",
            "dc stop studio studio-executor executor1 executor2",
            "dc stop executor-daemon",
            "systemctl daemon-reload",
            prefix+"executor-daemon",
            prefix+"executor1 executor2 studio-executor",
            prefix+"node1 node2 recovery1 recovery2 studio",
            prefix+"worker1 worker2"])

    def test_busy_blocks_stop(self):
        with patch.object(ops,"idle",side_effect=RuntimeError("busy")), self.assertRaises(RuntimeError):
            ops.lifecycle("stop",lambda s:None)
        self.assertFalse(self.calls)

    def test_namespace_drift_with_same_container_id(self):
        rows = {k: ("peer","t","net:[1]","container:api","img") for k in ops.PEERS}
        rows["api"] = ("api","t","net:[2]","bridge","img")
        self.assertEqual(ops.stale_peers(rows),list(ops.PEERS))
        with patch.object(ops,"network_snapshot",return_value=rows),self.assertRaises(RuntimeError):
            ops.lifecycle("network-check",lambda s:None)
        self.assertFalse(self.calls)

    def test_network_repair_drains_and_resumes_on_second_idle_failure(self):
        with patch.object(ops,"network_snapshot",return_value={"worker1":("w","t","net","mode","")}), \
             patch.object(ops,"stale_peers",return_value=["worker1"]), \
             patch.object(ops,"read",return_value={"services":{"worker1":{"image":"app"}}}), \
             patch.object(ops,"idle",side_effect=[None,RuntimeError("busy")]), self.assertRaisesRegex(RuntimeError,"busy"):
            ops.lifecycle("network-repair",lambda s:None)
        self.assertEqual(self.calls[-2:],["dc stop worker1 worker2","dc start worker1 worker2"])

    def test_new_work_restores_only_running_workers(self):
        self.running="worker1"
        with patch.object(ops,"idle",side_effect=[None,RuntimeError("busy")]),self.assertRaises(RuntimeError):
            ops.lifecycle("restart",lambda s:None)
        self.assertEqual(self.calls[1:],["dc stop worker1 worker2","dc start worker1"])

    def test_failed_wait_aborts(self):
        with patch.object(ops,"run",side_effect=[None,RuntimeError("unhealthy")]) as run,self.assertRaises(RuntimeError):
            ops.lifecycle("start",lambda s:None)
        self.assertEqual(run.call_count,2)

    def test_parallel_lock(self):
        with TemporaryDirectory() as temp:
            lock=Path(temp)/"lock"
            with ops.lock(lock), self.assertRaises(RuntimeError), ops.lock(lock):
                pass

    def test_network_repair_refuses_image_change(self):
        with patch.object(ops,"network_snapshot",return_value={"worker2":("w","t","net","mode","different")}), \
             patch.object(ops,"stale_peers",return_value=["worker2"]), \
             patch.object(ops,"read",return_value={"services":{"worker2":{"image":"app"}}}), \
             self.assertRaisesRegex(RuntimeError,"Image drift"):
            ops.lifecycle("network-repair",lambda s:None)
        self.assertFalse(any("stop" in c or " up " in c for c in self.calls))

    def test_requires_preflight(self):
        with TemporaryDirectory() as temp,patch.object(ops,"STATE",Path(temp)),self.assertRaisesRegex(RuntimeError,"30"):
            ops.update("apply",dict(digest="b"*64),{},lambda s:None)

    def test_site_change_invalidates_preflight(self):
        with TemporaryDirectory() as temp,patch.object(ops,"STATE",Path(temp)):
            digest="b"*64
            ops.save(ops.receipt_path(digest),dict(checked=ops.time.time()))
            with patch.object(ops,"ROOT",Path("/mnt/disk01/ops/r/other")),self.assertRaisesRegex(RuntimeError,"30"):
                ops.update("apply",dict(digest=digest),{},lambda s:None)

    def test_digest_is_pinned(self):
        with TemporaryDirectory() as temp,patch.object(ops,"STATE",Path(temp)):
            with self.assertRaisesRegex(RuntimeError,"版本已变化"):
                ops.execute("apply","admin","b"*64,True)
            with self.assertRaisesRegex(RuntimeError,"摘要不符"):
                ops.stage(__file__,"b"*64)


if __name__=="__main__":
    unittest.main()
