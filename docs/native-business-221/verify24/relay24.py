import json,socket,http.server,socketserver,os,http.client,subprocess,threading,ssl,time,sys
from pathlib import Path
class UNIX(http.client.HTTPConnection):
 def connect(self):
  self.sock=socket.socket(socket.AF_UNIX);self.sock.settimeout(280);self.sock.connect("isolated/gw")
class Server(socketserver.ThreadingMixIn,socketserver.UnixStreamServer): daemon_threads=True
class API(http.server.BaseHTTPRequestHandler):
 def log_message(self,*a):pass
 def do_POST(self):
  data=self.rfile.read(int(self.headers['content-length'])) if self.headers.get('content-length') else self.chunks()
  body=json.loads(data)
  if body['model']!='qwen3.8-27b' or self.path!='/v1/chat/completions':return self.send_error(403)
  if not self.server.real:
   msg={'role':'assistant','content':'<tool_call>\n{"name":"lookup","arguments":{"city":"X"}}\n</tool_call>'}
   self.send_response(200);self.send_header('content-type','application/json');self.end_headers()
   return self.wfile.write(json.dumps({'model':body['model'],'object':'chat.completion','id':'mock','choices':[{'index':0,'message':msg,'finish_reason':'stop'}]}).encode())
  raise RuntimeError('not armed')
 def chunks(self):
  raw=b''
  while True:
   n=int(self.rfile.readline(),16)
   if n==0: self.rfile.readline();return raw
   raw+=self.rfile.read(n);self.rfile.read(2)
def start(real=False):
 path=Path('isolated/up')
 if path.exists():path.unlink()
 srv=Server(str(path),API);srv.real=real
 threading.Thread(target=srv.serve_forever,daemon=True).start()
 return srv
def call(body):
 conn=UNIX('localhost');conn.request('POST','/v1/chat/completions',json.dumps(body).encode(),{'Content-Type':'application/json'})
 res=conn.getresponse();data=res.read()
 if res.status!=200:raise RuntimeError('gateway '+str(res.status))
 return json.loads(data)
if __name__=='__main__':
 start()
 x=call({'model':'qwen3.8-27b','stream':False,'messages':[{'role':'user','content':'test'}],'tools':[{'type':'function','function':{'name':'lookup','parameters':{'type':'object','properties':{'city':{'type':'string'}},'required':['city']}}}]})
 assert x['choices'][0]['message']['tool_calls'][0]['function']['name']=='lookup'
 print('symphony PASS')
