"""Archive contract tests. These fixtures contain no runnable application images."""
import hashlib
import io
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest

import package as release


def member(tar, name, data):
    info = tarfile.TarInfo(name)
    info.size = len(data)
    tar.addfile(info, io.BytesIO(data))


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.offline = self.base / "offline-images"
        self.offline.mkdir()
        config = b'{"os":"linux","architecture":"amd64"}'
        identity = "sha256:" + hashlib.sha256(config).hexdigest()
        roles = {role: dict(reference="sample/" + role + ":1", imageId=identity)
                 for role in release.ROLES}
        release.write(self.offline / "roles.json", json.dumps(roles))
        sums = []
        for index, name in enumerate(release.ARCHIVES):
            path = self.offline / name
            tags = [v["reference"] for k, v in roles.items() if (k == "installer") == bool(index)]
            with tarfile.open(path, "w") as tar:
                member(tar, "config.json", config)
                member(tar, "manifest.json", json.dumps([dict(Config="config.json", RepoTags=tags)]).encode())
            sums.append(release.sha(path) + "  " + name + "\n")
        release.write(self.offline / "SHA256SUMS", "".join(sums))
        release.write(self.base / "install-config/docker-config/cli-plugins/docker-compose", "test")
        release.write(self.base / "install-config/manual-install.env", "SECRET=old-site")
        release.write(self.base / ".env", "SECRET=old-site")

    def test_archive(self):
        command = [sys.executable, release.__file__, "--version", "1.4.0-test",
                   "--prepared", self.base, "--output", self.base]
        subprocess.run(command, check=True)
        archive = next(self.base.glob("*.tar.gz"))
        self.assertEqual(release.sha(archive), Path(str(archive) + ".sha256").read_text().split()[0])
        with tarfile.open(archive) as tar:
            tar.extractall(self.base, filter="data")
        folder = self.base / archive.name[:-7]
        self.assertTrue((folder / "scheduler.py").is_file())
        for name in ("install-network.sh", "ros21-network.service", "ros21-network.timer"):
            self.assertTrue((folder / name).is_file())
        self.assertIn("scheduler.py", (folder / "install.sh").read_text(encoding="utf-8"))
        self.assertFalse((folder / ".env").exists())
        self.assertNotIn("SECRET", (folder / "install-config/manual-install.env").read_text())
        for line in (folder / "SHA256SUMS").read_text().splitlines():
            digest, name = line.split()
            self.assertEqual(release.sha(folder / name), digest)
        self.assertNotEqual(subprocess.run(command, capture_output=True).returncode, 0)
        if sys.platform == "linux":
            subprocess.run(["bash", "install.sh", "verify"], cwd=folder, check=True)
            (folder / "ros21.py").write_text("bad")
            self.assertNotEqual(subprocess.run(["bash", "install.sh", "verify"],
                                               cwd=folder, capture_output=True).returncode, 0)

    def test_corrupt_archive(self):
        (self.offline / release.ARCHIVES[0]).write_bytes(b"bad")
        with self.assertRaisesRegex(ValueError, "Checksum mismatch"):
            release.check_inputs(self.offline)

    def test_missing_worker(self):
        file = self.offline / "roles.json"
        roles = json.loads(file.read_bytes())
        del roles["opencode"]
        release.write(file, json.dumps(roles))
        with self.assertRaisesRegex(ValueError, "missing roles"):
            release.check_inputs(self.offline)

    @unittest.skipUnless(shutil.which("docker"), "Docker CLI required")
    def test_compose(self):
        sys.path.insert(0, str(release.SOURCE / "tests"))
        self.addCleanup(sys.path.pop, 0)
        from test_installer import InstallerTests
        for status in ("PREPARING", "READY"):
            with tempfile.TemporaryDirectory() as folder:
                config = InstallerTests().render(folder, portable=True, status=status)
                self.assertIn("studio-executor", config["services"])
                self.assertEqual("profiles" in config["services"]["worker1"], status == "PREPARING")
                subprocess.run(["docker", "compose", "-f", Path(folder) / "compose.json",
                                "--profile", "*", "config", "--quiet"], check=True)
