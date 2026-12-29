// Isolated replay of masked exports. Never invoke tools or print their values.
import {readdirSync,readFileSync,statSync} from 'node:fs';
import {manifest,replayPackage} from '../dist/server/replay-package.js';
import {limit,unpack} from '../dist/server/replay-zip.js';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {replayField} from '../dist/server/field-replay.js';
import {identify} from '../dist/server/protocol-observation.js';
import {isDeepStrictEqual} from 'node:util';
import {createServer} from 'node:http';
import {once} from 'node:events';
import {proxy} from '../dist/server/proxy.js';
import {serviceSchema,modelSchema} from '../dist/server/config.js';
const dir=process.argv[2]??'/records';
function schemaTools(data){
  const tools=data.names.map(name=>{
    const schema=data.schemas?.find(s=>s.name===name);
    const props=schema?.properties??[];
    return {type:'function',function:{name,parameters:{type:'object',properties:Object.fromEntries(props.map(p=>[p.key,p.type?{type:p.type}:{}])),
      required:props.filter(p=>p.required).map(p=>p.key),additionalProperties:!schema?.closed}}};
  });
  return tools;
}
async function viaHttp(data,protocol,synthetic){
  const frames=data.frames.map(f=>({index:0,delta:{content:f.text,...(f.reason?{[f.reason]:'x'}:{})},finish_reason:f.end??null}));
  if(synthetic&&!frames.at(-1).finish_reason)frames.push({index:0,delta:{},finish_reason:'stop'});
  const server=createServer((req,res)=>{
    req.resume();
    res.writeHead(200,{'content-type':'text/event-stream'});
    for(const choice of frames)res.write('data: '+JSON.stringify({choices:[choice]})+'\n\n');
    res.end(synthetic?'data: [DONE]\n\n':'');
  });
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  const origin='http://127.0.0.1:'+server.address().port;
  const service=serviceSchema.parse({id:'mock',name:'mock',origin});
  const model=modelSchema.parse({alias:'fixture',upstream:'fixture',service:'mock',processingMode:'CUSTOM',protocol});
  const calls=[];
  let done=false,content='',reason='';
  try{
    await proxy({body:{tools:schemaTools(data),messages:[{role:'user',content:'local'}],stream:true,model:'fixture',parallel_tool_calls:data.parallel,tool_choice:data.selection},
      model,service,signal:AbortSignal.timeout(5000),metrics:{},writer:{start(){},async write(event){
        for(const line of event.split('\n').filter(l=>l.startsWith('data:'))){
          const payload=line.slice(5).trim();
          if(payload==='[DONE]'){done=true;continue;}
          for(const {delta} of JSON.parse(payload).choices){
            content+=delta.content??'';reason+=delta.reasoning_content??'';
            for(const c of delta.tool_calls??[])calls.push({name:c.function.name,arguments:JSON.parse(c.function.arguments)});
          }
        }
      }}});
    return {calls,count:calls.length,content,reason,done};
  }catch(error){return {count:calls.length,done,error:error.code??'failed'};}
  finally{server.closeAllConnections();server.close();}
}
function run(data,protocol){
  const tools=schemaTools(data);
  let phase='frame',n=0,content='',reason='',finish=null;
  const calls=[];
  try{
    const parser=new ResponseProtocol(protocol,{tools,parallel_tool_calls:data.parallel,tool_choice:data.selection});
    for(const f of data.frames){
      n++;
      const item={content:f.text,...(f.reason?{[f.reason]:'x'}:{})};
      const choice={index:0,delta:item,finish_reason:f.end??null};
      parser.normalize({choices:[choice]},true);
      content+=item.content??'';
      reason+=item.reasoning_content??'';
      finish=choice.finish_reason;
      for(const c of item.tool_calls??[])calls.push({name:c.function.name,arguments:JSON.parse(c.function.arguments)});
    }
    phase='finish';
    parser.assertFinished();
    return {count:calls.length,calls,content,reason,finish};
  }catch(e){return {error:e.message?.match(/\[([a-z]+)\]/)?.[1]??e.code??'error',protocolError:e.code==='upstream_protocol_error',frame:n,phase,rule:e.message?.match(/\[schema\] (#\d+ [a-zA-Z]+)$/)?.[1],count:calls.length};}
}
const strategy=process.argv.includes('--adaptive')?'adaptive':'field-auto';
import {continueTask} from './task-continuation.mjs';
const continuation=process.argv.includes('--continue-task');
const assess=!continuation&&process.argv.includes('--assess')?(await import('./assess.mjs')).assessment(run,strategy):null;
const rows=[];
for(const file of readdirSync(dir).filter(n=>n.endsWith('.zip')&&(process.argv.includes('--batches')||n.startsWith('replay-'))).sort()){
  const path=dir+'/'+file;
  if(statSync(path).size>limit+256)throw Error('archive size');
  const bytes=readFileSync(path);
  replayPackage(bytes);
  for(const row of manifest.parse(unpack(bytes)).records){
    const data=row.upstream.parts[0]?.data;
    if(assess){assess.add(row);continue;}
    if(!data?.stream||row.upstream.parts.length!==1||data.frames.some(f=>f.calls?.length))throw Error('requires single-choice text SSE');
    const text=data.frames.map(f=>f.text).join('');
    const orphan=text.includes('</think>')&&!text.includes('<think>');
    const config={tools:strategy,allowToolText:true,...(orphan?{reasoning:'prefilled-think'}:{})};
    const original=run(data,data.protocol);
    const info={record:row.id.slice(0,8),revision:row.revision,parser:data.protocol.tools,status:row.status,upstream:row.upstreamStatus,
      frames:data.frames.length,gatewayFrames:row.gateway.parts[0]?.data.frames.length,observed:identify(text)??'none',orphan,
      end:data.frames.at(-1).end??null,done:row.upstream.events.at(-1)==='done',original:original.error,failedAt:original.frame};
    if(continuation){
      if(info.parser!=='field-auto'||!data.protocol.allowToolText||info.observed!=='qwen-json'||info.end!=='stop')continue;
      if(process.argv.includes('--qwen25'))data.protocol={...data.protocol,tools:'qwen25'};
      const raw=await viaHttp(data,data.protocol,false);
      const block=text.slice(text.indexOf('<tool_call>'));
      const expected=[JSON.parse(block.split('</tool_call>')[0].slice('<tool_call>'.length))];
      const supplemented=await viaHttp(data,data.protocol,true);
      const originalFrames=supplemented.done&&isDeepStrictEqual(supplemented.calls,expected);
      const task=text=>continueTask(data.protocol,schemaTools(data),[{text,expected}],rows.length);
      const lead=text.slice(0,text.indexOf('<tool_call>'));
      const labels=new Set([...lead.matchAll(/"(x\d+)"/g)].map(m=>m[1]));
      let titles;
      if(labels.size&&[...labels].some(label=>block.includes('"'+label+'"'))){
        const labeled=text.replace(/"(x\d+)"/g,(s,x)=>labels.has(x)?'"季度（'+x+'）增长率%"':s);
        const args=JSON.parse(labeled.split('<tool_call>')[1].split('</tool_call>')[0]);
        titles=await continueTask(data.protocol,schemaTools(data),[{text:labeled,expected:[args]}]);
      }
      rows.push({record:info.record,originalFrames,titles,done:info.done,rawCalls:raw.count,rawError:raw.error,
        simulated:await task(text),variant:await task('I will inspect the workbook:\n'+block)});
      continue;
    }
    if(process.argv.includes('--baseline')){rows.push(info);continue;}
    const candidate=run(data,config);
    const trial=replayField({...data,protocol:config});
    const body=text.split('</think>').at(-1);
    if(process.argv.includes('--batches')){
      const actual=await viaHttp(data,config,false);
      const supplemental=info.end?await viaHttp(data,config,true):null;
      const expected=body.match(/<tool_call>\s*({[\s\S]*?})\s*<\/tool_call>/)?.[1];
      const match=supplemental?.done && supplemental.content.trim()===body.split('<tool_call>')[0].trim()
        && expected && isDeepStrictEqual(supplemental.calls,[JSON.parse(expected)]);
      rows.push({...info,model:file.split('-')[0],issue:row.finding,trial,complete:data.complete,
        candidate:candidate.error??candidate.finish,phase:candidate.phase,rule:candidate.rule,calls:candidate.count,rawHttpCalls:actual.count,rawHttpError:actual.error,
        simulated:!info.end?'not-attempted':supplemental?.error??(match?'match':'partial-schema-only'),simulatedCalls:supplemental?.count});
      continue;
    }
    const simulated=run({...data,frames:data.frames.at(-1).end?data.frames:[...data.frames,{text:'',end:'stop'}]},config);
    const block=body.match(/<tool_call>\s*([\s\S]*?)\s*<\/tool_call>/)?.[1];
    const xml=block?.match(/^<function=(t\d+)>\s*<parameter=(p\d+)>\n([^\n]+)\n<\/parameter>\s*<\/function>$/);
    const expected=xml?[{name:xml[1],arguments:{[xml[2]]:xml[3]}}]:block?[JSON.parse(block)]:[];
    const match=x=>!x.error&&isDeepStrictEqual(x.calls,expected)&&x.content.trim()===body.split('<tool_call>')[0].trim()
      &&(!orphan||x.reason.trim()===text.split('</think>')[0].trim());
    const actual=await viaHttp(data,config,false);
    const supplemented=await viaHttp(data,config,true);
    rows.push({...info,rawHttpCalls:actual.count,rawHttpError:actual.error,syntheticHttpMatch:supplemented.done&&match(supplemented),trial,candidate:candidate.error??candidate.finish,parsedCalls:candidate.count,
      complete:data.complete,observedFrameMatch:match(candidate),syntheticStop:!info.end,
      simulatedCalls:simulated.count,simulatedMatch:match(simulated),simulatedError:simulated.error});
  }
}
if(continuation&&(rows.length!==19||rows.filter(r=>r.titles).length!==11||rows.some(r=>!r.originalFrames||r.done||r.rawCalls!==0||!r.rawError||
  [r.simulated,r.variant,...(r.titles?[r.titles]:[])].some(task=>task.requests!==2||task.results!==1||task.error))))process.exitCode=1;
const report=assess?.report();
console.log(JSON.stringify(report??rows,null,2));
if(report&&process.argv.includes('--gate')&&report.synthetic.gate!=='passed-samples')process.exitCode=1;
// Regression contract for these two archived batches. No invented finish frames.
if(process.argv.includes('--verify-1515')){
  if(rows.length!==11 || new Set(rows.map(r=>r.record)).size!==11 ||
    rows.some(r=>r.done||r.complete||r.end!=='stop'||r.rawHttpCalls!==0||r.rawHttpError!=='upstream_protocol_error'||
      r.original||r.calls!==1||r.simulated!=='match'||r.simulatedCalls!==1||r.revision!==90))process.exitCode=1;
}
if(process.argv.includes('--verify-batches')){
  const flash=rows.filter(r=>r.model==='flash'),xml=rows.filter(r=>r.model==='0731'&&r.end);
  const cut=rows.filter(r=>r.model==='0731'&&!r.end);
  if(rows.length!==21 || new Set(rows.map(r=>r.record)).size!==21 ||
    rows.some(r=>r.done||r.complete||r.rawHttpCalls!==0||r.rawHttpError!=='upstream_protocol_error') ||
    flash.length!==8||flash.some(r=>r.simulated!=='match'||r.calls!==1||r.end!=='stop'||r.original) ||
    cut.length!==10||cut.some(r=>r.original!=='prose'||r.phase!=='finish'||r.candidate!=='unfinished'||r.calls!==0) ||
    xml.length!==3||xml.some(r=>r.issue!=='parameters')||xml.filter(r=>r.candidate==='schema'&&r.calls===0).length!==1||
    xml.filter(r=>r.simulated==='partial-schema-only').length!==2)process.exitCode=1;
}
if(process.argv.includes('--verify')&&(rows.length!==6||rows.some(r=>!r.original||r.failedAt!==r.frames||!r.simulatedMatch||!r.syntheticHttpMatch||r.rawHttpCalls!==0||r.rawHttpError!=='upstream_protocol_error'||r.done||r.complete||
  (r.end?!r.observedFrameMatch:r.parsedCalls!==0))))process.exitCode=1;
