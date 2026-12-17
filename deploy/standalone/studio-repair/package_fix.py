from pathlib import Path
import tarfile,hashlib,json
import sys
p=Path(sys.argv[1]).resolve()
src='runtime-os-ros21-hotfix-1.4.0-9fcbf6ff4'
name='ros21-studio-fix-9fcbf6ff4-r2'
out=p.parent/'target'/name
out.mkdir(exist_ok=True,parents=True)
source=p/(src+'.tar.gz')
with source.open('rb') as handle:
 if hashlib.file_digest(handle,'sha256').hexdigest() != 'ddedc5fad436169328394a9b3e781c1e848bcb633a630ef1f1a00d9e0dc25a77':
  raise SystemExit('Unexpected base package')
with tarfile.open(source) as tar:
 for n in ['update.py','delta.py','site_https.py']:
  (out/n).write_bytes(tar.extractfile(src+'/'+n).read())
(out/'manifest.json').write_text(json.dumps({'images':{k:{} for k in ('api','native','mcp')}}))
(out/'repair.py').write_bytes(Path(__file__).with_name('repair.py').read_bytes().replace(b'\r\n',b'\n'))
(out/'fix.sh').write_bytes(b'''#!/bin/sh
set -eu
cd "$(dirname "$0")"
sha256sum -c SHA256SUMS
if ! docker compose version >/dev/null 2>&1; then
 for bin in /opt/ros21/bin/docker-compose /usr/local/bin/docker-compose /usr/bin/docker-compose; do
  if [ -x "$bin" ]; then export RUNTIME_OS_COMPOSE_BIN="$bin"; break; fi
 done
fi
exec python3 -B repair.py "$@"
''')
files=['update.py','delta.py','site_https.py','manifest.json','repair.py','fix.sh']
(out/'SHA256SUMS').write_bytes(''.join(hashlib.sha256((out/n).read_bytes()).hexdigest()+'  '+n+'\n' for n in files).encode())
a=p/(name+'.tar.gz')
with tarfile.open(a,'w:gz') as t:
 for n in files+['SHA256SUMS']:t.add(out/n,name+'/'+n)
d=hashlib.sha256(a.read_bytes()).hexdigest()
print(d,a.stat().st_size)
Path(str(a)+'.sha256').write_bytes((d+'  '+a.name+'\n').encode())
