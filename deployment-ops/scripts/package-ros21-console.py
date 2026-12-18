"""Build the standalone console kit after web-ui build and mvn package."""
import gzip
import hashlib
import io
from pathlib import Path
import subprocess
import sys
import tarfile
import zipfile

base = Path(__file__).resolve().parents[1]
dest = Path(sys.argv[1]).resolve()
dest.mkdir(parents=True, exist_ok=True)
revision = subprocess.check_output(["git", "rev-parse", "--short=9", "HEAD"], cwd=base, text=True).strip()
name = "deployment-ops-ros21-" + revision
jar = base / "target/deployment-ops-1.0.0.jar"
with zipfile.ZipFile(jar) as z:
    z.getinfo("BOOT-INF/classes/com/chatchat/deployment/api/Ros21Operations.class")
    z.getinfo("BOOT-INF/classes/static/index.html")
    if not any(b"/platform/ros21" in z.read(p) for p in z.namelist()
               if p.startswith("BOOT-INF/classes/static/") and p.endswith(".js")):
        raise SystemExit("Rebuild web-ui and console first")
files = {"deployment-ops.jar": jar.read_bytes()}
for item in ("README.md", "install.sh", "ros21.py", "ros21-ops.socket", "ros21-ops@.service",
             "NETWORK.md", "install-network.sh", "ros21-network.service", "ros21-network.timer"):
    files[item] = (base / "deploy/ros21" / item).read_bytes().replace(b"\r\n", b"\n")
files["scheduler.py"] = (base.parent / "docker/scheduler.py").read_bytes().replace(b"\r\n", b"\n")
files["SHA256SUMS"] = "".join(f"{hashlib.sha256(data).hexdigest()}  {p}\n" for p, data in files.items()).encode()
archive = dest / (name + ".tar.gz")
with archive.open("wb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0) as gz:
    with tarfile.open(fileobj=gz, mode="w") as tar:
        for p, data in files.items():
            info = tarfile.TarInfo(name + "/" + p)
            info.size = len(data)
            info.mode = 0o755 if p.endswith((".sh", ".py")) else 0o644
            tar.addfile(info, io.BytesIO(data))
with tarfile.open(archive) as tar:
    for p, data in files.items():
        if tar.extractfile(name + "/" + p).read() != data:
            raise SystemExit("Verification failed for " + p)
checksum = hashlib.sha256(archive.read_bytes()).hexdigest() + "  " + archive.name + "\n"
archive.with_suffix(".gz.sha256").write_bytes(checksum.encode())
print(checksum, archive.stat().st_size)
