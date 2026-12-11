"""Build the scientific Python runtime and Native Worker images from this checkout."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[3]
PRODUCTION = ROOT / "deploy/docker/production"
REVISION = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
SHORT_REVISION = REVISION[:9]
STAGE = f"ros21-{SHORT_REVISION}"
OPENCODE_SHA = "44fb9fb3de611c98ea42a1f5b5fc016952044f69afafd392b86f867b64291def"
QUARTO_SHA = "9d037baa3b38ffac7217edca1d2e53760b0fab4d5749220740a32056e03a1530"


def checked_archive(path, expected):
    with path.open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != expected:
            raise ValueError(f"Archive SHA-256 mismatch: {path.name}")


def build(role, context, dockerfile, *, options=(), network=True):
    args = ["docker", "build", "--platform", "linux/amd64", "--progress", "plain",
            "-t", f"runtime-os-{role}:{STAGE}", "-f", str(dockerfile)]
    if network:
        relay = os.environ["BUILD_HTTP_RELAY"]
        args += ["--add-host", "host.docker.internal:host-gateway"]
        for key in ("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy"):
            args += ["--build-arg", f"{key}={relay}"]
        # The host's Docker daemon may already have a trusted registry pull proxy.
    else:
        args += ["--network", "none"]
    subprocess.run([*args, *options, str(context)], cwd=ROOT, check=True)


def cached_apt(text, name):
    original = "RUN apt-get update"
    if text.count(original) != 1:
        raise ValueError(f"Expected one apt layer in {name}")
    mount = (
        "RUN --mount=type=cache,sharing=locked,id=ros21-" + name + "-deb,target=/var/cache/apt "
        "--mount=type=cache,sharing=locked,id=ros21-" + name + "-lists,target=/var/lib/apt/lists "
        "rm -f /etc/apt/apt.conf.d/docker-clean "
        "&& printf 'Acquire::Retries \"5\";\\nAcquire::http::Timeout \"90\";\\n' > /etc/apt/apt.conf.d/99-ros21-build "
        "&& apt-get update"
    )
    return text.replace(original, mount).replace("python -m pip install",
                                                 "python -m pip --timeout 90 --retries 6 install")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("role", choices=("python", "native", "opencode"))
    p.add_argument("--assets", type=Path)
    a = p.parse_args()
    if a.role == "python":
        directory = ROOT / "deploy/docker/python-runtime"
        source = (directory / "Dockerfile").read_text(encoding="utf-8")
        with tempfile.TemporaryDirectory() as tmp:
            dockerfile = Path(tmp) / "Dockerfile"
            dockerfile.write_text("# syntax=docker/dockerfile:1\n" + cached_apt(source, "python"),
                                  encoding="utf-8", newline="\n")
            build(a.role, directory, dockerfile)
        return
    if a.assets is None:
        p.error("--assets is required")
    if a.role == "native":
        archive = a.assets / "quarto-1.11.9-linux-amd64.tar.gz"
        checked_archive(archive, QUARTO_SHA)
        # Keep upstream archives outside Git and provide the verified archive to BuildKit.
        with tempfile.TemporaryDirectory(dir=a.assets) as tmp:
            target = Path(tmp)
            shutil.copy2(archive, target / archive.name)
            # Additional context mounts keep the large archive outside the source tree.
            dockerfile = target / "Dockerfile"
            text = cached_apt((PRODUCTION / "Dockerfile.native-worker").read_text(encoding="utf-8"), "native")
            old = "RUN --mount=type=bind,target=/build-context"
            if old not in text:
                raise ValueError("Native Worker Dockerfile changed; review the offline archive mount")
            dockerfile.write_text(text.replace(old, "RUN --mount=type=bind,from=verified_quarto,target=/build-context"),
                                  encoding="utf-8", newline="\n")
            build(a.role, ROOT, dockerfile, options=(
                "--build-context", f"verified_quarto={target}",
                "--build-arg", f"CLINE_SOURCE_IMAGE=cline-agent-server:{STAGE}",
                "--build-arg", f"RUNTIME_BASE_IMAGE=runtime-os-python:{STAGE}",
                "--build-arg", f"QUARTO_ARCHIVE={archive.name}",
            ))
        return
    archive = a.assets / "opencode-linux-x64.tar.gz"
    checked_archive(archive, OPENCODE_SHA)
    with tempfile.TemporaryDirectory(dir=a.assets) as tmp:
        context = Path(tmp)
        shutil.copy2(archive, context / archive.name)
        shutil.copytree(PRODUCTION / "licenses", context / "licenses")
        for name in ("cline-agent-server/src", "coding-agent-node/src", "coding-agent-node/skills"):
            shutil.copytree(ROOT / name, context / name)
        build(a.role, context, PRODUCTION / "Dockerfile.native-opencode-worker", network=False,
              options=("--build-arg", f"NATIVE_WORKER_BASE=runtime-os-native:{STAGE}"))


if __name__ == "__main__":
    main()
