import assert from 'node:assert/strict';
import http from 'node:http';
import {spawn} from 'node:child_process';
import {mkdtempSync,mkdirSync,readdirSync,readFileSync,rmSync,statSync,writeFileSync} from 'node:fs';
import {createHash,randomUUID} from 'node:crypto';
import {dirname,join} from 'node:path';
import {setTimeout as wait} from 'node:timers/promises';
const mode=process.argv[2];
assert.ok(['analysis','analysis-skills','coding','python','version','exit','large-edit','coding-large-edit',
  'large-command','long-read','continuation'].includes(mode),'Unknown smoke mode');
const continuation=mode==='continuation',python=mode==='python',version=mode==='version',exit=mode==='exit';
const longRead=mode==='long-read';
const skills=mode==='analysis-skills'||longRead,largeEdit=['large-edit','coding-large-edit'].includes(mode),largeCommand=mode==='large-command';
const analysis=mode==='analysis'||python||version||exit||skills||mode==='large-edit'||largeCommand;
const toolName=largeEdit?'editor':python||version||exit||largeCommand?'run_commands':'read_files';
const servicePath=process.env.CLINE_SMOKE_SERVICE_PATH??'/srv/app/src/server.mjs';
const runtimePath=process.env.CLINE_SMOKE_RUNTIME_PATH??'/opt/cline/runtime';
const root=mkdtempSync('/tmp/cline-smoke-'), workspace=join(root,'workspace');
const data=analysis?join(workspace,'input/data/0'):workspace;
mkdirSync(data,{recursive:true});
const metadata='input/data/0/data-supply-manifest.json';
if(analysis)writeFileSync(join(workspace,metadata),'{"datasets":[]}');
const marker='CLINE_READ_TAIL_4_1_27',file=join(data,'large.txt');
writeFileSync(file,Array.from({length:240},(_,i)=>"line "+i+" "+'x'.repeat(52)).join('\n')+'\n'+marker+'\n');
const skillPath='.agents/skills/runtime-image-fixture/SKILL.md',skillMarker='APPROVED_NATIVE_SKILL_SMOKE';
let disclosedSkillFiles;
if(skills){
 const extra=longRead?'x'.repeat(4200)+'_TAIL':'', skill=join(workspace,skillPath);
 const bytes=Buffer.from('# Task Skill\n'+skillMarker+extra+'\n');
 mkdirSync(dirname(skill),{recursive:true});writeFileSync(skill,bytes);
 disclosedSkillFiles=[{path:skillPath,size:bytes.length,sha256:createHash('sha256').update(bytes).digest('hex')}];
}
const coverage=join(workspace,'coverage.txt');
const source='work/large.py', body='# Native source fixture\n'+('# line of Python comment\n'.repeat(300));
if(largeCommand)mkdirSync(join(workspace,'work'));
const callInput=largeEdit?{path:join(workspace,source),new_text:body}
 :largeCommand?{commands:[`cat > ${source} <<'SOURCE'\n${body}SOURCE`]}
 :version?{commands:[{command:'python3',args:['--version']}]}
 :exit?{commands:['exit 7']}:python?{commands:[{command:'python3',args:['-c',
  'from pathlib import Path; import sys; data=Path(sys.argv[1]).read_bytes(); Path(sys.argv[2]).write_text(str(len(data))); print(data.decode())',file,coverage]}]}:{files:[{path:file},...(skills?[{path:skillPath,start_line:2,end_line:2}]:[])]};
const continuationMarker='FOLLOW_UP_FROM_RUNTIME_532';
let observed=null,offered=false,followUpRequests=0,followUpHasToolReceipt=false,continuationProof;
const model=http.createServer(async(req,res)=>{
  if(req.method!=='POST'){
    res.writeHead(200,{'content-type':'application/json'});
    return res.end(JSON.stringify({object:'list',data:[{id:'isolated-smoke',object:'model'}]}));
  }
  let raw='';for await(const bytes of req)raw+=bytes;
  const input=JSON.parse(raw);
  const returned=input.messages.find(m=>m.role==='tool'&&m.tool_call_id==='call_read_smoke');
  const tool=input.tools?.find(t=>t.function?.name===toolName);
  if(tool)offered=true;
  if(returned)observed=typeof returned.content==='string'?returned.content:JSON.stringify(returned.content);
  const followUp=continuation&&input.messages.some(message=>message.role==='user'&&JSON.stringify(message.content).includes(continuationMarker));
  if(followUp){
    followUpRequests++;
    followUpHasToolReceipt ||= !!returned&&JSON.stringify(returned.content).includes(marker);
  }
  const delta=followUp||returned?{role:'assistant',content:followUp?'Follow-up completed.':'Read completed.'}:{role:'assistant',tool_calls:[{index:0,id:'call_read_smoke',type:'function',function:{name:toolName,arguments:JSON.stringify(callInput)}}]};
  res.writeHead(200,{'content-type':'text/event-stream'});
  const chunk=(value,finish_reason)=>JSON.stringify({id:'chatcmpl-smoke',object:'chat.completion.chunk',created:1,model:'isolated-smoke',choices:[{index:0,delta:value,finish_reason}]});
  res.end('data: '+chunk(delta,null)+'\n\ndata: '+chunk({},followUp||returned?'stop':'tool_calls')+'\n\ndata: [DONE]\n\n');
});
await new Promise(resolve=>model.listen(18325,'127.0.0.1',resolve));
const token=randomUUID(), config=join(root,'config.json');
writeFileSync(config,JSON.stringify({sourceRoot:'/not-mounted/upstream',distDir:runtimePath,
  stateDir:join(root,'state'),apiToken:token,model:'isolated-smoke',baseUrl:'http://127.0.0.1:18325/v1',
  apiKey:'unused-isolated-smoke',workspaces:{smoke:workspace},host:'127.0.0.1',port:18326,operationContext:true,...(analysis?{analysisMetadataPath:metadata}:{}),toolPermissions:[toolName]}));
const service=spawn(process.execPath,[servicePath],{env:{...process.env,CLINE_SERVER_CONFIG:config},stdio:['ignore','inherit','inherit']});
const base='http://127.0.0.1:18326';
const request=(path,options={})=>fetch(base+path,{...options,headers:{authorization:'Bearer '+token,'content-type':'application/json',accept:'application/json',...options.headers},signal:AbortSignal.timeout(2000)});
async function until(action) {
  for (let i=0;i<120;i++) {
    assert.equal(service.exitCode,null,'Server exited before smoke passed');
    const result=await action().catch(err=>{if(err instanceof TypeError)return null;throw err;});
    if(result)return result;
    await wait(500);
  }
  throw Error('Timed out waiting for Native session');
}
try {
  const ready=await until(async()=>{const r=await request('/health/ready');return r.ok?await r.json():null;});
  assert.equal(ready.runtimeAssets.sourceCommit,'cbc7d1419a74464c622117a740fdfe87a5e0a7b2');
  const live=await (await request('/health/live')).json();
  assert.match(live.version,/^4\.1\.28/);
  const created=await request('/v1/sessions',{method:'POST',body:JSON.stringify({workspaceRef:'smoke',disclosedSkillFiles})});
  assert.equal(created.status,201);
  const {sessionId}=await created.json(), path='/v1/sessions/'+sessionId;
  await until(async()=>{const x=await (await request(path+'/status')).json();if(x.status==='failed')throw Error('Native worker failed to start');return x.status==='idle';});
  const {events}=await (await request(path+'/events')).json();
  assert.ok(events.some(e=>e.eventType==='worker.ready'&&e.payload.native==='v4.1.28'));
  const task=await request(path+'/messages',{method:'POST',headers:{'idempotency-key':'read-smoke'},body:JSON.stringify({text:'Read large.txt and report its tail.'})});
  assert.equal(task.status,202);
  const completed=await until(async()=>{
    const x=await (await request(path+'/status')).json();
    if(x.status==='failed')throw Error('Native read turn failed');
    for(const pending of x.pendingPermissions) {
      assert.equal(pending.toolName,toolName);
      const ack=await request('/v1/permissions/'+pending.id+'/respond',{method:'POST',body:JSON.stringify({decision:'approve',reason:'Isolated read-only fixture'})});
      assert.ok(ack.ok);
    }
    return x.status==='turn_completed'?x:null;
  });
  assert.ok(offered,`${toolName} was not offered to the model`);
  assert.ok(observed,'The model did not receive any tool result');
  let pythonInputBytes;
  if(python){
    pythonInputBytes=Number(readFileSync(coverage,'utf8'));
    assert.equal(pythonInputBytes,statSync(file).size);
    assert.match(observed,/BOUNDED_DIAGNOSTICS/);
    assert.match(observed,/AVAILABLE/);
    const archive=join(workspace,'.runtime-tool-results');
    const evidenceName=readdirSync(archive).find(name=>readFileSync(join(archive,name),'utf8').includes(marker));
    assert.ok(evidenceName,'The original evidence was not archived');
    const evidenceHash=createHash('sha256').update(readFileSync(join(archive,evidenceName))).digest('hex');
    assert.equal(evidenceName,evidenceHash+'.json');
    assert.ok(observed.includes(evidenceHash),'The receipt does not identify its audit evidence');
    assert.doesNotMatch(observed,/\.runtime-tool-results/);
    assert.ok(!observed.includes(marker),'Python stdout reached the model');
  }else if(version){
    assert.match(observed,/BOUNDED_DIAGNOSTICS/);
    assert.match(observed,/Python 3\.11\.\d+/);
  }else if(exit){
    assert.match(observed,/BOUNDED_DIAGNOSTICS/);
    assert.match(observed,/"exitCode":\s*7/);
  }else if(largeEdit){
    assert.ok(body.length>6000);
    assert.match(observed,/Editor input too large.*6000/);
    assert.doesNotMatch(observed,/ANALYSIS_EDIT_SIZE_LIMIT/);
  }else if(largeCommand){
    assert.equal(readFileSync(join(workspace,source),'utf8'),body);
  }else if(analysis){
    assert.ok(!observed.includes(marker),'Original data reached the model');
    if(skills) assert.ok(observed.includes(skillMarker),'Approved Skill did not reach the model');
    else assert.match(observed,/signed catalog or profile/);
    if(longRead){
      assert.match(observed,/\[line truncated\]/);
      assert.ok(!observed.includes('x_TAIL'),'Unreturned bytes reached the model');
    }
  }else{
    assert.ok(observed.includes(marker),'The model did not receive the file tail');
    assert.ok(observed.length>8000,'Tool content was truncated before the model');
  }
  if(continuation){
    const send=(key,fence)=>request(path+'/messages',{method:'POST',headers:{'idempotency-key':key},
      body:JSON.stringify({text:continuationMarker,continuation:fence})});
    const fence={epoch:completed.epoch,taskId:completed.taskId};
    assert.equal((await send('unexpected-epoch',{...fence,epoch:randomUUID()})).status,409);
    const accepted=await send('continue-smoke',fence);
    assert.equal(accepted.status,202);
    const receipt=await accepted.json();
    assert.notEqual(receipt.taskId,completed.taskId);
    const duplicate=await send('continue-smoke',fence);
    assert.equal(duplicate.status,202);
    assert.deepEqual(await duplicate.json(),receipt);
    const continued=await until(async()=>{
      const state=await (await request(path+'/status')).json();
      assert.notEqual(state.status,'failed','Native follow-up failed');
      return state.status==='turn_completed'&&state.taskId===receipt.taskId?state:null;
    });
    assert.equal(continued.nativeSessionId,completed.nativeSessionId);
    assert.equal(continued.epoch,completed.epoch);
    assert.equal(followUpRequests,1);
    assert.ok(followUpHasToolReceipt,'Original tool receipt missing from the follow-up model input');
    assert.equal((await send('unexpected-completed-turn',fence)).status,409);
    continuationProof={sessionId,nativeSessionId:continued.nativeSessionId,epoch:continued.epoch,
      firstTurnId:completed.taskId,continuedTurnId:continued.taskId,followUpRequests,followUpHasToolReceipt};
  }
  const stop=await request(path+'/cancel',{method:'POST',body:'{}'});
  assert.ok(stop.ok);
  const stopped=await until(async()=>{const x=await (await request(path+'/status')).json();return x.status==='cancelled'?x:null;});
  assert.equal(stopped.status,'cancelled');
  console.log(JSON.stringify({mode,version:live.version,workerReady:true,cancelled:true,toolResultCharacters:observed.length,tailMarkerReceived:observed.includes(marker),pythonInputBytes,continuationProof,runtimeAssets:ready.runtimeAssets}));
} finally {
  model.close();
  service.kill('SIGTERM');
  await Promise.race([new Promise(resolve=>service.once('exit',resolve)),wait(7500,{ref:false})]);
  if(service.exitCode===null&&service.signalCode===null)service.kill('SIGKILL');
  rmSync(root,{recursive:true,force:true});
}
