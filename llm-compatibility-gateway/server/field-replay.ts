import {z} from 'zod';
import {protocolSchema,type Protocol} from '../protocol/compat-schema.js';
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
const sample=z.object({
  format:z.literal('gateway-structure-v1'),stream:z.boolean(),complete:z.boolean(),
  protocol:protocolSchema.pick({tools:true,reasoning:true,allowToolText:true}),
  names:z.array(name).max(128),frames:z.array(frame).min(1).max(4096)
}).strict();
type Frame=z.infer<typeof frame>;
export function replayField(input:unknown){
  const data=sample.parse(input);
  const tools=data.names.map(name=>({type:'function',function:{name,parameters:{type:'object',properties:{}}}}));
  const calls=new Map<number,string>();
  let ended=false,reasoning=false;
  try{
    const parser=new ResponseProtocol(data.protocol,{tools});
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
        calls.set(index,(calls.get(index)??'')+(c.function?.name??''));
      }
      ended=!!choice.finish_reason;
    }
    parser.assertFinished();
    if(!ended||!data.complete)return 'incomplete';
    return (calls.size?'calls/'+[...calls.values()].join(','):'text')+(reasoning?'/reasoning':'');
  }catch{return 'rejected';}
}

// Keep only protocol syntax. Match tags across deltas, then restore the number and
// ordering of content fragments. No schema, messages, original IDs or values leave memory.
function mask(text:string,aliases:Map<string,string>){
  const words=new Map<string,string>();
  return text.replace(/function(?=<｜tool▁sep｜>)|(?<=\x60\x60\x60)json\b|<\/?(?:tool_call|think|arg_key|arg_value|function|parameter)>|<(?:function|parameter)=|<\/?｜DSML｜ ?(?:function_calls|tool_calls|calls|invoke|parameter)\b|<｜tool▁(?:calls?▁(?:begin|end)|sep)｜>|"string"(?=\s*:)|string="(?:true|false)"|(?:name|arguments)(?=["']?\s*[:=])|[\w-]+|[^]/g,
    token=>{
      if(token==='function'||token==='json'||token.startsWith('<')&&token.length>1||token.startsWith('string="')||token==='"string"')return token;
      if(/^(?:name|arguments|true|false|null)$/.test(token))return token;
      if(/^[\s{}[\]":,<>\/=.'()\\\x60]$/.test(token))return token;
      if(/^-?\d+$/.test(token))return '1';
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
  constructor(body:JsonObject,private protocol:Protocol){
    if(Array.isArray(body.tools))for(const t of body.tools){
      if(this.aliases.size>=128){this.invalid=true;break;}
      if(typeof t?.function?.name==='string')this.aliases.set(t.function.name,'t'+(this.aliases.size+1));
    }
  }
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
        index:call.index??i,id:!!call.id,name:call.function?.name?this.aliases.get(call.function.name)??'t0':undefined,
        args:typeof call.function?.arguments==='string'?mask(call.function.arguments,new Map()):undefined
      }));
      this.frames.push(part);
    }catch{this.invalid=true;this.frames=[];}
  }
  finish(complete:boolean){
    try{
      if(this.invalid||!this.frames.length)return;
      const safe=mask(this.frames.map(f=>f.text).join(''),this.aliases);
      let offset=0,total=0;
      const length=this.frames.reduce((n,f)=>n+f.text.length,0);
      for(const f of this.frames){
        total+=f.text.length;
        const next=length?Math.round(total*safe.length/length):0;
        f.text=safe.slice(offset,next);offset=next;
      }
      const {tools,reasoning,allowToolText}=this.protocol;
      const data=sample.parse({format:'gateway-structure-v1',stream:this.stream,complete,
        protocol:{tools,reasoning,allowToolText},names:[...this.aliases.values()],frames:this.frames});
      return data;
    }catch{return;}
    finally{this.frames=[];}
  }
}
