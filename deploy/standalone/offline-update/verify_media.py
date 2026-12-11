"""Verify both update archives on an already started isolated Linux Docker daemon."""
import argparse
import json
from pathlib import Path
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=Path)
    parser.add_argument("--container", required=True)
    parser.add_argument("--inspect-loaded", action="store_true")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    manifest = json.loads((args.bundle / "manifest.json").read_bytes())
    exec_args = ["docker", "exec", args.container, "docker"]
    server = subprocess.check_output([*exec_args, "info", "--format", "{{.ServerVersion}} {{.Driver}}"],
                                     text=True).strip()
    if not args.inspect_loaded:
        for name in manifest["archives"]:
            print(f"Importing {name} on isolated Docker {server}", flush=True)
            with (args.bundle / name).open("rb") as source:
                subprocess.run(["docker", "exec", "-i", args.container, "docker", "image", "load"],
                               stdin=source, check=True, timeout=1800)
    identities = {}
    for role, item in manifest["images"].items():
        content = subprocess.check_output([*exec_args, "image", "inspect", "--format",
                                          "{{.Id}} {{.Os}}/{{.Architecture}}", item["reference"]],
                                         text=True)
        image, platform = content.split()
        if image not in item["identities"] or platform != "linux/amd64":
            raise ValueError(f"Unmatched imported image for {role}")
        identities[role] = image
    ref = manifest["images"]["opencode"]["reference"]
    version = subprocess.check_output([*exec_args, "run", "--rm", "--network", "none", "--pull", "never",
                                       "--entrypoint", "/opt/runtime-os/opencode/opencode", ref, "--version"],
                                      text=True, timeout=60).strip()
    version = version.removeprefix("opencode v")
    if version != manifest["opencodeVersion"]:
        raise ValueError(f"Unexpected imported OpenCode version {version}")
    proof = {"server": server, "revision": manifest["revision"], "openCodeVersion": version,
             "images": identities}
    args.output.write_text(json.dumps(proof, indent=2) + "\n", encoding="utf-8")
    print(f"{len(identities)} image identities and OpenCode {version} verified", flush=True)


if __name__ == "__main__":
    main()
