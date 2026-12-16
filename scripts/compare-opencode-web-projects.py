"""Check two web projects with the same Chromium build, steps and isolated viewports."""
import argparse
import base64
import hashlib
from html import escape
import json
from pathlib import Path
import subprocess
import re


def bundle(folder, names):
    if not isinstance(names, list) or not 1 <= len(names) <= 17:
        raise ValueError("Specify the entry HTML and up to 16 local assets")
    root = folder.resolve(strict=True)
    files = {}
    remaining = 2 * 1024 * 1024
    for name in names:
        if not isinstance(name, str) or not re.fullmatch(r"(?:[\w-]+/)*[\w-][\w.-]*\.(html|css|m?js|json|svg)", name):
            raise ValueError("Invalid local web resource")
        source = root / name
        if source.resolve(strict=True) != source or not source.is_file() or source.stat().st_nlink != 1:
            raise ValueError("Expected an unlinked project file")
        with source.open("rb") as stream:
            data = stream.read(remaining + 1)
        remaining -= len(data)
        if remaining < 0:
            raise ValueError("Project exceeds browser preview budget")
        files["output/" + name] = data.decode("utf8")
    return files


def write_gallery(output, folders, receipts):
    """Show the actual final frames without loading either project's code."""
    parts = ['''<!doctype html><html lang="zh-CN"><meta charset="utf-8">
    <meta name="viewport" content="width=device-width,initial-scale=1">
    <title>应用对照验收</title><style>
    body{margin:3vw;background:#f5f7fa;color:#172b48;font:15px/1.6 system-ui}
    main{max-width:1600px;margin:auto}h1{font-size:26px}h2{font-size:19px;margin:2em 0 .6em}
    section{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:18px}
    article{padding:16px;border:1px solid #d9e1ee;border-radius:14px;background:white;overflow-wrap:anywhere}
    img{display:block;max-width:100%;margin:14px auto 0}strong{color:#08745f}em{color:#ad2637}
    @media(max-width:760px){section{grid-template-columns:100%}}
    </style><main><h1>应用对照验收</h1>每次测试使用独立的离线浏览器。截图显示最后一步所在位置，点击可查看原图。''']
    for view, title in [('desktop','桌面'), ('tablet','平板'), ('phone','手机')]:
        parts.append(f'<h2>{title}</h2><section>')
        for i, folder in enumerate(folders, 1):
            receipt = receipts[i, view]
            status = '<strong>通过</strong>' if receipt['passed'] else '<em>未通过</em>'
            parts.append(f'<article><b>{escape(folder.name)}</b> · {status} · 已执行 {len(receipt.get("results", []))} 步')
            for error in receipt.get('errors', []) or [receipt.get('error', '')]:
                if error:
                    parts.append(f'<p>{escape(str(error))}</p>')
            if 'screenshotSha256' in receipt:
                src = f'{i}/{view}.png'
                parts.append(f'<a href="{src}"><img src="{src}" alt="{title}截图"></a>')
            parts.append('</article>')
        parts.append('</section>')
    (output / 'index.html').write_text(''.join(parts) + '</main></html>', encoding='utf8')


def check(folder, image, keyboard=False, scenario=None, screenshots=None, receipts=None):
    steps = [{"action": action, "selector": selector, "value": value} for action, selector, value in [
        ("click", "#add", ""), ("text", "#total", "合计 36 元"), ("chart", "#chart", ""),
        ("click", "#add", ""), ("text", "#total", "合计 72 元"), ("click", "#clear", ""),
        ("text", "#total", "合计 0 元")]]
    if keyboard:
        steps.extend(dict(action=a, selector=s, value=v) for a, s, v in [
            ("press", "#add", "Enter"), ("exact", "#total", steps[1]["value"]),
            ("press", "#add", "Space"), ("exact", "#total", steps[4]["value"]),
            ("press", "#clear", "Enter"), ("exact", "#total", steps[6]["value"])])
    names = ["index.html", "app.css", "app.js"]
    if scenario is not None:
        names, steps = scenario["files"], scenario["steps"]
        if not isinstance(steps, list) or not 1 <= len(steps) <= 40:
            raise ValueError("Specify 1–40 browser steps")
        if not isinstance(steps, list) or not 1 <= len(steps) <= 40:
            raise ValueError("Provide 1-40 browser steps")
    files = bundle(folder, names)
    if not names[0].endswith(".html"):
        raise ValueError("First file must be the entry page")
    for viewport in ("desktop", "tablet", "phone"):
        payload = dict(path="output/" + names[0], files=files, steps=steps, viewport=viewport)
        command = ["docker", "run", "--pull=never", "--rm", "-i", "--init", "--network", "none",
                   "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                   "--user", "10001:10001", "--cpus", "0.5", "--memory", "512m", "--pids-limit", "64",
                   "--tmpfs", "/tmp:rw,nosuid,nodev,size=32m,mode=1777", "--entrypoint", "/usr/bin/timeout",
                   image, "--kill-after=2s", "30s", "/usr/local/bin/node",
                   "/opt/runtime-os/coding-node/service/src/browser-preview.mjs"]
        receipt = json.loads(subprocess.check_output(command, input=json.dumps(payload).encode(), timeout=45))
        data = receipt.pop("data", None)
        if screenshots and data:
            png = base64.b64decode(data, validate=True)
            if not png.startswith(b"\x89PNG\r\n\x1a\n"):
                raise ValueError("Invalid preview PNG")
            with (screenshots / (viewport + ".png")).open("xb") as artifact:
                artifact.write(png)
            receipt["screenshotSha256"] = hashlib.sha256(png).hexdigest()
        receipt.update(project=folder.name, files={k: hashlib.sha256(v.encode()).hexdigest() for k,v in files.items()})
        receipt["passed"] = receipt["status"] == "PASSED" and len(receipt.get("results", [])) == len(steps)
        if receipts is not None:
            receipts[viewport] = receipt
        print(json.dumps(receipt, ensure_ascii=True), flush=True)
        yield receipt["passed"]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folders", type=Path, nargs=2)
    parser.add_argument("--image", required=True, help="Trusted local OpenCode Worker image")
    parser.add_argument("--screenshots", type=Path, help="New directory for final viewport PNGs by input order")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--keyboard", action="store_true", help="Also test keyboard activation and exact amounts")
    mode.add_argument("--scenario", type=Path, help="JSON files (entry first) and browser steps shared by both projects")
    args = parser.parse_args()
    scenario = json.loads(args.scenario.read_bytes()) if args.scenario else None
    if args.folders[0].samefile(args.folders[1]):
        parser.error("Choose two separate project directories")
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=False)
    checks = []
    gallery = {}
    for index, folder in enumerate(args.folders, 1):
        destination = None
        if args.screenshots:
            destination = args.screenshots / str(index)
            destination.mkdir()
        records = {}
        checks.extend(check(folder, args.image, args.keyboard, scenario, destination, records))
        gallery.update({(index, key): item for key, item in records.items()})
    if args.screenshots:
        write_gallery(args.screenshots, args.folders, gallery)
    raise SystemExit(0 if all(checks) else 1)
