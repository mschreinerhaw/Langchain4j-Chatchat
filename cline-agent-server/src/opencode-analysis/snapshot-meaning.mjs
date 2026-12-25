// Project declarations only. Keep the native index and MCP result metadata consistent.
const label=value=>typeof value==='string' && value.length<=160 ? value.trim()||undefined : undefined;
function declaredFields(semantic,names){
  const result=Object.create(null);
  for(const name of names){
    const field=semantic.fields?.[name];
    if(field?.semanticStatus!=='DECLARED')continue;
    const d=field.declaration;
    const details={};
    for(const k of ['description','title','unit','currency','type','statisticKind','statisticDefinition','timeScope','timeGrain','missingValueMeaning']){
      if(label(d?.[k]) && d[k]!=='UNKNOWN')details[k]=label(d[k]);
    }
    // Only an explicit code -> meaning mapping is a dictionary.
    const codes=d?.valueLabels;
    if(codes && typeof codes==='object' && !Array.isArray(codes) && Object.keys(codes).length<=64 &&
        Object.entries(codes).every(([k,v])=>label(k)&&label(v)))
      details.valueLabels=codes;
    if(Object.keys(details).length)result[name]=details;
  }
  return result;
}

export function snapshotMeaning(entry,semantic,alias){
  const names=Array.isArray(entry.observedFields)?entry.observedFields.filter(label):[];
  const declared=semantic.declarations;
  const keys=list=>Array.isArray(list)&&list.length>0&&list.every(k=>names.includes(k))?list:undefined;
  return {alias,path:entry.path,datasetReference:entry.datasetReference,contextPath:entry.contextPath,
    displayName:label(semantic.source?.displayName),recordMeaning:label(declared?.recordMeaning)||label(declared?.sourceDescription),
    grain:label(declared?.grain),timeScope:label(declared?.timeScope),
    statisticDefinition:label(declared?.statisticDefinition),primaryKeys:keys(semantic.primaryKeys),
    relationshipFields:keys(semantic.relationshipFields),
    fields:declaredFields(semantic,names),fieldInventoryComplete:entry.fieldInventoryComplete===true};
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
  if(!Object.hasOwn(row.fields,name))return;
  const {valueLabels,...definition}=row.fields[name];
  const entries=Object.entries(valueLabels??{});
  const page={alias:row.alias,field:name,definition,valueLabelCount:entries.length,offset,valueLabels:Object.create(null)};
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

export function semanticView(row,detail=false,offset=0){
  const {fields,...head}=row;
  const view=detail?{...head,fields:Object.create(null)}:
    {alias:row.alias,displayName:row.displayName,recordMeaning:row.recordMeaning,grain:row.grain,timeScope:row.timeScope,statisticDefinition:row.statisticDefinition,primaryKeys:row.primaryKeys,fieldLabels:Object.create(null)};
  if(detail){
    for(const key of ['relationships','relationshipFields','primaryKeys']){
      if(bytes(view[key]??[])>900){delete view[key];view.moreInContext=true;}
    }
  }
  const entries=Object.entries(fields);
  for(let i=offset;i<entries.length;i++){
    const [name,{valueLabels,...definition}]=entries[i];
    const target=detail?view.fields:view.fieldLabels;
    if(!detail){
      const summary=[definition.description||definition.title,definition.unit,definition.currency].filter(Boolean);
      if(valueLabels)summary.push('dictionary');
      if(!summary.length)continue;
      target[name]=summary.join(' / ');
    }else{
      if(valueLabels){
        if(bytes(valueLabels)<=600)definition.valueLabels=valueLabels;
        else definition.valueLabelCount=Object.keys(valueLabels).length;
      }
      target[name]=definition;
    }
    if(bytes(view)>(detail?5200:800)){
      delete target[name];
      if(detail && i===offset){
        target[name]={useFieldLookup:true};
        if(i+1<entries.length)view.nextOffset=i+1;
      }else if(detail)view.nextOffset=i;
      else view.more=true;
      break;
    }
  }
  return view;
}
