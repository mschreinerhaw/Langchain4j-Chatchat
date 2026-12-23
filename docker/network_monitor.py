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
                raise RuntimeError('Container changed during sample')
    return dict(sampledAt=int(time.time()*1000), containers=list(result.values()))


def site_config(config):
    # Use the same peers as scheduler.py on standard installations. Custom
    # topologies supply explicit container names, shared peers and paths.
    if 'containers' in config:
        return config
    services = json.loads(Path('/opt/ros21/compose.json').read_bytes())['services']
    peers = {'worker1', 'worker2'} | {k for k,v in services.items()
                                      if v.get('network_mode') == 'service:api'}
    roles = ['api', 'temporal', 'temporal-db', *sorted(peers)]
    checks = {k: [['Temporal','temporal',7233,'temporal']] for k in ('api','worker1','worker2')}
    checks.update(config.get('checks', {}))
    return dict(containers={k: services[k]['container_name'] for k in roles},
                shared=sorted(peers), checks=checks)


def main():
    config = site_config(json.loads(Path(sys.argv[1]).read_bytes()))
    data = sample(config)
    dest = Path(sys.argv[2])
    with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False, mode='w') as f:
        json.dump(data, f)
    os.chmod(f.name, 0o644)
    os.replace(f.name, dest)


if __name__ == '__main__':
    main()
