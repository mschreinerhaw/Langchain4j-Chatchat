// Only run in a disposable session test instance with the loopback simulation.
import assert from 'node:assert/strict';
assert.equal(process.env.FIELD_DEMO,'isolated');
assert.equal(process.env.DATA_DIR,'/app/data');
const headers={'content-type':'application/json'};
async function admin(path,body){
  const result=await fetch('http://127.0.0.1:18081/admin/'+path,{method:body?'POST':'GET',headers,body:JSON.stringify(body)});
  assert.equal(result.status,200,path);
  if(path==='login')headers.cookie=result.headers.get('set-cookie').split(';')[0];
  return result.json();
}
await admin('login',{password:process.env.ADMIN_PASSWORD});
const {config}=await admin('config');
assert.deepEqual(config.services.map(s=>s.origin),['http://127.0.0.1:18182']);
const root='request-capture/history';
const list=()=>admin(root,{});
const initial=await list();
const principal=initial.principals[0].value;
const n=initial.rows.length;
async function change(mode,target){
  const {version,hours,count,mib}=(await list()).policy;
  await admin(root+'/policy',{version,hours,count,mib,mode,principal,target});
}
let i=0;
async function send(task,session,model='demo-qwen'){
  const res=await fetch('http://127.0.0.1:18080/v1/chat/completions',{method:'POST',
    headers:{...{'content-type':'application/json'},authorization:'Bearer '+process.env.GATEWAY_API_KEY,
      'x-runtime-request-id':'request-'+(++i),'x-runtime-attempt-id':'attempt-'+i,
      'x-runtime-task-id':task,'x-runtime-session-id':session},
    body:JSON.stringify({model,stream:true,messages:[{role:'user',content:'test-only'}],
      tools:[{type:'function',function:{name:'gateway_echo',parameters:{type:'object',properties:{value:{type:'string'}},required:['value'],additionalProperties:false}}}]})});
  await res.text();
  assert.ok([200,502].includes(res.status));
}
await change('off');
await send('a','r');
assert.equal((await list()).rows.length,n);
await change('once');
await Promise.all(Array.from({length:8},()=>send('a','r')));
assert.equal((await list()).rows.length,n+1);
assert.equal((await list()).policy.mode,'off');
await change('task','wanted-task');
await send('different','r');
await send('wanted-task','r');
await send('wanted-task','r','demo-invalid');
assert.equal((await list()).rows.length,n+3);
await change('session','wanted-session');
await send('task-a','wrong');
await send('task-a','wanted-session');
await send('task-b','wanted-session','demo-invalid');
assert.equal((await list()).rows.length,n+5);
const history=await admin(root,{session:'wanted-session'});
assert.equal(history.rows.length,2);
const {rows}=await admin(root+'/timeline',{id:history.rows[0].id});
assert.deepEqual(rows.map(x=>x.outcome),['normal','error']);
assert.notEqual(rows[0].task,rows[1].task);
await change('continuous');
await send('task-a','r');await send('task-b','r');
assert.equal((await list()).rows.length,n+7);
console.log(JSON.stringify({upstream:'loopback',off:0,onceOfEight:1,taskOfThree:2,sessionOfThree:2,
  ordered:rows.map(r=>r.outcome),continuousOfTwo:2,commandsExecuted:0}));
