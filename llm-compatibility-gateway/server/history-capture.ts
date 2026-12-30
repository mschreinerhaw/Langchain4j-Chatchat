import {createHmac} from 'node:crypto';
import {FieldCapture,mask} from './field-replay.js';
import {record,type RecordView,compactProtocol} from './replay-package.js';
import {isObject,type JsonObject} from '../protocol/rules.js';
import type {Protocol} from '../protocol/compat-schema.js';

type Hash=(s:unknown)=>string|undefined;
type Side=RecordView['upstream'];
type Event=Side['events'][number];
export function link(key:Buffer,scope:string):Hash{
  return s=>typeof s==='string'&&s?createHmac('sha256',key).update(JSON.stringify([scope,s])).digest('hex').slice(0,32):undefined;
}
function request(body:JsonObject,ref:Hash):RecordView['inbound']{
  const projection=new FieldCapture(body,{},true);
  const numbers:RecordView['inbound']['numbers']=[];
  for(const key of ['temperature','top_p','max_tokens','max_completion_tokens','n','top_k'] as const){
    const value=body[key];
    if(typeof value==='number'&&Number.isFinite(value))numbers.push({key,value});
  }
  const messages=Array.isArray(body.messages)?body.messages:[];
  let limited=messages.length>4096||Array.isArray(body.tools)&&body.tools.length>128;
  let budget=65536;
  const choice=body.tool_choice;
  const history=messages.slice(-4096).map(m=>{
    if(Array.isArray(m?.tool_calls)&&m.tool_calls.length>128)limited=true;
    return {role:['assistant','user','tool','developer','system','function'].includes(m?.role)?m.role:'other',
      content:Array.isArray(m?.content)?'parts' as const:m?.content==null?'empty' as const:'masked' as const,
      resultOf:ref(m?.tool_call_id),calls:Array.isArray(m?.tool_calls)?m.tool_calls.slice(0,128).map((c:JsonObject)=>{
        const fn=isObject(c?.function)?c.function:{};
        let args:string|undefined;
        if(typeof fn.arguments==='string'){
          if(fn.arguments.length<=budget){
            args=projection.masked(fn.arguments);
            budget-=args.length;
            if(budget<0){args=undefined;limited=true;}
          }else limited=true;
        }
        return {id:ref(c?.id),name:projection.alias(fn.name),args};
      }):undefined};
  });
  return {stream:body.stream===true,numbers,messages:history,tools:projection.schema()??[],limited,
    choice:choice==='auto'||choice==='none'||choice==='required'?choice:choice?'specific':undefined,
    parallel:typeof body.parallel_tool_calls==='boolean'?body.parallel_tool_calls:undefined};
}
class Frames {
  private channels=new Map<number,FieldCapture>();
  private state:Side={parts:[],links:[],events:[],limited:false};
  private bytes=0;
  constructor(private body:JsonObject,private protocol:Protocol,private ref:Hash){}
  event(type:Event,raw?:string){
    if(this.state.events.length<8192)this.state.events.push(type);
    else this.state.limited=true;
    if(raw){
      this.state.fallback=mask(raw.slice(0,16000),new Map()).slice(0,65536);
      if(raw.length>16000)this.state.limited=true;
    }
  }
  frame(frame:JsonObject,stream:boolean){
    try{
      if(this.bytes>512000)return;
      this.bytes+=Buffer.byteLength(JSON.stringify(frame));
      if(this.bytes>512000){this.state.limited=true;return;}
      if(frame.error||!Array.isArray(frame.choices)){
        this.event('error',JSON.stringify(frame));return;
      }
      this.event(frame.choices.length?'data':'usage');
      for(const c of frame.choices){
        const index=c?.index??0;
        if(!Number.isSafeInteger(index)||index<0||index>=16){this.state.limited=true;continue;}
        const item=c[stream?'delta':'message'];
        if(Array.isArray(item?.tool_calls))for(const call of item.tool_calls){
          const id=this.ref(call?.id);
          if(id&&this.state.links.length<4096)this.state.links.push(id);
        }
        if(item?.function_call||item?.content!=null&&typeof item.content!=='string'){
          this.state.limited=true;
          this.state.fallback=mask(JSON.stringify(item).slice(0,16000),new Map()).slice(0,65536);
        }
        if(!this.channels.has(index))this.channels.set(index,new FieldCapture(this.body,this.protocol,true));
        this.channels.get(index)!.add({choices:[{...c,index:0}]},stream);
      }
    }catch{this.state.limited=true;}
  }
  finish(){
    const complete=this.body.stream!==true||this.state.events.at(-1)==='done';
    for(const [index,channel] of this.channels){
      const data=channel.finish(complete);
      if(data)this.state.parts.push({index,data});
      else this.state.limited=true;
    }
    return this.state;
  }
}
export class HistoryCapture {
  private started=Date.now();
  private upstream:Frames;
  private gateway:Frames;
  private protocol:Protocol={};
  private forwarded?:JsonObject;
  private ref:Hash;
  constructor(private key:Buffer,private client:string,private body:JsonObject,private principal?:string){
    this.ref=link(key,'call/'+(principal??client));
    this.upstream=new Frames(body,{},this.ref);
    this.gateway=new Frames(body,{},this.ref);
  }
  start(body:JsonObject,protocol:Protocol){
    const {tools,reasoning,allowToolText}=protocol;
    this.protocol={tools,reasoning,allowToolText};
    this.forwarded=body;
    this.upstream=new Frames(body,this.protocol,this.ref);
    this.gateway=new Frames(body,{},this.ref);
  }
  raw=(frame:JsonObject,stream:boolean)=>this.upstream.frame(frame,stream);
  output=(frame:JsonObject,stream:boolean)=>this.gateway.frame(frame,stream);
  event=(type:Event,raw?:string)=>{
    this.upstream.event(type,raw);
    if(type==='done')this.gateway.event('done');
  };
  finish(id:string,model:string,session:unknown,runtimeId:unknown,m:JsonObject){
    const error=m.error==='upstream_http_error'?'http':m.error==='upstream_protocol_error'?'protocol':
      m.error==='client_disconnected'?'cancelled':m.error?'other':undefined;
    const stats=isObject(m.protocolStats)?m.protocolStats:{};
    const finding=stats.invalid?'parameters':stats.truncated?'truncated':stats.unknown?'unknown':stats.leaked?'marker':undefined;
    const trace=(kind:string,value:unknown)=>link(this.key,kind+'/'+(this.principal??id))(value);
    return record.parse({id,principal:this.principal,finding,normalizedCalls:stats.normalizedCalls,validation:stats.validation,time:this.started,model:link(this.key,'model')(model),client:link(this.key,'client')(this.client),
      session:trace('session',session),requestId:trace('request',runtimeId),
      task:trace('task',m.taskId),attempt:trace('attempt',m.attemptId),
      revision:m.revision,status:m.status??500,upstreamStatus:m.upstreamStatus,error,
      outcome:error||Number(m.status)>=400?'error':'normal',protocol:compactProtocol.parse(this.protocol),
      inbound:request(this.body,this.ref),forwarded:this.forwarded?request(this.forwarded,this.ref):undefined,
      upstream:this.upstream.finish(),gateway:this.gateway.finish()});
  }
}
