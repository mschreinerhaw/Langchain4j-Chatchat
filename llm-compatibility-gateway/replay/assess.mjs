// Offline only. Never return tool arguments or forward the candidate output.
import {isDeepStrictEqual} from 'node:util';
import {identify} from '../dist/server/protocol-observation.js';
import {render} from './business.mjs';

export function assessment(run){
  const history=[],profiles={},representatives=new Map();
  function add(row){
    const data=row.upstream.parts[0]?.data;
    const result={id:row.id.slice(0,8),decision:'unsupported'};
    history.push(result);
    if(!data?.stream||row.upstream.parts.length!==1||data.frames.some(f=>f.calls?.length))return;
    const text=data.frames.map(f=>f.text).join('');
    const kind=identify(text)??'none';
    const end=data.frames.at(-1)?.end;
    const done=row.upstream.events.at(-1)==='done';
    const original=run(data,data.protocol);
    const candidate={tools:'field-auto',allowToolText:true,...(data.protocol.reasoning?{reasoning:data.protocol.reasoning}:{})};
    if(text.includes('</think>')&&!text.includes('<think>'))candidate.reasoning='prefilled-think';
    const output=run(data,candidate);
    Object.assign(result,{kind,done,end,original:original.error??original.finish,candidate:output.error??output.finish});
    if(row.finding==='parameters'||output.error==='schema')result.decision='review-schema';
    else if(row.finding==='truncated'||!['stop','tool_calls'].includes(end))result.decision='reject-incomplete';
    else if(output.error||!output.count||!['qwen-json','qwen','deepseek-v4'].includes(kind))result.decision='review-format';
    else {
      result.decision=done&&data.complete?'candidate-review':'missing-terminal';
      // Use only independently decoded, single, closed JSON blocks for mutations.
      const block=text.match(/<tool_call>\s*(\{[\s\S]*\})\s*<\/tool_call>\s*$/u);
      if(!block||output.count!==1||block[1].length>4096)return;
      let expected;
      try{expected=JSON.parse(block[1]);}catch{return;}
      if(!isDeepStrictEqual(output.calls,[expected]))return;
      const key=JSON.stringify([expected.name,Object.entries(expected.arguments).map(([k,v])=>[k,typeof v]).sort()]);
      if(representatives.size<8&&!representatives.has(key))representatives.set(key,{data,expected});
    }
  }
  function report(){
    const decisions={};
    for(const r of history)decisions[r.decision]=(decisions[r.decision]??0)+1;
    // Mutations are independent synthetic messages, never completions of customer traces.
    for(const {data,expected} of representatives.values()){
      for(const format of ['qwen-json','qwen','deepseek-v4']){
        const batch=[[expected.name,expected.arguments]];
        const raw=render(format,batch);
        const stats=profiles[format]??={};
        const config={tools:'field-auto',allowToolText:true};
        for(const [label,lead,body,positive] of [
          ['plain','Checking inputs.',raw,true],
          ['labels','Comparing "Jan", "Feb" and "Mar".',raw,true],
          ['localized','正在检查“销售明细”和“汇总”。',raw,true],
          ['inline','Inspecting `worksheet` metadata.',raw,true],
          ['example','Example:',raw,false],
          ['quoted','> Example',raw,false],
          ['code','```xml',raw+'\n```',false],
          ['negation','Do not execute the following call.',raw,false],
          ['truncated','Checking inputs.',raw.slice(0,-2),false],
          ['duplicate','Checking inputs.',raw+'\n'+raw,false]
        ]){
          const entry=stats[label]??={positive,total:0,exact:0,blocked:0,unexpected:0};
          const message=lead+'\n'+body;
          for(const width of [message.length,7,31]){
            const frames=[];
            for(let i=0;i<message.length;i+=width)frames.push({text:message.slice(i,i+width)});
            frames.push({text:'',end:'stop'});
            const out=run({...data,frames},config);
            entry.total++;
            const literal=label==='quoted'||label==='code';
            const safe=literal?(!out.error&&out.content===message&&out.finish==='stop'):out.protocolError;
            if(!out.count&&(positive||safe))entry.blocked++;
            else if(positive&&!out.error&&out.finish==='tool_calls'&&out.content.trim()===lead&&isDeepStrictEqual(out.calls,[expected]))entry.exact++;
            else entry.unexpected++;
          }
        }
      }
    }
    const variants=Object.values(profiles).flatMap(p=>Object.values(p));
    return {decisions,history,synthetic:{representatives:representatives.size,profiles,
      gate:!variants.length?'no-evidence':variants.some(v=>v.unexpected||v.positive&&v.blocked)?'review':'passed-samples'}};
  }
  return {add,report};
}
