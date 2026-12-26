"""Host-only, read-only ROS21 network sampling. No application credentials."""
import concurrent.futures
import ipaddress
import json
import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path

# Only read runtime metadata. In particular, do not collect environment variables.
FORMAT = ('{{.Id}} {{.State.Pid}} {{.State.Status}} {{.State.StartedAt}} '
          '{{.HostConfig.NetworkMode}} {{range .NetworkSettings.Networks}}{{.IPAddress}},{{end}}')
TCP = """
import socket,sys
try:
    with socket.create_connection((sys.argv[1], int(sys.argv[2])),timeout=2):
        print('OK')
except TimeoutError:
    print('TIMEOUT')
except ConnectionRefusedError:
    print('REFUSED')
except OSError:
    print('UNREACHABLE')
"""


def run(*args):
    return subprocess.check_output(args, timeout=4, stderr=subprocess.DEVNULL, text=True).strip()


def inspect(name):
    try:
        line = run('docker', 'inspect', '--type', 'container', '--format', FORMAT, name)
        cid, pid, status, started, mode, *ips = line.split()
        ns = os.readlink('/proc/' + pid + '/ns/net') if status == 'running' else None
        return cid, pid, status, started, mode, ns, set(ips[0].strip(',').split(',')) if ips else set()
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


def state(row, api, shared):
    if not row:
        return 'UNKNOWN'
    if row[2] != 'running':
        return 'STOPPED'
    if shared:
        if not api or not api[5]:
            return 'UNKNOWN'
        if row[4] != 'container:' + api[0] or row[5] != api[5]:
            return 'MISMATCH'
        return 'SHARED'
    return {'none': 'ISOLATED', 'host': 'HOST'}.get(row[4], 'ATTACHED')


def probe(row, host, port, target):
    try:
        try:
            ips = {str(ipaddress.IPv4Address(host))}
        except ValueError:
            try:
                output = run('docker', 'exec', row[0], 'getent', 'ahostsv4', host)
            except subprocess.CalledProcessError as exc:
                return 'DNS' if exc.returncode == 2 else 'UNKNOWN'
            ips = {str(ipaddress.IPv4Address(x.split()[0])) for x in output.splitlines() if x.strip()}
            if not ips:
                return 'DNS'
        if target is not None and not ips.issubset(target):
            return 'WRONG_IP'
        if os.readlink('/proc/' + row[1] + '/ns/net') != row[5]:
            return 'CHANGED'
        return run('nsenter', '-t', row[1], '-n', '--', '/usr/bin/python3', '-I',
                   '-c', TCP, sorted(ips)[0], str(port))
    except (OSError, ValueError, subprocess.SubprocessError):
        return 'UNKNOWN'


def sample(config):
    names = config['containers']
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        rows = dict(zip(names, pool.map(inspect, names.values())))
        result = {}
        jobs = []
        for name, row in rows.items():
            status = state(row, rows.get('api'), name in config.get('shared', []))
            item = result[name] = dict(name=name, container=names[name], state=status, checks=[])
            if status not in ('SHARED', 'HOST', 'ATTACHED'):
                continue
            for label, host, port, *peer in config.get('checks', {}).get(name, []):
                target = rows.get(peer[0]) if peer else None
                if peer and (not target or not target[5]):
                    item['checks'].append(dict(label=label, port=port, status='TARGET_DOWN'))
                    continue
                jobs.append((item, label, port, pool.submit(probe, row, host, port,
                                                            target[6] if target else None)))
        for item, label, port, job in jobs:
            item['checks'].append(dict(label=label, port=port, status=job.result()))
        # A restart may keep the container ID but invalidate all observations.
        for key, current in zip(names, pool.map(inspect, names.values())):
            if current != rows[key]:
                result[key].update(state='UNKNOWN', checks=[])
                for source, links in config.get('checks', {}).items():
                    for label, _, port, *peer in links:
                        if peer and peer[0] == key:
                            for check in result.get(source, {}).get('checks', []):
                                if check['label'] == label and check['port'] == port:
                                    check['status'] = 'CHANGED'
    return dict(sampledAt=int(time.time()*1000), containers=list(result.values()))


def discover(project):
    # Only deployment labels and names, never the Docker socket inside the API.
    fmt = '{{.Names}} {{.Label "com.docker.compose.service"}} {{.Label "com.docker.compose.oneoff"}}'
    lines = run('docker', 'ps', '--filter', 'label=com.docker.compose.project=' + project,
                '--format', fmt)
    found = {}
    for line in lines.splitlines():
        parts = line.split()
        if len(parts) < 2 or parts[-1].lower() == 'true':
            continue
        found.setdefault(parts[1], []).append(parts[0])
    return found


def site_config(config, compose=Path('/opt/ros21/compose.json')):
    # Explicit inventories remain authoritative, including multi-project sites.
    if 'containers' in config:
        return config
    spec = json.loads(compose.read_bytes())
    services = spec['services']
    project = config.get('project') or spec.get('name') or compose.parent.name
    found = discover(project)
    names, roles, shared, checks = {}, {}, [], {}
    for role, service in services.items():
        # Explicit container_name cannot be scaled by Compose. A restored
        # deployment can retain obsolete labels on replaced containers.
        fixed = service.get('container_name')
        instances = [fixed] if fixed else sorted(found.get(role, []))
        if not instances:
            if service.get('profiles') or service.get('restart') == 'no':
                continue
            instances = [project + '-' + role + '-1']
        for index, container in enumerate(instances, 1):
            key = role if index == 1 else role + '.' + str(index)
            while key in names or (key != role and key in services):
                key += '.replica'
            names[key], roles[key] = container, role
            if service.get('network_mode') == 'service:api':
                shared.append(key)
    if not 0 < len(names) <= 128:
        raise ValueError('Expected 1..128 deployment containers; configure a smaller inventory')
    for key, role in roles.items():
        configured = config.get('checks', {})
        if key in configured or role in configured:
            checks[key] = configured.get(key, configured.get(role))
            continue
        # Preserve Temporal checks on standard sites. Other links require a
        # declared dependency and its container TCP port, never the host port.
        links = []
        if 'temporal' in names and (role == 'api' or role.startswith('worker') and key in shared):
            links.append(['Temporal', 'temporal', 7233, 'temporal'])
        for peer in services[role].get('depends_on', []):
            if peer not in names or len(found.get(peer, [])) > 1:
                continue
            target = services[peer]
            for port in list(target.get('expose', [])) + list(target.get('ports', [])):
                if isinstance(port, dict):
                    if port.get('protocol', 'tcp') != 'tcp':
                        continue
                    port = port.get('target')
                number, _, protocol = str(port).rsplit(':', 1)[-1].partition('/')
                if protocol not in ('', 'tcp') or not number.isdecimal() or not 0 < int(number) <= 65535:
                    continue
                if not any(link[3] == peer and link[2] == int(number) for link in links):
                    links.append([peer, peer, int(number), peer])
        checks[key] = links[:64]
    return dict(containers=names, shared=shared, checks=checks)


def prepare_mount(root):
    path = root / 'compose.json'
    service_path = '/run/ros-runtime-switches'
    folder = root / 'config/api/runtime-switches'
    if folder.resolve() != folder or path.is_symlink():
        raise ValueError('Use physical installation paths')
    spec = json.loads(path.read_bytes())
    mounts = spec['services']['api'].setdefault('volumes', [])
    folder.mkdir(parents=True, exist_ok=True)
    folder.chmod(0o755)
    for m in mounts:
        if isinstance(m, str):
            if m == str(folder) + ':' + service_path + ':ro':
                return
            if service_path not in m.split(':'):
                continue
        elif m.get('target') != service_path:
            continue
        elif m.get('type') == 'bind' and m.get('source') == str(folder) and m.get('read_only') is True:
            return
        raise ValueError('Conflicting API monitor mount; check source and read-only mode')
    mounts.append(dict(type='bind', source=str(folder), target=service_path, read_only=True))
    with tempfile.NamedTemporaryFile(dir=root, delete=False, mode='w') as f:
        json.dump(spec, f)
    os.replace(f.name, path)


def main():
    if sys.argv[1] == '--prepare-mount':
        prepare_mount(Path(sys.argv[2]))
        return
    if sys.argv[1] == '--api':
        print(site_config(json.loads(Path(sys.argv[2]).read_bytes()))['containers']['api'])
        return
    config = site_config(json.loads(Path(sys.argv[1]).read_bytes()))
    data = sample(config)
    dest = Path(sys.argv[2])
    with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False, mode='w') as f:
        json.dump(data, f)
    os.chmod(f.name, 0o644)
    os.replace(f.name, dest)


if __name__ == '__main__':
    main()
