"""Check deployed analysis instructions against this checkout without reading task data."""
import argparse
import hashlib
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1] / "coding-agent-node" / "skills"
SKILLS = ("data-acquisition", "python-data-analysis", "financial-visualization", "report-generation")


def manifest(image, host):
    command = ["docker"] + (["--host", host] if host else [])
    command += ["run", "--rm", "--network", "none", "--entrypoint", "node", image,
                "-e", """
const {readFileSync} = require('node:fs')
const {createHash} = require('node:crypto')
for (const name of process.argv.slice(1)) {
  const path = '/opt/runtime-os/coding-node/coding-agent-node/skills/' + name + '/SKILL.md'
  const text = readFileSync(path, 'utf8').replaceAll('\\r\\n', '\\n')
  console.log(name, createHash('sha256').update(text).digest('hex'))
}
""", *SKILLS]
    return dict(line.split() for line in subprocess.check_output(command, text=True).splitlines())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for role in ("broker", "worker"):
        parser.add_argument("--" + role, required=True, help="Image tag or digest")
        parser.add_argument("--" + role + "-host", help="Docker daemon URI")
    args = parser.parse_args()
    expected = {name: hashlib.sha256((ROOT / name / "SKILL.md").read_text(encoding="utf8").encode()).hexdigest()
                for name in SKILLS}
    failed = False
    for role in ("broker", "worker"):
        actual = manifest(getattr(args, role), getattr(args, role + "_host"))
        for name, digest in expected.items():
            if actual.get(name) != digest:
                print(role, name, "does not match source", file=sys.stderr)
                failed = True
    if not failed:
        print("Broker and Worker match source for", ", ".join(SKILLS))
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
