"""Opt-in Linux test with isolated, disposable Docker peers. No production mounts."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest.mock import patch
import uuid

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"deploy/ros21"))
import ros21


def smoke(root):
    project = "netcheck" + uuid.uuid4().hex[:10]
    dc = ["docker","compose","-p",project,"-f",str(root/"compose.json")]
    services = {}
    for role in ("api", *ros21.PEERS):
        services[role] = dict(image="redis:7.4-alpine", container_name=project+"-"+role,
                              entrypoint=["sleep","300"],stop_grace_period="1s",pull_policy="never",
                              network_mode="none" if role=="api" else "service:api")
    ros21.save(root/"compose.json",dict(services=services))
    ros21.save(root/"installation.json",dict(project=project))
    # This topology has no database or task daemon. Exercise real Docker namespace changes.
    with patch.object(ros21,"ROOT",root), patch.object(ros21,"idle") as idle:
        try:
            ros21.run(*dc,"up","-d","--pull","never")
            initial = ros21.network_snapshot()
            assert not ros21.stale_peers(initial)
            ros21.run("docker","restart","-t","1",initial["api"][0])
            stale = ros21.network_snapshot()
            assert initial["api"][0] == stale["api"][0]
            assert set(ros21.stale_peers(stale)) == set(ros21.PEERS)
            ros21.run(*dc,"up","-d","--force-recreate","--no-deps","--pull","never","worker1")
            fresh = ros21.network_snapshot()["worker1"][0]
            ros21.reconcile(dc,None,print,repair=True)
            assert idle.call_count == 2
            final = ros21.network_snapshot()
            assert final["worker1"][0] == fresh and final["api"] == stale["api"]
            assert not ros21.stale_peers(final)
            ros21.reconcile(dc,None,print,repair=True)
            assert final == ros21.network_snapshot()
            print("API restart, partial recovery, repair and idempotency passed")
        finally:
            subprocess.run([*dc,"down","-v","--timeout","1"],check=True)


if __name__=="__main__":
    with tempfile.TemporaryDirectory() as folder:
        smoke(Path(folder))
