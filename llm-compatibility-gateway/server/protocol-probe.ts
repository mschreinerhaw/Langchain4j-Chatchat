import type {Model,Service} from './config.js';
import {isLiteLLM} from './config.js';
import {proxy,translate} from './proxy.js';
import {identify} from './protocol-observation.js';
import {ResponseProtocol} from '../protocol/compat.js';
import type {Protocol} from '../protocol/compat-schema.js';
import {isObject,type JsonObject} from '../protocol/rules.js';

const tools=[{type:'function',function:{name:'gateway_echo',description:'Diagnostic marker only',
  parameters:{type:'object',properties:{value:{type:'string'}},required:['value'],additionalProperties:false}}}];

function inspect(frames:JsonObject[]){
  let name='',args='',id='',content='',finish='',field='',reasoning=false,conflict=false;
  for(const frame of frames){
    if(!Array.isArray(frame.choices))continue;
    for(const choice of frame.choices){
      if(!isObject(choice)){conflict=true;continue;}
      if(choice.index!==0||finish)conflict=true;
      const item=isObject(choice.delta)?choice.delta:{};
      if(typeof item.content==='string')content+=item.content;
      if(item.reasoning_content)reasoning=true;
      if(item.reasoning)field='reasoning-field';
      if(item.thinking)field='thinking-field';
      if(Array.isArray(item.tool_calls))for(const c of item.tool_calls){
        if((c?.index??0)!==0||c?.type&&c.type!=='function')conflict=true;
        if(!isObject(c)||!isObject(c.function)&&c.function!=null){conflict=true;continue;}
        if(c.id!=null){if(id||typeof c.id!=='string'||!c.id)conflict=true;else id=c.id;}
        if(!isObject(c.function))continue;
        if((c.function.name!=null&&typeof c.function.name!=='string')||
          (c.function.arguments!=null&&typeof c.function.arguments!=='string')){conflict=true;continue;}
        name+=c.function.name??'';
        args+=c.function.arguments??'';
      }
      if(typeof choice.finish_reason==='string')finish=choice.finish_reason;
    }
  }
  let exact=false;
  try{
    const parsed=JSON.parse(args);
    exact=!!id&&!conflict&&finish==='tool_calls'&&name==='gateway_echo'&&isObject(parsed)
      &&parsed.value==='OK'&&Object.keys(parsed).length===1;
  }catch{ /* A missing or partial argument is not a successful call. */ }
  return {exact,content,finish,standard:!!(name||args||id),field,reasoning};
}

export async function protocolProbe(model:Model, service:Service, signal:AbortSignal){
  const raw:JsonObject[]=[],output:JsonObject[]=[];
  const metrics:JsonObject={};
  let bytes=0,limited=false,error:string|undefined;
  const remember=(list:JsonObject[],frame:JsonObject)=>{
    bytes+=Buffer.byteLength(JSON.stringify(frame));
    if(bytes>512000||list.length>=4096){limited=true;return;}
    list.push(structuredClone(frame));
  };
  // Do not invoke modelRoutes, retry, run tools or send requests for candidate parsers.
  try{
    await proxy({model,service,signal,metrics,probe:true,mode:'diagnostic',
      body:{model:model.alias,messages:[{role:'user',content:'Call gateway_echo once with value OK. No other output.'}],
        stream:true,max_tokens:512,tools,tool_choice:'auto'},
      onFrame:frame=>remember(raw,frame),
      writer:{start(){},async write(event){
        const data=event.split('\n').filter(s=>s.startsWith('data:')).map(s=>s.slice(5)).join('\n').trim();
        if(data&&data!=='[DONE]')remember(output,JSON.parse(data));
      }}});
  }catch(e){error=translate(e).code;}
  const before=inspect(raw),after=inspect(output);
  const kind=identify(before.content.replace(/^<think>[\s\S]*?<\/think>/,''));
  const mixed=before.standard&&!!kind;
  const detected=mixed?'mixed':before.standard?'openai':kind??'unobserved';
  const tagged=before.content.includes('<think>');
  const separated=!limited&&!error&&after.reasoning&&!/<\/?think>/.test(after.content);
  const current=!limited&&!error&&!mixed&&after.exact&&!identify(after.content);
  let suggested:Protocol|undefined;
  if(!limited && !error && detected!=='mixed' && detected!=='unknown' && detected!=='unobserved' && !isLiteLLM(service)){
    const candidate:Protocol={tools:detected};
    if(before.field==='thinking-field'||before.field==='reasoning-field')candidate.reasoning=before.field;
    else if(tagged)candidate.reasoning='think-tags';
    try{
      const replay=new ResponseProtocol(candidate,{tools});
      const trial=inspect(raw.map(f=>replay.normalize(structuredClone(f),true)));
      replay.assertFinished();
      if(trial.exact&&!identify(trial.content)&&!/<\/?think>/.test(trial.content))suggested=candidate;
    }catch{ /* No automatic recommendation for ambiguous or incomplete responses. */ }
  }
  return {detected,current,limited,error,http:metrics.upstreamStatus??null,
    reasoning:separated?'separated':before.field||before.reasoning||tagged?'unseparated':'unobserved',
    finish:['stop','length','tool_calls','content_filter'].includes(before.finish)?before.finish:null,
    suggested,framework:isLiteLLM(service)};
}
