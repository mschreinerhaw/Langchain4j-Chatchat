import {resolveParameter,parameterFeedback} from '../parameter-recovery.mjs';
import {pageHistory,receiptProjection} from './resource-receipts.mjs';
import {emptyExecutionFeedback} from './empty-results.mjs';
import {populationReader,snapshotMeaning,semanticView} from './snapshot-meaning.mjs';
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {createHash} from 'node:crypto';
import {lstatSync, readFileSync, realpathSync} from 'node:fs';
import {join} from 'node:path';

// Resolve only a missing inventory shorthand against this task's immutable
// transport index. The native reader retains authorization and pagination.
function inventoryTarget(root, path) {
  const alias = 'input/data-supply-manifest.json';
  if (path !== alias && path !== './' + alias && path !== join(root, alias)) return;
  try {
    if (!lstatSync(join(root, 'input')).isDirectory() ||
        lstatSync(join(root, alias), {throwIfNoEntry:false})) return;
    const index = join(root, 'input/manifest.json');
    const stat = lstatSync(index);
    if (!stat.isFile() || stat.size > 4194304) return;
    const {schemaVersion, files} = JSON.parse(readFileSync(index, 'utf8'));
    if (schemaVersion !== 'coding_node_input.v1' || !Array.isArray(files)) return;
    const matches = files.filter(f => typeof f?.path === 'string' &&
      /^input\/data\/\d+\/data-supply-manifest\.json$/.test(f.path));
    if (matches.length !== 1) return;
    const [entry] = matches;
    const target = join(root, entry.path);
    if (realpathSync(target) !== target) return;
    const mounted = lstatSync(target);
    if (mounted.isFile() && mounted.size === entry.size) return entry.path;
  } catch {
    // Preserve native errors for unavailable or inconsistent mounts.
  }
}

// Only project the default read of a large, immutable Runtime inventory. Explicit
// pagination, programmatic reads, evidence and the signed file stay unchanged.
export function inventoryPreview(root, input) {
  if (typeof input?.path !== 'string' || Object.keys(input).some(k => k !== 'path')) return;
  const relative = input.path.startsWith(root + '/') ? input.path.slice(root.length + 1) : input.path;
  if (!/^input\/data\/\d+\/data-supply-manifest\.json$/.test(relative)) return;
  const path = join(root, relative);
  try {
    const stat = lstatSync(path);
    if (!stat.isFile() || stat.size < 4096 || stat.size > 16777216 || realpathSync(path) !== path) return;
    const manifest = JSON.parse(readFileSync(path, 'utf8'));
    if (manifest.schemaVersion !== 'native-data-supply-inventory.v1' || !Array.isArray(manifest.datasets)) return;
    const datasets = [];
    const populations=populationReader(root);
    for (const {semantics, verifiedSnapshotFacts, ...entry} of manifest.datasets) {
      if (!entry.path || !entry.contextPath) return;
      if(semantics && entry.datasetReference && ['DELIVERED_SNAPSHOT','VERIFIED_EMPTY_SNAPSHOT'].includes(entry.inputStatus)){
        const aliases=Object.entries(manifest.queryBindings??{}).filter(([,id])=>id===entry.datasetReference);
        if(aliases.length===1){
          const row=snapshotMeaning(entry,semantics,aliases[0][0],populations(entry));
          entry.sourceSemantics=semanticView(row);
        }
      }
      datasets.push(entry);
    }
    const view={...manifest,datasets};
    const catalog=manifest.analysisCatalog;
    // The direct-analysis catalog repeats the same immutable dataset inventory.
    // Keep statuses, paths and all non-duplicate fields visible.
    if(Array.isArray(catalog?.dataset_refs)){
      const refs=new Map(datasets.map(d=>[d.datasetReference,d]));
      view.analysisCatalog={...catalog,dataset_refs:catalog.dataset_refs.map(ref=>{
        const original=ref.datasetReference&&refs.get(ref.datasetReference);
        if(!original||ref.path!==original.path||ref.sha256!==original.sha256)return ref;
        return Object.fromEntries(Object.entries(ref).filter(([k,v])=>
          ['datasetReference','path','contextPath','inputStatus'].includes(k)||
          (!['semantics','verifiedSnapshotFacts'].includes(k)&&JSON.stringify(v)!==JSON.stringify(original[k]))));
      })};
    }
    const index = JSON.stringify(view);
    if (Buffer.byteLength(index) > Math.min(stat.size * 0.75, 48000)) return;
    return 'Runtime inventory index for ' + relative + ' (not the raw file). ' +
      'Before aggregation verify time coverage and row grain. Row counts need an event key or a verified one-row-per-event contract to count events. A snapshot alone cannot establish habits. Use analysis_catalog({semantics:alias}) for definitions. ' +
      'Source labels are declarations, not directions or code mappings. See contextPath for details. Full semantics and verifiedSnapshotFacts ' +
      'are in the original JSON, available via read with offset=1 or programmatic access.\n' + index;
  } catch {
    return;
  }
}

// Project only the successful native read result. Never reopen a file or
// bypass native path/permission checks. Explicit ranges retain native semantics.
export function snapshotPreview(root, input, text) {
  if (typeof input?.path !== 'string' || Object.keys(input).some(key => key !== 'path')) return;
  const path = input.path.replace(/^\.\//, '');
  const relative = path.startsWith(root + '/') ? path.slice(root.length + 1) : path;
  if (!/^input\/data\/\d+\/source-\d+\.jsonl$/.test(relative) || Buffer.byteLength(text) <= 6144) return;
  const prefix = Buffer.from(text).subarray(0, 3072).toString('utf8').replace(/\uFFFD$/, '');
  const boundary = prefix.lastIndexOf('\n');
  const sample = boundary >= 1024 ? prefix.slice(0, boundary) : prefix;
  return JSON.stringify({
    type: 'snapshot_preview', path: relative, format: 'jsonl', partial: true,
    nativeResultBytes: Buffer.byteLength(text), nativeResultSha256: hash(text),
    access: {page: {path: relative, offset: 1, limit: 5}, fullFile: relative},
    nativeReadPrefix: sample
  });
}

const parser = fileURLToPath(new URL('./snapshot_query.py', import.meta.url));
const hash = value => createHash('sha256').update(JSON.stringify(value)).digest('hex');

function fixedSnapshot(input) {
  if (Object.keys(input).some(k => k !== 'command') || input.command.length > 16384) return false;
  try {
    return execFileSync('/usr/local/bin/python3', ['-I','-B','-S',parser], {
      input:input.command, encoding:'utf8', timeout:1000, maxBuffer:1024, stdio:['pipe','pipe','ignore'],
    }).trim() === 'snapshot';
  } catch { return false; }
}

// Only after native authorization and execution. Retain digests, never page data.
// Mutable results must be read natively every time. Remember only the last
// returned digest per path, never file contents or a prior authorization.
export function resultHistory(root) {
  const seen = new Map();
  return (sessionID,input,text) => {
    if (!sessionID || typeof input?.path !== 'string' || Object.keys(input).length !== 1) return;
    const path = input.path.startsWith(root+'/') ? input.path.slice(root.length+1) : input.path.replace(/^\.\//,'');
    if (!/^output\/result\/[^./\\\x00-\x1f][^/\\\x00-\x1f]*\.(?:txt|jsonl?|csv|tsv)$/i.test(path) || path.length > 512) return;
    const key = hash([sessionID,path]);
    const last = seen.get(key);
    seen.delete(key);
    const bytes = Buffer.byteLength(text);
    if (bytes < 2048) return;
    const digest = hash(text);
    const count = last?.digest === digest ? last.count+1 : 1;
    if (seen.size >= 128) seen.delete(seen.keys().next().value);
    seen.set(key,{digest,count});
    if (count === 1) return;
    return JSON.stringify({type:'result_repeat',path,count,partial:true,nativeResultBytes:bytes,
      nativeResultSha256:digest, note:'Identical default read response. Reuse prior evidence if sufficient. For details request offset and limit or process the file directly.',
      page:{path,offset:1,limit:20},nativeReadPrefix:Buffer.from(text).subarray(0,512).toString('utf8').replace(/\uFFFD$/,'')});
  };
}

export function snapshotHistory(root) {
  const pages = new Map();
  return (sessionID,input,text) => {
    if (typeof input?.path !== 'string' || Object.keys(input).some(k=>!['path','offset','limit'].includes(k))) return;
    const path = input.path.startsWith(root+'/') ? input.path.slice(root.length+1) : input.path.replace(/^\.\//,'');
    if (!/^input\/data\/\d+\/source-\d+\.jsonl?$/.test(path) || Buffer.byteLength(text)<2048) return;
    const nativeResultSha256 = hash(text);
    const key = hash([sessionID,path,input.offset,input.limit,nativeResultSha256]);
    const count = (pages.get(key) ?? 0)+1;
    pages.delete(key);
    if (pages.size>=128) pages.delete(pages.keys().next().value);
    pages.set(key,count);
    // A deliberate retry of an explicit page can recover its full contents after compaction.
    if (count===1 || (('offset' in input || 'limit' in input) && count%2===1)) return;
    return JSON.stringify({type:'snapshot_repeat',path,count,partial:true,nativeResultSha256,
      nativeResultBytes:Buffer.byteLength(text),offset:input.offset,limit:input.limit,
      access:{fullFile:path,page:'Retry explicit page for full text or change offset/limit'},
      nativeReadPrefix:Buffer.from(text).subarray(0,640).toString('utf8').replace(/\uFFFD$/,'')});
  };
}

// Metadata is attached to a native exploration result only once per compaction.
// Read the worker's root binding, never a directory supplied by a tool call.
export function resumeDiscovery(binding, summary) {
  let pending=false;
  return {
    request(request) {
      if(request.kind==='compaction' && request.sessionID===binding.id) pending=true;
    },
    after(event) {
      if(!pending || event.sessionID!==binding.id || event.status!=='completed') return;
      if(event.result?.isError) return;
      if(event.tool==='runtime_python_status') {pending=false;return;}
      if(!['read','glob','shell','write','edit','apply_patch'].includes(event.tool) || !Array.isArray(event.result?.content)
          || (event.tool==='shell' && event.result.metadata?.exit!==0)) return;
      pending=false;
      try {
        const text=summary(binding.progressDir);
        if(text) event.result.content=[...event.result.content,{type:'text',text}];
      } catch { /* Optional metadata must not invalidate a successful read. */ }
    }
  };
}

function progressBinding(){
  try {
    const path=process.env.OPENCODE_CONFIG+'.progress';
    const info=lstatSync(path);
    if(info.uid!==0 || !info.isFile() || (info.mode & 0o022) || info.size>2048) return;
    return JSON.parse(readFileSync(path,'utf8'));
  } catch { return; }
}

// Reuse only SDK-confirmed identical deliveries within one uncompacted session.
// Keep the full preview, pagination and table binding usable by callers.
export function queryHistory(){
  const seen=new Map();
  return {
    reset(){seen.clear();},
    observe({sessionID,input,result}){
      let data;
      try{data=JSON.parse(result.content[0].text);}catch{return;}
      if(result.isError||data?.status!=='SUCCEEDED'||data.tool!=='analysis.query'||
          !data.resultTable||!data.resultRef?.sha256||!Array.isArray(data.preview)||
          !Number.isSafeInteger(data.rows)||data.sampleScope||data.evidenceNote)return;
      const key=hash([sessionID,input,data.resultTable,data.resultRef.sha256,data.fields,data.rows,
        data.preview,data.previewComplete,data.pagination]);
      const prior=seen.get(key)??0;
      if(!prior&&seen.size>=128)seen.delete(seen.keys().next().value);
      seen.set(key,prior+1);
      if(!prior||data.computation!=='reused'||Object.hasOwn(data,'replay'))return;
      const replay={priorIdenticalResults:prior,newRows:0,tableRef:data.resultTable,
        totalRows:data.rows,previewRows:data.preview.length,complete:data.previewComplete===true};
      // Do not round arbitrary-precision values by reserializing the SDK preview.
      const part=result.content[0];
      part.text=part.text.slice(0,part.text.lastIndexOf('}'))+',"replay":'+JSON.stringify(replay)+'}';
    }
  };
}

export default {
  id: 'runtime-analysis',
  async setup({tool,session}) {
    let discovery;
    const receipts=receiptProjection();
    const queries=queryHistory();
    const branches=branchProgress(Number(process.env.ANALYSIS_STAGNANT_LIMIT)>0 ? Number(process.env.ANALYSIS_STAGNANT_LIMIT):3);
    let pages=pageHistory();
    const observeEmpty = emptyExecutionFeedback(progressBinding);
    if(session) await session.hook('model.request',request=>{
      const owner=progressBinding();
      if(request.sessionID===owner?.id){
        receipts.begin();
        if(owner?.parameterChannel&&request.kind!=='compaction')request.headers['x-runtime-parameter-channel']=owner.parameterChannel;
      }
      if(request.kind!=='compaction')branches.request(request.sessionID);
      observeEmpty.request(request);
      if(request.kind!=='compaction') return;
      queries.reset();
      pages=pageHistory();
      const binding=progressBinding();
      if(!binding) return;
      discovery ??= resumeDiscovery(binding,dir=>execFileSync('/usr/local/bin/node',
        [fileURLToPath(new URL('./resume.mjs',import.meta.url)),dir,binding.draftDir??''],
        {env:{},timeout:2000,maxBuffer:4096,encoding:'utf8',stdio:['ignore','pipe','ignore']}));
      discovery.request(request);
    });
    const recovery=parameterFeedback();
    const root = process.cwd();
    let skillContext;
    const previous = new Map();
    const repeat = snapshotHistory(root);
    const resultRepeat = resultHistory(root);
    // A second successful execution is an independent check. A third
    // identical query on the same immutable input cannot add evidence.
    await tool.hook('execute.before', event => {
      resolveParameter(event,progressBinding());
      // A complete Python payload can use the execute tool's field name.
      // Keep the native write path, permission checks and execution unchanged.
      const input = event.input;
      if (event.tool === 'read') {
        const target = inventoryTarget(root, input?.path);
        if (target) event.input = {...input, path:target};
        return;
      }
      if (event.tool === 'write' && input && Object.keys(input).sort().join(',') === 'path,source'
          && typeof input.path === 'string' && /^(?:\/workspace\/|\.\/)?(?:work\/)?[\p{L}\p{N}_-][\p{L}\p{N}_.-]*\.py$/u.test(input.path)
          && typeof input.source === 'string' && input.source.length <= 16384
          && input.source.trim() && input.source.isWellFormed() && !input.source.includes('\0')) {
        event.input = {path:input.path, content:input.source};
      }
      const last = previous.get(event.sessionID);
      if (!last || event.tool !== 'shell' || !event.input ||
          last.input !== hash(event.input) || Date.now() - last.at > 120000) return;
      // Never reuse a mutable command's result or report a skipped operation as successful.
      if (!last.fixed) {
        if (last.count >= 3) throw Error('Repeated shell operation blocked: three consecutive identical successful executions with unchanged output. No command executed.');
        return;
      }
      throw Error('Duplicate snapshot query skipped. Two consecutive executions already returned identical output.');
    });
    function projectResult(event) {
      const {sessionID, tool:name, input, result} = event;
      if (!sessionID) return;
      const last = previous.get(sessionID);
      previous.delete(sessionID);
      if (event.status !== 'completed' || result?.content?.length !== 1 ||
          result.content[0].type !== 'text' || typeof result.content[0].text !== 'string') return;
      if (name === 'runtime_python_analysis_query') queries.observe(event);
      if (!result.isError && (name?.startsWith('runtime_direct_')||name?.startsWith('runtime_resources_'))) {
        const binding=progressBinding();
        if(binding?.id===sessionID && binding.resources?.some(t=>name==='runtime_direct_'+t||name==='runtime_resources_'+t)){
          const part=result.content[0];
          if(part.text.length<=65536)try{
            const value=JSON.parse(part.text);
            const info=pages(name,typeof input==='string'?JSON.parse(input):input,value);
            if((info?.matchingPreviousRows || info?.emptyResponsesForInput) && !Object.hasOwn(value,'_runtimePage'))
              part.text=part.text.slice(0,part.text.lastIndexOf('}'))+',"_runtimePage":'+JSON.stringify(info)+'}';
          }catch{} // Keep non-JSON tool results intact.
        }
      }
      if(name==='skill' && !result.isError && sessionID===progressBinding()?.id && !skillContext){
        const path=inventoryTarget(root,'input/data-supply-manifest.json');
        if(path)try{
          const inventory=JSON.parse(readFileSync(join(root,path),'utf8'));
          const populations=populationReader(root),tables=[];
          for(const entry of inventory.datasets){
            const bindings=Object.entries(inventory.queryBindings??{}).filter(([,v])=>v===entry.datasetReference);
            if(bindings.length!==1||!entry.semantics||!entry.deliveredRowCount)continue;
            const row=snapshotMeaning(entry,entry.semantics,bindings[0][0],populations(entry));
            tables.push(semanticView(row));
            if(Buffer.byteLength(JSON.stringify(tables))>4096){tables.pop();break;}
          }
          if(tables.length){
            skillContext={tables,scope:'Snapshot counts describe physical records only. Match Skills to declared grain, population, units and period. Read fullDefinition for the actual rules. Ask about material conflicts or disclose unresolved assumptions. Unspecified event identity requires qualification. Numeric signs alone do not define business events.',details:'analysis_catalog({semantics:alias})'};
            result.content[0].text+='\n[runtime.skill-snapshot.v1] '+JSON.stringify(skillContext);
          }
        }catch{} // Native Skill content remains authoritative and independently usable.
      }
      if (name === 'read') {
        if (result.isError) return;
        const index = resultRepeat(sessionID,input,result.content[0].text) ??
          repeat(sessionID,input,result.content[0].text) ?? snapshotPreview(root, input, result.content[0].text) ?? inventoryPreview(root, input);
        if (index) result.content = [{type:'text', text:index}];
        return;
      }
      // Ignore failed, background and truncated executions.
      if (name !== 'shell' || result.metadata?.exit !== 0 || result.metadata.truncated !== false ||
          result.metadata.status !== 'completed' || typeof input?.command !== 'string') return;
      const text = result.content[0].text;
      const digest = hash([input,text]);
      const count = last?.digest === digest ? last.count + 1 : 1;
      if (previous.size >= 128) previous.delete(previous.keys().next().value);
      const fixed = count >= 2 && fixedSnapshot(input);
      previous.set(sessionID, {digest,count,fixed,input:hash(input),at:Date.now()});
      if (fixed) {
        result.content = [{type:'text', text:'[Runtime: snapshot query verified twice, exit 0. Output byte-identical to preceding result.]'}];
      } else if (count > 1) {
        result.content = [{type:'text',text:'[Runtime execution receipt: identical command, exit 0 and identical output ' +
          count + ' times consecutively in this session. No new output.]\n' + text}];
      }
    }
    await tool.hook('execute.after', event=>{
      recovery(event,progressBinding());
      branches.observe(event);
      projectResult(event);
      const projected=event.tool==='execute' && event.sessionID===progressBinding()?.id && receipts.project(event);
      observeEmpty(event,projected);
      discovery?.after(event);
    });
  },
};

// Count model turns, never parallel calls within the same turn. A changed
// observation or a different page starts a fresh evidence chain.
export function branchProgress(limit=3) {
  const sessions=new Map();
  function state(id){
    if(!sessions.has(id)){
      if(sessions.size>=64)sessions.delete(sessions.keys().next().value);
      sessions.set(id,{round:0,seen:new Map()});
    }
    return sessions.get(id);
  }
  return {
    request(id){if(id)state(id).round++;},
    observe({sessionID,tool,input,result,status}){
      if(!sessionID || status!=='completed'||result?.content?.length!==1 ||
        !['runtime_python_analysis_catalog','runtime_python_analysis_query','runtime_python_analysis_discover'].includes(tool))return;
      const part=result.content[0];
      if(typeof part.text!=='string'||part.text.length>131072)return;
      let value;
      try{value=JSON.parse(part.text);}catch{return;}
      if(!value||value.analysisItem||value.status!=='SUCCEEDED'||result.isError)return;
      const {seen,round}=state(sessionID);
      if(!round)return;
      const key=hash([tool,input]);
      const evidence=hash(value.resultRef?.sha256 ?
        [value.resultTable,value.resultRef.sha256,value.rows,value.fields,value.pagination]:part.text);
      const prior=seen.get(key);
      const count=prior?.evidence===evidence ? prior.count+Number(prior.round!==round):1;
      if(!prior&&seen.size>=128)seen.delete(seen.keys().next().value);
      seen.set(key,{evidence,count,round});
      if(count<limit || Array.isArray(value))return;
      const item={status:'SKIPPED',reason:'NO_NEW_EVIDENCE',observations:count,evidence,
        missing:'No additional information in this branch',resume:'Use prior facts. Return to this question with changed evidence. Deliver other results and specify unresolved requirements.'};
      part.text=part.text.slice(0,part.text.lastIndexOf('}'))+',"analysisItem":'+JSON.stringify(item)+'}';
    }
  };
}
