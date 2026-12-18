"""Build local infrastructure images and assemble the verified customer update media."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import zipfile

from roles import MIGRATIONS
from build_native import OPENCODE_SHA, QUARTO_SHA, REVISION, ROOT, SHORT_REVISION, STAGE, build, checked_archive

HERE = Path(__file__).resolve().parent
TAG = f"1.4.0-{SHORT_REVISION}"
APP = {
    "api": f"chatchat-api:{STAGE}", "mcp": f"chatchat-mcp-server:{STAGE}",
    "news": f"chatchat-runtime-news:{STAGE}", "native": f"runtime-os-native:{STAGE}",
    "opencode": f"runtime-os-opencode:{STAGE}", "frontend": f"frontend-resource-hub:{STAGE}",
    "gateway": f"runtime-os-gateway:{STAGE}", "python": f"runtime-os-python:{STAGE}",
    "llm-gateway": f"runtime-os-llm-gateway:{STAGE}",
}
INFRA = {
    "postgres": "postgres:18", "redis": "redis:7.4-alpine", "silo": "pgsty/silo:latest",
    "temporal": "temporalio/auto-setup:1.29.7", "temporal-server": "temporalio/server:1.29.7",
    "opensearch": f"runtime-os-search:{STAGE}",
    "daemon": f"runtime-os-daemon:{STAGE}",
}


def run(*cmd, get=False):
    return subprocess.run([str(part) for part in cmd], cwd=ROOT, check=True, text=True,
                          stdout=subprocess.PIPE if get else None).stdout


def file_hash(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def java_images(assets, modules):
    for module in modules:
        with tempfile.TemporaryDirectory(dir=assets) as tmp:
            context = Path(tmp)
            recipe = ROOT / module / "Dockerfile"
            full = recipe.read_text(encoding="utf-8")
            marker = "FROM "+chr(36)+"{JAVA_RUNTIME_IMAGE} AS runtime"
            runtime = full[full.index(marker):]
            # Application artifacts are the clean Maven reactor outputs from the same local tree.
            jar = ROOT / module / "target" / f"{module}-1.0.0-SNAPSHOT.jar"
            with zipfile.ZipFile(jar) as archive:
                names = archive.namelist()
                if "BOOT-INF/classes/" not in names or not any(n.startswith("BOOT-INF/lib/") for n in names):
                    raise ValueError(f"Expected Spring Boot reactor artifact for {module}")
                web = {"chatchat-api": "index.html", "chatchat-mcp-server": "admin/index.html"}
                if module in web and "BOOT-INF/classes/static/" + web[module] not in names:
                    raise ValueError(f"Frontend assets missing from {module}")
            prefix = "# syntax=docker/dockerfile:1\nARG JAVA_RUNTIME_IMAGE=eclipse-temurin:17-jre-jammy\n"
            if module == "chatchat-mcp-server":
                prefix += "FROM docker:27.5.1-cli AS docker-cli\n"
            if module == "chatchat-api":
                directory = context / "deploy/docker/application"
                directory.mkdir(parents=True)
                filename = "sql-toolchain-requirements.txt"
                shutil.copyfile(ROOT / "deploy/docker/application" / filename, directory / filename)
            old = f"COPY --from=build --chown=app:app /source/{module}/target/{jar.name}"
            if old not in runtime:
                raise ValueError(f"Production runtime Dockerfile changed for {module}")
            runtime = runtime.replace(old, "COPY --chown=app:app app.jar")
            shutil.copyfile(jar, context / "app.jar")
            dockerfile = context / "Dockerfile"
            dockerfile.write_text(prefix + runtime + f'\nLABEL org.opencontainers.image.revision="{REVISION}"\n',
                                  encoding="utf-8", newline="\n")
            build(module, context, dockerfile, options=("-t", f"{module}:{STAGE}"))


def infrastructure(assets):
    standalone = ROOT / "deploy/standalone"
    with tempfile.TemporaryDirectory(dir=assets) as tmp:
        stage = Path(tmp)
        gateway = stage / "gateway"
        context = gateway / "assets"
        context.mkdir(parents=True)
        source = (standalone / "prepare-build.py").read_text(encoding="utf-8")
        config = source.split("gateway.write_text('''", 1)[1].split("'''", 1)[0]
        (context / "public-gateway.conf").write_text(config, encoding="utf-8", newline="\n")
        shutil.copytree(ROOT / "chatchat-api/src/main/resources/coding-monitor", context / "coding-monitor")
        build("gateway", gateway, standalone / "Dockerfile.gateway", network=False,
              options=("--build-arg", "NGINX_IMAGE=nginx:1.27.5-alpine"))
        search = stage / "search"
        search.mkdir()
        lines = ["FROM opensearchproject/opensearch:2.19.1"]
        for plugin in ("analysis-icu", "analysis-ik", "analysis-pinyin"):
            filename = plugin + ".zip"
            source = assets / filename
            with zipfile.ZipFile(source) as archive:
                descriptor = archive.read("plugin-descriptor.properties").decode()
            if "opensearch.version=2.19.1" not in descriptor.splitlines():
                raise ValueError(f"Wrong OpenSearch version in {filename}")
            shutil.copy2(source, search / filename)
            lines.append(f"COPY --chown=1000:1000 {filename} /tmp/{filename}")
        urls = " ".join(f"file:///tmp/{plugin}.zip" for plugin in ("analysis-icu", "analysis-ik", "analysis-pinyin"))
        lines.extend((f"RUN bin/opensearch-plugin install --batch {urls} && rm /tmp/analysis-*.zip"
                      " && cp -a config/opensearch-analysis-ik config/analysis-ik",
                      "RUN bin/opensearch-plugin list | grep -qx opensearch-analysis-ik && "
                      "bin/opensearch-plugin list | grep -qx opensearch-analysis-pinyin && "
                      "bin/opensearch-plugin list | grep -qx analysis-icu"))
        recipe = search / "Dockerfile"
        recipe.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
        build("search", search, recipe, network=False)


def archive_image_identities(path, tags):
    # Classic Docker reports the config ID. The containerd store can report the exported OCI manifest ID.
    configs = {}
    manifests = {}
    archive_tags = {name: tag for tag in tags for name in (tag, f"docker.io/{tag}")}
    with tarfile.open(path) as archive:
        for image in json.load(archive.extractfile("manifest.json")):
            config = archive.extractfile(image["Config"]).read()
            identity = "sha256:" + hashlib.sha256(config).hexdigest()
            configs.update({tag: identity for tag in image["RepoTags"]})
        if "index.json" in archive.getnames():
            index = json.load(archive.extractfile("index.json"))
            for descriptor in index["manifests"]:
                name = descriptor.get("annotations", {}).get("io.containerd.image.name")
                if name not in archive_tags:
                    continue
                tag = archive_tags[name]
                digest = descriptor["digest"]
                data = archive.extractfile("blobs/" + digest.replace(":", "/", 1)).read()
                if "sha256:" + hashlib.sha256(data).hexdigest() != digest:
                    raise ValueError(f"Corrupt OCI manifest for {tag}")
                config = json.loads(data).get("config", {})
                if config.get("digest") != configs[tag] or tag in manifests:
                    raise ValueError(f"Unexpected OCI manifest for {tag}")
                manifests[tag] = digest
            if set(manifests) != set(tags):
                raise ValueError("Saved OCI index does not identify every release tag")
    return {tag: [configs[tag]] + ([manifests[tag]] if tag in manifests else []) for tag in tags}


def save(stage, name, releases):
    destination = stage / name
    tags = [item["reference"] for item in releases.values()]
    print(f"Saving {len(tags)} local images to {name}", flush=True)
    run("docker", "image", "save", "--platform", "linux/amd64", "-o", destination, *tags)
    archived = archive_image_identities(destination, tags)
    for item in releases.values():
        item["identities"] = list(dict.fromkeys([*item["identities"], *archived[item["reference"]]]))


def assemble(output, assets, evidence):
    if output.exists():
        raise ValueError(f"Output already exists: {output}")
    checked_archive(assets / "opencode-linux-x64.tar.gz", OPENCODE_SHA)
    checked_archive(assets / "quarto-1.11.9-linux-amd64.tar.gz", QUARTO_SHA)
    refs = {}
    for role, source in {**APP, **INFRA}.items():
        metadata = json.loads(run("docker", "image", "inspect", source, get=True))[0]
        if (metadata["Os"], metadata["Architecture"]) != ("linux", "amd64"):
            raise ValueError(f"{role} is not a Linux amd64 image")
        tag = f"runtime-os-ros21/{role}:{TAG}"
        run("docker", "image", "tag", source, tag)
        refs[role] = {"reference": tag, "buildReference": source, "identities": [metadata["Id"]],
                      "bytes": metadata["Size"], "repoDigests": metadata.get("RepoDigests") or []}
    # Build manifests are written in a staging directory. Only complete media acquire an output name.
    stage = output.with_name("." + output.name + ".staging")
    stage.mkdir(parents=False, exist_ok=True)
    archives = {"runtime-os-app-images.tar": APP, "runtime-os-infra-images.tar": INFRA}
    for archive, roles in archives.items():
        save(stage, archive, {role: refs[role] for role in roles})
    for name in ("roles.py", "update.py", "update.sh", "repair-opencode.py", "opencode_policy.py", "README.md"):
        shutil.copyfile(HERE / name, stage / name)
    (stage / "bin").mkdir(exist_ok=True)
    container = run("docker", "create", "--pull", "never", INFRA["daemon"], get=True).strip()
    try:
        run("docker", "cp", container + ":/usr/local/libexec/docker/cli-plugins/docker-compose",
            stage / "bin/docker-compose")
    finally:
        run("docker", "rm", "-v", container)
    (stage / "sql").mkdir(exist_ok=True)
    for migrations in MIGRATIONS.values():
        for name in migrations:
            shutil.copyfile(ROOT / "database/migration/postgresql" / name, stage / "sql" / name)
    shutil.copytree(ROOT / "chatchat-api/src/main/resources/coding-monitor", stage / "coding-monitor",
                    dirs_exist_ok=True)
    shutil.copytree(ROOT / "deploy/docker/production/licenses", stage / "licenses", dirs_exist_ok=True)
    if evidence:
        directory = stage / "verification"
        directory.mkdir(exist_ok=True)
        for path in evidence:
            shutil.copyfile(path, directory / path.name)
    files = {path.relative_to(stage).as_posix(): file_hash(path)
             for path in sorted(stage.rglob("*")) if path.is_file()
             and path.name not in {"SHA256SUMS", "manifest.json"}}
    recipes = [ROOT / "frontend-resource-hub/Dockerfile.production", ROOT / "scripts/build-production-images.py",
               *HERE.glob("*.py"), HERE / "update.sh"]
    manifest = {"revision": REVISION, "buildKind": "local-source", "platform": "linux/amd64",
                "recipeSha256": {path.relative_to(ROOT).as_posix(): file_hash(path) for path in recipes},
                "opencodeVersion": "2.6.3",
                "upstreamFiles": {path.name: file_hash(path) for path in sorted(assets.iterdir())
                                  if path.is_file() and path.suffix in {".zip", ".gz"}},
                "images": refs, "archives": list(archives), "files": files}
    (stage / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8", newline="\n")
    files["manifest.json"] = file_hash(stage / "manifest.json")
    (stage / "SHA256SUMS").write_text("".join(f"{digest}  {path}\n" for path, digest in files.items()),
                                      encoding="utf-8", newline="\n")
    stage.rename(output)
    print(f"Verified image archives and checksums: {output}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=("java", "infrastructure", "assemble"))
    parser.add_argument("--assets", required=True, type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--evidence", action="append", type=Path, default=[])
    parser.add_argument("--java-module", action="append",
                        choices=("chatchat-api", "chatchat-mcp-server", "chatchat-runtime-news"))
    args = parser.parse_args()
    if args.stage == "java":
        java_images(args.assets.resolve(), args.java_module or ("chatchat-api", "chatchat-mcp-server", "chatchat-runtime-news"))
    elif args.stage == "infrastructure":
        infrastructure(args.assets.resolve())
    else:
        if args.output is None:
            parser.error("assemble requires --output")
        assemble(args.output.resolve(), args.assets.resolve(), args.evidence)


if __name__ == "__main__":
    main()
