import {setTimeout as delay} from 'node:timers/promises';
import {createHash} from 'node:crypto';

export const modelInfoPath = '/model/v1/model/info';
export const skillPath = '/native-skills/mcp';
export const skillServer = 'runtime_skills';
const extension = 'io.modelcontextprotocol/skills';
const sha = text => createHash('sha256').update(text).digest('hex');

export function taskModelInfo(profile) {
  const {model, contextWindow, maxTokens, imageInput} = profile;
  if (typeof model !== 'string' || !model) throw Error('Missing task model');
  return {data:[{model_name:model, model_info:{
    mode:'chat', supports_function_calling:true, supports_vision:imageInput === true,
    ...(Number.isSafeInteger(contextWindow) && contextWindow > 0 ? {max_input_tokens:contextWindow} : {}),
    ...(Number.isSafeInteger(maxTokens) && maxTokens > 0 ? {max_output_tokens:maxTokens} : {}),
  }}]};
}

// A managed gateway can narrow a task's model capabilities, never extend its grant.
// Only the selected alias crosses the worker boundary. Direct providers stay local.
export async function discoverTaskModel(profile, origins, fetchImpl = fetch) {
  const result = taskModelInfo(profile);
  const url = new URL(profile.baseUrl);
  if (!origins.has(url.origin) || url.username || url.password || url.search || url.hash
      || !/^https?:$/.test(url.protocol) || !/\/v1\/?$/.test(url.pathname))
    throw Error('Model discovery requires a trusted gateway v1 endpoint');
  url.pathname = url.pathname.replace(/\/$/, '') + '/model/info';
  const response = await fetchImpl(url, {method:'GET', redirect:'error', signal:AbortSignal.timeout(5000),
    headers:{authorization:'Bearer '+profile.apiKey,accept:'application/json'}});
  if (response.status !== 200) {
    await response.body?.cancel();
    // Preserve status for startup diagnostics and avoid retrying a rejected grant.
    throw Object.assign(Error('Gateway model directory unavailable'),{status:response.status});
  }
  let bytes=0;
  const chunks=[];
  for await (const chunk of response.body) {
    bytes+=chunk.length;
    if (bytes > 2*1024*1024) throw Error('Gateway model directory exceeds budget');
    chunks.push(chunk);
  }
  const {data}=JSON.parse(Buffer.concat(chunks).toString('utf8'));
  const matches=Array.isArray(data) ? data.filter(row=>row?.model_name===profile.model) : [];
  if (matches.length!==1 || matches[0].model_info?.mode!=='chat')
    throw Error('Authorized chat model missing or ambiguous');
  const info=matches[0].model_info;
  const selected=result.data[0].model_info;
  for (const key of ['max_input_tokens','max_output_tokens']) {
    const limit=info[key];
    if (limit==null) continue;
    if (!Number.isSafeInteger(limit) || limit<=0 || selected[key]>limit)
      throw Error('Published model limits conflict with gateway');
    selected[key] ??= limit;
  }
  if (selected.max_input_tokens <= selected.max_output_tokens)
    throw Error('Invalid discovered model limits');
  if (selected.supports_vision && info.supports_vision!==true)
    throw Error('Published image support conflicts with gateway');
  selected.supports_function_calling=info.supports_function_calling===true;
  selected.supports_reasoning=info.supports_reasoning===true;
  // A Java-frozen preference must not acquire a gateway default. An explicit
  // empty list disables inference of generic efforts by OpenCode 2.6.7.
  if (selected.supports_reasoning && profile.requestedReasoningEffort===undefined
      && Array.isArray(info.reasoning_effort_levels)) {
    const allowed=new Set(['none','minimal','low','medium','high','xhigh','max']);
    const levels=[...new Set(info.reasoning_effort_levels.filter(level=>allowed.has(level)))];
    selected.reasoning_effort_levels=levels;
    if (levels.includes(info.default_reasoning_effort))
      selected.default_reasoning_effort=info.default_reasoning_effort;
  }
  return result;
}

export function runtimeProvider(model, {contextWindow, maxOutputTokens, imageInput}) {
  return {
    name:'Runtime model broker', env:['RUNTIME_OPENCODE_LOCAL'],
    package:'@opencode/ai/providers/openai-compatible',
    settings:{baseURL:'http://127.0.0.1:18329/model/v1'},
    discovery:{format:'litellm'},
    // Explicit model limits remain authoritative on cache misses and reconnects.
    models:{[model]:{limit:{context:contextWindow,output:maxOutputTokens},
      ...(imageInput === true ? {attachment:true,modalities:{input:['text','image'],output:['text']}} : {})}},
  };
}

// The native service connects MCP servers asynchronously. A successful Session
// creation alone does not mean the first model request will include the catalog.
export async function waitForSkillCatalog(api, signal) {
  for (;;) {
    const {data} = await api.call('/api/skill',{signal});
    if (!Array.isArray(data)) throw Error('Invalid native skill catalog');
    if (data.some(skill => skill.id?.startsWith(skillServer + ':'))) return;
    await delay(100, undefined, {signal});
  }
}

export function skillServerConfig(credential) {
  return {type:'remote',url:'http://127.0.0.1:18329'+skillPath,protocol:'legacy',
    codemode:false,pool:false,headers:{Authorization:'Bearer '+credential}};
}

// Only replace a simple name/description header. Preserve any other YAML
// (including invocation flags and multiline metadata) on the workspace path.
function instructions(text) {
  if (typeof text !== 'string') return;
  if (!/^\s*---/.test(text)) return text;
  const front = /^---\r?\n((?:(?:name|description):[^\r\n]*\r?\n){1,2})---\r?\n/.exec(text);
  if (front) return text.slice(front[0].length);
}

export function skillPins(entries) {
  return Object.fromEntries([...entries].map(([uri,{skill}]) => [uri,skill.resources[0].digest]));
}

export function partitionSkills(packages) {
  const staged = [], entries = new Map();
  for (const pkg of packages) {
    const file = pkg.files?.[0];
    // The native identifier is opaque. Keep the business name searchable
    // without shortening the approved description or exposing internal IDs.
    const label = String(pkg.name ?? '').trim();
    const detail = String(pkg.description ?? '').trim() || label;
    const named = label + ' — ' + detail;
    const description = label && !detail.includes(label) && named.length<=1024
      && !/[\x00-\x1f]/.test(label) ? named : detail;
    const body = instructions(file?.content);
    if (pkg.files?.length !== 1 || file.path !== 'SKILL.md' || file.encoding !== 'utf8'
        || !body?.trim() || typeof pkg.id !== 'string' || !pkg.id
        || !description || description.length > 1024 || /[\x00-\x1f]/.test(description)
        || Buffer.byteLength(file.content) > 256 * 1024 || !file.sha256) {
      staged.push(pkg);
      continue;
    }
    if (sha(file.content) !== file.sha256) throw Error('Skill source hash mismatch');
    const name = 'runtime-agent-' + sha(pkg.id).slice(0,24);
    const uri = 'skill://runtime/' + name + '/SKILL.md';
    if (entries.has(uri)) throw Error('Duplicate authorized Skill');
    const text = '---\nname: ' + name + '\ndescription: ' + JSON.stringify(description) + '\n---\n' + body;
    const resource = {uri, digest:'sha256:'+sha(text), size:Buffer.byteLength(text)};
    entries.set(uri, {skillId:pkg.id,version:pkg.version,skill:{uri,frontmatter:{name,description},resources:[resource]},text});
  }
  return {staged, entries};
}

// Recheck the Java grant on every read. New or changed packages require a new task.
export async function skillRpc(rpc, pins, loadPackages, observe) {
  const id = rpc?.id ?? null;
  const result = value => ({jsonrpc:'2.0',id,result:value});
  const fail = (code,message) => ({jsonrpc:'2.0',id,error:{code,message}});
  if (rpc?.jsonrpc !== '2.0' || typeof rpc.method !== 'string') return fail(-32600,'Invalid request');
  const {method,params} = rpc;
  if (method === 'initialize') return result({
    protocolVersion:params?.protocolVersion ?? '2025-06-18',
    capabilities:{resources:{},extensions:{[extension]:{}}},
    serverInfo:{name:skillServer,version:'1'},
  });
  if (method === 'notifications/initialized') return null;
  if (method === 'ping') return result({});
  if (method === 'resources/list') return result({resources:[]});
  if (!['skills/list','skills/get','resources/read'].includes(method))
    return fail(-32601,'Method not granted');
  if (method !== 'skills/list' && (typeof params?.uri !== 'string' || !Object.hasOwn(pins,params.uri)))
    return fail(-32002,'Skill unavailable');
  const {entries} = partitionSkills(await loadPackages());
  const approved = [...entries.values()].filter(({skill}) =>
    pins[skill.uri] === skill.resources[0].digest);
  const cache = {cacheScope:'private',ttlMs:0};
  if (method === 'skills/list') return result({...cache,skills:approved.map(({skill}) => skill)});
  const entry = approved.find(({skill}) => skill.uri === params?.uri);
  if (!entry) return fail(-32002,'Skill unavailable');
  if (method === 'skills/get') return result({...cache,skill:entry.skill});
  observe({name:skillServer+':'+entry.skill.frontmatter.name,skillId:entry.skillId,version:entry.version,
    bytes:entry.skill.resources[0].size,sha256:pins[entry.skill.uri].slice(7),digest:pins[entry.skill.uri]});
  return result({contents:[{uri:entry.skill.uri,mimeType:'text/markdown',text:entry.text}]});
}
