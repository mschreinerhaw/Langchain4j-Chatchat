// Reconstructed from a screenshot. No production request, file access or tool execution.
import assert from 'node:assert/strict';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {render,declarations} from './business.mjs';
import {identify} from '../dist/server/protocol-observation.js';
const expected=['5/data-supply-manifest.json','1/source-1.jsonl','2/source-1-context.json']
  .map(s=>['read',{path:'input/data/'+s}]);
const json=expected.map(([,args])=>'<tool_call>\n{ "name" : "read" , "arguments" : { "path" : "'+args.path+'" }}\n</tool_call>').join('\n');
const dsml=render('deepseek-v4',expected);
const tools=declarations(expected);
const mode='deepseek-v4-json';
function play(text,parser=mode,width=0,request={tools},finish='stop',allowToolText=false,reasoning=undefined){
  const protocol=new ResponseProtocol({tools:parser,allowToolText,reasoning},request);
  const calls=[],ids=new Set();
  let content='',reason='';
  const push=(fragment,end)=>{
    const item={content:fragment};
    const frame={index:0,[width?'delta':'message']:item,finish_reason:end?finish:null};
    protocol.normalize({choices:[frame]},!!width);
    content+=item.content??'';
    reason+=item.reasoning_content??'';
    if(!end)assert.equal(item.tool_calls,undefined);
    for(const call of item.tool_calls??[]){
      assert.equal(frame.finish_reason,'tool_calls');
      assert.ok(call.id&&!ids.has(call.id));
      ids.add(call.id);
      if(width)assert.equal(call.index,calls.length);
      calls.push([call.function.name,JSON.parse(call.function.arguments)]);
    }
  };
  if(width)for(let i=0;i<text.length;i+=width)push(text.slice(i,i+width),false);
  push(width?'':text,true);
  protocol.assertFinished();
  return {calls,content:content.trim(),reason};
}
assert.equal(identify(json),'qwen-json');
assert.equal(play(json,'openai').content,json);
assert.throws(()=>play(json,'deepseek-v4'),{code:'upstream_protocol_error'});
assert.deepEqual(play(json,'qwen-json').calls,expected);
for(const width of [0,1,2,7,13,97,999]){
  for(const text of [json,dsml]){
    for(const lead of ['','<think>checking</think>']){
      assert.deepEqual(play(lead+text,mode,width),{calls:expected,content:'',reason:lead?'checking':''});
    }
  }
  for(const bad of [json.slice(0,-2),json+'\n'+json,json+dsml,dsml+json,json.replace('read','missing'),
    json.replace('"path"','"path":"duplicate","path"')]){
    assert.throws(()=>play(bad,mode,width),{code:'upstream_protocol_error'});
  }
  for(const request of [{tools:[]},{tools,parallel_tool_calls:false},{tools,tool_choice:'none'},
    {tools:declarations([['read',{filePath:'test'}]])}]){
    assert.throws(()=>play(json,mode,width,request),{code:'upstream_protocol_error'});
  }
  assert.throws(()=>play(json,mode,width,{tools},'length'),{code:'upstream_protocol_error'});
  assert.equal(play('```\n'+json+'\n```',mode,width).calls.length,0);
  assert.equal(play('plain text',mode,width).content,'plain text');
}
const standard={choices:[{index:0,message:{content:null,tool_calls:[{id:'call_1',type:'function',function:{name:'read',arguments:'{"path":"one"}'}}]},finish_reason:'tool_calls'}]};
assert.deepEqual(new ResponseProtocol({tools:mode},{tools}).normalize(structuredClone(standard),false),standard);
// A stream without finish_reason never commits a tool, even for a complete XML block.
const cut=new ResponseProtocol({tools:mode},{tools});
const delta={content:json};
cut.normalize({choices:[{index:0,delta,finish_reason:null}]},true);
assert.equal(delta.tool_calls,undefined);
assert.ok(!delta.content?.includes('tool_call'));
assert.throws(()=>cut.assertFinished(),{code:'upstream_protocol_error'});
// Adjacent choices must not share the selected decoder.
const parallel=new ResponseProtocol({tools:mode},{tools});
for (const [index,text] of [json,dsml].entries()){
  const frame={index,delta:{content:text.slice(0,3)},finish_reason:null};
  parallel.normalize({choices:[frame]},true);
  assert.equal(frame.delta.tool_calls,undefined);
}
for(const [index,text] of [json,dsml].entries()){
  const frame={index,delta:{content:text.slice(3)},finish_reason:'stop'};
  parallel.normalize({choices:[frame]},true);
  assert.deepEqual(frame.delta.tool_calls.map(c=>[c.function.name,JSON.parse(c.function.arguments)]),expected);
}
parallel.assertFinished();
const intro="The user wants me to analyze an Excel file attachment. Let me start by understanding the workspace structure, the data manifest, and the source context. Then I'll work with the actual Excel file.\nLet me begin by reading the data supply manifest and the source context to understand what data is available.\n";
const read=expected.slice(0,2).map(([name,args])=>[name,{path:'/workspace/'+args.path}]);
const xml=render('qwen',read);
const auto=(raw,width=0)=>play(raw,'field-auto',width,{tools},'stop',true);
for(const width of [0,1,2,3,5,11,12,13,17,32,89,301,999]){
  for(const [raw,calls] of [[xml,read],[json,expected],[dsml,expected]]){
    assert.deepEqual(auto(intro+raw,width),{calls,content:intro.trim(),reason:''});
    assert.deepEqual(auto('<think>checking</think>'+raw,width),{calls,content:'',reason:'checking'});
    assert.throws(()=>play(intro+raw,'field-auto',width),{code:'upstream_protocol_error'});
  }
  for(const pre of ['I\'ll inspect "report.xlsx" using `read`.\n\n','x0\'x1 x2 "x3.x4" x5 `read`.\n\n']){
    assert.deepEqual(auto(pre+json,width),{calls:expected,content:pre.trim(),reason:''});
  }
  // Independent synthetic continuation. No missing customer data is inferred.
  const prefilled='checking</think>\n\nInspecting inputs.\n'+xml;
  assert.deepEqual(play(prefilled,'field-auto',width,{tools},'stop',true,'prefilled-think'),
    {calls:read,content:'Inspecting inputs.',reason:'checking'});
  assert.throws(()=>play(prefilled,'field-auto',width,{tools},'stop',false,'prefilled-think'),{code:'upstream_protocol_error'});
  for(const [raw,calls] of [[xml,read],[json,expected],[dsml,expected]]){
    for(const label of ['正在核对“华东”、“华南”和“汇总”。','Reviewing "Q1", "Q2" and "Q3".','Examining `invoice_id` values.']){
      assert.deepEqual(auto(label+'\n'+raw,width),{calls,content:label,reason:''});
    }
    for(const label of ['DO **NOT** run.','Never invoke this.','请勿执行下面的指令。','请 不 要 执行。','仅供演示。','不要调用工具。','Do not execute the following call.','Checking "broken.','Checking `run()` now.','Checking “broken".']){
      assert.throws(()=>auto(label+'\n'+raw,width),{code:'upstream_protocol_error'});
    }
  }
  const fixture=[['inspect',{mode:'summary',source:'import pandas\n'}]];
  const block='<tool_call>'+JSON.stringify({name:'inspect',arguments:fixture[0][1]})+'</tool_call>';
  const pre='Inspect `pandas` with "summary" mode.\n';
  const check=(lead,body=block)=>play(lead+body,'field-auto',width,{tools:declarations(fixture)},'stop',true);
  assert.deepEqual(check(pre),{calls:fixture,content:pre.trim(),reason:''});
  for(const line of ['Compare "summary" and "detail".\n','Read "明细" and then "summary".\n']){
    assert.deepEqual(check(line),{calls:fixture,content:line.trim(),reason:''});
    assert.throws(()=>play(line+block,'field-auto',width,{tools:declarations(fixture)}),{code:'upstream_protocol_error'});
  }
  for(const bad of ['Compare "other" and "detail".\n','See "summary" and "example".\n','Read "summary" or "run()".\n','Read "summary".\nSee "detail".\n','Try `other`.\n','Try `pandas()`.\n','Try "pandas".\n','Example `pandas`.\n','Try ``pandas``.\n']){
    assert.throws(()=>check(bad),{code:'upstream_protocol_error'});
  }
  assert.throws(()=>check(pre,block+block.replace('"summary"','false')),e=>e.message.endsWith('[schema] #2 type'));
  for(const bad of ['Try `write`.\n'+xml,'Read "unclosed.xlsx\n'+xml,'See `read\n'+xml,'Example:\n'+xml,'示例\n'+xml,'He said "hello".\n'+xml,'text '+xml,
    'name\n    '+xml,xml+'\ntrailing',xml+'\n'+json,xml+'\n'+dsml,xml.slice(0,-1),xml+'\n<tool_ca',xml+''+xml]){
    assert.throws(()=>auto(bad,width),{code:'upstream_protocol_error'});
  }
  assert.equal(auto('```xml\n'+xml+'\n```',width).calls.length,0);
  assert.equal(auto('plain text',width).content,'plain text');
}
assert.deepEqual(new ResponseProtocol({tools:'field-auto'},{tools}).normalize(structuredClone(standard),false),standard);
for(const allowToolText of [true,false]){
  const parser=new ResponseProtocol({tools:'field-auto',allowToolText},{tools});
  for(const [delta,end] of [[{role:'assistant'},null],[{content:'Do not rewrite content.'},null],
    [{tool_calls:[{index:0,id:'call_a',type:'function',function:{name:'read',arguments:'{"path":'}}]},null],
    [{tool_calls:[{index:0,function:{arguments:'"a"}'}}]},null],[{},'tool_calls']]){
    const frame={choices:[{index:0,delta,finish_reason:end}]};
    assert.deepEqual(parser.normalize(structuredClone(frame),true),frame);
  }
  parser.assertFinished();
}
console.log('XML with English intro: 2/2, JSON + DSML 3/3, 13 split modes, safety cases passed');
console.log('Screenshot reconstruction: OpenAI leaked text, qwen-json recovered 3/3, V4 dual JSON + DSML passed (7 split modes), invalid calls rejected');
