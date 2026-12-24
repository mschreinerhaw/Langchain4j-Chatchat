"""Coordinate a pinned Hub and Worker release on a Linux deployment host."""
import argparse
import fcntl
import hashlib
import json
from pathlib import Path
import re
import subprocess
import urllib.request


def run(*args):
    return subprocess.check_output(args, timeout=180).strip()


def verify(pair):
    for name, host, root in (("worker", args.worker_host, "/opt/chatchat/report-spec"),
                             ("hub", args.hub_host, "/app/report-assets/spec2")):
        image = pair[name]
        if not re.fullmatch("sha256:[0-9a-f]{64}", image):
            raise ValueError("Pin the local Docker image ID for " + name)
        command = ["docker", "-H", host, "run", "--rm", "--network", "none",
                   "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                   "--entrypoint", "cat", image]
        manifest = json.loads(run(*command, root + "/manifest.json"))
        files = manifest["files"]
        if sorted(files) != ["components.json","financial.js","layout.json","report.css","report.js"]:
            raise ValueError("Unexpected file set")
        digest = hashlib.sha256(json.dumps(files,sort_keys=True,separators=(",",":")).encode()).hexdigest()
        if manifest["protocol"] != 2 or manifest["resourceVersion"] != "2-"+digest[:16]:
            raise ValueError("Invalid manifest")
        if name == "worker":
            expected = manifest
            if run(*command, root+"/mode") != b"quality":
                raise ValueError("Expected quality mode")
        elif expected != manifest:
            raise ValueError("Hub and Worker manifests differ")
        listing = run(*[v if v!="cat" else "sha256sum" for v in command],
                      *(root+"/"+f for f in sorted(files)))
        if [line.split()[0].decode() for line in listing.splitlines()] != [files[f] for f in sorted(files)]:
            raise ValueError("Image content differs from manifest")
    if pair["resourceVersion"] != expected["resourceVersion"]:
        raise ValueError("Wrong release version")
    return expected


def check(pair, manifest):
    active = json.loads(run(args.adapter, "status"))
    if any(active[key] != pair[key] for key in ("hub","worker")):
        raise ValueError("Active images differ")
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    def fetch(path):
        with client.open(active["url"].rstrip("/")+path, timeout=8) as response:
            return response.read()
    if json.loads(fetch("/api/v1/report-spec")) != manifest:
        raise ValueError("Live Hub manifest differs")
    for name, digest in manifest["files"].items():
        if hashlib.sha256(fetch("/assets/spec2/"+name)).hexdigest() != digest:
            raise ValueError("Live resource differs: "+name)


def main():
    target = json.loads(args.target.read_text())
    manifest = verify(target)
    if args.action == "check":
        check(target, manifest)
    elif args.action == "apply":
        if not args.current:
            raise ValueError("Supply --current for rollback")
        current = json.loads(args.current.read_text())
        before = verify(current)
        check(current, before)
        run(args.adapter,"idle")
        try:
            run(args.adapter,"activate",target["hub"],target["worker"])
            check(target, manifest)
        except BaseException:
            run(args.adapter,"activate",current["hub"],current["worker"])
            check(current,before)
            raise
    print(args.action,target["resourceVersion"])


if __name__=="__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action",choices=["verify","check","apply"])
    parser.add_argument("target",type=Path)
    parser.add_argument("--current",type=Path)
    parser.add_argument("--worker-host",required=True)
    parser.add_argument("--hub-host",default="unix:///var/run/docker.sock")
    parser.add_argument("--adapter",required=True)
    parser.add_argument("--lock",default="/run/lock/report-pair.lock")
    args = parser.parse_args()
    with open(args.lock,"a") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        main()
