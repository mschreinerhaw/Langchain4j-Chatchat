import {Worker} from 'node:worker_threads';
import {GatewayError} from './config.js';
import {routes,type Policy} from './history.js';
import {link} from './history-capture.js';
import type {JsonObject} from '../protocol/rules.js';
import type {Protocol} from '../protocol/compat-schema.js';
import type {FastifyInstance,FastifyRequest} from 'fastify';

type Client={id:string;mode:string;capturePrincipal?:{tenant:string;user:string}};
type Failure={time:number;id:string;reason:string};
const unavailable=()=>new GatewayError(503,'capture_unavailable','捕获服务暂不可用，模型转发不受影响');
// Free-form prompts, tool outputs, attachments, credentials and user metadata
// are never needed for structural replay. Do not copy them into the queue.
function project(b:JsonObject){
  const {temperature,top_p,max_tokens,max_completion_tokens,n,top_k,stream,tools,parallel_tool_calls,tool_choice}=b;
  const messages=Array.isArray(b.messages)?b.messages.slice(-4097).map(m=>({
    role:m?.role,content:Array.isArray(m?.content)?[]:m?.content==null?null:'x',
    tool_call_id:m?.tool_call_id,tool_calls:Array.isArray(m?.tool_calls)?m.tool_calls.slice(0,129).map((c:{id?:unknown;function?:JsonObject})=>({
      id:c?.id,function:{name:c?.function?.name,arguments:c?.function?.arguments}
    })):undefined
  })):[];
  return {temperature,top_p,max_tokens,max_completion_tokens,n,top_k,stream,parallel_tool_calls,messages,
    tool_choice:typeof tool_choice==='string'?tool_choice:tool_choice?'specific':undefined,
    tools:Array.isArray(tools)?tools.slice(0,129).map(t=>{
      const fn=t?.function,s=fn?.parameters;
      const properties=s?.properties&&typeof s.properties==='object'?Object.fromEntries(
        Object.keys(s.properties).slice(0,257).map(k=>[k,{type:s.properties[k]?.type}])):undefined;
      return {function:{name:fn?.name,parameters:{properties,required:s?.required,additionalProperties:s?.additionalProperties===false?false:undefined}}};
    }):undefined};
}
export class CaptureQueue {
  private worker?:Worker;
  private policy?:Policy;
  private principals=new Map<string,string>();
  private pending=new Map<string,number>();
  private rpc=new Map<number,{ok:(v:any)=>void;fail:(e:Error)=>void}>();
  private serial=0;
  private used=0;
  private peak=0;
  private lost=0;
  private failures:Failure[]=[];
  private closed=false;
  private paused=false;
  private generation=0;
  readonly ready:Promise<void>;
  constructor(private file:string,private key:Buffer,private clients:Client[],private metadata:(hours:number)=>void){
    this.ready=new Promise(resolve=>{
      const timer=setTimeout(resolve,4000).unref();
      this.start(()=>{clearTimeout(timer);resolve();});
    });
  }
  private drop(id:string,reason:string){
    this.lost++;
    this.failures.unshift({time:Date.now(),id,reason});
    this.failures.length=Math.min(30,this.failures.length);
  }
  private start(ready:()=>void){
    if(this.closed)return;
    const retry=()=>{
      ready();
      this.worker=undefined;this.policy=undefined;
      for(const [id,bytes] of this.pending){this.drop(id,'worker');this.used-=bytes;}
      this.pending.clear();
      for(const cb of this.rpc.values())cb.fail(unavailable());
      this.rpc.clear();
      if(!this.closed)setTimeout(()=>this.start(ready),5000).unref();
    };
    try{
      const w=new Worker(new URL('./capture-writer.js',import.meta.url),{
        env:Object.fromEntries(Object.entries(process.env).filter(([k])=>k.startsWith('CAPTURE_'))),
        execArgv:[],resourceLimits:{maxOldGenerationSizeMb:192},
        workerData:{file:this.file,key:this.key,clients:this.clients.map(({id,mode,capturePrincipal})=>({id,mode,capturePrincipal}))}
      });
      this.generation++;
      this.worker=w;
      w.on('error',()=>console.error('Capture worker unavailable'));
      w.once('exit',retry);
      w.on('message',m=>{
        if(m.policy){
          if(!this.policy||m.policy.version>=this.policy.version)this.policy=m.policy;
          this.paused=m.paused;
          this.principals=m.principals;
          this.metadata(m.policy.metadataHours);
          ready();
        }else if(m.id){
          this.used-=this.pending.get(m.id)??0;
          this.pending.delete(m.id);
          if(m.failure)this.drop(m.id,m.failure);
        }else{
          const cb=this.rpc.get(m.serial);
          this.rpc.delete(m.serial);
          if(m.error)cb?.fail(new GatewayError(m.status,'capture_history',m.error));
          else cb?.ok(m.result);
        }
      });
    }catch{retry();}
  }
  private call(action:string,body:unknown,actor='',params?:unknown):Promise<any>{
    return new Promise((ok,fail)=>{
      if(!this.worker||this.rpc.size>=16)return fail(unavailable());
      const serial=++this.serial;
      const timer=setTimeout(()=>{this.rpc.delete(serial);fail(unavailable());},35000).unref();
      this.rpc.set(serial,{ok:v=>{clearTimeout(timer);ok(v);},fail:e=>{clearTimeout(timer);fail(e);}});
      this.worker.postMessage({action,body,actor,params,serial});
    });
  }
  async audit(...args:[string,string,boolean,number,string]){await this.call('audit',args);}
  register(admin:FastifyInstance,owner:(req:FastifyRequest)=>string){
    routes(admin,owner,async(action,body,actor,params)=>{
      const result=await this.call(action,body,actor,params);
      if(action==='list'||action==='stats')Object.assign(result.storage,{lost:this.lost,failures:this.failures,queued:this.pending.size,queueBytes:this.used,peak:this.peak});
      return result;
    },async()=>{
      this.closed=true;
      try{await this.call('close',{});}catch{}finally{await this.worker?.terminate();}
    });
  }
  begin(id:string,client:string,model:string,body:JsonObject,trace?:Record<string,string>){
    const p=this.policy;
    if(!p){this.drop(id,'worker');return;}
    const principal=this.principals.get(client);
    if(p.client&&(principal||p.client!==link(this.key,'client')(client)))return;
    if(p.mode==='off'||p.model&&p.model!==model||p.principal&&p.principal!==principal)return;
    if(p.deepUntil&&p.deepUntil<=Date.now())return;
    if(p.mode==='session'||p.mode==='task'){
      if(!principal||!p.target||p.target!==link(this.key,p.mode+'/'+principal)(trace?.[p.mode+'Id']))return;
    }
    if(this.paused){this.drop(id,'disk');return;}
    if(p.mode==='once'){
      this.policy={...p,mode:'off',version:p.version+1};
      void this.call('once',{client,model,trace,version:p.version}).catch(()=>this.drop(id,'claim'));
    }
    const started=Date.now(),generation=this.generation;
    const overhead=4096;
    if(this.used+overhead>96*1024*1024){this.drop(id,'queue');return;}
    this.used+=overhead;
    let bytes=overhead,limited=false,failed=false;
    const events:string[]=[];
    const append=(type:string,value?:unknown,stream?:boolean,extra?:unknown,encoded?:string)=>{
      if(failed||limited)return;
      try{
        const ms=Math.max(0,Date.now()-started);
        // Both wire strings are already valid JSON. Avoid serializing every delta twice.
        const line=encoded!==undefined?'["'+type+'",'+ms+','+encoded+','+stream+']':
          JSON.stringify([type,ms,type==='in'||type==='start'?project(value as JsonObject):value,stream,extra]);
        const n=line.length*2+192;
        if(this.used+n>96*1024*1024){failed=true;return;}
        if(bytes-overhead+n>p.requestKiB*2048){limited=true;return;}
        events.push(line);bytes+=n;this.used+=n;this.peak=Math.max(this.peak,this.used);
      }catch{failed=true;}
    };
    append('in',body);
    return {
      start:(v:JsonObject,protocol:Protocol)=>append('start',v,false,protocol),
      raw:(v:JsonObject,s:boolean,wire?:string)=>append('raw',v,s,undefined,wire),
      output:(v:JsonObject,s:boolean,wire?:string)=>append('output',v,s,undefined,wire),
      event:(type:string,raw?:string)=>append(type,raw),
      finish:(metrics:JsonObject)=>{
        if(!failed&&generation===this.generation&&this.worker){
          try{
            const {status,revision,error,upstreamStatus,protocolStats,firstTokenMs,upstreamHeadersMs,requestBytes,elapsedMs,taskId,attemptId}=metrics;
            this.worker.postMessage({id,started,events:'['+events.join(',')+']',client,model,principal,trace,limited,deepUntil:p.deepUntil,
              metrics:{status,revision,error,upstreamStatus,protocolStats,firstTokenMs,upstreamHeadersMs,requestBytes,elapsedMs,taskId,attemptId}});
            this.pending.set(id,bytes);return;
          }catch{}
        }
        this.used-=bytes;this.drop(id,failed?'queue':'worker');
      }
    };
  }
}
