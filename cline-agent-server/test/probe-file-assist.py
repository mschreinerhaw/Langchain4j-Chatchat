"""Run as the restricted UID in an empty, networkless analysis worker."""
import json
import os
from pathlib import Path
import subprocess
import tempfile

assert os.getuid() == 10001
root = Path('/workspace')
target = 'output/check.json'
def start(directory):
    return subprocess.Popen(['node','/opt/runtime-os/coding-node/service/src/opencode-browser.mjs',
        '--desktop-only','--output-tokens','4096','--work-scripts','--file-assist','--proactive',
        '--draft-dir',directory], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)

def call(name, path=target, reject=False, **kwargs):
    params = dict(name=name, arguments=dict(path=path, **kwargs))
    print(json.dumps(dict(jsonrpc='2.0', id=1, method='tools/call', params=params)),file=p.stdin,flush=True)
    out = json.loads(p.stdout.readline())
    if 'error' in out:
        assert reject, out
        return
    assert out['result']['isError'] == reject, out
    return json.loads(out['result']['content'][0]['text'])

def close():
    p.stdin.close()
    assert p.wait(timeout=5) == 0

with tempfile.TemporaryDirectory() as directory:
    p=start(directory)
    plan=call('prepare',characters=24000)
    assert plan['risk']=='HIGH' and plan['suggestedChunkTokens']==2048
    call('append',content='oops',reject=True)
    first=call('append',part=1,content='{"a":')
    close()
    p=start(directory)
    assert call('append',part=1,content='{"a":')==first
    call('append',part=1,content='bad',reject=True)
    call('append',part=3,content='bad',reject=True)
    call('inspect','work/../output/check.json',reject=True)
    assert call('inspect')['nextPart']==2
    call('finalize',parts=1,sha256=first['sha256'],reject=True)
    assert not (root/target).exists()
    ref=call('append','work/ref.txt',part=1,content='1')
    fragments=[{'path':'work/ref.txt','sha256':ref['sha256']},{'text':'}'}]
    final=call('compose',part=2,fragments=fragments)
    assert final==call('compose',part=2,fragments=fragments)
    call('finalize',parts=2,sha256=first['sha256'],reject=True)
    call('finalize',parts=2,sha256=final['sha256'])
    assert call('finalize',parts=2,sha256=final['sha256'])['alreadyApplied']
    assert json.loads((root/target).read_text())=={'a':1}
    (root/'work').mkdir(exist_ok=True)
    (root/'work/link.txt').symlink_to(root/target)
    call('inspect','work/link.txt',reject=True)
    for path,bad,good in [('work/x.py','def f(','raise Exception()'),('output/index.html','<script>const =</script>','<script>throw Error()</script>'),('work/a.md','~~~','~~~\n~~~')]:
        prior=call('append',path,part=1,content=bad)
        err=call('finalize',path,parts=1,sha256=prior['sha256'],reject=True)
        assert err['code']=='FILE_VALIDATION_FAILED'
        fixed=call('append',path,part=1,content=good,replaceSha256=prior['sha256'])
        call('finalize',path,parts=1,sha256=fixed['sha256'])
    asset='output/project.html'
    prior=call('append',asset,part=1,content='<script src="missing.js?key=secret"></script>')
    receipt=call('finalize',asset,**prior['resume']['finalize'])
    assert receipt['resources']=={'assets':[],'issues':['Check local asset missing.js']}
    close()
print('PASS file assist MCP')
