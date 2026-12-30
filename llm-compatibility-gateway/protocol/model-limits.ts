// Gateway v20 reference values. The third number is a request budget, not a model limit.
import { z } from 'zod';
type Family = 'qwen'|'deepseek'|'tencent'|'local'|'openai'|'glm';
type Entry = [Family,number,number?,number?];
const catalog = new Map<string,Entry>([
  ['qwen3.6-35b-a3b',['qwen',262144,65536,16384]],
  ['qwen3.6-plus',['qwen',1000000,65536,16384]],
  ['qwen3.7-plus',['qwen',1000000,131072,32768]],
  ['qwen3.7-flash',['qwen',1000000,131072,16384]],
  ['qwen3.7-flash-2026-07-15',['qwen',1000000,131072,16384]],
  ['qwen3.8-max',['qwen',1000000,131072,32768]],
  ['qwen3.8-flash',['qwen',1000000,131072,16384]],
  ['qwen3.8-omni-flash',['qwen',1000000,131072,16384]],
  ['qwen3.8-27b',['qwen',1000000,131072,32768]],
  ['qwen4-35b-a3b',['qwen',1000000,131072,32768]],
  ['deepseek-v4-pro',['deepseek',1048576,393216,32768]],
  ['deepseek-v4-flash',['deepseek',1048576,393216,32768]],
  ['minimax-m3',['tencent',1000000,512000,32768]],
  ['kimi-k3',['tencent',1000000,1000000,32768]],
  ['hy3',['tencent',256000,128000,16384]],
  ['kinfra-text-embedding-4b',['tencent',32000]],
  ['bge-small-zh-v1.5',['local',512]],
  ['glm-4.7',['glm',200000,128000,16384]],
  ['gpt-4o',['openai',128000,16384,8192]],
  ['gpt-4.1',['openai',1047576,32768,16384]],
  ['gpt-5',['openai',400000,128000,32768]],
]);

const tokens=z.number().int().min(1).max(100000000);
const modelId=z.string().min(1).max(240).regex(/^[\p{L}\p{N}_.:/\\+-]+$/u);
export const presetSchema=z.strictObject({
  id:modelId,aliases:z.array(modelId).max(16).optional(),
  contextWindow:tokens,maxOutput:tokens.optional(),budget:tokens.optional(),
  name:z.enum(['max_tokens','max_completion_tokens']).optional()
}).refine(r=>(!r.maxOutput||r.maxOutput<=r.contextWindow)&&(!r.budget||r.budget<=(r.maxOutput??0))&&(!r.name||!!r.budget),
  '请检查上下文、最大输出、默认预算及参数名的关系');
export type Preset=z.infer<typeof presetSchema>;
export const presetsSchema=z.array(presetSchema).max(300).superRefine((rows,ctx)=>{
  const seen=new Set<string>();
  for(const r of rows)for(const id of [r.id,...r.aliases??[]]){
    if(seen.has(id))ctx.addIssue({code:'custom',message:'重复的模型 ID 或别名：'+id});
    seen.add(id);
  }
  if(new TextEncoder().encode(JSON.stringify(rows)).length>131072)ctx.addIssue({code:'custom',message:'参数库超过 128 KiB'});
});
export const bundleSchema=z.strictObject({version:z.literal(1),models:presetsSchema});
export function savePreset(rows:Preset[],next:Preset){
  const old=rows.find(r=>r.id===next.id||r.aliases?.includes(next.id));
  if(old&&old.id!==next.id)throw Error('该 ID 已作为其他记录的别名，请先在离线参数库中调整');
  return presetsSchema.parse([...rows.filter(r=>r!==old),{...next,aliases:old?.aliases}]);
}
export function referenceId(raw:string){
  const leaf=raw.trim().split(/[\\/]/).pop()?.toLowerCase()??'';
  if(catalog.has(leaf))return leaf;
  // Remove only recognized packaging suffixes. Do not strip model versions or arbitrary prefixes.
  const id=leaf.replace(/\.gguf$/,'').replace(/(?:[-_.:](?:int[48]|fp8|bf16|fp16|awq|gptq|gguf|w[48]a(?:8|16)|q[2-8](?:_k(?:_[sml])?|_[01])?))+$/,'');
  return catalog.has(id)?id:undefined;
}

export type ListedModel={id:string;context_length?:number;context_window?:number;max_model_len?:number;max_output_tokens?:number};
export type Endpoint={origin:string;chatPath:string;offlineLimits?:Preset[]};
export const embedding=(s:Endpoint)=>/\/embeddings\/?$/.test(s.chatPath);
function vendor(s:Endpoint):Family {
  const host=new URL(s.origin).hostname;
  if (host==='api.openai.com') return 'openai';
  if (host==='open.bigmodel.cn') return 'glm';
  if (host==='api.deepseek.com') return 'deepseek';
  if (host==='tokenhub.tencentmaas.com') return 'tencent';
  if (/^(?:dashscope(?:-intl|-us)?|[\w.-]+\.maas)\.aliyuncs\.com$/.test(host)) return 'qwen';
  return 'local';
}
export function knownModels(s:Endpoint) {
  const family=vendor(s);
  const reference=[...catalog].filter(([,v])=>(family==='local'||v[0]===family)&&embedding(s)===(v[2]===undefined)).map(([k])=>k);
  return [...new Set([...(s.offlineLimits??[]).flatMap(r=>[r.id,...r.aliases??[]]),...reference])];
}
function positive(n?:number){return n&&Number.isSafeInteger(n)&&n>0?n:undefined;}
function lower(a?:number,b?:number){return a&&b?Math.min(a,b):a??b;}
export function recommend(s:Endpoint,id:string,list:ListedModel[]=[]){
  if(!id) return;
  const row=list.find(x=>x.id===id);
  const preset=s.offlineLimits?.find(r=>r.id===id||r.aliases?.includes(id));
  const key=referenceId(id)??'';
  const ref=catalog.get(key);
  const vector=embedding(s);
  if(!preset&&ref&&vector!==(ref[2]===undefined))return;
  const official=!!ref&&key===id.toLowerCase()&&ref[0]!=='local'&&ref[0]===vendor(s);
  const reported=lower(positive(row?.max_model_len),lower(positive(row?.context_length),positive(row?.context_window)));
  const output=vector?undefined:positive(row?.max_output_tokens);
  if(!preset&&!ref&&!reported&&!output)return;
  // An endpoint that publishes only its context does not establish a private output limit.
  const referenceOnly=!preset&&!official&&!reported&&!output;
  const fallback=official||referenceOnly?ref:undefined;
  const contextWindow=lower(reported,preset?preset.contextWindow:fallback?.[1]);
  const ceiling=lower(output,preset?preset.maxOutput:fallback?.[2]);
  const limit=vector||!ceiling?undefined:lower(contextWindow,ceiling);
  const budget=preset?preset.budget:ref?.[3];
  const sources=[(reported||output)&&'上游声明',preset?'管理员配置 · '+preset.id:
    ref&&(fallback||budget&&limit)?'内置参考 · '+key:undefined].filter(Boolean);
  return {contextWindow,maxOutput:limit,referenceOnly,reported:!!(reported||output),source:sources.join(' + '),
    budget:limit&&budget?Math.min(limit,budget):undefined,
    name:preset?preset.name??'max_tokens':key==='kimi-k3'||key.startsWith('gpt-')?'max_completion_tokens':'max_tokens'};
}
