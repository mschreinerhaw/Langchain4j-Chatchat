import {spawnSync} from 'node:child_process';

const integer={type:'integer',minimum:0,maximum:100000000};
const part={type:'integer',minimum:1,maximum:127};
const hash={type:'string',pattern:'^[a-f0-9]{64}$'};
const path={type:'string',description:'New work/ or output/ file. HTML, JS, MJS, CSS, JSON, MD, CSV, SVG, TXT or work/*.py.'};
function tool(name,description,properties={},required=[]){
 return {name,description,inputSchema:{type:'object',additionalProperties:false,
  properties:{path,...properties},required:['path',...required]}};
}

export function plan({characters,sections=0,charts=0,rows=0,columns=0},limit,target,bytes=0){
 for(const n of [characters??0,sections,charts,rows,columns])
  if(!Number.isSafeInteger(n)||n<0||n>integer.maximum)throw Error('Expected a bounded nonnegative size');
 // A planning heuristic for generated source, not a tokenizer or a file size limit.
 const chars=characters??(sections*800+charts*1400+rows*Math.max(1,columns)*12);
 const estimate=chars?Math.ceil(chars/2):null;
 const risk=estimate===null?'UNKNOWN':estimate>target?'HIGH':'LOW';
 return {modelOutputLimit:limit,estimatedOutputTokens:estimate,risk,suggestedChunkTokens:target,
  recommendedStrategy:bytes?'RESUME':charts||rows?'TEMPLATE_COMPOSE':risk==='HIGH'?'CHUNKED_WRITE':'NATIVE_WRITE'};
}

export function fileTools(limit,target,proactive,htmlReport){
 const hint=proactive?(htmlReport?' Interactive HTML requested. Custom pages may exceed the output limit.':'')+' Single response budget '+limit+' tokens including arguments. Aim below '+target+' tokens per part. For many charts prefer ReportSpec/tableRef or Python over serializing data. Empty or clipped arguments did not save a part. Inspect before retrying.':'';
 return [
  tool('prepare','Estimate before writing. Supply total characters or planned sections/charts and inline rows/columns. Returns draft progress.'+hint,
   {characters:integer,sections:integer,charts:integer,rows:integer,columns:integer}),
  tool('inspect','Get draft or existing file bytes, digest, tail and nextPart. Inspect after interrupted calls.'),
  tool('append','Save one draft part starting at 1. Retry with identical content. To repair an existing part pass replaceSha256 of entire current draft. Publish with finalize.'+hint,
   {part,content:{type:'string',minLength:1,maxLength:16384},replaceSha256:hash},['part','content']),
  tool('compose','Append one numbered part from ordered literal text and SHA-pinned UTF-8 work/output files or drafts. Exact concatenation without escaping. Use inspect to obtain hashes.',
   {part,fragments:{type:'array',minItems:1,maxItems:32,items:{type:'object',additionalProperties:false,properties:{text:{type:'string'},path,sha256:hash}}}},['part','fragments']),
  tool('finalize','Check draft, publish atomically. Pass last part number as parts and latest draft sha256. Use browser test for rendered HTML.',
   {parts:part,sha256:hash},['parts','sha256'])
 ];
}

function parse(program,args,source){
 const r=spawnSync(program,args,{input:source,encoding:'utf8',timeout:3000,killSignal:'SIGKILL',
  maxBuffer:32768,cwd:'/',env:{PATH:'/usr/local/bin:/usr/bin:/bin'}});
 if(r.status!==0)throw Error(r.error?.code||r.stderr?.trim().slice(0,350)||'Parser unavailable');
}
const js=(source,module)=>parse(process.execPath,['--check','--input-type='+(module?'module':'commonjs'),'-'],source);
export function validate(path,data){
 if(path.endsWith('.json')){JSON.parse(data);return 'JSON_SYNTAX';}
 if(path.endsWith('.py')){
  parse('/usr/local/bin/python3',['-I','-B','-c','import sys; compile(sys.stdin.buffer.read(), "<draft>", "exec")'],data);
  return 'PYTHON_COMPILE';
 }
 if(/\.m?js$/.test(path)){js(data,path.endsWith('.mjs'));return 'JS_SYNTAX';}
 if(path.endsWith('.md')){
  let fence;
  for(const line of data.split('\n')){
   if(fence){if(fence.test(line))fence=null;continue;}
   const m=line.match(/^ {0,3}(\x60{3,}|~{3,})/);
   if(m)fence=new RegExp('^ {0,3}'+m[1][0]+'{'+m[1].length+',}\\s*$');
  }
  if(fence)throw Error('Unclosed Markdown fence');
  return 'MARKDOWN_FENCES';
 }
 if(path.endsWith('.html')){
  let count=0;
  const markup=data.replace(/<!--[\s\S]*?-->|<script\b([^>]*)>([\s\S]*?)<\/script\s*>/gi,(all,attrs,body)=>{
   if(attrs===undefined)return '';
   const type=attrs.match(/\btype\s*=\s*["']?([^\s"'>]+)/i)?.[1]?.toLowerCase();
   if(!/\bsrc\s*=/i.test(attrs)&&(!type||type==='module'||/^(application|text)\/javascript$/.test(type))){
    if(++count>16)throw Error('Too many inline scripts for static check; use browser test');
    js(body,type==='module');
   }
   return '';
  });
  if(/<\/?script\b/i.test(markup)||['html','body','style'].some(tag=>
   (markup.match(new RegExp('<'+tag+'\\b','gi'))||[]).length!==(markup.match(new RegExp('</'+tag+'\\s*>','gi'))||[]).length))
    throw Error('Check incomplete HTML, body, style or script tag');
  return 'HTML_BASIC_AND_INLINE_JS_ONLY';
 }
 return 'UTF8_ONLY';
}
