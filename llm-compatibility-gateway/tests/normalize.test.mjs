import assert from 'node:assert/strict';
import test from 'node:test';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {Observation} from '../dist/server/protocol-observation.js';

const schema={type:'object',properties:{active:{type:'boolean'},count:{type:'integer',minimum:0,maximum:100},ratio:{type:'number'},code:{type:'string'}},required:['active'],additionalProperties:false};
const tool=parameters=>({type:'function',function:{name:'lookup',parameters}});
const call=args=>'<tool_call>'+JSON.stringify({name:'lookup',arguments:args})+'</tool_call>';
function run(raw,{format='adaptive',parameters=schema,stream=false,finish='stop',request={}}={}){
  const parser=new ResponseProtocol({tools:format,allowToolText:true},{tools:[tool(parameters)],...request});
  const obs=new Observation(format);
  const key=stream?'delta':'message';
  function push(content,finish_reason){
    const frame={choices:[{index:0,[key]:{content},finish_reason}]};
    return obs.normalize(frame,stream,()=>parser.normalize(frame,stream)).choices[0][key];
  }
  if(stream)for(const c of raw)assert.equal(push(c,null).tool_calls,undefined);
  const out=push(stream?'':raw,finish);
  parser.assertFinished();
  return {args:out.tool_calls.map(c=>JSON.parse(c.function.arguments)),stats:obs.summary(true)};
}
for(const stream of [false,true]) {
  test('adaptive normalizes only declared scalar strings after native decoding, stream='+stream,()=>{
    const raw=call({active:'False',count:'42',ratio:'0.25',code:'00042'});
    const {args,stats}=run(raw,{stream});
    assert.deepEqual(args,[{active:false,count:42,ratio:0.25,code:'00042'}]);
    assert.equal(stats.normalizedCalls,1);
    assert.equal(run(call({active:true,code:'false'}),{stream}).stats.normalizedCalls,undefined);
    const xml='<tool_call>\n<function=lookup>\n<parameter=active>\nTRUE\n</parameter>\n</function>\n</tool_call>';
    assert.deepEqual(run(xml,{stream}).args,[{active:true}]);
    const glm='<tool_call>lookup<arg_key>active</arg_key><arg_value>False</arg_value></tool_call>';
    assert.deepEqual(run(glm,{stream}).args,[{active:false}]);
  });
  test('bad envelope, duplicate, denied or incomplete calls never escape, stream='+stream,()=>{
    const raw=call({active:'false'});
    for(const text of [raw.slice(0,-1),raw+raw.slice(0,-1),raw+call({active:false}),
       raw+call({active:'yes'}),raw.replace('lookup','unknown'),'Example: '+raw,
       raw.replace('"active":','"active":true,"active":')]){
      assert.throws(()=>run(text,{stream}),{code:'upstream_protocol_error'});
    }
    for(const request of [{tools:[]},{tool_choice:'none'},{tool_choice:{type:'function',function:{name:'other'}}}])
      assert.throws(()=>run(raw,{stream,request}),{code:'upstream_protocol_error'});
    assert.throws(()=>run(raw+call({active:true}),{stream,request:{parallel_tool_calls:false}}),/parallel/);
    assert.throws(()=>run(raw,{stream,finish:'length'}),{code:'upstream_protocol_error'});
    assert.throws(()=>run(raw+call({active:false}),{stream}),/duplicate/);
  });
}
test('reject ambiguous spelling, ambiguous schemas and failed post-conversion constraints',()=>{
  for(const args of [{active:'1'},{active:' true '},{active:'yes'},{active:1},{active:null},{active:'false',extra:'1'},
    {count:'1'},...['00','-0','1e2','+1','0.1','101','-1','9007199254740992'].map(count=>({active:'true',count})),
    ...['NaN','Infinity','1.2.3','0.1234567890123456789'].map(ratio=>({active:'true',ratio}))])
    assert.throws(()=>run(call(args)),{code:'upstream_protocol_error'});
  const raw=call({active:'false'});
  for(const spec of [{type:['boolean','null']},{type:'boolean',enum:[true]},{type:'boolean',oneOf:[{type:'boolean'}]}])
    assert.throws(()=>run(raw,{parameters:{...schema,properties:{active:spec}}}),/schema/);
  assert.throws(()=>run(raw,{parameters:{...schema,allOf:[{type:'object'}]}}),/schema/);
  for(const format of ['qwen-json','qwen25','field-auto'])assert.throws(()=>run(raw,{format}),/schema/);
});
test('explicit DSML string types and standard calls stay outside native coercion',async()=>{
  const {render}=await import('../replay/business.mjs');
  const raw=render('deepseek-v4',[['lookup',{active:'False'}]]);
  assert.throws(()=>run(raw),/schema/);
  const parser=new ResponseProtocol({tools:'adaptive',reasoning:'prefilled-think'},{tools:[tool(schema)]});
  const fn={name:'lookup',arguments:'{"active":"False"}'};
  const message={tool_calls:[{id:'call_1',type:'function',function:fn}]};
  assert.throws(()=>parser.normalize({choices:[{index:0,message,finish_reason:'tool_calls'}]},false),/schema/);
  assert.equal(fn.arguments,'{"active":"False"}');
});
test('capture and offline replay preserve a count without argument values',async()=>{
  const {HistoryCapture}=await import('../dist/server/history-capture.js');
  const {diagnoseRecord}=await import('../dist/server/replay-package.js');
  const request={tools:[tool(schema)],stream:false,messages:[]};
  const protocol={tools:'adaptive'};
  const capture=new HistoryCapture(Buffer.alloc(32),'sample',request);
  capture.start(request,protocol);
  const raw=call({active:'false',code:'PRIVATE'});
  const frame={choices:[{index:0,message:{content:raw},finish_reason:'stop'}]};
  const obs=new Observation('adaptive');
  const parser=new ResponseProtocol(protocol,request);
  capture.raw(frame,false);
  capture.output(obs.normalize(frame,false,()=>parser.normalize(frame,false)),false);
  const row=capture.finish(crypto.randomUUID(),'internal',undefined,undefined,{status:200,revision:1,protocolStats:obs.summary(true)});
  const report=diagnoseRecord(row);
  assert.equal(report.normalizedCalls,1);
  assert.equal(report.results[0].matches,true);
  assert.doesNotMatch(JSON.stringify(row),/PRIVATE|lookup|active/);
});
