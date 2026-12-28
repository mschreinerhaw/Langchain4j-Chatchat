// Run only in a fresh, network-disabled stand.mjs container.
import assert from 'node:assert/strict';
import {setTimeout as delay} from 'node:timers/promises';
import {readFileSync} from 'node:fs';
assert.equal(process.env.FIELD_DEMO,'isolated');
assert.equal(process.env.ROLLING_BENCH,'disposable');
const headers={'content-type':'application/json'};
async function admin(path,body,method=body?'POST':'GET'){
  const r=await fetch('http://127.0.0.1:18081/admin/'+path,{method,headers,body:JSON.stringify(body)});
  assert.equal(r.status,200,path);
  if(path==='login')headers.cookie=r.headers.get('set-cookie').split(';')[0];
  return r.json();
}
await admin('login',{password:process.env.ADMIN_PASSWORD});
const root='request-capture/history';
const origin='http://127.0.0.1:18182';
const config={services:[{id:'mock',name:'mock',concurrency:128,origin}],
  models:[{alias:'demo-qwen',service:'mock',upstream:'qwen',protocol:{tools:'qwen'}}]};
await admin('config',{version:1,config},'PUT');
assert.deepEqual((await admin('config')).config.services.map(s=>s.origin),[origin]);
const list=()=>admin(root,{page:1,size:1});
let policy=(await list()).policy;
async function change(mode,extra={}){
  policy=await admin(root+'/policy',{...policy,mode,...extra});
}
const payload=JSON.stringify({model:'demo-qwen',stream:true,messages:[{role:'user',content:'customer-secret'.repeat(1000)}],
  tools:[{type:'function',function:{name:'gateway_echo',parameters:{type:'object',properties:{value:{type:'string'}},required:['value'],additionalProperties:false}}}]});
let sent=0;
async function send(data=payload){
  const id=++sent;
  const start=performance.now();
  const r=await fetch('http://127.0.0.1:18080/v1/chat/completions',{method:'POST',headers:{'content-type':'application/json',
    authorization:'Bearer '+process.env.GATEWAY_API_KEY,'x-runtime-session-id':'s'+Math.floor(id/10),
    'x-runtime-task-id':'t'+id,'x-runtime-request-id':'r'+id,'x-runtime-attempt-id':'a'+id},body:data});
  assert.equal(r.status,200);
  let first,text='';
  for await(const chunk of r.body){
    text+=Buffer.from(chunk).toString();
    if(!first&&text.includes('"tool_calls"'))first=performance.now()-start;
  }
  assert.ok(first&&text.includes('[DONE]'));
  return first;
}
const cpu=()=>readFileSync('/proc/1/stat','utf8').split(' ').slice(13,15).reduce((a,v)=>a+Number(v),0);
async function run(n,iterations){
  const ticks=cpu();
  const start=performance.now();
  const values=(await Promise.all(Array.from({length:n},async()=>{
    const v=[];
    for(let i=0;i<iterations;i++)v.push(await send());
    return v;
  }))).flat().sort((a,b)=>a-b);
  return {n,total:values.length,ticks:cpu()-ticks,values,rps:values.length*1000/(performance.now()-start),p95:values[Math.ceil(values.length*0.95)-1]};
}
let expected=0;
const log=obj=>console.log(JSON.stringify(obj));
async function check(){
  const {total,storage}=await list();
  log({sent,expected,total,storage,rss:readFileSync('/proc/1/status','utf8').match(/VmRSS:.*/)?.[0]});
  assert.equal(total,expected);
  assert.equal(storage.lost,0);
  assert.equal(storage.partial,0);
  assert.ok(storage.peak<=128*1048576&&storage.used<=policy.mib*1048576);
}
if(process.argv[2]==='faults'){
  const {DatabaseSync}=await import('node:sqlite');
  const {renameSync,readdirSync,statSync}=await import('node:fs');
  const {gunzipSync}=await import('node:zlib');
  assert.equal(process.env.DATA_DIR,'/app/data');
  assert.equal((await list()).total,0);
  const dir='/app/data/replay-bodies';
  await change('continuous',{freeMiB:10485760});
  await send();
  assert.equal((await list()).storage.paused,true);
  await change('continuous',{freeMiB:10240});
  renameSync(dir,dir+'-hold');
  try{await send();await list();}finally{renameSync(dir+'-hold',dir);}
  await admin(root+'/clean',{purge:false});
  const db=new DatabaseSync('/app/data/capture.sqlite');
  try{
    db.exec('BEGIN IMMEDIATE');
    await send();
    assert.equal((await list()).storage.lost,3);
    db.exec('ROLLBACK');
    db.exec("CREATE TRIGGER write_fault BEFORE INSERT ON history BEGIN SELECT RAISE(ABORT,'storage unavailable'); END");
    await send();
    const result=await list();
    assert.equal(result.storage.lost,4);
    assert.equal(readdirSync(dir).length,0);
    db.exec('DROP TRIGGER write_fault');
    log({faults:result.storage.failures.map(f=>f.reason),forwarded:sent,failed:0});
  }finally{db.close();}
  const sizes=[];
  for(const kib of [50,100,200,500]){
    const b=JSON.parse(payload);
    b.messages=[{role:'system',content:'client-secret'},...Array.from({length:10},(_,i)=>({role:'user',content:'private-text-'+i}))];
    b.messages[0].content+='Z'.repeat(1024*kib-JSON.stringify(b).length);
    const start=(await list()).storage;
    for(let i=0;i<10;i++)await send(JSON.stringify(b));
    const end=(await list()).storage;
    assert.equal(end.count-start.count,10);
    assert.equal(end.partial,0);
    sizes.push({kib,requests:10,gzip:end.compressed-start.compressed,allocated:end.used-start.used});
  }
  let raw=0,physical=0;
  for(const name of readdirSync(dir)){
    const file=dir+'/'+name;
    physical+=statSync(file).blocks*512;
    const json=gunzipSync(readFileSync(file)).toString();
    assert.doesNotMatch(json,/private-text|client-secret|customer-secret|ZZZZ|gateway_echo|Bearer/);
    const data=JSON.parse(json);
    assert.equal(data.upstream.ms.length,data.upstream.events.length);
    assert.ok(data.upstream.ms.every((v,i,a)=>i===0||v>=a[i-1]));
    raw+=Buffer.byteLength(json);
  }
  const {storage}=await list();
  const overview=await admin('overview');
  assert.equal(overview.metrics.length,sent);
  assert.equal(overview.metadataLost,0);
  log({sizes,raw,physical,metadata:overview.metrics.length,compressed:storage.compressed,charged:storage.used});
  process.exit(0);
}
await change('off');
await run(80,12);
for(const n of [16,32,80]){
  const groups={off:[],continuous:[]};
  for(const mode of ['off','continuous','continuous','off','continuous','off','off','continuous']){
    await change(mode);
    const result=await run(n,Math.ceil(480/n));
    if(mode==='continuous')expected+=result.total;
    groups[mode].push(result);
    log({mode,...result,values:undefined});
    await check();
  }
  const summary={n};
  for(const [mode,runs] of Object.entries(groups)){
    const values=runs.flatMap(x=>x.values).sort((a,b)=>a-b);
    summary[mode]={ticks:runs.reduce((total,r)=>total+r.ticks,0),p95:values[Math.ceil(values.length*0.95)-1],rps:values.length/runs.reduce((sum,r)=>sum+r.total/r.rps,0)};
  }
  log({summary,extraMs:summary.continuous.p95-summary.off.p95,dropPct:(1-summary.continuous.rps/summary.off.rps)*100});
}
await change('continuous');
const start=Date.now();
const duration=Number(process.argv[2]??3600)*1000;
let next=start;
for(let i=0;Date.now()-start<duration;i++){
  const n=[16,32,80][i%3];
  await run(n,1);expected+=n;
  if(Date.now()>=next){log({seconds:(Date.now()-start)/1000});await check();next=Date.now()+60000;}
  await delay(3000);
}
await check();
log({soakSeconds:(Date.now()-start)/1000,done:true});
