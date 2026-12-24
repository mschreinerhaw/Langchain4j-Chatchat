// Project declarations only. Keep the native index and MCP result metadata consistent.
const label=value=>typeof value==='string' && value.length<=160 ? value.trim()||undefined : undefined;
function declaredFields(semantic,names){
  const result=Object.create(null);
  for(const name of names){
    const field=semantic.fields?.[name];
    if(field?.semanticStatus!=='DECLARED')continue;
    const d=field.declaration;
    const details={};
    for(const k of ['description','unit','type','statisticKind','timeScope','missingValueMeaning']){
      if(label(d?.[k]) && d[k]!=='UNKNOWN')details[k]=label(d[k]);
    }
    // Only an explicit code -> meaning mapping is a dictionary.
    const codes=d?.valueLabels;
    if(codes && typeof codes==='object' && !Array.isArray(codes) && Object.keys(codes).length<=16 &&
        Object.entries(codes).every(([k,v])=>label(k)&&label(v)) && JSON.stringify(codes).length<=400)
      details.valueLabels=codes;
    if(Object.keys(details).length)result[name]=details;
  }
  return result;
}

export function snapshotMeaning(entry,semantic,alias){
  const names=Array.isArray(entry.observedFields)?entry.observedFields.filter(label):[];
  const declared=semantic.declarations;
  return {alias,path:entry.path,datasetReference:entry.datasetReference,contextPath:entry.contextPath,
    displayName:label(semantic.source?.displayName),recordMeaning:label(declared?.recordMeaning)||label(declared?.sourceDescription),
    grain:label(declared?.grain),timeScope:label(declared?.timeScope),
    fields:declaredFields(semantic,names),fieldInventoryComplete:entry.fieldInventoryComplete===true};
}

export function semanticView(row,detail=false,offset=0){
  const {fields,...head}=row;
  const view=detail?{...head,fields:Object.create(null)}:
    {alias:row.alias,displayName:row.displayName,recordMeaning:row.recordMeaning,grain:row.grain,fieldLabels:Object.create(null)};
  const entries=Object.entries(fields);
  for(let i=offset;i<entries.length;i++){
    const [name,definition]=entries[i];
    const target=detail?view.fields:view.fieldLabels;
    if(!detail&&!definition.description)continue;
    target[name]=detail?definition:definition.description;
    if(Buffer.byteLength(JSON.stringify(view))>(detail?5200:800)){
      delete target[name];
      if(detail)view.nextOffset=i;
      else view.more=true;
      break;
    }
  }
  return view;
}
