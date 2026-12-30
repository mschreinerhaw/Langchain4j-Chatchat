import {validationFailures,type ValidationFailure} from '../protocol/legacy-tools.js';
import {z} from 'zod';
import {protocolSchema,type Protocol} from '../protocol/compat-schema.js';
import {nativeRejections,parameterFailures} from '../protocol/native-tools.js';
import {ResponseProtocol} from '../protocol/compat.js';
import {isObject,type JsonObject} from '../protocol/rules.js';

const name=z.string().regex(/^t[0-9]{1,3}$/);
const finish=z.enum(['stop','tool_calls','length','content_filter','other']);
const field=z.enum(['reasoning_content','reasoning','thinking']);
const frame=z.object({
  text:z.string(),reason:field.optional(),end:finish.optional(),
  calls:z.array(z.object({index:z.number().int().min(0).max(127),id:z.boolean(),
    name:name.optional(),args:z.string().optional()}).strict()).max(128).optional()
}).strict();
const primitive=z.enum(['string','number','integer','boolean','array','object','null']);
export const declaration=z.object({name,closed:z.boolean(),properties:z.array(z.object({
  key:z.string().regex(/^[pt][0-9]{1,5}$/),type:primitive.optional(),required:z.boolean()
}).strict()).max(256)}).strict();
export type Declaration=z.infer<typeof declaration>;
export const sample=z.object({
  format:z.literal('gateway-structure-v1'),stream:z.boolean(),complete:z.boolean(),
  protocol:protocolSchema.pick({tools:true,reasoning:true,allowToolText:true}),
  schemas:z.array(declaration).max(128).optional(),parallel:z.boolean().optional(),selection:z.enum(['auto','none','required']).optional(),
  names:z.array(name).max(128),frames:z.array(frame).min(1).max(4096)
}).strict();
type Frame=z.infer<typeof frame>;
export type ReplayEvidence={arguments:string[];valid:boolean;rejection?:string;validation?:ValidationFailure};
export function replayField(input:unknown,evidence?:ReplayEvidence){
  const data=sample.parse(input);
  const tools=data.names.map(name=>{
    const schema=data.schemas?.find(s=>s.name===name);
    const fields=schema?.properties??[];
    const parameters={type:'object',properties:Object.fromEntries(fields.map(p=>[p.key,p.type?{type:p.type}:{}])),
      required:fields.filter(p=>p.required).map(p=>p.key),additionalProperties:!schema?.closed};
    return {type:'function',function:{name,parameters}};
  });
  const calls=new Map<number,string>();
  const args=new Map<number,string>();
  const ids=new Set<number>();
  let ended=false,reasoning=false;
  try{
    const parser=new ResponseProtocol(data.protocol,{tools,parallel_tool_calls:data.parallel,tool_choice:data.selection});
    for(const f of data.frames){
      if(ended)return 'rejected';
      const message={content:f.text,...(f.reason?{[f.reason]:'x'}:{}),
        ...(f.calls?{tool_calls:f.calls.map(c=>({
          ...(data.stream?{index:c.index}:{}),...(c.id?{id:'call_'+c.index,type:'function'}:{}),
          function:{name:c.name,arguments:c.args}
        }))}:{})};
      const key=data.stream?'delta':'message';
      const out=parser.normalize({choices:[{index:0,[key]:message,finish_reason:f.end??null}]},data.stream);
      const choice=(out.choices as JsonObject[])[0];
      const item=choice[key] as JsonObject;
      reasoning ||= Boolean(item.reasoning_content);
      if(Array.isArray(item.tool_calls))for(const [i,c] of item.tool_calls.entries()){
        const index=c.index??i;
        if(c.id)ids.add(index);
        args.set(index,(args.get(index)??'')+(c.function?.arguments??''));
        calls.set(index,(calls.get(index)??'')+(c.function?.name??''));
      }
      ended=!!choice.finish_reason;
    }
    if(!ended&&!data.complete)return 'incomplete';
    parser.assertFinished();
    if(!ended||!data.complete)return 'incomplete';
    if(evidence){
      for(const [i,value] of args){
        try{
          const object=JSON.parse(value);
          if(!isObject(object)||!ids.has(i)||!data.names.includes(calls.get(i)??''))evidence.valid=false;
          const shape=Object.entries(object).map(([k,v])=>[
            /^[pt][0-9]+$/.test(k)?k:'other',Array.isArray(v)?'array':v===null?'null':typeof v
          ]).sort();
          evidence.arguments.push(JSON.stringify(shape));
        }catch{evidence.valid=false;}
      }
    }
    return (calls.size?'calls/'+[...calls.values()].join(','):'text')+(reasoning?'/reasoning':'');
  }catch(error){
    if(evidence&&isObject(error)){
      evidence.valid=false;
      evidence.validation=validationFailures.get(error);
      evidence.rejection=nativeRejections.get(error)??(evidence.validation||parameterFailures.has(error)?'schema':'protocol');
    }
    return 'rejected';
  }
}

// Keep only protocol syntax. Match tags across deltas, then restore the number and
// ordering of content fragments. No schema, messages, original IDs or values leave memory.
export function mask(text:string,aliases:Map<string,string>){
  const words=new Map<string,string>();
  const numbers=new Map<string,string>();
  return text.replace(/\\(?:u[0-9a-fA-F]{4}|["\\/bfnrt])|function(?=<｜tool▁sep｜>)|(?<=\x60\x60\x60)json\b|<\/?(?:tool_call|think|arg_key|arg_value|function|parameter)>|<(?:function|parameter)=|<\/?｜DSML｜ ?(?:function_calls|tool_calls|calls|invoke|parameter)\b|<｜tool▁(?:calls?▁(?:begin|end)|sep)｜>|"string"(?=\s*:)|string="(?:true|false)"|(?:name|arguments)(?=["']?\s*[:=])|[\p{L}\p{M}\p{N}_-]+|[^]/gu,
    (token:string,offset:number)=>{
      if(token.startsWith('\\')&&token.length>1)return token.length===6?'\\u0078':token;
      const context=text.slice(Math.max(0,offset-40),offset);
      if(aliases.has(token)&&(/(?:<parameter=|<function=|<arg_key>|<tool_call>|name=")$/.test(context)
        ||/^\s*"\s*:/.test(text.slice(offset+token.length,offset+token.length+12))&&
          (!['name','arguments'].includes(token)||!/<tool_call>\s*\{\s*"|"\s*,\s*"$/.test(context))))return aliases.get(token)!;
      if(token==='function'||token==='json'||token.startsWith('<')&&token.length>1||token.startsWith('string="')||token==='"string"')return token;
      if(/^(?:name|arguments|true|false|null)$/.test(token))return token;
      if(/^[\s{}[\]":,<>\/=.'()\\\x60]$/.test(token))return token;
      if(/^-?\d+$/.test(token)){
        if(!numbers.has(token)&&numbers.size<8192)numbers.set(token,String(101+numbers.size));
        return numbers.get(token)??'1';
      }
      if(!words.has(token)&&words.size<8192)words.set(token,'x'+words.size);
      return aliases.get(token)??words.get(token)??'x';
    });
}

export class FieldCapture {
  private frames:Frame[]=[];
  private size=0;
  private stream=true;
  private aliases=new Map<string,string>();
  private invalid=false;
  private symbols=new Map<string,string>();
  private schemas?:Declaration[];
  private parallel?:boolean;
  private selection?:'auto'|'none'|'required';
  constructor(body:JsonObject,private protocol:Protocol,project=false){
    if(Array.isArray(body.tools))for(const t of body.tools){
      if(this.aliases.size>=128){this.invalid=true;break;}
      if(typeof t?.function?.name==='string')this.aliases.set(t.function.name,'t'+(this.aliases.size+1));
    }
    this.symbols=new Map(this.aliases);
    if(project){
      this.schemas=[];
      if(typeof body.parallel_tool_calls==='boolean')this.parallel=body.parallel_tool_calls;
      if(body.tool_choice==='auto'||body.tool_choice==='none'||body.tool_choice==='required')this.selection=body.tool_choice;
      let n=0;
      if(Array.isArray(body.tools))for(const t of body.tools.slice(0,128)){
        const name=this.aliases.get(t?.function?.name);
        if(!name)continue;
        const obj=t.function.parameters;
        const properties=isObject(obj?.properties)?Object.entries(obj.properties).slice(0,256).map(([key,v])=>{
          if(!this.symbols.has(key))this.symbols.set(key,'p'+(++n));
          return {key:this.symbols.get(key)!,type:isObject(v)?primitive.safeParse(v.type).data:undefined,
            required:Array.isArray(obj.required)&&obj.required.includes(key)};
        }):[];
        this.schemas.push({name,properties,closed:obj?.additionalProperties===false});
      }
    }
  }
  schema(){return this.schemas;}
  alias(value:unknown){return typeof value==='string'?this.aliases.get(value):undefined;}
  masked(text:string){return mask(text,this.symbols);}
  add(raw:JsonObject,stream:boolean){
    if(this.invalid)return;
    try{
      this.stream=stream;
      this.size+=Buffer.byteLength(JSON.stringify(raw));
      if(this.size>512000||this.frames.length>=4096||!Array.isArray(raw.choices))throw Error();
      if(!raw.choices.length)return;
      const [c]=raw.choices;
      const item=c[stream?'delta':'message'];
      if(raw.choices.length!==1||c.index!==0||!isObject(item)||item.function_call||
         (item.content!=null&&typeof item.content!=='string'))throw Error();
      const part:Frame={text:item.content??''};
      part.reason=field.options.find(k=>!!item[k]);
      if(c.finish_reason!=null)part.end=finish.safeParse(c.finish_reason).data??'other';
      if(Array.isArray(item.tool_calls))part.calls=item.tool_calls.map((call,i)=>({
        index:call.index??i,id:!!call.id,name:typeof call.function?.name==='string'?call.function.name:undefined,
        args:typeof call.function?.arguments==='string'?call.function.arguments:undefined
      }));
      this.frames.push(part);
    }catch{this.invalid=true;this.frames=[];}
  }
  finish(complete:boolean){
    try{
      if(this.invalid||!this.frames.length)return;
      // Join names and arguments before masking: a fragment can end inside a key or escape.
      const groups=new Map<number,NonNullable<Frame['calls']>>();
      for(const f of this.frames)for(const c of f.calls??[]){
        const group=groups.get(c.index)??[];
        group.push(c);groups.set(c.index,group);
      }
      for(const group of groups.values()){
        const full=group.map(c=>c.name??'').join('');
        const raw=group.map(c=>c.args??'').join('');
        const args=this.masked(raw);
        let pos=0,assigned=false;
        for(const c of group){
          if(c.name!==undefined){
            c.name=assigned?undefined:this.aliases.get(full)??'t0';
            assigned=true;
          }
          if(c.args!==undefined){
            const end=pos+c.args.length;
            c.args=args.slice(Math.round(pos*args.length/(raw.length||1)),Math.round(end*args.length/(raw.length||1)));
            pos=end;
          }
        }
      }
      const safe=this.masked(this.frames.map(f=>f.text).join(''));
      let offset=0,total=0;
      const length=this.frames.reduce((n,f)=>n+f.text.length,0);
      for(const f of this.frames){
        total+=f.text.length;
        const next=length?Math.round(total*safe.length/length):0;
        f.text=safe.slice(offset,next);offset=next;
      }
      const {tools,reasoning,allowToolText}=this.protocol;
      const data=sample.parse({format:'gateway-structure-v1',stream:this.stream,complete,
        protocol:{tools,reasoning,allowToolText},schemas:this.schemas,parallel:this.parallel,selection:this.selection,names:[...this.aliases.values()],frames:this.frames});
      return data;
    }catch{return;}
    finally{this.frames=[];}
  }
}
