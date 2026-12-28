import assert from 'node:assert/strict';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {readEvents} from '../dist/protocol/sse.js';
import {chunks} from './fixtures.mjs';
import {business,declarations,render,formats} from './business.mjs';
import upstream from './corpus/upstream.json' with {type:'json'};
import recordings from './corpus/recordings.json' with {type:'json'};
import templates from './corpus/templates.json' with {type:'json'};
import sources from './corpus/sources.json' with {type:'json'};

const summary={}, errors=new Map();
const start=performance.now();
async function test(group,name,fn){
  const row=summary[group]??={passed:0,total:0};
  row.total++;
  try{await fn();row.passed++;}
  catch(error){
    const key=group+'/'+name.split('/').at(-1);
    if(!errors.has(key))errors.set(key,{name,detail:error.message.slice(0,230)});
  }
}
function split(raw,seed){
  if(seed===100)return raw.match(/[\s\S]{1,1021}/gu);
  if(seed===1)return [...raw];
  if(seed===2)return raw.match(/[\s\S]{1,7}/gu);
  if(seed===3)return raw.split(/(?<=<)|(?=>)/u);
  if(seed===4)return [raw.slice(0,2),raw.slice(2)];
  return chunks(raw,seed);
}

async function replay(sample,seed=0,options={}){
  const {format,expected,raw}=sample;
  const config={tools:format,allowToolText:Boolean(sample.prose),...sample.config};
  const protocol=new ResponseProtocol(config,{tools:declarations(expected),...options});
  const calls=[],ids=new Set();
  let reasoning='',content='';
  function accept(frame,stream){
    const [choice]=protocol.normalize(frame,stream).choices;
    const item=stream?choice.delta:choice.message;
    content+=item.content??'';
    reasoning+=item.reasoning_content??'';
    for(const c of item.tool_calls??[]){
      assert.equal(choice.finish_reason,'tool_calls');
      assert.equal(c.index,stream?calls.length:undefined);
      assert.ok(c.id&&!ids.has(c.id));
      ids.add(c.id);
      calls.push([c.function.name,JSON.parse(c.function.arguments)]);
    }
  }
  if(!seed) accept({choices:[{index:0,message:{content:raw},finish_reason:'stop'}]},false);
  else {
    const parts=split(raw,seed);
    const wire=Buffer.from([...parts,null].map(content=>'data: '+JSON.stringify({choices:[{index:0,
      delta:content===null?{}:{content},finish_reason:content===null?'stop':null}]})+'\r\n\r\n').join('')+'data: [DONE]\n\n');
    const size=seed===5?1:seed===1?4096:97+seed*19;
    let done=false;
    for await(const e of readEvents((async function*(){
      for(let i=0;i<wire.length;i+=size)yield wire.subarray(i,i+size);
    })())){
      if(e.data==='[DONE]'){done=true;break;}
      accept(JSON.parse(e.data),true);
    }
    assert.ok(done);
  }
  protocol.assertFinished();
  assert.deepEqual(calls,expected);
  assert.equal(reasoning,sample.reasoning??'');
  assert.equal(content.trim(),sample.prose??'');
}

const versions=[];
for(const s of templates){
  let exact=0;
  for(const seed of [0,1,3,5]){
    try{await replay(s,seed);exact++;}
    catch(e){
      if(s.raw.endsWith('<｜tool▁calls▁end｜>') || s.format!=='deepseek-v3' || e.code!=='upstream_protocol_error')throw e;
    }
  }
  versions.push({template:s.source,format:s.format,exact,total:4});
  if(s.format==='deepseek-v3' && !s.raw.endsWith('<｜tool▁calls▁end｜>'))assert.equal(exact,0);
  else assert.equal(exact,4);
}
const quick=process.argv.includes('--quick');
const base=[...business()];
assert.equal(new Set(base.map(s=>s.raw)).size,576);
assert.equal(new Set([...upstream,...base].map(s=>s.raw)).size,upstream.length+base.length);
for(const key of Object.keys(sources).filter(k=>k.startsWith('13_')||k==='tpl13')){
  assert.equal(sources[key].sha256,sources[key.replace('13','14')].sha256);
}
const profiles={};
for(const s of [...upstream,...base]){
  const kind=s.source==='synthetic'?'synthetic':s.oracle?'official':'oss';
  if(kind!=='synthetic')assert.ok(sources[s.source]);
  for(let seed=0;seed<(quick?2:20);seed++){
    const key=kind+'/'+s.format;
    const before=summary[key]?.passed??0;
    await test(key,s.id??s.source,()=>replay(s,seed));
    const metric=profiles[s.format]??={independent:0,exact:0,runs:0};
    metric.independent+=Number(seed===0);metric.runs++;
    metric.exact+=summary[key].passed-before;
  }
}

for(const rec of recordings)await test('public-standard',rec.source,()=>{
  const p=new ResponseProtocol({tools:rec.format},{tools:declarations([rec.expected])});
  let name='',args='';
  for(const group of [...rec.parts,null]){
    const frame={choices:[{index:0,delta:group?{tool_calls:group}:{},finish_reason:group?null:'tool_calls'}]};
    const out=p.normalize(structuredClone(frame),true);assert.deepEqual(out,frame);
    for(const c of out.choices[0].delta.tool_calls??[]){name+=c.function.name??'';args+=c.function.arguments??'';}
  }
  p.assertFinished();assert.deepEqual([name,JSON.parse(args)],rec.expected);
});
const one=[['read',{filePath:'input/orders.xlsx'}]];
const two=[['read',{filePath:'input/refunds.xlsx'}]];
for(const format of formats){
  const raw=render(format,one);
  for(const seed of [0,1,3])await test('prefilled',format,()=>replay({
    format,raw:'分析文件</think>\n\n'+raw,expected:one,reasoning:'分析文件',config:{reasoning:'prefilled-think'}},seed));
  const prefix=format==='qwen25'?'':'<think>检查</think>\n\n';
  const mixed={format,raw:prefix+'开始核对。\n'+raw+'\n结束。',expected:one,reasoning:prefix?'检查':'',prose:'开始核对。\n\n结束。'};
  for(const seed of [0,1,4,5])await test('mixed',format,()=>replay(mixed,seed));
  for(const size of [4096,16384,65536,262144]){
    if(quick)break;
    const expected=[['write',{content:'a'.repeat(size-6)+'中文'}]];
    for(const seed of [0,100])await test('large',format,()=>replay({format,raw:render(format,expected),expected},seed));
  }
  const between={format,raw:raw+'\n转到下一份。\n'+render(format,two)+'\n完成。',
    expected:[...one,...two],prose:'转到下一份。\n\n完成。'};
  for(const seed of [0,1,5])await test('issue59218',format,()=>replay(between,seed));
  for(const value of ['true','00123','null','', '  hi  ','line\n','<think>x</think>', '\\n','<｜Assistant｜>',
    ...(format==='qwen'?[]:['</parameter>','<tool_call>','</tool_call>'])]){
    const expected=[['write',{value}]];
    for(const seed of [0,1])await test('special-strings',format,()=>replay({format,raw:render(format,expected),expected},seed));
  }
  for(const seed of [0,1,4])await test('markdown-text',format,()=>{
    const prose='```xml\n'+raw+'\n```';
    return replay({format,raw:prose,expected:[],prose},seed);
  });
  const allowed=declarations(one);
  function attempt(text,reason='stop',opts={},extra={}){
    const p=new ResponseProtocol({tools:format,allowToolText:true},{tools:allowed,...opts});
    return p.normalize({choices:[{index:0,finish_reason:reason,message:{content:text,...extra}}]},false).choices[0].message;
  }
  function blocked(...args){
    let out;
    try{out=attempt(...args);}catch(e){if(e.code==='upstream_protocol_error')return;throw e;}
    assert.equal(out.tool_calls,undefined);
  }
  for(const text of ['    '+raw,'~~~xml\n'+raw+'\n~~~','说明\n```xml\n'+raw+'\n```']){
    await test('issue57541',format,()=>blocked(text));
  }
  for(const risk of ['```xml\n'+raw+'\n```','> '+raw,'示例：\n'+raw,'`'+raw+'`','"'+raw+'"',
    raw+raw,raw.slice(0,-1),raw+'\n'+raw.slice(0,-3),raw.replace('read','unknown'),raw.replace('filePath','other')]){
    await test('safety',format,()=>blocked(risk));
  }
  const damaged=raw.includes('"filePath"') && !raw.includes('DSML')
    ? [raw.replace('"filePath":','"filePath":"a","filePath":'),raw.replace('{"filePath":','{"filePath":,')]
    : [raw.replace(/(<[^<>]*parameter[^<>]*>[^<>]+<\/[^<>]*parameter>)/,'$1$1'),raw.replace(/<\/[^<>]*parameter>/,'')];
  for(const text of damaged)await test('malformed',format,()=>{assert.notEqual(text,raw);blocked(text);});
  for(const opts of [{tools:[]},{tool_choice:'none'},{tool_choice:{type:'function',function:{name:'edit'}}}]){
    await test('safety',format,()=>blocked(raw,'stop',opts));
  }
  for(const [text,reason] of [[raw,'length'],[raw,'content_filter'],[render(format,[...one,...two]),'stop']]){
    await test('safety',format,()=>blocked(text,reason,{parallel_tool_calls:false}));
  }
  const long=render(format,[['read',{filePath:'项目/'.repeat(48)+'main.py'}]]);
  for(let i=1;i<long.length;i++)await test('truncated',format,()=>blocked(long.slice(0,i)));
  await test('no-tool',format,()=>assert.deepEqual(attempt('普通正文'),{content:'普通正文'}));
  await test('field',format,()=>assert.equal(attempt(raw,'stop',{},{reasoning_content:'计划'}).reasoning_content,'计划'));
  if(format!=='qwen25')await test('reasoning',format,()=>replay({format,raw:'<think>计划</think>',expected:[],reasoning:'计划'},1));
  await test('mixed-standard',format,()=>assert.throws(()=>attempt(raw,'stop',{},{tool_calls:[{index:0}]})));
}
// A complete streamed call must not escape a truncated final tool in the same choice.
for(const format of formats){
  const joint=render(format,[...one,...two]);
  for(const reason of ['stop','length'])await test('partial-batch',format,()=>{
    const p=new ResponseProtocol({tools:format},{tools:declarations(one)});
    const delta={content:joint.slice(0,-2)};
    p.normalize({choices:[{index:0,delta}]},true);
    assert.equal(delta.tool_calls,undefined);
    const last={};
    assert.throws(()=>p.normalize({choices:[{index:0,finish_reason:reason,delta:last}]},true));
    assert.equal(last.tool_calls,undefined);
  });
}
for(const format of ['deepseek','deepseek-v4','deepseek-v41']){
  const expected=[['search',{}],['run_query',{}],['get_weather',{city:-7}]];
  const raw=render(format,expected);
  for(let at=1;at<raw.length;at++)await test('issue35563',format,()=>{
    const p=new ResponseProtocol({tools:format},{tools:declarations(expected)});
    const first={content:raw.slice(0,at)};
    p.normalize({choices:[{index:0,delta:first}]},true);
    assert.equal(first.tool_calls,undefined);
    const last={content:raw.slice(at)};
    p.normalize({choices:[{index:0,delta:last,finish_reason:'stop'}]},true);
    assert.deepEqual(last.tool_calls.map(c=>[c.function.name,JSON.parse(c.function.arguments)]),expected);
  });
  for(const k of ['arguments','input'])await test('issue38924',format,()=>{
    const wrapped=render(format,[['read',{[k]:JSON.stringify(one[0][1])}]]);
    const p=new ResponseProtocol({tools:format},{tools:declarations(one)});
    assert.throws(()=>p.normalize({choices:[{index:0,message:{content:wrapped},finish_reason:'stop'}]},false));
  });
  await test('issue24566',format,()=>{
    const raw=render(format,[['question',{questions:[{question:'x',options:[{label:'y'}]}]}]]);
    for(const broken of [raw.replace('>',''),raw.replace('[{','[{,'),raw.replaceAll('｜','|')]){
      const p=new ResponseProtocol({tools:format},{tools:[{type:'function',function:{name:'question',parameters:{type:'object',required:['questions'],properties:{questions:{type:'array'}}}}}]});
      let result;
      try{result=p.normalize({choices:[{index:0,message:{content:broken},finish_reason:'stop'}]},false);}
      catch(e){assert.equal(e.code,'upstream_protocol_error');continue;}
      assert.equal(result.choices[0].message.tool_calls,undefined);
    }
  });
}
for(const format of ['qwen','qwen-json','deepseek-v31']){
  const expected=[['lookup',{page:42,active:false,notes:'tail \\ 结尾'}]];
  await test('issue48702',format,()=>replay({format,expected,raw:render(format,expected)},1));
  const invalid=render(format,expected).replace('42','"42"');
  await test('quoted-number',format,()=>{
    const p=new ResponseProtocol({tools:format},{tools:declarations(expected)});
    let msg;
    try{msg=p.normalize({choices:[{index:0,message:{content:invalid},finish_reason:'stop'}]},false).choices[0].message;}
    catch(e){assert.equal(e.code,'upstream_protocol_error');return;}
    assert.deepEqual(JSON.parse(msg.tool_calls[0].function.arguments),expected[0][1]);
  });
}
for(const size of [1999999,2000000,2000001])await test('limit',String(size),async()=>{
  const empty=render('qwen',[['write',{content:''}]]);
  const expected=[['write',{content:'x'.repeat(size-Buffer.byteLength(empty))}]];
  const sample={format:'qwen',raw:render('qwen',expected),expected};
  for(const seed of [0,100]){
    if(size>2000000)await assert.rejects(replay(sample,seed),{code:'upstream_protocol_error'});
    else await replay(sample,seed);
  }
});
const modelMatrix=Array.from({length:16},(_,i)=>{
  const template='tpl'+i;
  const source=sources[template];
  const format=versions[i]?.format??(i===12?'deepseek':i===15?'deepseek-v41':'deepseek-v4');
  return {model:source.url.split('/resolve/')[0].split('/').at(-1),template,commit:source.commit,format,
    evidence:i<12?'rendered-template':i===14?'identical-files-to-flash':'official-encoding-output',
    matched:i<12?versions[i].exact:summary['official/'+format].passed,
    tested:i<12?versions[i].total:summary['official/'+format].total};
});
const cpu=process.cpuUsage();
console.log(JSON.stringify({summary,modelMatrix,profiles,errors:Object.fromEntries(errors),ms:performance.now()-start,cpu,rssKiB:process.resourceUsage().maxRSS},null,2));
if(errors.size)process.exitCode=1;
