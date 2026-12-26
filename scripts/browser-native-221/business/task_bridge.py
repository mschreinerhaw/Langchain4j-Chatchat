"""Isolated acceptance harness. One trusted Java admin test session per run.
The model container receives only a local socket and read-only input mount.
"""
import base64
import hashlib
import json
import os
import socketserver
from pathlib import Path

class TaskBridge(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(50)
        action = 'invalid'
        result = {'status':'DENIED'}
        try:
            request = json.loads(self.rfile.readline(8192))
            action = request['action']
            if action not in self.server.allowed:
                raise PermissionError()
            args = request.get('input', {})
            if not isinstance(args,dict) or set(args)-{'ref','text','key','id','offset'}:
                raise PermissionError()
            result = self.server.invoke(action,args)
            if action == 'download' and result.get('status') == 'OK':
                data = base64.b64decode(result.pop('data'),validate=True)
                digest = hashlib.sha256(data).hexdigest()
                ext = result['ext']
                if digest != result['sha256'] or ext not in {'txt','sql','csv','xlsx','xls','json','pdf','tsv'}:
                    raise ValueError()
                name = digest+'.'+ext
                path = self.server.inbox/name
                try:
                    with path.open('xb') as out:
                        out.write(data)
                    path.chmod(0o444)
                except FileExistsError:
                    if hashlib.sha256(path.read_bytes()).hexdigest()!=digest:
                        raise ValueError()
                result = {'status':'OK','origin':result['origin'],'path':'input/'+name,'sha256':digest,'bytes':len(data)}
        except Exception:
            result = {'status':'DENIED'}
        record = dict(action=action if isinstance(action,str) and action in self.server.allowed else 'invalid',
                      status=result.get('status'), generated=bool(result.get('code')), origin=result.get('origin'))
        with self.server.audit.open('a') as log:
            print(json.dumps(record),file=log)
        self.wfile.write(json.dumps(result,ensure_ascii=False).encode())

def task_bridge(server_type,root,invoke,tests):
    path = root/'io'/'business.sock'
    server = server_type(str(path),TaskBridge)
    server.invoke = invoke
    server.audit = root/'actions'
    server.inbox = root/'inbox'
    server.allowed = set('open login snapshot click double_click context_menu hover copy_text type press diagnostics exports download close'.split())
    if tests:
        server.allowed.update(('verify','recheck'))
    os.chown(path,10001,10001)
    path.chmod(0o600)
    return server
