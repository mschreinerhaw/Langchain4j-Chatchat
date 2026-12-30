// Gateway v20 reference values. The third number is a request budget, not a model limit.
type Family = 'qwen'|'deepseek'|'tencent'|'local';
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
]);

export type ListedModel={id:string;context_length?:number;context_window?:number;max_model_len?:number;max_output_tokens?:number};
export type Endpoint={origin:string;chatPath:string};
export const embedding=(s:Endpoint)=>/\/embeddings\/?$/.test(s.chatPath);
function vendor(s:Endpoint):Family {
  const host=new URL(s.origin).hostname;
  if (host==='api.deepseek.com') return 'deepseek';
  if (host==='tokenhub.tencentmaas.com') return 'tencent';
  if (/^(?:dashscope(?:-intl|-us)?|[\w.-]+\.maas)\.aliyuncs\.com$/.test(host)) return 'qwen';
  return 'local';
}
export function knownModels(s:Endpoint) {
  const family=vendor(s);
  return [...catalog].filter(([,v])=>(family==='local'||v[0]===family)&&embedding(s)===(v[2]===undefined)).map(([k])=>k);
}
function positive(n?:number){return n&&Number.isSafeInteger(n)&&n>0?n:undefined;}
function lower(a?:number,b?:number){return a&&b?Math.min(a,b):a??b;}
export function recommend(s:Endpoint,id:string,list:ListedModel[]=[]){
  if(!id) return;
  const row=list.find(x=>x.id===id);
  const key=id.toLowerCase();
  const ref=catalog.get(key);
  const vector=embedding(s);
  if(ref&&vector!==(ref[2]===undefined))return;
  const official=!!ref&&ref[0]!=='local'&&ref[0]===vendor(s);
  const reported=positive(row?.max_model_len)??positive(row?.context_length)??positive(row?.context_window);
  const output=vector?undefined:positive(row?.max_output_tokens);
  if(!ref&&!reported&&!output)return;
  // An endpoint that publishes only its context does not establish a private output limit.
  const referenceOnly=!official&&!reported&&!output;
  const contextWindow=lower(reported,official||referenceOnly?ref?.[1]:undefined);
  const ceiling=lower(output,official||referenceOnly?ref?.[2]:undefined);
  const limit=vector||!ceiling?undefined:lower(contextWindow,ceiling);
  return {contextWindow,maxOutput:limit,referenceOnly,reported:!!(reported||output),
    budget:limit&&ref?.[3]?Math.min(limit,ref[3]):undefined,
    name:key==='kimi-k3'?'max_completion_tokens':'max_tokens'};
}
