import test from 'node:test';
import assert from 'node:assert/strict';
import {emptyExecutionBudget,emptyExecutionFeedback} from '../src/opencode-analysis/empty-results.mjs';
import plugin from '../src/opencode-analysis/index.mjs';

function turn(n, content='[]') {
  const id='call_'+n;
  return [{role:'assistant',content:null,tool_calls:[{id,type:'function',function:{name:'execute',arguments:JSON.stringify({code:String(n)})}}]},
    {role:'tool',tool_call_id:id,content}];
}
const history=n=>Array.from({length:n},(_,i)=>turn(i)).flat();
function event(sessionID='main',text='[]'){
  return {tool:'execute',sessionID,status:'completed',input:{code:'return []'},result:{content:[{type:'text',text}]}};
}
test('empty tool result feedback is session scoped, factual and free of source or credentials',()=>{
  const observe=emptyExecutionFeedback(()=>({id:'main',resources:['document_search'],secret:'private'}));
  for (const id of ['main','child']) {
    for(let n=1;n<=3;n++){
      observe.request({sessionID:id});
      const e=event(id);
      observe(e);
      const text=e.result.content[0].text;
      if(n<3 && id==='child')assert.equal(text,'[]');
      else{
        assert.match(text,/consecutiveEmptyResults/);
        if(id==='main')assert.match(text,/runtime_direct_document_search/);
        assert.equal(text.includes('document_search'),id==='main');
        assert.doesNotMatch(text,/private|return/);
      }
    }
  }
  observe(event('main','[1]'));
  const next=event();observe(next);assert.match(next.result.content[0].text,/consecutiveEmptyResults":1/);
});
test('analysis plugin reports empty progress and broker recognizes the same outputs',async()=>{
  const hooks={};
  const api={hook:(k,f)=>hooks[k]=f};
  await plugin.setup({tool:api,session:api});
  const messages=[],worker={},guard=emptyExecutionBudget();
  for(let i=1;i<=12;i++){
    await hooks['model.request']({sessionID:'main'});
    const e=event();
    await hooks['execute.after'](e);
    messages.push(...turn(i,e.result.content[0].text));
    assert.equal(guard.exhausted(worker,messages),i===12);
  }
});
test('separate empty wrappers count, resource dispatch and other activity break the streak',()=>{
  const g=emptyExecutionBudget(), w={},rows=history(12);
  assert.equal(g.exhausted(w,rows),true);
  assert.deepEqual(g.diagnostics(rows),{wrapper:'execute',output:'EMPTY_ARRAY',resourceDispatch:'NOT_OBSERVED',
    consecutiveTurns:12,firstCallId:'call_0',lastCallId:'call_11'});
  g.dispatched(w);
  assert.equal(g.exhausted(w,rows),false);
  assert.equal(g.exhausted(w,rows),false);
  assert.equal(g.exhausted({},rows),true);
  const tail=history(24).slice(24);
  assert.equal(g.exhausted(w,[...rows,...tail.slice(0,-2)]),false);
  assert.equal(g.exhausted(w,[...rows,...tail]),true);
  for(const change of [
    a=>a[11].content='[1]',a=>a[11].content='error',a=>a[11].tool_call_id='other',
    a=>a[10].tool_calls[0].function.name='read',a=>a[10].content='progress',
    a=>a[10].tool_calls.push(a[10].tool_calls[0]),a=>a.splice(10,0,{role:'user',content:'continue'}),
    a=>a.splice(10,2,...turn(0))]){
    const list=history(12);change(list);
    assert.equal(g.exhausted({},list),false);
  }
});

test('one parallel batch does not generate a streak or carry over into later turns',()=>{
  const observe=emptyExecutionFeedback(()=>undefined);
  for (const width of [14,1,1]) {
    observe.request({sessionID:'main'});
    for(let n=0;n<width;n++){
      const e=event();observe(e);
      assert.equal(e.result.content[0].text,'[]');
    }
  }
});

test('isolated relay only records matching Code Mode channels and granted tool replies',{skip:process.getuid?.()!==0},async()=>{
  const {resourceChannel,observeResource}=await import('../src/opencode-analysis/resource-receipts.mjs');
  const {EventEmitter}=await import('node:events');
  const {mkdtempSync,readFileSync,rmSync}=await import('node:fs');
  const root=mkdtempSync('/tmp/receipts-');
  const path=root+'/config';
  const channel=resourceChannel(path,process.getgid(),['document_search']);
  try{
    const send=(key,name)=>{
      const req=new EventEmitter(),upstream=new EventEmitter(),reply=new EventEmitter();
      observeResource(key,req,upstream);
      req.emit('data',Buffer.from(JSON.stringify({method:'tools/call',params:{name,arguments:{query:'private-input'}}})));
      req.emit('end');
      reply.statusCode=200;
      upstream.emit('response',reply);
      reply.emit('data',Buffer.from(JSON.stringify({result:{content:[{type:'text',text:'empty'}]}})));
      reply.emit('end');
    };
    {
      const req=new EventEmitter(),upstream=new EventEmitter(),reply=new EventEmitter();
      observeResource(channel.key,req,upstream);
      req.emit('data',Buffer.from(JSON.stringify({method:'tools/list'})));
      req.emit('end');
      reply.statusCode=200;
      upstream.emit('response',reply);
      const tools=[{name:'not_granted'},{name:'document_search',inputSchema:{
        required:['query'],properties:{query:{type:'string',default:'private-input'}}}}];
      reply.emit('data',Buffer.from(JSON.stringify({result:{tools}})));
      reply.emit('end');
      const inventory=JSON.parse(readFileSync(path+'.resource-receipts','utf8'));
      assert.equal(inventory.sequence,0);
      assert.deepEqual(inventory.catalog,[{name:'document_search',params:['query:string']}]);
    }
    send('different','document_search');
    send(channel.key,'not_granted');
    send(channel.key,'document_search');
    const raw=readFileSync(path+'.resource-receipts','utf8');
    assert.doesNotMatch(raw,/private-input|not_granted/);
    const {sequence,receipts}=JSON.parse(raw);
    assert.equal(sequence,1);
    assert.equal(receipts[0].state,'RETURNED');
    assert.equal(receipts[0].tool,'document_search');
    send(channel.key,'document_search');
    const second=JSON.parse(readFileSync(path+'.resource-receipts','utf8')).receipts[1];
    assert.deepEqual(second.replay,{previousSequence:1,identicalPayload:true});
    assert.equal(second.requestKey,undefined);
    assert.equal(second.payloadKey,undefined);
  }finally{
    channel.close();
    rmSync(root,{recursive:true});
  }
});

test('resource observations retain source semantics, not inferred from []',async()=>{
  const {resourceReceipt}=await import('../src/opencode-analysis/resource-receipts.mjs');
  function receipt(status,data){
    const content=[{type:'text',text:JSON.stringify(data)}];
    return resourceReceipt('x',status,Buffer.from(JSON.stringify({result:{content}})));
  }
  assert.equal(receipt(403,{}).outcome,'ACCESS_DENIED');
  assert.equal(receipt(400,{}).outcome,'INVALID_ARGUMENT');
  assert.equal(receipt(200,[]).outcome,'RETURNED');
  const empty=receipt(200,{dataObservation:{status:'EMPTY_RESULT',returnedRowCount:0}});
  assert.equal(empty.outcome,'EMPTY_RESULT');
  assert.equal(empty.rows,0);
  assert.equal(receipt(200,{dataObservation:{status:'DATE_MISMATCH'}}).outcome,'DATE_MISMATCH');
});
test('only observed granted signatures, no phantom direct aliases in Code Mode',()=>{
  const observe=emptyExecutionFeedback(()=>({id:'main',resources:['x'],directAlias:false}),
    ()=>({catalog:[{name:'x',params:['arg:string']},{name:'hidden'}]}));
  const e=event();observe(e);
  assert.match(e.result.content[0].text,/arg:string/);
  assert.doesNotMatch(e.result.content[0].text,/hidden|runtime_direct/);
});

test('flat MCP pages preserve pagination, data status and visible counts before clipping',async()=>{
  const {resourceReceipt}=await import('../src/opencode-analysis/resource-receipts.mjs');
  const view=data=>resourceReceipt('x',200,Buffer.from(JSON.stringify({result:{content:[{type:'text',text:JSON.stringify(data)}]}})));
  const empty=view({items:[],count:0,offset:0,metadata:'x'.repeat(4000)});
  assert.equal(empty.truncated,true);
  assert.equal(empty.outcome,'EMPTY_RESULT');
  assert.equal(empty.page.rows,0);
  assert.equal(view({items:[],offset:10,count:0}).outcome,'EMPTY_PAGE');
  assert.equal(view({items:[],count:0,complete:false}).outcome,'EMPTY_PAGE');
  assert.equal(view({items:[],count:0,status:'NO_DIRECTORY_MATCH'}).outcome,'NO_DIRECTORY_MATCH');
  assert.equal(view({items:[{}],count:23}).page.rows,1);
  assert.equal(view({items:[{}],count:23}).page.reportedCount,23);
  assert.equal(view({items:[],hits:[{}]}).page,undefined);
});

test('pagination diagnostics compare actual rows within one scope only',async()=>{
  const {pageHistory}=await import('../src/opencode-analysis/resource-receipts.mjs');
  const observe=pageHistory();
  const read=(offset,items,filter='a')=>observe('t',{filter,offset},{offset,next_offset:offset+items.length,items});
  assert.equal(read(10,[1,2,3]).previousOffset,undefined);
  const overlap=read(9,[2,2,3]);
  assert.equal(overlap.matchingPreviousRows,2);
  assert.equal(overlap.unmatchedRows,1);
  assert.equal(overlap.previousOffset,10);
  assert.equal(overlap.nextOffset,12);
  assert.equal(read(9,[2,2,3],'b').previousOffset,undefined);
  assert.equal(observe('t',{offset:1},{offset:9,items:[2]}),undefined);
  assert.equal(observe('t',{}, {items:[2]}),undefined);
});

test('large combined receipts retain all dispatch outcomes under the byte limit',async()=>{
  const {receiptProjection,resourceReceipt}=await import('../src/opencode-analysis/resource-receipts.mjs');
  const w={sequence:0,receipts:[]};
  const projection=receiptProjection(()=>w);
  projection.begin();
  for(let i=0;i<12;i++){
    const text=JSON.stringify({count:1,items:['数据'.repeat(1500)]});
    const raw=Buffer.from(JSON.stringify({result:{content:[{type:'text',text}]}}));
    w.receipts.push({...resourceReceipt('t'+i,i===0?403:200,raw),sequence:++w.sequence});
  }
  const e=event();
  assert.equal(projection.project(e),true);
  const report=JSON.parse(e.result.content[0].text.split('] ').at(-1));
  assert.equal(report.omitted,0);
  assert.equal(report.receipts.length,12);
  assert.equal(report.receipts[0].outcome,'ACCESS_DENIED');
  assert.equal(report.receipts[1].page.rows,1);
  assert.equal(report.receipts[1].payloadKind,'JSON_OBJECT');
  assert.ok(Buffer.byteLength(JSON.stringify(report.receipts))<=8192);
});

test('observed inventory never suggests direct aliases missing from the live listing',()=>{
  const observe=emptyExecutionFeedback(()=>({id:'main',resources:['one','two']}),
    ()=>({catalog:[{name:'one',params:[]},{name:'notGranted',params:[]}]}));
  const e=event();observe(e);
  const info=JSON.parse(e.result.content[0].text.split('] ').at(-1));
  assert.deepEqual(info.directTools,['runtime_direct_one']);
  assert.deepEqual(info.listed,['one']);
  assert.equal(info.catalogState,'OBSERVED');
});
test('resource errors distinguish unavailable replies and access failures',async()=>{
  const {resourceReceipt}=await import('../src/opencode-analysis/resource-receipts.mjs');
  const read=result=>resourceReceipt('t',200,Buffer.from(JSON.stringify({result})));
  assert.equal(read({content:[]}).state,'UNCONFIRMED');
  const denied=read({isError:true,content:[{type:'text',text:JSON.stringify({errorCode:'INTERNET_NOT_AUTHORIZED'})}]});
  assert.equal(denied.outcome,'ACCESS_DENIED');
  assert.equal(denied.errorCode,'INTERNET_NOT_AUTHORIZED');
});

test('caught wrapper errors expose real scoped alternatives without changing permission or normal results',()=>{
  const grant={id:'main',resources:['web_fetch'],directAlias:true,deniedNative:['webfetch']};
  const observe=emptyExecutionFeedback(()=>grant,()=>({catalog:[{name:'web_fetch'},{name:'outside'}]}));
  const caught='Logs:\n'+JSON.stringify({error:'ReferenceError: Unknown identifier'});
  for(const output of [caught,'Error: Permission denied: webfetch']){
    const e=event('main',output);
    observe(e);
    const text=e.result.content[0].text;
    assert.ok(text.startsWith(output));
    assert.match(text,/REPORTED_ERROR/);
    assert.match(text,/runtime_direct_web_fetch/);
    assert.match(text,/deniedNative.*webfetch/);
    assert.doesNotMatch(text,/outside/);
  }
  for(const [id,value,projected] of [['other',caught,false],['main',caught,true],['main','{"result":1}',false]]){
    const e=event(id,value);observe(e,projected);
    assert.equal(e.result.content[0].text,value);
  }
  grant.directAlias=false;
  const e=event('main',caught);observe(e);
  assert.doesNotMatch(e.result.content[0].text,/runtime_direct/);
});

test('confirmed empty history is scoped and reset on data, unknown and later pages never imply absence',async()=>{
  const {pageHistory}=await import('../src/opencode-analysis/resource-receipts.mjs');
  const observe=pageHistory(),empty={items:[],count:0,offset:0};
  const n=(args={},value=empty)=>observe('t',args,value)?.emptyResponsesForInput;
  assert.equal(n(),1);
  assert.equal(n(),2);
  assert.equal(n({filter:'x'}),1);
  assert.equal(n({}, {items:[1],count:1}),undefined);
  assert.equal(n(),1);
  for(const delta of [{count:1},{offset:2},{next_offset:1},{success:false},{truncated:true},{errorCode:'ACCESS_DENIED'}])
    assert.equal(n({},{...empty,...delta}),undefined);
});
