// Counterfactual wire format only. No inference, execution or publication of model text.
import {readFileSync,readdirSync,createReadStream} from 'node:fs';
import {readEvents} from '../dist/protocol/sse.js';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {parse} from './check.mjs';
import {createRequire} from 'node:module';
import {wire,chunks} from './fixtures.mjs';
import assert from 'node:assert/strict';
const dir=process.argv[2]??'excel-once';
const rounds=[];
const compare=process.argv.includes('--compare')?createRequire(import.meta.url)('../native/compare.node').compare:null;
for(const file of readdirSync(dir).filter(f=>/^wire-\d+$/.test(f)).sort((a,b)=>a.localeCompare(b,'en',{numeric:true}))){
  const request=JSON.parse(readFileSync(dir+'/request-'+file.slice(5)+'.json','utf8'));
  const calls=[];
  for await(const event of readEvents(createReadStream(dir+'/'+file))){
    if(event.data==='[DONE]')break;
    const data=JSON.parse(event.data);
    for(const c of data.choices.flatMap(c=>c.delta.tool_calls??[])){
      const item=calls[c.index]??={name:'',args:''};
      item.name+=c.function.name??'';
      item.args+=c.function.arguments??'';
    }
  }
  if(!calls.length)continue;
  const expected=calls.map(({name,args})=>[name,JSON.parse(args)]);
  const raw=expected.map(([name,args])=>['<tool_call>','<function='+name+'>',
    ...Object.entries(args).flatMap(([k,v])=>['<parameter='+k+'>',typeof v==='string'?v:JSON.stringify(v),'</parameter>']),
    '</function>','</tool_call>'].join('\n')).join('\n');
  let exact=0,smg=0;
  for(let seed=0;seed<11;seed++){
    if(compare){
      try{
        const out=JSON.parse(compare('qwen',chunks(raw,seed),JSON.stringify(request.tools)));
        assert.deepEqual(out.calls.map(([name,args])=>[name,JSON.parse(args)]),expected);
        smg++;
      }catch{ /* count every mismatch without publishing arguments */ }
    }
    const bytes=Buffer.from(wire({raw},seed));
    const protocol=new ResponseProtocol({tools:'qwen'},request);
    try{
      const actual=await parse((async function*(){yield bytes;})(),protocol);
      assert.deepEqual(actual.calls,expected);
      exact++;
    }catch{ /* count every mismatch without emitting private fields */ }
  }
  rounds.push({round:Number(file.slice(5)),calls:calls.length,attempts:11,exact,smg:compare?smg:undefined});
}
console.log(JSON.stringify({source:'synthetic-qwen-xml-from-real-standard-calls',rounds}));
assert.ok(rounds.length&&rounds.every(r=>r.exact===r.attempts));
