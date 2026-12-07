// Run in the unmodified pinned upstream image with Bun and an isolated network.
import assert from 'node:assert/strict';
import http from 'node:http';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {createCompactionStateAwarePrepareTurn, createContextCompactionPrepareTurn} from '/build/cline/sdk/packages/core/src/extensions/context/compaction.ts';

const recent='RECENT_CONTEXT_SENTINEL';
const original='ORIGINAL_INSTRUCTION_SENTINEL';
const messages = [{role:'user',content:original}];
for (let i=0;i<24;i++) {
 messages.push({role:'assistant',content:'History block '+i+' item '.repeat(220)});
 messages.push({role:'user',content:'Continue with '+i});
}
messages.push({role:'assistant',content:recent});
const bytes=x=>Buffer.byteLength(JSON.stringify(x));
const snapshot=bytes(messages);
let calls=0;
const responses=[];
const broker=process.env.CLINE_COMPACTION_BROKER_SOCKET;
const server=http.createServer(async(req,res)=>{
 const input=[];
 for await (const part of req) input.push(part);
 calls++;
 const body=Buffer.concat(input);
 const record={requestBytes:body.length};
 responses.push(record);
 if(broker){
  const proxy=http.request({socketPath:broker,path:'/compaction',method:'POST',headers:{
   'content-type':'application/json','content-length':body.length
  }},upstream=>{
   const parts=[];
   res.writeHead(upstream.statusCode,{'content-type':upstream.headers['content-type']??'text/event-stream'});
   upstream.on('data',piece=>{parts.push(piece);res.write(piece);});
   upstream.on('end',()=>{
    for(const line of Buffer.concat(parts).toString().split('\n')){
     if(!line.startsWith('data: {'))continue;
     const payload=JSON.parse(line.slice(6));
     if(payload.usage)record.usage=payload.usage;
    }
    res.end();
   });
  });
  proxy.on('error',()=>res.writeHead(502).end());
  proxy.end(body);
  return;
 }
 const chunk=(delta,finish_reason,usage)=>JSON.stringify({id:'local',object:'chat.completion.chunk',
  created:1,model:'matrix',choices:[{index:0,delta,finish_reason}],...(usage?{usage}:{})});
 res.writeHead(200,{'content-type':'text/event-stream'});
 res.end('data: '+chunk({role:'assistant',content:'## Goal\n'+original+'\n## Next\nContinue.'},null)+'\n\ndata: '
  +chunk({},'stop',{prompt_tokens:6000,completion_tokens:20,total_tokens:6020})+'\n\ndata: [DONE]\n\n');
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
const stateDir=await mkdtemp('/tmp/cline-compaction-matrix-');
const baseUrl='http://127.0.0.1:'+server.address().port+'/v1';
const input={agentId:'a',conversationId:'s',parentAgentId:null,iteration:2,abortSignal:new AbortController().signal,
 systemPrompt:'Retain task and recent context.',tools:[],messages,apiMessages:messages,
 model:{id:'matrix',provider:'openai-compatible',info:{id:'matrix',maxInputTokens:32000}}};
function setup(strategy, mode) {
 return createContextCompactionPrepareTurn({providerId:'openai-compatible',modelId:'matrix',apiKey:'local',
  providerConfig:{providerId:'openai-compatible',modelId:'matrix',apiKey:'local',baseUrl},
  compaction:{enabled:true,strategy,preserveRecentTokens:200},logger:undefined},{mode});
}
try {
 const output=[];
 for(const [name,strategy,mode] of [
  ['automatic-default','agentic','auto'],
  ['manual-early','agentic','manual'],
  ['manual-basic','basic','manual']
 ]) {
  const before=calls;
  const stateFile=join(stateDir,name+'.json');
  const run=createCompactionStateAwarePrepareTurn({compact:setup(strategy,mode),
   prepareApiMessages:async msgs=>msgs,saveState:(state,source)=>{
    assert.equal(bytes(source),snapshot);
    return writeFile(stateFile,JSON.stringify(state));
   }});
  const result=await run(input);
  const next=result?.messages??messages;
  let freshReplayWithNewTail;
  if(result){
   const state=JSON.parse(await readFile(stateFile,'utf8'));
   const fresh=createCompactionStateAwarePrepareTurn({getState:()=>state,prepareApiMessages:async msgs=>msgs});
   const tail=[...messages,{role:'user',content:'NEW_USER_TAIL'}];
   const restored=await fresh({...input,messages:tail,apiMessages:tail});
   freshReplayWithNewTail=JSON.stringify(restored?.messages).includes('NEW_USER_TAIL')
    &&JSON.stringify(restored?.messages).includes(recent)&&bytes(restored.messages)<bytes(tail);
   assert.equal(freshReplayWithNewTail,true);
  }
  output.push({name,strategy,mode,compacts:!!result,sourceBytes:snapshot,projectedBytes:bytes(next),
   providerRequests:calls-before,providerRequestsObserved:responses.slice(before),
   freshReplayWithNewTail,
   originalPresent:JSON.stringify(next).includes(original),recentPresent:JSON.stringify(next).includes(recent)});
 }
 console.log(JSON.stringify({fixture:'synthetic history',summaryUsageEmulated:!broker,output},null,2));
 assert.equal(output[0].compacts,false);
 assert.equal(output[1].providerRequests,1);
 assert.equal(output[2].providerRequests,0);
 assert.equal(output[1].recentPresent,true);
 assert.equal(output[2].recentPresent,true);
 if(broker)assert.ok(output[1].providerRequestsObserved[0]?.usage?.total_tokens>0);
 assert.equal(bytes(messages),snapshot);
} finally {
 server.closeAllConnections();
 await new Promise(resolve=>server.close(resolve));
 await rm(stateDir,{recursive:true,force:true});
}
