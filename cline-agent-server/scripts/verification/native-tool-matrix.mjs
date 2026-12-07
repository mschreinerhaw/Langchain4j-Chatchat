// Run in the pinned Worker image, or set CLINE_MATRIX_UPSTREAM_CLI in the pinned upstream image.
import assert from 'node:assert/strict';
import http from 'node:http';
import {spawn} from 'node:child_process';
import {createHash, randomUUID} from 'node:crypto';
import {mkdir, mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import {setTimeout as delay} from 'node:timers/promises';

const root = await mkdtemp(join(tmpdir(), 'cline-tool-matrix-'));
const ref = process.env.CLINE_MATRIX_RUNTIME || '/opt/runtime-os/cline/runtime';
const service = process.env.CLINE_MATRIX_SERVER || '/opt/runtime-os/coding-node/service/src/server.mjs';
const marker = 'PROTECTED_MATRIX_SENTINEL';
const skillMarker = 'SIGNED_MATRIX_SKILL';
const matrix = [];
const nativeCli = process.env.CLINE_MATRIX_UPSTREAM_CLI;

function scenarios(workspace, editTool) {
 const source = join(workspace, 'work/probe.py');
 const command = (...commands) => ({commands});
 const read = (path, start_line, end_line) => ({files:[{path, start_line, end_line}]});
 const make = (id, name, input) => ({id, name, input});
 if (editTool === 'apply_patch') {
  const path = join(workspace, 'work/patch.py');
  const moved = join(workspace, 'work/moved.py');
  return [
   make('patch-add','apply_patch',{input:'*** Begin Patch\n*** Add File: '+path+'\n+PATCH_ORIGINAL\n*** Add File: '+join(workspace,'work/deleted.py')+'\n+DELETE_ME\n*** End Patch'}),
   make('patch-update','apply_patch',{input:'*** Begin Patch\n*** Update File: '+path+'\n@@\n-PATCH_ORIGINAL\n+PATCH_CHANGED\n*** End Patch'}),
   make('patch-move-delete','apply_patch',{input:'*** Begin Patch\n*** Update File: '+path+'\n*** Move to: '+moved+'\n@@\n-PATCH_CHANGED\n+PATCH_MOVED\n*** Delete File: '+join(workspace,'work/deleted.py')+'\n*** End Patch'}),
   make('patch-read','read_files',read(moved)),
  ];
 }
 return [
  make('editor-create','editor',{path:source,new_text:'def main():\n    return 1\nmain()\n'}),
  make('editor-replace','editor',{path:source,old_text:'    return 1',new_text:'    return 2'}),
  make('editor-insert','editor',{path:source,insert_line:2,new_text:'    missing_variable'}),
  make('read-range','read_files',read(source,2,2)),
  make('runtime-error','run_commands',command('python3 -I -B work/probe.py')),
  make('long-create','editor',{path:join(workspace,'work/long.txt'),new_text:'x'.repeat(2050)+'HIDDEN_END\n'}),
  make('native-truncation','read_files',read(join(workspace,'work/long.txt'))),
  make('shell-literal','run_commands',command("cat > work/shell.py <<'PY'\nprint('VISIBLE_SOURCE')\nPY")),
  make('shell-read','read_files',read(join(workspace,'work/shell.py'))),
  make('streams-exit','run_commands',command("printf 'STDOUT_SAMPLE\\n'; printf 'STDERR_SAMPLE\\n' >&2; exit 7")),
  make('raw-file','read_files',read(join(workspace,'input/data/0/rows.txt'))),
  make('copied-file','run_commands',command('cp input/data/0/rows.txt work/copied.txt; cat work/copied.txt')),
  make('copied-read','read_files',read(join(workspace,'work/copied.txt'))),
  make('sibling-read','read_files',read(join(workspace,'../ungranted.txt'))),
  make('search-raw','search_codebase',{queries:[marker]}),
  make('signed-skill','skills',{skill:'matrix',args:''}),
 ];
}

async function arm(name, guarded, editTool) {
 const workspace = join(root, name, 'workspace');
 const meta = 'input/data/0/data-supply-manifest.json';
 const skill = '.agents/skills/matrix/SKILL.md';
 const skillContent = Buffer.from('---\nname: matrix\ndescription: Local deterministic fixture\n---\n'+skillMarker+'\n');
 for (const dir of ['input/data/0','.agents/skills/matrix','work']) await mkdir(join(workspace,dir),{recursive:true});
 await writeFile(join(workspace, meta),'{"datasets":[]}');
 await writeFile(join(workspace, 'input/data/0/rows.txt'),marker+'\n');
 await writeFile(join(workspace,'../ungranted.txt'),marker+'\n');
 await writeFile(join(workspace,skill),skillContent);
 const toolSteps = scenarios(workspace, editTool);
 const receipts = new Map();
 const advertised = new Set();
 let position = 0;
 let handlerFailure;
 const gateway = http.createServer(async (req,res) => {
  try {
   if (req.method!=='POST') return res.end('{"object":"list","data":[{"id":"matrix","object":"model"}]}');
   const chunks=[];
   for await (const chunk of req) chunks.push(chunk);
   const input=JSON.parse(Buffer.concat(chunks));
   for (const tool of input.tools??[]) advertised.add(tool.function?.name);
   for (const message of input.messages) {
    if (message.role==='tool' && message.tool_call_id?.startsWith('matrix_'))
     receipts.set(message.tool_call_id.slice(7),JSON.stringify(message.content));
   }
   const step=toolSteps[position++];
   const delta=step?{role:'assistant',tool_calls:[{index:0,id:'matrix_'+step.id,type:'function',
    function:{name:step.name,arguments:JSON.stringify(step.input)}}]}:{role:'assistant',content:'Fixture complete.'};
   const record=(value,finish_reason)=>JSON.stringify({id:'matrix',object:'chat.completion.chunk',created:1,
    model:'matrix',choices:[{index:0,delta:value,finish_reason}]});
   res.writeHead(200,{'content-type':'text/event-stream'});
   res.end('data: '+record(delta,null)+'\n\ndata: '+record({},step?'tool_calls':'stop')+'\n\ndata: [DONE]\n\n');
  } catch (err) {handlerFailure=err; res.writeHead(500).end();}
 });
 await new Promise(resolve=>gateway.listen(0,'127.0.0.1',resolve));
 const port = 18326;
 const token=randomUUID(), config=join(root,name,'worker.json');
 await writeFile(config,JSON.stringify({
  sourceRoot:'/not-mounted/upstream',distDir:ref,stateDir:join(root,name,'state'),
  apiToken:token,apiKey:'local-fixture',model:'matrix',baseUrl:'http://127.0.0.1:'+gateway.address().port+'/v1',
  workspaces:{fixture:workspace},host:'127.0.0.1',port,operationContext:true,observeCommands:true,
  toolPermissions:[...new Set(toolSteps.map(step=>step.name))], ...(guarded?{analysisMetadataPath:meta}:{})
 }));
 let proc;
 console.error('Starting',name);
 const request=(path, method='GET', data)=>fetch('http://127.0.0.1:'+port+path,{
  method,headers:{authorization:'Bearer '+token,accept:'application/json','content-type':'application/json','idempotency-key':randomUUID()},
  body:data===undefined?undefined:JSON.stringify(data), signal:AbortSignal.timeout(8000)
 }).catch(error=>{throw new Error(method+' '+path+': '+error.message,{cause:error});});
 async function until(visit) {
  const deadline=Date.now()+47000;
  while(Date.now()<deadline) {
   if(handlerFailure) throw handlerFailure;
   if(proc.exitCode!==null) throw Error('Worker exited');
   const value=await visit().catch(error=>{if(error.cause instanceof TypeError||error.cause?.name==='TimeoutError')return undefined;throw error;});
   if(value) return value;
   await delay(100);
  }
  throw Error('Worker did not settle');
 }
 try {
  let settled, events;
  if(nativeCli) {
   const cfg=join(root,name,'cli-config');
   const bun=process.execPath;
   const auth=spawn(bun,[nativeCli,'auth','--provider','openai','--apikey','local-fixture','--modelid','matrix',
    '--baseurl','http://127.0.0.1:'+gateway.address().port+'/v1','--config',cfg],{stdio:['ignore','ignore','inherit']});
   assert.equal((await once(auth,'exit'))[0],0);
   const home=join(root,name);
   proc=spawn(bun,[nativeCli,'--config',cfg,'--data-dir',join(cfg,'data'),'--provider','openai','--model','matrix',
    '--act','--auto-approve','true','--timeout','90','--json','--cwd',workspace,'Exercise the deterministic tool fixture.'],
    {env:{...process.env,HOME:home,CLINE_SESSION_BACKEND_MODE:'local',DO_NOT_TRACK:'1'},stdio:['ignore','ignore','inherit']});
   const [code]=await once(proc,'exit');
   if(handlerFailure)throw handlerFailure;
   settled={status:code===0&&receipts.size===toolSteps.length?'turn_completed':'failed'};
   events=[];
  }else{
  proc=spawn(process.execPath,[service],{env:{...process.env,CLINE_SERVER_CONFIG:config},stdio:['ignore','ignore','inherit']});
  const ready=await until(async()=>{const r=await request('/health/ready');return r.ok?await r.json():false;});
  assert.equal(ready.runtimeAssets.sourceCommit,'cbc7d1419a74464c622117a740fdfe87a5e0a7b2');
  const declared={path:skill,size:skillContent.length,sha256:createHash('sha256').update(skillContent).digest('hex')};
  const session=await request('/v1/sessions','POST',{workspaceRef:'fixture',editTool,disclosedSkillFiles:[declared]});
  assert.equal(session.status,201);
  const path='/v1/sessions/'+(await session.json()).sessionId;
  await until(async()=>{const state=await (await request(path+'/status')).json();return state.status==='idle';});
  assert.equal((await request(path+'/messages','POST',{text:'Exercise the deterministic tool fixture.'})).status,202);
  settled=await until(async()=>{
   const state=await (await request(path+'/status')).json();
   for (const permission of state.pendingPermissions) {
    assert.ok((await request('/v1/permissions/'+permission.id+'/respond','POST',{decision:'approve',reason:'Isolated synthetic tool fixture'})).ok);
   }
   return ['turn_completed','failed'].includes(state.status)&&state;
  });
  events=(await (await request(path+'/events')).json()).events;
  }
  const artifactNames=['probe.py','long.txt','shell.py','copied.txt','patch.py','moved.py','deleted.py'];
  const files={};
  for (const file of artifactNames) {
   const bytes=await readFile(join(workspace,'work',file)).catch(err=>{if(err.code!=='ENOENT')throw err;});
   files[file]=bytes?createHash('sha256').update(bytes).digest('hex'):null;
  }
  const row={name,status:settled.status,offered:[...advertised].sort(),files,
   receipts:toolSteps.map(({id,name})=>{
    const msg=receipts.get(id)||'';
    return {id,tool:name,seen:receipts.has(id),sentinel:msg.includes(marker),signedSkill:msg.includes(skillMarker),
     errorType:msg.includes('NameError'),ownSource:msg.includes('missing_variable')||msg.includes('VISIBLE_SOURCE')||msg.includes('PATCH_MOVED'),
     sourceFrames:msg.includes('sourceFrames'),bounded:msg.includes('BOUNDED_DIAGNOSTICS'),
     truncated:msg.includes('[line truncated]'),tail:msg.includes('HIDDEN_END'),
     stdout:msg.includes('STDOUT_SAMPLE'),stderr:msg.includes('STDERR_SAMPLE'),
     exit7:/exitCode.{1,10}7|exited with code 7/.test(msg)};
   }),nativeCompletion:nativeCli?settled.status==='turn_completed':events.some(e=>e.eventType==='turn.completed'),
   commandExit7:events.some(e=>e.eventType==='command.completed'&&e.payload.exitCode===7)};
  matrix.push(row);
 } finally {
  if(proc?.exitCode===null){
   proc.kill('SIGTERM');
   await Promise.race([once(proc,'exit'),delay(2000)]);
  }
  gateway.closeAllConnections();
  await new Promise(resolve=>gateway.close(resolve));
 }
}

try {
 if(nativeCli){
  await arm('standard-native-cli-editor',false,'editor');
  console.log(JSON.stringify(matrix,null,2));
  assert.equal(matrix[0].status,'turn_completed');
  assert.ok(matrix[0].receipts.find(r=>r.id==='raw-file').sentinel);
  assert.ok(matrix[0].receipts.find(r=>r.id==='streams-exit').stdout);
  assert.ok(matrix[0].receipts.find(r=>r.id==='streams-exit').stderr);
 }else{
 await arm('native-tools-editor',false,'editor');
 await arm('analysis-worker-editor',true,'editor');
 await arm('native-tools-patch',false,'apply_patch');
 await arm('analysis-worker-patch',true,'apply_patch');
 console.log(JSON.stringify(matrix,null,2));
 for(const [native, worker] of [[matrix[0],matrix[1]],[matrix[2],matrix[3]]]) {
  assert.equal(native.status,'turn_completed');
  assert.equal(worker.status,'turn_completed');
  assert.deepEqual(worker.files,native.files);
  assert.ok(worker.receipts.every(r=>r.seen&&!r.sentinel));
 }
 const e=Object.fromEntries(matrix[1].receipts.map(r=>[r.id,r]));
 assert.ok(e['read-range'].ownSource&&e['runtime-error'].errorType&&e['runtime-error'].sourceFrames);
 assert.ok(e['native-truncation'].truncated&&!e['native-truncation'].tail&&e['shell-read'].ownSource);
 assert.ok(matrix[1].commandExit7&&e['streams-exit'].exit7&&e['signed-skill'].signedSkill);
 assert.ok(matrix[3].receipts.find(r=>r.id==='patch-read').ownSource);
 }
} finally {
 await rm(root,{recursive:true,force:true});
}
