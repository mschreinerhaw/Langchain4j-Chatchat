import repair as r, json
raw={'services':{'api':{'image':r.IMAGE,'environment':{'CHATCHAT_CODING_ENABLED':'true','CHATCHAT_CODING_CLINE_ENABLED':'true','SPRING_APPLICATION_JSON':'{"keep":123}'}}}}
for name in ('worker1','worker2'):
    raw['services'][name]=json.loads(json.dumps(raw['services']['api']))
env=raw['services']['api']['environment']
r.repair(raw)
assert r.value(env,r.KEY) is True and r.value(env,r.PY)=='/usr/bin/python3'
assert json.loads(env['SPRING_APPLICATION_JSON'])['keep']==123
old=json.dumps(raw)
r.repair(raw)
assert old==json.dumps(raw)
env['SPRING_APPLICATION_JSON']='{"chatchat.coding.workspace.enabled":false}'
try:r.repair(raw)
except RuntimeError:pass
else:raise AssertionError
from unittest.mock import MagicMock,patch
from pathlib import Path
from tempfile import TemporaryDirectory
for name in ('worker1','worker2'):
    raw['services'][name]['environment']['SPRING_APPLICATION_JSON']='{}'
env['SPRING_APPLICATION_JSON']='{"chatchat.coding.workspace.enabled":true,"chatchat.coding.workspace.sqlglot-python":"/usr/bin/python3"}'
for group in r.ORDER:
    for name in group:
        raw['services'].setdefault(name,{'image':'fixture'})
with TemporaryDirectory() as t,patch.object(r.u,'run'),patch.object(r.u,'output',return_value='id'),patch.object(r.u,'docker_image',return_value='id'):
    app=MagicMock()
    app.work=Path(t)
    app.file=Path(t)/'compose.json'
    app.native.return_value=({}, {})
    original=json.dumps(raw).encode()
    app.file.write_bytes(original)
    def live(app,name='api'):
        return json.loads(app.file.read_bytes())['services'][name]['environment']
    with patch.object(r,'running',live):
        for action in ['check','apply','rollback']:
            app.raw=json.loads(app.file.read_bytes())
            r.execute(app,action)
            assert r.value(live(app),r.KEY) is True
            for name in ('worker1','worker2'):
                assert bool(r.value(live(app,name),r.KEY)) == (action=='apply')
        assert original==app.file.read_bytes()
        app.raw=json.loads(app.file.read_bytes())
        app.start.side_effect=[RuntimeError('health'),None]
        try:
            r.execute(app,'apply')
        except RuntimeError as e:
            assert str(e)=='health'
        else:
            raise AssertionError
        assert original==app.file.read_bytes()
print('transaction tests passed')
