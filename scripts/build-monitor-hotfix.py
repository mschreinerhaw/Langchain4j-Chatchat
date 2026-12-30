"""Build from the repo root. Optional split directory contains the four original public assets."""
import argparse
import difflib
import hashlib
import json
from pathlib import Path
import subprocess
import zipfile

SRC = Path('chatchat-api/src/main/resources/coding-monitor')
SPLIT = 'platform-tasks-20261209-r1/'
BASE = 'f16c66e1c'
FILES = ('style.css', 'workbench.js', 'app.js', 'index.html')


def digest(body):
    return hashlib.sha256(body).hexdigest()


def git(*args):
    return subprocess.check_output(['git', *args])


def merge(base, current, target):
    if base == current:
        return target
    a, b, c = [data.splitlines(True) for data in (base, current, target)]
    positions = {i+k: j+k for i, j, n in difflib.SequenceMatcher(None, a, b, autojunk=False).get_matching_blocks()
                 for k in range(n)}
    for kind, i, end, j, stop in reversed(difflib.SequenceMatcher(None, a, c, autojunk=False).get_opcodes()):
        if kind == 'equal':
            continue
        at = positions.get(i, positions.get(i-1, -2)+1)
        if at < 0 or b[at:at+end-i] != a[i:end]:
            raise ValueError('Overlapping changes in split baseline')
        b[at:at+end-i] = c[j:stop]
    return b''.join(b)


def main():
    cli = argparse.ArgumentParser()
    cli.add_argument('--split-dir', type=Path)
    cli.add_argument('--out', type=Path, required=True)
    args = cli.parse_args()
    version = git('rev-parse', '--short=10', 'HEAD').decode().strip()
    name = 'ros21-monitor-' + version
    args.out.mkdir(parents=True, exist_ok=True)
    archive = args.out / (name + '.zip')
    data = {n: git('show', 'HEAD:scripts/monitor-hotfix/'+n) for n in ('update.py', 'README.md')}
    layouts = {}
    old, new = [{n: git('show', ref+':'+SRC.as_posix()+'/'+n) for n in FILES} for ref in (BASE, 'HEAD')]
    for layout in (['standard', 'split'] if args.split_dir else ['standard']):
        split = layout == 'split'
        before = old
        if split:
            before = {n: (args.split_dir / ('platform-style.css' if n == 'style.css' else n))
                      .read_bytes().replace(b'\r\n', b'\n') for n in FILES}
        after = {n: merge(old[n], before[n], new[n]) for n in FILES if n != 'index.html'}
        prefix = SPLIT if split else ''
        html = new['index.html']
        for n in ('app.js', 'style.css'):
            html = html.replace(('/monitor/'+n).encode(), ('/monitor/'+prefix+n).encode())
        if split:
            normalized = before['index.html'].replace(('/monitor/'+prefix).encode(), b'/monitor/')
            if normalized != old['index.html']:
                raise ValueError('Unexpected split entry')
        # Some installations serve workbench.js from Java. Bundle it into the versioned app.
        script = b'<script src="/monitor/workbench.js?v=workbench-12" defer></script>'
        if html.count(script) != 1:
            raise ValueError('Check workbench script version')
        after['index.html'] = html.replace(script, b'')
        after['app.js'] = after['workbench.js'] + b'\n;\n' + after['app.js']
        rows = []
        for n in ('style.css', 'app.js', 'index.html'):
            path = 'plan-report-structured/platform-style.css' if split and n == 'style.css' else prefix+n
            key = layout+'/'+n
            data[key] = after[n]
            rows.append(dict(path=path, key=key, url='' if n == 'index.html' else prefix+n,
                             base=digest(before[n]), target=digest(after[n])))
        layouts[layout] = dict(files=rows, workbench=digest(before['workbench.js']))
    data['manifest.json'] = json.dumps(dict(version=version, layouts=layouts), indent=2).encode()
    data['SHA256SUMS'] = ''.join(digest(v)+'  '+k+'\n' for k, v in data.items()).encode()
    with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as z:
        for k, v in data.items():
            z.writestr(name+'/'+k, v)
    archive.with_suffix('.zip.sha256').write_bytes((digest(archive.read_bytes())+'  '+archive.name+'\n').encode())
    print(archive)


if __name__ == '__main__':
    main()
