"""Create a Linux amd64 ROS21 offline package from local release inputs."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
REPO = HERE.parent
SOURCE = REPO / "deploy/standalone"
ROLES = set("api mcp news postgres redis temporal search silo gateway frontend daemon node "
            "task executor recovery studio opencode installer".split())
ARCHIVES = ("runtime-os-local-images.tar", "runtime-os-local-installer.tar")


def preflight(args):
    errors = []
    images = []
    if not args.prepared:
        for module in ("chatchat-api", "chatchat-mcp-server", "chatchat-runtime-news"):
            path = REPO / module / "target" / f"{module}-1.0.0-SNAPSHOT.jar"
            if not zipfile.is_zipfile(path):
                errors.append(f"Missing or invalid JAR: {path}")
            else:
                with zipfile.ZipFile(path) as jar:
                    if not any(n.startswith("BOOT-INF/lib/") for n in jar.namelist()):
                        errors.append(f"Expected Spring Boot executable JAR: {path}")
            images.append(module + ":1.3.2")
        for plugin in ("analysis-icu", "analysis-ik", "analysis-pinyin"):
            path = args.plugins / plugin / "plugin-descriptor.properties"
            if not path.is_file() or not re.search(r"(?m)^opensearch\.version=2\.19\.1\s*$",
                                                    path.read_text(encoding="utf-8")):
                errors.append(f"Expected OpenSearch 2.19.1 plugin: {path}")
        images += [args.opencode_image, "runtime-os-native-worker:1.3.2", "frontend-resource-hub:1.3.2",
                   "postgres:18", "redis:7.4-alpine", "pgsty/silo:latest", "temporalio/auto-setup:1.29.7",
                   "nginx:1.27.5-alpine", "python:3.11-alpine", "docker:27.5.1-dind", "docker:27.5.1-cli",
                   "opensearchproject/opensearch:2.19.1", "eclipse-temurin:17-jdk-jammy"]
    if args.gateway_image:
        images.append(args.gateway_image)
    if images:
        if not shutil.which("docker") or subprocess.run(["docker", "info"], capture_output=True).returncode:
            errors.append("Docker daemon unavailable")
        else:
            for image in images:
                result = subprocess.run(["docker", "image", "inspect", "--format",
                                         "{{.Os}}/{{.Architecture}}", image], capture_output=True, text=True)
                if result.returncode or result.stdout.strip() != "linux/amd64":
                    errors.append(f"Expected local linux/amd64 image: {image}")
    if errors:
        raise SystemExit("\n".join(errors))


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")


def include(src, dst):
    if not src.is_file() or src.is_symlink():
        raise ValueError(f"Missing or unsafe input: {src}")
    dst.parent.mkdir(parents=True, exist_ok=True)
    try:
        os.link(src, dst)
    except OSError:
        shutil.copyfile(src, dst)


def check_inputs(offline):
    roles = json.loads((offline / "roles.json").read_bytes())
    if set(roles) != ROLES:
        raise ValueError(f"Unexpected or missing roles: {set(roles) ^ ROLES}")
    refs = {}
    for role, item in roles.items():
        if set(item) - {"reference", "imageId", "acceptedImageIds"}:
            raise ValueError(f"Unexpected metadata for {role}")
        ref = item["reference"]
        if not re.fullmatch(r"[a-z0-9][a-z0-9./:_-]*:[\w.-]+", ref, re.ASCII):
            raise ValueError(f"Invalid image tag for {role}")
        ids = [item["imageId"], *item.get("acceptedImageIds", [])]
        if not all(re.fullmatch("sha256:[0-9a-f]{64}", i) for i in ids):
            raise ValueError(f"Invalid image identity for {role}")
        if ref in refs and refs[ref] != ids:
            raise ValueError("Conflicting identities for " + ref)
        refs[ref] = ids
    sums = {}
    for line in (offline / "SHA256SUMS").read_text().splitlines():
        digest, name = line.split()
        sums[name] = digest
    if set(sums) != set(ARCHIVES):
        raise ValueError("Unexpected archive list")
    actual = {}
    for name in ARCHIVES:
        path = offline / name
        if sha(path) != sums[name]:
            raise ValueError("Checksum mismatch: " + name)
        with tarfile.open(path) as tar:
            for entry in json.load(tar.extractfile("manifest.json")):
                config = tar.extractfile(entry["Config"]).read()
                metadata = json.loads(config)
                if (metadata["os"], metadata["architecture"]) != ("linux", "amd64"):
                    raise ValueError("Only linux/amd64 images are supported")
                for ref in entry.get("RepoTags") or []:
                    actual[ref] = "sha256:" + hashlib.sha256(config).hexdigest()
    if actual != {ref: ids[0] for ref, ids in refs.items()}:
        raise ValueError("Docker archives do not match roles.json")
    return roles, refs


def gateway(folder, image):
    source = REPO / "llm-compatibility-gateway"
    info = json.loads(subprocess.check_output(["docker", "image", "inspect", image]))[0]
    if image not in (info["RepoTags"] or []) or (info["Os"], info["Architecture"]) != ("linux", "amd64"):
        raise ValueError("Expected a tagged Linux amd64 gateway")
    folder.mkdir()
    archive = folder / "llm-compatibility-gateway.tar"
    subprocess.run(["docker", "save", "-o", archive, image], check=True)
    write(folder / (archive.name + ".sha256"), f"{sha(archive)}  {archive.name}\n")
    write(folder / ".env.example", f"GATEWAY_IMAGE={image}\nADMIN_PASSWORD=\nGATEWAY_API_KEY=\n"
          "CONFIG_ENCRYPTION_KEY=\nUPSTREAM_ALLOWED_ORIGINS=\nTLS_SERVER_NAMES=localhost\n"
          "API_BIND=127.0.0.1\nADMIN_BIND=127.0.0.1\n")
    for path in ("docker-compose.yml", "scripts/install-offline.sh", "scripts/import-java-ca.sh"):
        write(folder / Path(path).name, (source / path).read_text(encoding="utf-8"))
    return {"reference": image, "imageId": info["Id"]}


def assemble(prepared, root, version, gateway_image):
    offline = prepared / "offline-images"
    roles, refs = check_inputs(offline)
    target = root / "offline-images"
    for name in (*ARCHIVES, "SHA256SUMS"):
        include(offline / name, target / name)
    write(target / "images.tsv", "".join(f"{ref}\t{' '.join(ids)}\n" for ref, ids in refs.items()))
    plugin = Path("install-config/docker-config/cli-plugins/docker-compose")
    include(prepared / plugin, root / plugin)
    for src, name in [(HERE / "install.sh", "install.sh"), (HERE / "ops.sh", "ops.sh"),
                      (HERE / "README.md", "README.md"), (HERE / "scheduler.py", "scheduler.py"),
                      (HERE / "network_monitor.py", "network_monitor.py"),
                      (HERE / "install-monitor.sh", "install-monitor.sh"),
                      (HERE / "ros21-network-monitor.service", "ros21-network-monitor.service"),
                      (HERE / "ros21-network-monitor.timer", "ros21-network-monitor.timer"),
                      (SOURCE / "portable-package/install.sh", "install-config/install.sh"),
                      (REPO / "deployment-ops/deploy/ros21/ros21.py", "ros21.py")]:
        write(root / name, src.read_text(encoding="utf-8"))
    write(root / "install-config/manual-install.env",
          'ROOT=/opt/ros21\nPROJECT=runtime-manual-21\nHTTP_PORT=${HTTP_PORT:-18100}\n'
          'MCP_PORT=${MCP_PORT:-18101}\nINSTALLER_IMAGE=' + roles["installer"]["reference"] + "\n")
    for name in ("NETWORK.md", "install-network.sh", "ros21-network.service", "ros21-network.timer"):
        write(root / name, (REPO / "deployment-ops/deploy/ros21" / name).read_text(encoding="utf-8"))
    manifest = {"version": version, "platform": "linux/amd64", "images": roles}
    if gateway_image:
        manifest["llmGateway"] = gateway(root / "llm-gateway", gateway_image)
    write(root / "release.json", json.dumps(manifest, indent=2) + "\n")
    write(root / "SHA256SUMS", "".join(f"{sha(p)}  {p.relative_to(root).as_posix()}\n"
                                     for p in sorted(root.rglob("*")) if p.is_file()))


def permissions(entry):
    entry.uid = entry.gid = 0
    entry.uname = entry.gname = "root"
    entry.mode = 0o755 if entry.isdir() or entry.name.endswith((".sh", "/docker-compose")) else 0o644
    return entry


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    parser.add_argument("--output", type=Path, default=REPO.parent / "runtime-os")
    parser.add_argument("--prepared", type=Path, help="Reuse a portable build with offline-images/roles.json")
    parser.add_argument("--plugins", type=Path)
    parser.add_argument("--opencode-image")
    parser.add_argument("--gateway-image", help="Also export a standalone LLM gateway")
    parser.add_argument("--check", action="store_true", help="Check inputs without creating a release")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9][\w.-]{0,100}", args.version, re.ASCII):
        parser.error("Invalid release version")
    if args.prepared and (args.plugins or args.opencode_image):
        parser.error("--prepared cannot be combined with build options")
    if not args.prepared and not (args.plugins and args.opencode_image):
        parser.error("Provide --plugins and --opencode-image or --prepared")
    preflight(args)
    if args.check:
        if args.prepared:
            check_inputs(args.prepared / "offline-images")
            if not (args.prepared / "install-config/docker-config/cli-plugins/docker-compose").is_file():
                parser.error("Missing portable Compose plugin")
        print("Release input checks passed")
        return
    args.output.mkdir(parents=True, exist_ok=True)
    name = "runtime-os-ros21-" + args.version + "-linux-amd64"
    final = args.output / (name + ".tar.gz")
    checksum = Path(str(final) + ".sha256")
    if final.exists() or checksum.exists():
        parser.error("Release already exists, use a new version or output directory")
    with tempfile.TemporaryDirectory(dir=args.output) as tmp:
        work = Path(tmp)
        prepared = args.prepared or work / "prepared"
        if not args.prepared:
            subprocess.run([sys.executable, SOURCE / "build-local-portable.py",
                            "--work-dir", work / "build", "--output", prepared,
                            "--version", args.version, "--plugins", args.plugins,
                            "--opencode-image", args.opencode_image], check=True)
        assemble(prepared, work / name, args.version, args.gateway_image)
        archive = work / final.name
        with tarfile.open(archive, "w:gz", compresslevel=3) as tar:
            tar.add(work / name, arcname=name, filter=permissions)
        digest = sha(archive)
        archive.rename(final)
        write(checksum, f"{digest}  {final.name}\n")
        print(final, digest)


if __name__ == "__main__":
    main()
