"""Offline ROS21 monitor update. Linux, Python 3.6+, standard library."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import tempfile
import urllib.request

PACKAGE = Path(__file__).resolve().parent


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(body):
    return hashlib.sha256(body.replace(b'\r\n', b'\n')).hexdigest()


def replace(path, content):
    stat = path.stat()
    with tempfile.NamedTemporaryFile(dir=str(path.parent), delete=False) as tmp:
        try:
            tmp.write(content)
            tmp.flush()
            os.fchown(tmp.fileno(), stat.st_uid, stat.st_gid)
            os.fchmod(tmp.fileno(), stat.st_mode & 0o777)
            os.fsync(tmp.fileno())
            tmp.close()
            os.replace(tmp.name, str(path))
        finally:
            if os.path.exists(tmp.name):
                os.unlink(tmp.name)


def verify_url(url, files, status, workbench):
    if not url:
        print('HTTP verification skipped. Confirm the active /monitor/ route before use.')
        return
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    checks = [(row['url'], row[status]) for row in files]
    if status == 'base':
        checks.append(('workbench.js', workbench))
    for suffix, expected in checks:
        req = urllib.request.Request(url.rstrip('/')+'/'+suffix, headers={'Cache-Control': 'no-cache'})
        with opener.open(req, timeout=6) as response:
            require(digest(response.read(4000000)) == expected, 'Unexpected HTTP content: '+(suffix or 'index'))
    print('HTTP verified:', status)


def install(args, root):
    for line in (PACKAGE/'SHA256SUMS').read_text().splitlines():
        checksum, key = line.split('  ')
        require(hashlib.sha256((PACKAGE/key).read_bytes()).hexdigest() == checksum, 'Bad package: '+key)
    meta = json.loads((PACKAGE/'manifest.json').read_text())
    public = root/'bootstrap/coding-monitor'
    split = (public/'platform-tasks-20261209-r1/index.html').exists()
    layout = 'split' if split else 'standard'
    spec = meta['layouts'][layout]
    files = spec['files']
    backup = root/('.monitor-'+meta['version']+'-'+layout+'.backup')
    print(meta['version'], layout, public)
    require(backup.resolve() == backup, 'Invalid backup path')
    paths = [public/r['path'] for r in files]
    for path in paths:
        require(path.is_file() and path.resolve() == path, 'Missing or linked file: '+str(path))
    wb = public/('plan-report-structured/workbench.js' if split else 'workbench.js')
    if wb.exists():
        require(digest(wb.read_bytes()) == spec['workbench'], 'Unknown workbench version')
    current = [p.read_bytes() for p in paths]
    states = [s for s in ('base', 'target') if all(digest(v) == r[s] for v, r in zip(current, files))]
    require(len(states) == 1, 'Unknown or mixed monitor version. No files changed.')
    state = states[0]
    print('Current:', state)
    verify_url(args.url, files, state, spec['workbench'])
    goal = 'base' if args.action == 'rollback' else 'target'
    if args.action == 'check' or state == goal:
        return
    if goal == 'target' and not backup.exists():
        stage = Path(tempfile.mkdtemp(dir=str(root)))
        try:
            for path, body in zip(paths, current):
                (stage/path.name).write_bytes(body)
            stage.rename(backup)
        finally:
            if stage.exists():
                shutil.rmtree(str(stage))
    print('Backup:', backup)
    saved = [(backup/p.name).read_bytes() for p in paths]
    require(all(digest(v) == r['base'] for v, r in zip(saved, files)), 'Invalid backup')
    if goal == 'target':
        require(saved == current, 'Existing backup differs')
    desired = saved if goal == 'base' else [(PACKAGE/r['key']).read_bytes() for r in files]
    changed = []
    try:
        for path, original, body in zip(paths, current, desired):
            require(path.read_bytes() == original, 'Changed during update: '+str(path))
            replace(path, body)
            changed.append((path, original))
        require([p.read_bytes() for p in paths] == desired, 'Readback failed')
        verify_url(args.url, files, goal, spec['workbench'])
    except BaseException:
        for path, original in reversed(changed):
            replace(path, original)
        print('Restored previous files')
        raise
    print('Verified:', goal)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('action', choices=['check', 'apply', 'rollback'])
    parser.add_argument('--root', required=True, type=Path)
    parser.add_argument('--url', help='Internal static monitor URL, e.g. http://127.0.0.1:18100/monitor/')
    options = parser.parse_args()
    try:
        directory = options.root.resolve()
        lock = os.open(str(directory), os.O_RDONLY | os.O_DIRECTORY)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        install(options, directory)
    except Exception as exc:
        raise SystemExit('Stopped: '+str(exc))
