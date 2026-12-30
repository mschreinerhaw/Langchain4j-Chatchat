import {createHash} from 'node:crypto';
import {lstatSync,readFileSync,realpathSync} from 'node:fs';
import {join} from 'node:path';

// Descriptive populations only. Zero is a value, never an inferred event status.
// Restrict inline profiling by total bytes, not by column position.
export function populationReader(root){
  let remaining=4194304;
  return entry=>{
    const {path,sha256,bytes,deliveredRowCount:rows}=entry;
    if(!Number.isSafeInteger(rows)||rows<=0||!Number.isSafeInteger(bytes)||bytes<=0||bytes>remaining||
        !/^input\/data\/\d+\/[^/\\]+\.jsonl$/.test(path)||!Array.isArray(entry.observedFields))return;
    try{
      const file=join(root,path),stat=lstatSync(file);
      if(!stat.isFile()||stat.nlink!==1||stat.size!==bytes||realpathSync(file)!==file)return;
      remaining-=bytes;
      const raw=readFileSync(file);
      if(createHash('sha256').update(raw).digest('hex')!==sha256)return;
      const counts=Object.create(null),fields=new Set(entry.observedFields);
      let n=0;
      for(const line of raw.toString('utf8').split('\n')){
        if(!line.trim())continue;
        const obj=JSON.parse(line);
        if(!obj||typeof obj!=='object'||Array.isArray(obj))return;
        n++;
        for(const [key,v] of Object.entries(obj)){
          if(!fields.has(key)||v==null)continue;
          const c=counts[key]??={positive:0,negative:0,zero:0,other:0};
          if(!Number.isFinite(v))c.other++;
          else if(v>0)c.positive++;
          else if(v<0)c.negative++;
          else c.zero++;
        }
      }
      if(n!==rows)return;
      for(const [k,c] of Object.entries(counts)){
        if(!c.positive&&!c.negative&&!c.zero){delete counts[k];continue;}
        c.nullOrMissing=n-c.positive-c.negative-c.zero-c.other;
      }
      return counts;
    }catch{return;}
  };
}

// Project declarations only. Keep the native index and MCP result metadata consistent.
// Keep identifiers exact. Only prose gets a bounded summary.
const definitions=new WeakMap();
const prose=value=>typeof value==='string' && value.trim() ?
  (value.length>160?Array.from(value).slice(0,150).join('')+'…':value.trim()):undefined;
export function definitionPage(row,offset=0,field){
  const raw=definitions.get(row);
  if(!raw||!Number.isSafeInteger(offset)||offset<0)return;
  if(field!==undefined&&!row.observedFields.includes(field))return;
  const producer=raw.producerSemanticDeclaration;
  const data=field===undefined?{source:raw.source,declarations:raw.declarations,
    evidenceScope:producer?.evidenceScope,rules:producer?.rules,allowedOperations:producer?.allowedOperations,
    capabilityId:producer?.capabilityId,producerFields:producer?.fields,relationships:raw.relationships}:
    {field,schema:raw.fields?.[field]?.declaration,producer:producer?.fields?.filter(f=>f.name===field)};
  const json=JSON.stringify(data);
  if(offset>=json.length||offset>0 && /[\uDC00-\uDFFF]/.test(json[offset]))return;
  let end=offset,bytes=0;
  for(const ch of json.slice(offset)){
    bytes+=Buffer.byteLength(JSON.stringify(ch))-2;
    if(bytes>3600)break;
    end+=ch.length;
  }
  return {alias:row.alias,field,offset,definitionJson:json.slice(offset,end),
    ...(end<json.length?{nextOffset:end}:{}),complete:end===json.length};
}
const label=value=>typeof value==='string' && value.length<=160 ? value.trim()||undefined : undefined;
function declaredFields(semantic,names){
  const producer=new Map();
  for(const f of semantic.producerSemanticDeclaration?.fields??[]){
    if(!producer.has(f.name))producer.set(f.name,[]);
    producer.get(f.name).push(f);
  }
  const result=Object.create(null);
  for(const name of names){
    const field=semantic.fields?.[name];
    const d=field?.semanticStatus==='DECLARED'?field.declaration:undefined;
    const details={};
    const sourceType=label(field?.physicalType?.typeName);
    if(sourceType)details.sourceType=sourceType;
    if(Array.isArray(field?.observedTypes) && field.observedTypes.length<=8 && field.observedTypes.every(label))
      details.observedTypes=field.observedTypes;
    const coverage=field?.valueCoverage;
    if(coverage && [coverage.nonNull,coverage.nullOrMissing].every(n=>Number.isSafeInteger(n)&&n>=0))
      details.valueCoverage={nonNull:coverage.nonNull,nullOrMissing:coverage.nullOrMissing};
    for(const k of ['description','title','unit','currency','type','statisticKind','statisticDefinition','timeScope','timeGrain','missingValueMeaning']){
      if(prose(d?.[k]) && d[k]!=='UNKNOWN')details[k]=prose(d[k]);
    }
    // Only an explicit code -> meaning mapping is a dictionary.
    const codes=d?.valueLabels;
    if(codes && typeof codes==='object' && !Array.isArray(codes) && Object.keys(codes).length<=64 &&
        Object.entries(codes).every(([k,v])=>label(k)&&label(v)))
      details.valueLabels=codes;
    for(const f of producer.get(name)??[]){
      for(const [k,v] of [['description',f.meaning],['unit',f.unit],['additivity',f.additivity]]){
        if(!prose(v))continue;
        if(details[k] && (d?.[k]??details[k])!==v)details.reviewConflict=true;
        else details[k]=prose(v);
      }
    }
    if(Object.keys(details).length)result[name]=details;
  }
  return result;
}

export function snapshotMeaning(entry,semantic,alias,populations){
  const names=Array.isArray(entry.observedFields)?entry.observedFields.filter(label):[];
  const declared=semantic.declarations;
  const fields=declaredFields(semantic,names);
  for(const name of names)if(populations?.[name])(fields[name]??={}).numericPopulation=populations[name];
  const keys=list=>Array.isArray(list)&&list.length>0&&list.every(k=>names.includes(k))?list:undefined;
  const owner=semantic.producerSemanticDeclaration,scope=owner?.evidenceScope;
  const grain=prose(declared?.grain)||prose(scope?.grain);
  const row={alias,path:entry.path,datasetReference:entry.datasetReference,contextPath:entry.contextPath,
    templateNote:prose(declared?.dataDescription),
    templateNoteTruncated:declared?.dataDescription?.length>160||undefined,
    displayName:prose(semantic.source?.displayName),recordMeaning:prose(declared?.recordMeaning)||prose(declared?.sourceDescription),
    grain,timeScope:prose(declared?.timeScope)||prose(scope?.timeScope),
    rulePreview:owner?.rules?.slice(0,2).map(r=>({ruleId:r.ruleId,operation:r.operation,basis:prose(r.basis),unit:prose(r.outputUnit)})),
    populationScope:prose(scope?.populationScope),ruleCount:owner?.rules?.length,
    scopeConflict:['grain','timeScope'].some(k=>declared?.[k]&&scope?.[k]&&declared[k]!==scope[k])||undefined,
    producerStatus:owner?'DECLARED':semantic.producerDeclarationStatus??'NOT_SUPPLIED',
    fullDefinition:{semantics:alias,definition:true},
    statisticDefinition:prose(declared?.statisticDefinition),primaryKeys:keys(semantic.primaryKeys),
    relationshipFields:keys(semantic.relationshipFields),
    observedFields:names,fields,
    snapshotRows:entry.deliveredRowCount,sourceComplete:semantic.coverage?.sourceComplete,
    eventGrain:grain?'DECLARED':'UNDECLARED',
    fieldInventoryComplete:entry.fieldInventoryComplete===true && names.length===entry.observedFields?.length};
  definitions.set(row,semantic);
  return row;
}

// Resolve only against independently verified bindings in this snapshot.
// Multiple executions of a template can have different filters. Never pick one by position.
export function bindRelationships(verified){
  for(const {row,entry,semantic} of verified){
    if(!Array.isArray(semantic.relationships))continue;
    for(const link of semantic.relationships){
      if(!label(link?.targetTemplateId)||!label(link.field)||!label(link.targetField)||
          !entry.observedFields?.includes(link.field))continue;
      const matches=verified.filter(r=>r.semantic.declarations?.sourceTemplateId===link.targetTemplateId);
      if(matches.length!==1 || !matches[0].entry.observedFields?.includes(link.targetField)){
        row.unresolvedRelationship=true;
        continue;
      }
      (row.relationships??=[]).push({field:link.field,targetAlias:matches[0].row.alias,targetField:link.targetField});
    }
  }
  return verified.map(v=>v.row);
}

const bytes=value=>Buffer.byteLength(JSON.stringify(value));
export function labelPage(row,name,offset){
  if(!row.observedFields.includes(name))return;
  const {valueLabels,...definition}=Object.hasOwn(row.fields,name)?row.fields[name]:{};
  const entries=Object.entries(valueLabels??{});
  // A physical type, title or distribution does not establish a business rule.
  const meaning=definition.reviewConflict?'CONFLICT':
    definition.description||definition.statisticDefinition?'DECLARED':'UNKNOWN';
  const raw=definitions.get(row)?.fields?.[name];
  const dictionary=entries.length?'DECLARED':
    raw?.semanticStatus==='DECLARED' && raw.declaration?.valueLabels &&
    Object.keys(raw.declaration.valueLabels).length?'CHECK_FULL_DEFINITION':'UNKNOWN';
  const page={alias:row.alias,field:name,definition,meaning,dictionary,
    valueLabelCount:entries.length,offset,valueLabels:Object.create(null)};
  for(let i=offset;i<entries.length;i++){
    const [code,meaning]=entries[i];
    page.valueLabels[code]=meaning;
    if(bytes(page.valueLabels)>3200){
      delete page.valueLabels[code];
      page.nextOffset=i;
      break;
    }
  }
  return page;
}

// Only the native agent decides whether a missing definition matters for its goal.
export function clarificationOptions(questions){
  return {status:'PENDING_DEFINITION',scope:'dependent goals only',
    record:{tool:'runtime_python_analysis_catalog',itemStatus:'BLOCKED'},
    ...(questions?{ask:{tool:'question',when:'A missing business definition changes the answer. Ask for the definition, without customer data.'}}:{}),
    unresolved:'Mark the affected metric unknown / pending clarification. Preserve verified results and continue independent work.'};
}

export function semanticView(row,detail=false,offset=0){
  const {fields,observedFields=Object.keys(fields),...head}=row;
  const view=detail?{...head,observedFields:[],fields:Object.create(null)}:
    {alias:row.alias,templateNote:row.templateNote,templateNoteTruncated:row.templateNoteTruncated,producerStatus:row.producerStatus,scopeConflict:row.scopeConflict,ruleCount:row.ruleCount,rulePreview:row.rulePreview,fullDefinition:row.fullDefinition,displayName:row.displayName,recordMeaning:row.recordMeaning,grain:row.grain,timeScope:row.timeScope,statisticDefinition:row.statisticDefinition,primaryKeys:row.primaryKeys,snapshotRows:row.snapshotRows,eventGrain:row.eventGrain,sourceComplete:row.sourceComplete,fieldLabels:Object.create(null)};
  if(detail){
    for(const key of ['relationships','relationshipFields','primaryKeys']){
      if(bytes(view[key]??[])>900){delete view[key];view.moreInContext=true;}
    }
  }
  const entries=detail?observedFields.map(k=>[k,fields[k]??{}]):Object.entries(fields);
  for(let i=offset;i<entries.length;i++){
    const [name,{valueLabels,...definition}]=entries[i];
    const target=detail?view.fields:view.fieldLabels;
    if(!detail){
      const summary=[definition.description||definition.title,definition.unit,definition.currency].filter(Boolean);
      if(definition.reviewConflict)summary.push('CONFLICT: check both definitions');
      if(valueLabels)summary.push('dictionary');
      const pop=definition.numericPopulation;
      if(pop && (pop.zero||pop.nullOrMissing||pop.negative) && pop.positive+pop.negative+pop.zero)
        summary.push('rows (>0 / =0 / <0 / null / other) '+[pop.positive,pop.zero,pop.negative,pop.nullOrMissing,pop.other].join('/'));
      if(!summary.length)continue;
      target[name]=summary.join(' / ');
    }else{
      if(valueLabels){
        if(bytes(valueLabels)<=600)definition.valueLabels=valueLabels;
        else definition.valueLabelCount=Object.keys(valueLabels).length;
      }
      view.observedFields.push(name);
      if(Object.hasOwn(fields,name))target[name]=definition;
    }
    if(bytes(view)>(detail?5200:800)){
      delete target[name];
      if(detail && i===offset){
        target[name]={useFieldLookup:true};
        if(i+1<entries.length)view.nextOffset=i+1;
      }else if(detail){view.observedFields.pop();view.nextOffset=i;}
      else view.more=true;
      break;
    }
  }
  return view;
}


// Keep table identities even when a wide earlier table uses up its own page.
export function catalogSemantics(row,budget){
  const view=semanticView(row);
  const base={alias:row.alias,fieldInventoryComplete:row.fieldInventoryComplete,observedFields:[]};
  if(bytes(view)<budget/2)Object.assign(base,view);
  else if(row.templateNote){
    // Keep the lookup even if a wide schema would otherwise displace the declaration.
    base.fullDefinition=row.fullDefinition;
    base.templateNoteTruncated=true;
    if(bytes({...base,templateNote:row.templateNote})<=budget/2){
      base.templateNote=row.templateNote;
      base.templateNoteTruncated=row.templateNoteTruncated;
    }
  }
  for(const name of row.observedFields){
    base.observedFields.push(name);
    if(bytes(base)>budget){
      base.observedFields.pop();
      base.more=true;
      base.fieldInventoryComplete=false;
      break;
    }
  }
  if(bytes({...view,...base})<=budget)return {...view,...base};
  return {...base,displayName:row.displayName,more:true};
}

export const sqlGuidance='Before SQL verify each tableName and exact observed columns. sampleFields is partial. For more or incomplete inventories check analysis_catalog({semantics:alias}) and analysis_profile for missing schema. Load relevant authorized business Skills for grain, units, formulas and codes. Never infer a column from a Skill or similar spelling.';

export function snapshotRecovery(input,receipt,rows){
  const binding=receipt.code==='INVALID_REQUEST' && receipt.detail?.includes('Use tableName from analysis_catalog');
  const binder=receipt.code==='SQL_EXECUTION_ERROR' && /Binder Error/i.test(receipt.detail);
  if(!rows.length||(!binding&&!binder))return;
  const refs=Object.values(input.tables??{});
  const selected=refs.length?rows.filter(r=>refs.includes(r.datasetReference)):rows;
  const sources=[];
  for(const row of selected.slice(0,8)){
    const source={...catalogSemantics(row,800),tables:{[row.alias]:row.datasetReference}};
    if(bytes([...sources,source])>4000)break;
    sources.push(source);
  }
  return {tool:'runtime_python_analysis_catalog',arguments:sources.length===1?{semantics:sources[0].alias}:{},
    sources,use:'Use catalog tableName directly in FROM or pass matching tables for supply aliases. '+sqlGuidance};
}
