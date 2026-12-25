import {createHash,randomUUID} from 'node:crypto';
import {constants} from 'node:fs';
import {open,readFile,realpath,rename,writeFile} from 'node:fs/promises';
import {join} from 'node:path';

const hash=b=>createHash('sha256').update(b).digest('hex');
const object=x=>x && typeof x==='object' && !Array.isArray(x);
const id=x=>typeof x==='string' && !Object.hasOwn(Object.prototype,x) && /^[a-zA-Z][\w]{0,47}$/.test(x);
const assert=(ok,message)=>{if(!ok)throw Error(message);};
const quote=k=>'"'+k+'"';
export function compile(doc){
  assert(object(doc) && doc.version===1 && Array.isArray(doc.steps) && doc.steps.length>0 && doc.steps.length<=32,'Use version 1 and 1–32 steps');
  const mode=doc.mode??'guided';
  assert(['free','guided','standard'].includes(mode),'Unknown analysis mode');
  const steps=new Map();
  for(const s of doc.steps){
    assert(id(s?.id) && !steps.has(s.id),'Invalid or duplicate step id');
    const deps=s.dependsOn??[],dims=s.dimensions??[],metrics=s.metrics??[];
    assert(Array.isArray(deps)&&deps.every(id)&&Array.isArray(dims)&&dims.every(id)&&Array.isArray(metrics),s.id+': invalid dependencies or dimensions');
    assert(typeof s.sql==='string' && s.sql.trim() && (s.required===undefined || typeof s.required==='boolean'),s.id+': specify sql and boolean required');
    assert(s.check===undefined || s.check==='empty',s.id+': check queries return violation rows');
    assert(!s.check||!metrics.length,s.id+': checks cannot aggregate away violation rows');
    const fields=new Set(dims),columns=dims.map(quote);
    for(const m of metrics){
      assert(id(m?.field)&&!fields.has(m.field)&&typeof m.formula==='string'&&m.formula.trim()&&
        typeof m.label==='string'&&m.label.trim()&&typeof m.definition==='string'&&m.definition.trim()&&
        typeof m.unit==='string'&&Number.isInteger(m.precision)&&m.precision>=0&&m.precision<=10,s.id+': invalid metric definition');
      fields.add(m.field);
      columns.push('round(('+m.formula+'),'+m.precision+') AS '+quote(m.field));
    }
    const sql=metrics.length?'SELECT '+columns.join(', ')+' FROM ('+s.sql+') AS source_rows'+
      (dims.length?' GROUP BY '+dims.map(quote).join(', ')+' ORDER BY '+dims.map(quote).join(', '):''):s.sql;
    assert(sql.length<=16384,s.id+': query too long');
    for(const [,ref] of sql.matchAll(/\{\{(\w+)\}\}/g))assert(deps.includes(ref),s.id+': undeclared dependency '+ref);
    steps.set(s.id,{...s,sql,metrics,dimensions:dims,dependsOn:deps,required:s.required!==false});
  }
  const ordered=[],visiting=new Set();
  function visit(key){
    const s=steps.get(key);
    assert(s&&!visiting.has(key),'Missing or cyclic dependency '+key);
    if(ordered.includes(s))return;
    visiting.add(key);
    for(const dep of s.dependsOn)visit(dep);
    visiting.delete(key);
    ordered.push(s);
  }
  for(const key of steps.keys())visit(key);
  if(doc.report){
    assert(Array.isArray(doc.report.sections)&&doc.report.sections.length,'Missing sections');
    for(const section of doc.report.sections)
      assert(object(section)&&steps.has(section.step)&&!steps.get(section.step).check,'Unknown report source');
  }
  return {mode,steps:ordered,report:doc.report};
}

async function verified(path,sha256,size){
  const file=join('/workspace',path);
  assert(await realpath(file)===file,'Redirected resource');
  const handle=await open(file,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
  try{
    const stat=await handle.stat();
    assert(stat.isFile()&&stat.nlink===1&&stat.size<=49152&&stat.size===size,'Invalid resource size');
    const bytes=await handle.readFile();
    assert(hash(bytes)===sha256,'Resource digest mismatch');
    return bytes;
  }finally{await handle.close();}
}

export async function discover(directory,inputs){
  let grants=[];
  try{grants=JSON.parse(await readFile(join(directory,'..','disclosed-skills.json'),'utf8'));}
  catch{}
  const skill=/^\.agents\/skills\/runtime-(?:agent|image)-[a-z0-9-]+\/(?:references\/)?analysis\.json$/;
  const attachment=/^input\/data\/\d+\/[^/\\]+\.analysis\.json$/;
  const entries=new Map();
  for(const file of [...grants.filter(x=>skill.test(x.path)),...inputs.filter(x=>attachment.test(x.path))].slice(0,12)){
    const key=hash(file.path).slice(0,12);
    try{
      const bytes=await verified(file.path,file.sha256,file.size);
      entries.set(key,{path:file.path,digest:hash(bytes),bytes});
    }catch{entries.set(key,{path:file.path,error:'Unverified resource'});}
  }
  return entries;
}

export function draftGuide(input){
  let draft=input?.draft;
  if(typeof draft==='string'){
    try{draft=JSON.parse(draft);}catch{return input;}
  }
  if(!object(draft)||!Object.hasOwn(draft,'guide')||Object.keys(draft).length!==1)return input;
  assert(input.guide===undefined||input.guide===draft.guide,'Conflicting guide references');
  const {draft:ignored,...args}=input;
  return {...args,guide:draft.guide};
}

export function overview(entries){
  return [...entries].map(([guide,{path,error}])=>({guide,path,error}));
}

// Expose structure, never source SQL, free-form labels or step instructions in tool metadata.
export function guideIndex(entries){
  const index=[];
  for(const [guide,entry] of entries){
    if(!entry.bytes)continue;
    try{
      const plan=compile(JSON.parse(entry.bytes.toString('utf8').replace(/^\uFEFF/,'')));
      if(plan.mode==='free')continue;
      const steps=plan.steps.map(s=>({id:s.id,...(!s.required?{optional:true}:{}),
        ...(s.check?{audit:true}:{}),...(s.metrics.length?{by:s.dimensions,measures:s.metrics.map(m=>m.field)}:{})}));
      const row={guide,mode:plan.mode,steps,sections:plan.report?.sections.length};
      if(JSON.stringify(row).length>640)row.steps=steps.length;
      index.push(row);
    }catch{/* Keep invalid resources inspectable via catalog, never offer execution. */}
  }
  return index;
}

export function runTool(index){
  if(!index.length)return;
  const ids=index.map(x=>x.guide);
  return {name:'analysis_run_guide',description:'Execute verified analysis configuration via DuckDB after checking scope and formulas. Reuse complete results. Returns missing checks and layout if available. Optional extra SQL remains available. '+
    (ids.length===1?'Call {} for all required steps. ':'Choose guide via analysis_catalog. ')+JSON.stringify(index.slice(0,2)),
    inputSchema:{type:'object',additionalProperties:false,required:ids.length===1?[]:['guide'],
      properties:{guide:{type:'string',enum:ids},steps:{type:'array',items:{type:'string'},minItems:1,maxItems:32},
        bindings:{type:'object',additionalProperties:{type:'string'},description:'Corrected source step to registered resultTable. Rechecks dependents.'}}}};
}

// Keep the verified result grain beside its executable reference. A replacement
// proves column availability only, not the configured formulas.
function reusePlan(step,row){
  if(!step.metrics.length || row?.status!=='done' || !row.resultTable || row.replaced)return;
  const measures=step.metrics.slice(0,12).map(({field,formula,unit,precision,label})=>({
    field,unit:unit.slice(0,40),precision,label:label.slice(0,80),
    ...(formula.length<=160?{formula}:{})}));
  return {step:step.id,tableRef:row.resultTable,by:step.dimensions,measures,
    ...(measures.length<step.metrics.length?{more:true}:{}),
    from:'FROM '+row.resultTable,
    ...(row.rows>0 && row.rows<=2000 && step.dimensions.length===1?{
      evidence:{tableRef:row.resultTable,highest:'{{stat:argmax:'+measures[0].field+':'+step.dimensions[0]+'}}',
        maximum:'{{stat:max:'+measures[0].field+'}}'}}:{})};
}

// Only suggest the guide alongside a related result. Never substitute a query
// on the basis of field names or equal preview values.
export function continuation(catalog,receipt){
  if(!catalog?.reportBinding || catalog.missing?.length || receipt?.status!=='SUCCEEDED' ||
      receipt.scratch || receipt.sampleScope || !receipt.resultTable || !Array.isArray(receipt.fields))return;
  const match=catalog.computed?.find(r=>r.tableRef===receipt.keyedEvidence?.overlap?.resultTable ||
    r.tableRef===receipt.resultTable || (r.by.length && r.by.every(k=>receipt.fields.includes(k)) &&
      r.measures.some(m=>receipt.fields.includes(m.field))));
  // A scalar check is not a substitute for a grouped table. Still surface
  // the independently verified pending layout, even across different grains.
  if(!match && receipt.rows!==0 && receipt.rows!==1 && receipt.computation!=='reused')return;
  const {tool,draft}=catalog.reportBinding;
  return {tool,draft,...(match?{candidate:match.tableRef,by:match.by}:{}),
    next:'Verify grain and filters. Keep the configured layout via guide. Add only new findings via conclusions or appendSections. Use sections for a custom layout.'};
}

export function keepGuideHandoff(feedback,configured){
  if(!configured?.draft?.guide)return feedback;
  const next='已完成配置计算，复查未产生新数据。可直接调用 '+configured.tool+' '+JSON.stringify(configured.draft)+
    ' 添加 summary、conclusions 或 appendSections。仍可自主补充分析或编程。';
  const update=hint=>{
    const {draft,...rest}=hint;
    return {...rest,next};
  };
  return {...feedback,notice:next,configuredReport:configured,
    reportBinding:{...feedback.reportBinding,tool:configured.tool,draft:configured.draft},
    ...(feedback.reuseFeedback?{reuseFeedback:update(feedback.reuseFeedback)}:{}),
    ...(feedback.cycleFeedback?{cycleFeedback:update(feedback.cycleFeedback)}:{})};
}

export function layout(plan,state){
  assert(plan.report,'No report layout declared. Use resultTable directly.');
  const sections=plan.report.sections.map(({step,...section})=>{
    if(step===undefined)return section; // Native section supplied by the caller.
    const s=plan.steps.find(x=>x.id===step),row=state[step];
    assert(s&&!s.check&&row?.status==='done'&&row.resultTable,'Missing report source '+step);
    assert(section.tableRef===undefined||section.tableRef===row.resultTable||section.tableRef==='result:'+row.resultTable,
      'Conflicting tableRef for '+step+'. Omit tableRef to bind the registered result.');
    const labels={},units={};
    for(const m of s.metrics){
      const projection=section.fields??(Array.isArray(section.y)?[section.x,...section.y]:null);
      if(projection && !projection.includes(m.field))continue;
      labels[m.field]=m.label;
      if(m.unit)units[m.field]=m.unit;
    }
    return {...section,labels:{...labels,...section.labels},units:{...units,...section.units},tableRef:row.resultTable};
  });
  return {...plan.report,version:2,sections};
}

export async function guideCall({entry,directory,progress,query,render},name,args){
  assert(entry?.bytes,'Select a verified guide from analysis_catalog');
  const plan=compile(JSON.parse(entry.bytes.toString('utf8').replace(/^\uFEFF/,'')));
  const path=join(directory,'guide-'+entry.digest+'.json');
  let state={};
  try{state=JSON.parse(await readFile(path,'utf8'));}catch(e){if(e.code!=='ENOENT')throw e;}
  const persist=async()=>{
    const tmp=path+'.'+randomUUID();
    await writeFile(tmp,JSON.stringify(state),{flag:'wx',mode:0o600});
    await rename(tmp,path);
  };
  const refs=Object.values(state).map(r=>r.resultTable).filter(Boolean);
  const live=refs.length?await progress.recentQueries({tables:refs}):[];
  for(const s of plan.steps){
    const r=state[s.id];
    if(r?.resultTable&&(!live.some(x=>x.resultTable===r.resultTable&&x.registration)||
        s.dependsOn.some(k=>state[k]?.status!=='done'))){delete state[s.id];delete state.$report;}
  }
  const current=state.$report && (await progress.status()).dashboards?.find(x=>
    x.sha256===state.$report.sha256 && x.paths?.includes(state.$report.path));
  const binding=()=>{
    if(current && state.$report)return;
    if(!render || !plan.report || plan.mode==='free')return;
    const ready=plan.report.sections.every(s=>state[s.step]?.status==='done');
    if(ready)return {tool:'runtime_python_frontend_generate_report',draft:{guide:args.guide},
      sections:plan.report.sections.map((s,i)=>({section:i+1,step:s.step,tableRef:state[s.step].resultTable,
        title:s.title?.slice?.(0,80),component:s.component??'auto',x:s.x,y:s.y,fields:s.fields})),
      extend:'Keep guide and omit sections. Optional conclusions keyed by section number and appendSections for extra results.'};
  };
  const status=()=>({
    reportBinding:binding(),
    ...(name==='frontend_generate_report'?{}:{computed:plan.steps.map(s=>reusePlan(s,state[s.id])).filter(Boolean).slice(0,6)}),
    guide:args.guide,mode:plan.mode,digest:entry.digest,
    missing:plan.steps.filter(s=>s.required&&state[s.id]?.status!=='done').map(s=>s.id),
    steps:plan.steps.map(s=>({id:s.id,required:s.required,dependsOn:s.dependsOn,
      status:s.dependsOn.some(k=>state[k]?.status!=='done')?'waiting':'pending',...state[s.id]}))
  });
  if(name==='analysis_catalog'){
    assert(Object.keys(args).every(k=>k==='guide'),'Use guide separately from other catalog options');
    const checks=current?.checks;
    const desktop=checks?.find(x=>x.path===state.$report.path&&x.viewport==='desktop');
    const complete=!status().missing.length;
    return {...status(),...(plan.mode==='free'?{}:{execute:{tool:'runtime_python_analysis_run_guide',arguments:{guide:args.guide}}}),definitions:plan.steps,layout:plan.report,report:state.$report,
      ...(plan.mode==='standard'?{conforms:complete&&!Object.values(state).some(x=>x.replaced)&&
        (!plan.report||Boolean(state.$report?.layoutMatched&&desktop?.status==='succeeded'))}:{}),
      desktop:checks?.length?checks:'unverified'};
  }
  assert(plan.mode!=='free','Free mode: choose analysis_query SQL and report sections yourself');
  if(name==='analysis_query')
    assert(Object.keys(args).every(k=>['guide','steps','bindings','title'].includes(k)),'Use guide with steps or bindings alone. Results already include resultRef and resultTable. See analysis_catalog with guide to recover saved files without rerunning SQL.');
  if(args.bindings!==undefined){
    assert(!args.base,'Revise a base without guide or bindings');
    if(typeof args.bindings==='string'){
      try{args={...args,bindings:JSON.parse(args.bindings)};}catch{throw Error('Use bindings as a step to resultTable object');}
    }
    assert(object(args.bindings),'Expected step to resultTable mapping');
    const rows=await progress.recentQueries(args.bindings);
    const dirty=new Set();
    for(const [key,ref] of Object.entries(args.bindings)){
      const step=plan.steps.find(s=>s.id===key);
      const result=rows.find(x=>x.resultTable===ref&&x.registration&&x.kind==='DELIVERY'&&!x.sampleScope);
      assert(step&&!step.check&&!step.dependsOn.length&&result&&
        [...step.dimensions,...step.metrics.map(m=>m.field)].every(k=>result.fields.includes(k)),
        'Bind only a registered full result with matching columns to a source step: '+key);
      if(state[key]?.status==='done' && state[key].resultTable===ref)continue;
      state[key]={status:'done',resultTable:ref,resultRef:result.resultRef,rows:result.rows,fields:result.fields,replaced:true};
      dirty.add(key);
    }
    for(const s of plan.steps)if(s.dependsOn.some(k=>dirty.has(k))){delete state[s.id];dirty.add(s.id);}
    if(dirty.size){delete state.$report;await persist();}
  }
  if(name==='analysis_query'){
    const selected=args.steps??plan.steps.filter(x=>x.required).map(x=>x.id);
    assert(Array.isArray(selected)&&selected.length&&selected.every(k=>plan.steps.some(s=>s.id===k)),'Select valid step ids');
    const wanted=new Set(selected);
    for(const s of [...plan.steps].reverse())if(wanted.has(s.id))for(const k of s.dependsOn)wanted.add(k);
    const results=[];
    const reused=plan.steps.filter(s=>wanted.has(s.id)&&state[s.id]?.status==='done')
      .map(s=>({step:s.id,resultTable:state[s.id].resultTable}));
    for(const s of plan.steps){
      if(!wanted.has(s.id)||state[s.id]?.status==='done'||s.dependsOn.some(k=>state[k]?.status!=='done'))continue;
      const sql=s.sql.replace(/\{\{(\w+)\}\}/g,(_,dep)=>{
        assert(s.dependsOn.includes(dep)&&/^r_[a-f0-9]{20}$/.test(state[dep]?.resultTable),'Unknown result '+dep);
        return state[dep].resultTable;
      });
      const receipt=await query({sql});
      const {rows,resultTable,resultRef,fields,preview}=receipt;
      const issues=[];
      if(!resultTable||!Number.isInteger(rows)||!Array.isArray(fields))issues.push(String(receipt.error||receipt.message||'No registered result').slice(0,450));
      else{
        if(s.check==='empty'&&rows!==0)issues.push('Validation found '+rows+' violation rows. Inspect the result and correct the calculation or disclose discrepancies.');
        for(const k of [...s.dimensions,...s.metrics.map(m=>m.field)])if(!fields.includes(k))issues.push('Missing field '+k);
      }
      state[s.id]={status:issues.length?'review':'done',resultTable,resultRef,rows,fields,issues};
      const sample=preview?.slice(0,3);
      const result={id:s.id,resultTable,previewComplete:receipt.previewComplete===true && sample?.length===rows && JSON.stringify(sample).length<=1500,preview:JSON.stringify(sample??[]).length<=1500?sample:undefined,grainReview:receipt.grainReview};
      if(!issues.length && result.preview?.length && s.dimensions.length && s.metrics.length &&
          result.preview.every(row=>object(row)&&s.dimensions.every(k=>Object.hasOwn(row,k)))){
        // These are the registered result positions, independent of subsequent ranking or UI sort.
        const rowKeys=result.preview.map((row,index)=>({row:index+1,
          where:Object.fromEntries(s.dimensions.map(k=>[k,row[k]]))}));
        result.rowKeys=rowKeys;
        const key=s.dimensions[0];
        if(rows<=2000 && s.dimensions.length===1 && rowKeys.length){
          const v=rowKeys[0].where[key];
          if(typeof v==='string'&&/^[^:{}\r\n]{1,80}$/.test(v))
            result.lookupExample='{{lookup:'+resultTable+':'+s.metrics[0].field+':'+key+'='+v+'}}';
        }
        if(rows<=2000)result.metricExample={tableRef:resultTable,field:s.metrics[0].field,where:rowKeys[0].where};
      }
      results.push(result);
      await persist();
    }
    const repeat=reused.length>0&&!results.length;
    const existing=current && state.$report;
    const reuseHint='Report already assembled. Use existingReport for desktop checks or revise via base and changes.';
    return {...status(),results,...(reused.length?{reused}:{}),...(existing?{existingReport:existing}:{}),...(repeat?{
      computation:'reused',remaining:existing?reuseHint:
        binding()?'Computation complete. Submit reportBinding.draft to frontend_generate_report.':'Use registered results directly. Only query missing measures.'
    }:{}),...(results.some(r=>r.rowKeys)?{
      bindingHint:'For one string dimension use lookupExample with the exact key. For other groups use metrics with exact where values and {{metric:id}} for named groups. Row positions belong only to that resultTable. Never borrow positions from a ranking or another query.'
    }:{}),...(args.title?{note:'title is presentation metadata. Pass it to frontend_generate_report.'}:{}),next:status().missing.length?
      'Review missing steps. For a corrected source use bindings with a registered resultTable to rerun dependent checks.':
      existing?reuseHint:binding()?'Computed measures are ready. Send reportBinding.draft plus summary directly to frontend_generate_report. For additional ratios or ordering use computed.from at the same grain and precision. Query raw data only for missing evidence.':'Use registered resultTable values directly.'};
  }
  assert(!args.base,'Use base and changes without guide to revise an existing report');
  const {guide,bindings,appendSections,conclusions,...overrides}=args;
  const ready=plan.report?.sections.every(section=>state[section.step]?.status==='done'&&state[section.step].resultTable);
  if(!ready&&!Array.isArray(overrides.sections)){
    const missing=plan.report?.sections.find(s=>!state[s.step]?.resultTable);
    assert(plan.report,'No layout declared. Provide your own sections and tableRef.');
    throw Error('Missing report source '+missing?.step+'. Use analysis_run_guide with {guide:"'+guide+'"} or bind verified existing SQL via bindings:{'+missing?.step+':"r_..."} instead of repeating it.');
  }
  const draft=ready?layout(plan,state):{...plan.report,version:2};
  if(Array.isArray(overrides.sections)){
    overrides.sections=layout({...plan,report:{sections:overrides.sections}},state).sections;
  }
  if(appendSections!==undefined || conclusions!==undefined){
    assert(ready && overrides.sections===undefined,'Use guide with conclusions or appendSections for the configured layout, or sections alone for a custom layout');
    if(conclusions!==undefined){
      assert(object(conclusions),'Use conclusions as a map of 1-based section number to text');
      for(const [key,text] of Object.entries(conclusions)){
        assert(/^[1-9]\d*$/.test(key) && Number(key)<=draft.sections.length && typeof text==='string',
          'Invalid conclusion section '+key+'. Choose 1–'+draft.sections.length);
        draft.sections[Number(key)-1].conclusion=text;
      }
    }
    if(appendSections!==undefined){
      assert(Array.isArray(appendSections) && appendSections.length && appendSections.every(object) &&
        draft.sections.length+appendSections.length<=20,'Append complete sections, up to 20 total');
      const extra=layout({...plan,report:{sections:appendSections}},state).sections;
      // Adding a detail table must not detach a summary from its declared
      // source. Require a matching keyed citation for every local statistic.
      const summary=overrides.summary??draft.summary;
      if(typeof summary==='string' && draft.tableRef===undefined && overrides.tableRef===undefined &&
          !overrides.metrics && !draft.metrics && !String(overrides.sourceNote??draft.sourceNote??'').includes('{{stat:') &&
          !summary.includes('{{cell:') && draft.sections.length){
        const ref=draft.sections[0].tableRef;
        const names=[...summary.matchAll(/\{\{stat:[a-z0-9]+:([a-zA-Z]\w*)\}\}/g)].map(m=>m[1]);
        const keys=[...summary.matchAll(/\{\{lookup:(r_[a-f0-9]{20}):([^:{}]+):/g)];
        if(ref && names.length && names.length===summary.split('{{stat:').length-1 &&
           draft.sections.every(s=>s.tableRef===ref) && keys.every(m=>m[1]===ref) &&
           names.every(k=>keys.some(m=>m[2]===k)) && extra.every(s=>s.tableRef))
          overrides.tableRef=ref;
      }
      overrides.sections=[...draft.sections,...extra];
    }
  }
  const response=await render({...draft,...overrides});
  if(response.report){
    const {sha256,path:output,revision}=response.report;
    const layoutMatched=Boolean(ready)&&['sections','scene','layout','theme'].every(k=>!Object.hasOwn(overrides,k)||
      JSON.stringify(overrides[k])===JSON.stringify(draft[k]));
    state.$report={sha256,path:output,revision,layoutMatched};
    await persist();
    response.guideReview={...status(),reportBinding:undefined,desktop:'unverified',next:'Use browserBatch then analysis_catalog with guide. Review evidence warnings and revise via base and changes.'};
    if(response.guideReview.missing.length)response.guideReview.next=
      'Incomplete guide. Use analysis_run_guide with guide to check outstanding steps. Do not repeat bound calculations. Verify the report in the browser.';
    response.guideReview.layoutMatched=layoutMatched;
    response.guideReview.layoutUse=!ready?'custom':appendSections?'extended':
      overrides.sections!==undefined?'explicit':conclusions?'annotated':'declared';
  }
  return response;
}

// Compare only complete small registered results. Equality is a recommendation,
// never permission to bypass SDK execution, filters, registration or authorization.
export function groupedEvidence(row,prior){
  if(!row.outerSelect?.grouped||!row.registration||row.kind!=='DELIVERY'||row.sampleScope||
     !row.previewComplete||row.rows<2||row.rows>64||row.preview?.length!==row.rows||
     !row.preview.every(object)||!Array.isArray(row.fields))return;
  const fields=row.fields.filter(k=>/^[^:{}=\r\n]{1,80}$/.test(k));
  const key=fields.find(k=>row.preview.every(r=>typeof r[k]==='string'&&/^[^:{}\r\n]{1,80}$/.test(r[k]))&&
    new Set(row.preview.map(r=>r[k])).size===row.rows && row.preview.some(r=>!/^[+-]?[\d.]+$/.test(r[k])));
  if(!key)return;
  const measures=fields.filter(k=>k!==key&&row.preview.every(r=>
    Number.isFinite(r[k])||typeof r[k]==='string'&&/^-?\d+(?:\.\d+)?$/.test(r[k])));
  if(!measures.length)return;
  const hint={lookupExample:'{{lookup:'+row.resultTable+':'+measures[0]+':'+key+'='+row.preview[0][key]+'}}'};
  for(const p of prior.slice(-12).reverse()){
    if(p.resultTable===row.resultTable||!p.registration||!p.outerSelect?.grouped||p.kind!=='DELIVERY'||p.sampleScope||
       !p.previewComplete||p.rows!==row.rows||p.preview?.length!==p.rows||!p.preview.every(object))continue;
    const lookup=new Map(p.preview.map(v=>[v[key],v]));
    if(lookup.size!==p.rows)continue;
    const equal=measures.filter(k=>row.preview.every(v=>lookup.get(v[key])?.[k]===v[k]));
    if(!equal.length)continue;
    hint.overlap={resultTable:p.resultTable,key,fields:equal,
      next:'Same observed values by key, not proof of identical scope. Verify filters and grain. Use FROM the registered result for missing measures or bind directly.'};
    break;
  }
  return hint;
}
