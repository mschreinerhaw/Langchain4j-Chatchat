"""Inspect installed Python APIs without importing the inspected package."""
import argparse
import ast
from functools import cache
from importlib import metadata
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import tokenize
import tomllib
from xml.etree import ElementTree

DOTTED = re.compile(r"[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*")
TOOLS = {
    "node": ("node", "--version"),
    "java": ("java", "-version"),
    "javac": ("javac", "-version"),
    "maven": ("mvn", "--version"),
    "git": ("git", "--version"),
    "ripgrep": ("rg", "--version"),
    "quarto": ("quarto", "--version"),
    "pandoc": ("pandoc", "--version"),
    "typst": ("typst", "--version"),
    "ruff": ("ruff", "--version"),
    "pyright": ("pyright", "--version"),
}
PROJECT_FILES = ("pyproject.toml", "requirements.txt", "uv.lock", "poetry.lock", "package.json",
                 "package-lock.json", "pom.xml", "mvnw", "build.gradle", "build.gradle.kts",
                 "settings.gradle", "gradlew", "_quarto.yml", "pytest.ini", "tox.ini")


def installed(name):
    try:
        return metadata.distribution(name)
    except metadata.PackageNotFoundError:
        return None


def tool_status(command):
    executable = shutil.which(command[0])
    if not executable and command[0] in {"pandoc", "typst"}:
        executable = shutil.which("quarto")
        if executable:
            command = ("quarto", *command)
    if not executable:
        return {"status": "unavailable"}
    try:
        call = subprocess.run([executable, *command[1:]], capture_output=True, text=True,
                              errors="replace", timeout=5)
    except (OSError, subprocess.TimeoutExpired) as error:
        return {"status": type(error).__name__}
    lines = (call.stdout or call.stderr).splitlines()
    return {"status": "ok" if call.returncode == 0 else "failed", "exitCode": call.returncode,
            "command": list(command),
            "versionOutput": lines[0][:240] if lines else None}


def project_dependencies():
    declared = {}
    manifest = Path("pyproject.toml")
    if manifest.is_file():
        with manifest.open("rb") as data:
            document = tomllib.load(data)
        project = document.get("project", {})
        declared["pyproject.toml"] = {"requiresPython": project.get("requires-python"),
                                     "dependencies": [constraint(value) for value in project.get("dependencies", [])],
                                     "buildRequires": [constraint(value) for value in
                                                       document.get("build-system", {}).get("requires", [])]}
    manifest = Path("package.json")
    if manifest.is_file():
        document = json.loads(manifest.read_text(encoding="utf-8"))
        declared["package.json"] = {key: {name: constraint(value) for name, value in document[key].items()}
                                    for key in ("engines", "dependencies", "devDependencies")
                                    if isinstance(document.get(key), dict)}
    manifest = Path("pom.xml")
    if manifest.is_file():
        project = ElementTree.parse(manifest).getroot()
        declared["pom.xml"] = [{"groupId": node.findtext("{*}groupId"),
                                 "artifactId": node.findtext("{*}artifactId"),
                                 "version": node.findtext("{*}version"),
                                 "scope": node.findtext("{*}scope")}
                                for node in project.findall("{*}dependencies/{*}dependency")]
    return declared


def constraint(value):
    if not isinstance(value, str) or not re.search(r"://|\s@\s|^(?:file:|link:|git\+)", value):
        return value
    name, separator, _ = value.partition(" @ ")
    if separator:
        return name + " [direct reference omitted]"
    return "[direct reference omitted]"


def inventory(packages, tools, include_project=False):
    versions = {}
    for name in packages:
        dist = installed(name)
        versions[name] = dist.version if dist is not None else None
    result = {"python": sys.version.split()[0], "packages": versions,
              "projectFiles": [name for name in PROJECT_FILES if Path(name).is_file()],
              "tools": {tool: tool_status(TOOLS[tool]) for tool in tools}}
    if include_project:
        result["projectDependencies"] = project_dependencies()
    return result


def read_control(path):
    try:
        return path.read_text(encoding="ascii").strip()
    except (OSError, UnicodeError):
        return None


def limit(value, unlimited=("max",)):
    if value in unlimited:
        return {"status": "unlimited", "value": None}
    if value and value.isdecimal():
        return {"status": "limited", "value": int(value)}
    return {"status": "unknown", "value": None}


def counters(value):
    result = {}
    for line in (value or "").splitlines():
        pair = line.split()
        if len(pair) == 2 and pair[1].isdecimal():
            result[pair[0]] = int(pair[1])
    return result


def numeric_control(path):
    value = read_control(path)
    return int(value) if value and value.isdecimal() else None


def sandbox_resources(root=Path("/sys/fs/cgroup")):
    unified = (root / "cgroup.controllers").is_file()
    memory = root if unified else root / "memory"
    pid = root if unified else root / "pids"
    memory_limit = limit(read_control(memory / ("memory.max" if unified else "memory.limit_in_bytes")))
    if not unified and memory_limit["value"] is not None and memory_limit["value"] >= 2**60:
        memory_limit = limit("max")
    observed = counters(read_control(memory / ("memory.events" if unified else "memory.oom_control")))
    if unified:
        values = (read_control(root / "cpu.max") or "").split()
        quota, period = values if len(values) == 2 else (None, None)
    else:
        quota = read_control(root / "cpu" / "cpu.cfs_quota_us")
        period = read_control(root / "cpu" / "cpu.cfs_period_us")
    return {"memoryLimitBytes": memory_limit,
            "memoryUsageBytes": numeric_control(memory / ("memory.current" if unified else "memory.usage_in_bytes")),
            "memoryPeakBytes": numeric_control(memory / ("memory.peak" if unified else "memory.max_usage_in_bytes")),
            "pidLimit": limit(read_control(pid / "pids.max")),
            "oomEvents": observed.get("oom"), "oomKills": observed.get("oom_kill"),
            "oomScope": "cgroup_cumulative", "cpuQuotaMicroseconds": limit(quota, ("max", "-1")),
            "cpuPeriodMicroseconds": int(period) if period and period.isdecimal() else None}


def writable_directory(path):
    try:
        with tempfile.TemporaryFile(dir=path) as sample:
            sample.write(b"ok")
        return True
    except OSError:
        return False


def sandbox_inventory():
    workspace = Path.cwd()
    try:
        temporary = tempfile.gettempdir()
    except OSError:
        temporary = None
    resources = sandbox_resources()
    affinity = getattr(os, "sched_getaffinity", None)
    try:
        resources["affinityCpuCount"] = len(affinity(0)) if affinity else None
    except OSError:
        resources["affinityCpuCount"] = None
    return {"os": platform.system(), "architecture": platform.machine(), "cwd": str(workspace),
            "cwdWritable": writable_directory(workspace), "tempDirectory": temporary,
            "tempWritable": writable_directory(temporary) if temporary else None, "resources": resources,
            "networkAuthorization": "unknown_use_task_grant"}


class PackageSource:
    def __init__(self, distribution):
        self.distribution = distribution
        self.files = {path.as_posix(): path for path in distribution.files or ()
                      if not path.is_absolute() and ".." not in path.parts}

    def split_target(self, module, object_name):
        """Find the installed module prefix without importing a package."""
        components = module.split(".")
        members = object_name.split(".") if object_name else []
        for end in range(len(components), 0, -1):
            candidate = ".".join(components[:end])
            if self.definitions(candidate) is not None:
                return candidate, (*components[end:], *members)
        return module, tuple(members)

    @cache
    def definitions(self, module):
        base = module.replace(".", "/")
        for suffix in ("/__init__.pyi", "/__init__.py", ".pyi", ".py"):
            relative = base + suffix
            entry = self.files.get(relative)
            if entry is not None:
                path = self.distribution.locate_file(entry)
                with tokenize.open(path) as source:
                    tree = ast.parse(source.read(), filename=str(path))
                return tree.body, relative, suffix.startswith("/")
        return None

    def find(self, module, names, seen):
        key = (module, names)
        if key in seen or len(seen) >= 24:
            return None
        seen.add(key)
        definition = self.definitions(module)
        if definition is None:
            return None
        body, file, package = definition
        if not names:
            symbols = {node.name for node in body
                       if isinstance(node, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef))}
            symbols.update(binding.asname or binding.name for node in body if isinstance(node, ast.ImportFrom)
                           for binding in node.names if binding.name != "*")
            symbols = sorted(name for name in symbols if not name.startswith("_"))
            return {"source": file, "definitions": symbols[:60], "truncated": len(symbols) > 60}
        name, *tail = names
        for node in body:
            if isinstance(node, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)) and node.name == name:
                if not tail:
                    return self.describe(node, file)
                for member in getattr(node, "body", ()):
                    if (len(tail) == 1 and isinstance(member, (ast.FunctionDef, ast.AsyncFunctionDef))
                            and member.name == tail[0]):
                        return self.describe(member, file)
                if isinstance(node, ast.ClassDef):
                    for base in node.bases:
                        if isinstance(base, ast.Name):
                            inherited = self.find(module, (base.id, *tail), seen)
                            if inherited is not None:
                                return inherited
            if isinstance(node, ast.ImportFrom):
                for binding in node.names:
                    if binding.name != "*" and (binding.asname or binding.name) != name:
                        continue
                    origin = node.module or ""
                    if node.level:
                        scope = module.split(".") if package else module.split(".")[:-1]
                        if node.level > len(scope):
                            continue
                        origin = ".".join(scope[:len(scope) - node.level + 1] + ([origin] if origin else []))
                    resolved = self.find(origin, (name if binding.name == "*" else binding.name, *tail), seen)
                    if resolved is not None:
                        return resolved
        return None

    @staticmethod
    def describe(node, file):
        signature = None
        declaration = node
        if isinstance(node, ast.ClassDef):
            declaration = next((child for child in node.body if isinstance(child, ast.FunctionDef)
                                and child.name == "__init__"), None)
        if declaration is not None:
            signature = f"{node.name}({ast.unparse(declaration.args)})"
            if declaration.returns and not isinstance(node, ast.ClassDef):
                signature += " -> " + ast.unparse(declaration.returns)
        doc = ast.get_docstring(node) or ""
        return {"source": file, "line": node.lineno, "signature": signature,
                "documentation": doc[:1600], "documentationTruncated": len(doc) > 1600}


def api_report(distribution, module, object_name, source):
    result = {"distribution": distribution, "version": source.distribution.version if source else None,
              "module": module, "object": object_name}
    if source is None:
        result["status"] = "distribution_not_installed"
        return result
    try:
        module, names = source.split_target(module, object_name)
        result.update(module=module, object=".".join(names) or None)
        found = source.find(module, names, set())
    except (OSError, ValueError, SyntaxError) as error:
        result["status"] = "static_source_unreadable"
        result["detail"] = type(error).__name__
    else:
        result["status"] = "declared" if found is not None else "not_resolved_statically"
        if found is not None:
            result.update(found)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    environment = commands.add_parser("env", help="Check project markers and selected runtime tools")
    environment.add_argument("--package", action="append", default=[])
    environment.add_argument("--tool", action="append", choices=TOOLS, default=[])
    environment.add_argument("--project-dependencies", action="store_true",
                             help="Read declared dependencies from supported manifests in the current directory")
    environment.add_argument("--sandbox", action="store_true",
                             help="Observe workspace, temporary directory and cgroup limits")
    api = commands.add_parser("api", help="Read declarations and docstrings from the installed package")
    api.add_argument("distribution")
    api.add_argument("module")
    api.add_argument("object", nargs="?", help="Optional function, class or Class.method")
    batch = commands.add_parser("batch", help="Inspect several MODULE:OBJECT targets in one package")
    batch.add_argument("distribution")
    batch.add_argument("targets", nargs="+", metavar="MODULE:OBJECT")
    args = parser.parse_args()
    if args.action == "env":
        try:
            result = inventory(args.package, args.tool, args.project_dependencies)
            if args.sandbox:
                result["sandbox"] = sandbox_inventory()
        except (OSError, ValueError, AttributeError, TypeError, ElementTree.ParseError) as error:
            parser.error(f"Cannot read local project dependencies ({type(error).__name__})")
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return 0
    if args.action == "api":
        queries = [(args.module, args.object)]
    else:
        if not 1 <= len(args.targets) <= 8 or any(":" not in target for target in args.targets):
            parser.error("batch requires one to eight MODULE:OBJECT targets")
        queries = [tuple(target.split(":", 1)) for target in args.targets]
    for module, object_name in queries:
        if not DOTTED.fullmatch(module) or object_name is not None and not DOTTED.fullmatch(object_name):
            parser.error("Module and object must be dotted Python names")
    dist = installed(args.distribution)
    source = PackageSource(dist) if dist is not None else None
    results = [api_report(args.distribution, module, object_name, source) for module, object_name in queries]
    print(json.dumps(results[0] if args.action == "api" else results, ensure_ascii=False, indent=2))
    return 0 if any(result["status"] == "declared" for result in results) else 1


if __name__ == "__main__":
    sys.exit(main())
