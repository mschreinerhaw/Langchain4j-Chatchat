"""Derive a bounded offline companion from one authorized Markdown output."""
import base64
import hashlib
import html
import json
import os
import posixpath
import secrets
import stat
from urllib.parse import unquote

from markdown_it import MarkdownIt

LIMIT = 2 * 1024 * 1024
DIRECTORY = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
EXCLUDED = {"input", "logs", "work", "secrets", "credentials", "evidence", "__pycache__", "node_modules"}


def read_at(root, path, limit):
    parts = path.split("/")
    parent = os.dup(root)
    try:
        for name in parts[:-1]:
            child = os.open(name, DIRECTORY, dir_fd=parent)
            os.close(parent)
            parent = child
        fd = os.open(parts[-1], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
        with os.fdopen(fd, "rb") as stream:
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or not 0 < info.st_size <= limit:
                raise ValueError("Invalid companion input")
            data = stream.read(limit + 1)
            if len(data) != info.st_size:
                raise ValueError("Input changed")
            return data
    finally:
        os.close(parent)


def render(root):
    reports, charts = [], set()
    count = 0
    for folder, dirs, files, _ in os.fwalk(".", dir_fd=root, follow_symlinks=False):
        count += len(dirs) + len(files)
        if count > 512 or folder.count("/") > 5:
            return None
        dirs[:] = [d for d in dirs if not d.startswith(".") and d.lower() not in EXCLUDED]
        for name in files:
            if name.startswith("."):
                continue
            path = posixpath.normpath(posixpath.join(folder, name))
            if name.lower().endswith((".html", ".htm")):
                return None
            if name.lower().endswith(".md"):
                reports.append(path)
            if name.lower().endswith(".png"):
                charts.add(path)
    if len(reports) != 1 or len(charts) > 16:
        return None
    report = reports[0]
    source = read_at(root, report, 256 * 1024)
    text = source.decode("utf-8-sig").strip()
    if not text:
        return None
    parser = MarkdownIt("commonmark", {"html": False}).enable("table")
    tokens = parser.parse(text)
    seen = set()
    remaining = LIMIT - len(source)

    def embed(path):
        nonlocal remaining
        image = read_at(root, path, remaining)
        if not image.startswith(b"\x89PNG\r\n\x1a\n") or image[-8:-4] != b"IEND":
            raise ValueError("Invalid PNG")
        url = "data:image/png;base64," + base64.b64encode(image).decode("ascii")
        remaining -= len(url)
        if remaining < 0:
            raise ValueError("Companion too large")
        seen.add(path)
        return url

    for token in tokens:
        for child in token.children or ():
            if child.type == "image":
                src = unquote(child.attrGet("src") or "")
                path = posixpath.normpath(posixpath.join(posixpath.dirname(report), src))
                # Nested reports may refer to a chart relative to output/.
                # Prefer the document directory. Never guess by basename.
                if path not in charts and src.startswith("chart/") and src in charts:
                    path = src
                if path not in charts:
                    return None
                child.attrSet("src", embed(path))
            elif child.type == "link_open":
                # No active links in the offline derivative. Keep the source intact.
                child.attrs = {}
    body = parser.renderer.render(tokens, parser.options, {})
    for path in sorted(charts - seen):
        body += '<figure><img alt="' + html.escape(posixpath.basename(path), quote=True) + '" src="' + embed(path) + '"></figure>'
    page = ("""<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none';img-src data:;style-src 'unsafe-inline';base-uri 'none'">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>""" + html.escape(posixpath.basename(report)) + """</title>
<style>body{max-width:960px;margin:auto;padding:3vw;color:#172c48;background:#fff;font:16px/1.7 system-ui;overflow-wrap:anywhere}
h1,h2{line-height:1.35}img{max-width:100%;height:auto}figure{margin:1rem 0}
table,pre{display:block;overflow:auto}table{border-collapse:collapse}th,td{border:1px solid #ccd6df;padding:.4em .8em}
th,pre{background:#eef4fa}pre{padding:1em}</style></head><body><main>""" + body + "</main></body></html>").encode()
    if len(page) > LIMIT:
        return None
    digest = hashlib.sha256(source).hexdigest()
    temp = ".render-" + secrets.token_hex(16)
    fd = os.open(temp, os.O_CREAT | os.O_WRONLY | os.O_EXCL, 0o600, dir_fd=root)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(page)
            stream.flush()
            os.fsync(stream.fileno())
        if read_at(root, report, 256 * 1024) != source:
            return None
        os.link(temp, "report-" + digest[:16] + ".html", src_dir_fd=root, dst_dir_fd=root, follow_symlinks=False)
    finally:
        os.unlink(temp, dir_fd=root)
    return {"source": digest, "sha256": hashlib.sha256(page).hexdigest()}


if __name__ == "__main__":
    directory = os.open("output", DIRECTORY)
    try:
        print(json.dumps(render(directory)))
    finally:
        os.close(directory)
