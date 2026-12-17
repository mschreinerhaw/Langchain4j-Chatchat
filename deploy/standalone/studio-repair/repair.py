"""ROS21 9fcbf6ff4 Studio profile repair, shipped with that release's update helpers."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import tempfile
import update as u

IMAGE = 'runtime-os-ros21/api:1.4.0-9fcbf6ff4-hotfix'
KEY = 'chatchat.coding.workspace.enabled'
PY = 'chatchat.coding.workspace.sqlglot-python'
ORDER = (('api',), ('executor1','executor2','studio-executor'),
         ('node1','node2','recovery1','recovery2','studio'), ('worker1','worker2'), ('gateway',))


def value(env, key):
    props = json.loads(env.get('SPRING_APPLICATION_JSON') or '{}')
    current = props
    for part in key.split('.'):
        current = current.get(part, {}) if isinstance(current, dict) else {}
    return props.get(key, current if current != {} else env.get(key.upper().replace('.', '_').replace('-', '_')))


def report(env):
    for k in ('chatchat.coding.enabled', 'chatchat.coding.cline.enabled', KEY, PY):
        v = value(env, k)
        print(k, 'missing' if v is None else str(v) if str(v).lower() in ('true','false','/usr/bin/python3') else 'custom')


JAVA = ('api','worker1','worker2')


def repair(raw):
    for name in JAVA:
        repair_service(raw['services'][name])


def repair_service(api):
    u.require(api['image'] == IMAGE, 'Expected 9fcbf6ff4 API')
    env = api['environment']
    for key in ('chatchat.coding.enabled', 'chatchat.coding.cline.enabled', KEY):
        v = value(env,key)
        u.require(v is None or str(v).lower() == 'true', 'Explicit override, review '+key)
        if key != KEY:
            u.require(v is not None, 'Missing prerequisite '+key)
    props = json.loads(env.get('SPRING_APPLICATION_JSON') or '{}')
    if value(env, KEY) is None:
        props[KEY] = True
    python = value(env,PY)
    if python is None:
        props[PY] = '/usr/bin/python3'
    else:
        u.require(python == '/usr/bin/python3','Custom SQLGlot path, review manually')
    if props != json.loads(env.get('SPRING_APPLICATION_JSON') or '{}'):
        env['SPRING_APPLICATION_JSON'] = json.dumps(props,separators=(',',':'))


def running(app,name):
    cid = app.container(name)
    lines = json.loads(u.output('docker','inspect','--format','{{json .Config.Env}}',cid))
    return dict(line.split('=',1) for line in lines)


def execute(app, action):
    original = app.file.read_bytes()
    live = {}
    for name in JAVA:
        print('Running',name)
        live[name] = running(app,name)
        print('Live profile:')
        report(live[name])
        print('Compose profile:')
        report(app.raw['services'][name]['environment'])
        u.require(app.raw['services'][name]['image'] == IMAGE, 'Expected 9fcbf6ff4')
    backup = app.work/'studio-9fcbf6ff4-r2'
    if action == 'rollback':
        u.require(original == (backup/'after').read_bytes(), 'Compose has changed, refusing rollback')
        target = (backup/'before').read_bytes()
    else:
        candidate = json.loads(original)
        repair(candidate)
        if candidate == app.raw:
            u.require(all(str(value(live[name],k)).lower() == str(value(candidate['services'][name]['environment'],k)).lower()
                          for name in JAVA for k in (KEY,PY)), 'Live and Compose differ, review deployment')
            print('Already configured. No changes. If still failing inspect Spring overrides and API logs.')
            return
        target = u.encode(candidate)
        u.run('docker','exec',app.container('api'),'/usr/bin/python3','-c',
              'import sqlglot; assert sqlglot.__version__=="30.23.0"')
    app.host_id = u.output('docker','info','--format','{{.ID}}')
    executors,_ = app.native()
    expected = {}
    for group in ORDER:
        for name in group:
            svc = app.raw['services'][name]
            cid = app.container(name)
            expected[name] = u.docker_image(svc['image'])
            u.require(expected[name] == u.output('docker','inspect','--format','{{.Image}}',cid),
                      'Running image differs from local tag: '+name)
    with tempfile.NamedTemporaryFile(dir=app.work) as f:
        f.write(target)
        f.flush()
        u.run(*app.command('config','--quiet',compose_file=f.name))
    if action == 'check':
        print('Profile repair needed. Pause submissions and drain tasks before apply.')
        return
    app.ensure_idle(executors.values())
    u.require(original == app.file.read_bytes(), 'Compose changed')
    if action == 'apply':
        backup.mkdir(mode=0o700)
        u.journal_file(backup/'before',original)
        u.journal_file(backup/'after',target)
        u.sync_dir(backup)
    u.CHANGE_ORDER = ORDER
    drained = False
    try:
        app.via_compose('stop',ORDER[-1])
        app.via_compose('stop',ORDER[-2])
        app.ensure_idle(executors.values())
        drained = True
        for group in reversed(ORDER[:-2]):
            app.via_compose('stop',group)
        u.atomic_write(app.file,target)
        app.start(expected)
        if action == 'apply':
            for name in JAVA:
                current = running(app,name)
                u.require(str(value(current,KEY)).lower()=='true' and value(current,PY)=='/usr/bin/python3',
                          name+' did not receive workspace profile')
    except BaseException:
        print('Failed. Restoring original Compose and services.')
        if drained:
            u.atomic_write(app.file,original)
            app.start(expected)
        else:
            u.run(*app.command('start','worker1','worker2','gateway'))
        if action == 'apply':
            backup.rename(app.work/('failed-studio-'+os.urandom(6).hex()))
        raise
    if action == 'rollback':
        backup.rename(app.work/('rolled-back-studio-'+os.urandom(6).hex()))
    print('Done. Verify both Studio assistants.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('action',choices=['check','apply','rollback'])
    args = parser.parse_args()
    os.umask(0o077)
    root = Path('/opt/ros21')
    work = root/'.runtime-updates'
    u.require(root.resolve()==root and work.resolve()==work and work.is_dir(),'Missing ROS21 update journal')
    with (work/'.lock').open('a+') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        execute(u.Update(root,u.read_json(u.PACKAGE/'manifest.json'),None),args.action)
