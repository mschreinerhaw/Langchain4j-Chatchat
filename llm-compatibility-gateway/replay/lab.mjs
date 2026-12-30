// A private Unix socket gives the networkless worker access only to this lab deployment.
import http from 'node:http';
import {once} from 'node:events';
import {spawn} from 'node:child_process';
import fs from 'node:fs';
import {wire} from './fixtures.mjs';
import {workbook} from './workbook.mjs';
const offlineWorkbook=process.argv[2]==='workbook';
const format=offlineWorkbook?process.argv[3]:'qwen';
const live=process.argv[2]==='live';
if(!live && !offlineWorkbook && process.argv[2]!=='mock') throw Error('expected mock or live');
const model='Qwen3.8-27B';
const dir=live?'excel-once':'dry-'+Date.now();
fs.mkdirSync(dir,{mode:0o700});
fs.mkdirSync(dir+'/io');
fs.chmodSync(dir+'/io',0o755);
fs.mkdirSync(dir+'/work');
fs.chownSync(dir+'/work',10001,10001);
fs.writeFileSync(dir+'/config.json',JSON.stringify({providers:{runtime:{name:'Runtime',env:['RUNTIME_OPENCODE_LOCAL'],
 package:'@opencode/ai/providers/openai-compatible',settings:{baseURL:'http://127.0.0.1:8999/v1'},
 models:{[model]:{limit:{context:32768,output:4096}}}}},compaction:{background:false}}),{mode:0o444});
fs.chmodSync(dir+'/config.json',0o444);
const base='http://'+process.env.LAB_IP;
const json={'content-type':'application/json'};
const login=await fetch(base+':18081/admin/login',{method:'POST',headers:json,body:JSON.stringify({password:process.env.ADMIN_PASSWORD})});
if(login.status!==200)throw Error('login '+login.status);
const headers={...json,cookie:login.headers.get('set-cookie').split(';')[0]};
const current=await (await fetch(base+':18081/admin/config',{headers})).json();
let upstreamCount=0;
const upstream=http.createServer(async(req,res)=>{
  let data='';
  for await(const b of req)data+=b;
  const request=JSON.parse(data);
  if(req.headers.authorization!=='Bearer '+process.env.MOCK_KEY){res.writeHead(403);res.end();return;}
  const index=++upstreamCount;
  fs.writeFileSync(dir+'/request-'+index+'.json',live?JSON.stringify({...request,return_token_ids:true}):data,{mode:0o600});
  if(live){
    const s=credentials;
    if(index>20){res.writeHead(403);res.end();return;}
    const response=await fetch(s.origin+s.chatPath,{method:'POST',redirect:'error',headers:{...json,[s.authHeader]:s.authPrefix+s.apiKey},
      body:JSON.stringify({...request,return_token_ids:true}),signal:AbortSignal.timeout(180000)});
    res.writeHead(response.status,{'content-type':response.headers.get('content-type')});
    for await(const chunk of response.body){
      fs.appendFileSync(dir+'/wire-'+index,chunk,{mode:0o600});
      res.write(chunk);
    }
    res.end();
    return;
  }
  if(index>4){res.writeHead(403);res.end();return;}
  console.log('simulated',index,request.stream,request.tools?.map(t=>t.function.name));
  const raw=offlineWorkbook?workbook(format,index,request.messages):index===1?'<tool_call>\n<function=shell>\n<parameter=command>\npython -c "print(123)"\n</parameter>\n</function>\n</tool_call>':'Offline verification complete';
  res.writeHead(200,{'content-type':'text/event-stream'});
  res.end(wire({raw},2));
});
const credentials=live?JSON.parse(fs.readFileSync(0,'utf8')):null;
upstream.listen(0,process.env.LAB_BRIDGE);
await once(upstream,'listening');
const origin='http://'+process.env.LAB_BRIDGE+':'+upstream.address().port;
const config={services:[{id:'lab',name:'lab',origin,apiKey:process.env.MOCK_KEY}],
  models:[{alias:model,service:'lab',upstream:'qwen3.8-27b',protocol:{tools:format},processingMode:'CUSTOM'}]};
const published=await fetch(base+':18081/admin/config',{method:'PUT',headers,body:JSON.stringify({version:current.version,config})});
if(published.status!==200)throw Error(await published.text());
const proxy=http.createServer(async(req,res)=>{
  if(req.url!=='/v1/chat/completions'||req.method!=='POST'){res.writeHead(404);res.end();return;}
  let body='';
  for await(const b of req)body+=b;
  const response=await fetch(base+':18080'+req.url,{method:'POST',headers:{...json,authorization:'Bearer '+process.env.GATEWAY_API_KEY},body});
  console.log('gateway',response.status);
  res.writeHead(response.status,{'content-type':response.headers.get('content-type')});
  for await(const chunk of response.body){fs.appendFileSync(dir+'/gateway-'+upstreamCount,chunk,{mode:0o600});res.write(chunk);}
  res.end();
});
proxy.listen(dir+'/io/model');
await once(proxy,'listening');
fs.chmodSync(dir+'/io/model',0o666);
const task=live?'用 Python 分析 input/orders.xlsx。按地区计算订单金额减退款金额的净额及总净额，注意同一订单多次退款。把计算口径、订单数、退款笔数、各地区净额及总净额写入中文报告 report.md，保留 Python 脚本。':offlineWorkbook?'Run offline workbook verification':'Check Python';
const cwd=process.cwd();
const child=spawn('docker',['run','--rm','--name','gw-f16-worker','--network','none','--cpus','2','--memory','2g','--pids-limit','256','--cap-drop','ALL','--security-opt','no-new-privileges','--read-only','--tmpfs','/tmp:rw,exec,size=512m',
 '-e','HOME=/tmp/home','-e','OPENCODE_CONFIG=/config.json','-e','RUNTIME_OPENCODE_LOCAL=isolated-lab',
 '-v',cwd+'/'+dir+'/config.json:/config.json:ro','-v',cwd+'/'+dir+'/work:/workspace','-v',cwd+'/'+dir+'/io:/io:ro',
 '-v',cwd+'/input:/workspace/input:ro','-v',cwd+'/replay/worker.sh:/worker.sh:ro',
 '-w','/workspace','--entrypoint','sh','chatchat-worker:deploy22-dev','/worker.sh',task],
 {stdio:['ignore',fs.openSync(dir+'/events','w'),fs.openSync(dir+'/err','w')]});
const [status]=await once(child,'exit');
console.log({dir,status,upstreamCount});
proxy.close();upstream.close();
process.exitCode=status||!upstreamCount?1:0;
