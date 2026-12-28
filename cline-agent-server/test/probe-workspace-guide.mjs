/** Linux-only native integration probe. Run with the pinned binary and --network none. */
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';

import {analyzeCommand,submitAnalysis} from '../src/analysis-command.mjs';
const executable = process.argv[2];
assert(executable);
import {installAnalysisGuide} from '../src/workspace-guide.mjs';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';
import {modelReceipt} from '../src/model-receipt.mjs';
import {readFile,stat} from 'node:fs/promises';
import {createHash} from 'node:crypto';
const html=process.argv[3]==='html';
const config={openCodeOciShell:true,analysisStarter:true,coreUid:10001,
  analysisMetadataPath:'input/data/2/data-supply-manifest.json',toolPermissions:['editor','read_files','python_execute','skills'],
  ...(html?{chartOutputMode:'HTML_JS',deliveryRules:[{type:'REPORT',directory:'output',formats:['html']}]}:{})};
const cap=openCodeWorkerPermissions(config,'runtime-analysis');
const workspace='/workspace';
await mkdir(workspace+'/input/data/2',{recursive:true});
await writeFile(join(workspace,config.analysisMetadataPath),JSON.stringify({
  schemaVersion:'native-data-supply-inventory.v1',workspaceGuide:{version:1,initialLimit:7},datasets:[]}));
const steps=[];
await installAnalysisGuide(workspace,config,cap,e=>steps.push(e));
assert.deepEqual(steps.map(e=>e.guideState),['STARTED','VERIFIED']);
const path=join(workspace,'AGENTS.md');
assert.equal((await stat(path)).mode & 0o777,0o440);
process.setgroups([]);process.setgid(10001);process.setuid(10001);
const guide=(await readFile(path,'utf8')).trim();
assert.equal(guide.includes('runtime_python_frontend_generate_report'),html);
assert.match(guide,/second identical query/);
assert.match(guide,/Analysis SDK first/);
assert.match(guide,/three distinct corrections/);
const expected=createHash('sha256').update(guide).digest('hex');
assert.equal(steps[1].guideHash,expected);
assert.equal(steps[1].guideText,guide);
let verified=0;
const root = await mkdtemp(join(tmpdir(),'analysis-probe-'));
const profile = join(root,'profile'), configFile = join(root,'config.json');
const server = createServer(async (req,res) => {
  const bytes = [];
  for await (const part of req) bytes.push(part);
  const body = JSON.parse(Buffer.concat(bytes));
  const r=modelReceipt({body,request:JSON.stringify(body),model:'fixture',emit:(type,data)=>{
    if(type==='model.request.completed' && data.requestContext.analysisGuideCount){
      assert.equal(data.requestContext.analysisGuideCount,1);
      assert.equal(data.requestContext.analysisGuideSha256,expected);
      verified++;
    }
  }});
  r.finish({httpStatus:200});
  const interrupted=false,call=null,delta={role:'assistant',content:'Done'};
  const chunk = (delta,finish_reason=null) => 'data: '+JSON.stringify({
    id:'probe',object:'chat.completion.chunk',created:1,model:'fixture',choices:[{index:0,delta,finish_reason}]
  })+'\n\n';
  res.writeHead(200,{'content-type':'text/event-stream'});
  res.end(chunk(delta)+chunk({},interrupted?'length':call?'tool_calls':'stop')+'data: [DONE]\n\n');
});
try {
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  await mkdir(profile);
  await writeFile(configFile,JSON.stringify({
    providers:{fixture:{name:'Fixture',env:['RUNTIME_OPENCODE_LOCAL'],
      package:'@opencode/ai/providers/openai-compatible',
      settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
      models:{fixture:{limit:{context:1000000,output:4096}}}}},
    ...cap.review,
    commands:{analyze:analyzeCommand},
    shell:'/bin/sh',permissions:['*','edit','read','runtime_python_execute'].map(action=>({action,resource:'*',effect:action==='*'?'deny':'allow'}))
  }));
  const signal = AbortSignal.timeout(30000);
  const native = await startOpenCodeNative({executable,workspace,profile,configFile,signal,localCredential:'a'.repeat(64)});
  try {
    const api = new OpenCodeSessionApi(native.request);
    const id = 'ses_analysis_probe';
    await api.create({id,title:'Probe',model:{id:'fixture',providerID:'fixture'}},signal);
    if(html)await api.prompt(id,{id:'msg_analysis_probe',text:'Synthetic probe'},signal);
    else {
      const message=await submitAnalysis(api,id,'Synthetic probe',signal);
      assert.equal((await api.message(id,message,signal)).data.type,'user');
    }
    await api.wait(id,signal);
    assert.equal((await api.status(id,signal)).data.outcome,'succeeded');
    assert.ok(verified>0);
    console.log({html,verified,expected});
  } finally { await native.close(); }
} finally {
  server.close();
  await rm(root,{recursive:true,force:true});
}
