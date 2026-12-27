import {existsSync} from 'node:fs';

// Image-owned marker. A workspace, prompt or tool argument cannot turn this on.
const enabled = existsSync('/opt/runtime-os/experiments/analysis-tools');
export const polarsBranchHint = 'Polars: .then(pl.lit("label")).otherwise(pl.lit("other")) for text values; bare strings are column names.';

export function polarsDiagnostic(stderr) {
  if (/^polars\.exceptions\.DuplicateError:/m.test(stderr))
    return {kind:'DuplicateError',check:'Use distinct .alias(...) names for aggregates. Check grouping keys and overlapping join columns (suffix=...).'};
  if (/^TypeError: Cannot pass a dictionary as a single positional argument/m.test(stderr))
    return {kind:'TypeError',check:'For Polars named expressions use df.select(**expressions) or df.with_columns(**expressions). For column names use df.select(list(mapping.keys())).'};
  if (!/(?:^|\n)(?:polars\.exceptions\.)?ColumnNotFoundError:/m.test(stderr)) return;
  return {kind:'ColumnNotFoundError',check:polarsBranchHint+
    ' For field references check df.columns and use pl.col(name). Split dependent expressions into consecutive with_columns calls.'};
}

const ref = {description:'Use tableRef from files or excel_inspect/profile, or a registered dataset ID.',type:'string',minLength:1,maxLength:240};
const query = {
  sql:{type:'string',minLength:1,maxLength:16384,
    description:'One DuckDB SELECT. For independent counts use SELECT (SELECT count(*) FROM a) AS na, (SELECT count(*) FROM b) AS nb without an outer FROM. Comma joins multiply rows.'},
  tables:{type:'object',description:'Optional {"src":"<tableRef>"} binds FROM src. Never paste tbl: into SQL. Use exact quoted field names.',minProperties:1,maxProperties:32,propertyNames:{pattern:'^[A-Za-z][A-Za-z0-9_]{0,62}$'},additionalProperties:ref},
  parameters:{anyOf:[{type:'array'},{type:'object'}]},
  maxRows:{type:'integer',minimum:1,maximum:10000,description:'Default 1000. Excess rows fail the query, no silent truncation.'}
};
function tool(name,description,properties={},required=[]){
  return {name:'analysis_'+name,description,inputSchema:{type:'object',additionalProperties:false,properties,required}};
}
const joinKeys={type:'array',minItems:1,maxItems:2,uniqueItems:true,items:{type:'string',minLength:1,maxLength:160}};
const relation={type:'object',additionalProperties:false,required:['left','right','leftKeys','rightKeys'],
  properties:{left:{type:'string'},right:{type:'string'},leftKeys:joinKeys,rightKeys:joinKeys}};
function reference(name,description,maxLength=192){
  return tool(name,description,{
    engine:{type:'string',pattern:'^[a-z][a-z0-9_-]{0,31}$',description:'analysis-sdk, polars, duckdb, openpyxl, xlsxwriter, matplotlib, pyarrow or another indexed component'},
    query:{type:'string',minLength:1,maxLength}
  },['query']);
}
export const analysisTools = enabled ? [
  tool('catalog','Automatic SQL tableNames for each Excel sheet and flat file (JSONL, JSON, CSV, TSV, Parquet). Use for first look or recovery: columns, key multiplicity, different-name candidateLinks and reusable resultTables. Optional relation={left,right,leftKeys,rightKeys} checks one or two keys on two aliases across files (100k rows each). Excludes incomplete keys. uniqueNonblank and matchesZeroOneMany are left/right (input rows with 0, 1, 2+ matches). Explicit relation includes numericSums for up to 3 numeric non-key fields per side: all rows, matched once, inner join. No inferred measures. completeResults contains all rows of earlier outputs. outerSelect describes grouping and measures, not proof of equivalent filters or scope. Row expansion does not measure changes in sums. Use excel_read for flagged layout coordinates. Continue with nextOffset and nextSheetOffset as offset and sheetOffset.',{
    items:{type:'boolean',description:'Read current task analysis items alone. Model notes are not verified evidence.'},
    item:{type:'object',additionalProperties:false,description:'Upsert one task goal alone. Record confirmed gaps without guessing internal rules. Preserve completed items. Update after new evidence.',
      required:['goal','status','reason','missing','evidence','resume'],properties:{
        goal:{type:'string',maxLength:120},status:{type:'string',enum:['COMPLETED','SKIPPED','BLOCKED','FAILED']},
        ...Object.fromEntries(['reason','missing','evidence','resume'].map(k=>[k,{type:'string',maxLength:400}]))}},
    relation,definition:{type:'boolean',description:'With semantics, true reads full table rules or the selected field definition. Concatenate definitionJson pages by nextOffset. Resolve conflicts with the user or disclose uncertainty.'},semantics:{type:'string',maxLength:64,description:'Supply alias for verified table and field meanings. Use offset to page.'},field:{type:'string',maxLength:160,description:'With semantics, get one field and its code dictionary. offset pages codes.'},offset:{type:'integer',minimum:0},sheetOffset:{type:'integer',minimum:0}}),
  tool('profile','Field types, row and null counts. Specify dataset or all:true.',
    {dataset:ref,all:{type:'boolean',const:true}}),
  tool('discover','Discover authorized analysis programs and their references.'),
  tool('explore','One bounded SELECT on catalog tableNames or explicit aliases. Scratch JSON only.',query,['sql']),
  tool('query','rows is a count. Data is in preview. Keep resultTable and previewComplete. DuckDB SQL on authorized JSONL/JSON, Excel sheets, CSV and Parquet. JOIN, GROUP BY, window functions or UNNEST in one SELECT without a script. Use tableName from analysis_catalog or excel_inspect directly in SQL, no tables argument needed. Alternatively bind aliases to tableRefs or dataset IDs. previewComplete=true contains all result rows. Use recent resultTable directly in SQL or Python tables.get(name). Check analysis_catalog for live names. Reuse complete previews for conclusions and resultTable for reports. Combine related measures at the same grain in one SELECT. Compare scope and units before reuse.',
    {...query,resultFormat:{type:'string',enum:['records','arrays'],description:'Omit for reports. Both formats share the same typed resultTable. Use arrays only for a requested positional JSON export.'},resultPath:{type:'string',pattern:'^output/.+[.](json|parquet)$',description:'Optional delivery. Use .parquet with records for a typed table reusable in later authorized turns (4 MiB max). Scratch results stay private.'},reportPath:{type:'string',pattern:'^output/.+[.](md|html)$'},
      title:{type:'string',minLength:1,maxLength:200}},['sql']),
  reference('search_docs','Offline Analysis SDK and library guides. Search by concept, API or parameter, e.g. tableRef, snapshot, dashboard.'),
  reference('get_api','Installed signatures without reading source. Default analysis-sdk: query Report, charts or tables to browse, Report.dashboard or charts.line for details. Set engine for other libraries.',96),
  reference('get_examples','Find a build-tested code example by task or function. Adapt the synthetic inputs.'),
  reference('search_error','Find fixes by exception class or brief redacted error. Omit data, secrets and paths.',512)
] : [];
if(enabled) analysisTools[1].inputSchema.oneOf=[{required:['dataset']},{required:['all']}];

export function sdkArgs(name,input){
  const schema=analysisTools.find(t=>t.name===name)?.inputSchema;
  if(!schema || !input || typeof input!=='object'||Array.isArray(input) ||
      Object.keys(input).some(k=>!Object.hasOwn(schema.properties,k)) ||
      schema.required.some(k=>!Object.hasOwn(input,k))) throw Error('Invalid SDK arguments');
  switch(name){
    case 'analysis_catalog':
      if(Object.hasOwn(input,'relation')){
        const value=input.relation;
        if(Object.keys(input).length!==1 || !value || Object.keys(value).length!==4 ||
            !relation.required.every(k=>Object.hasOwn(value,k)) || JSON.stringify(value).length>2048)
          throw Error('Specify relation alone with left, right, leftKeys, rightKeys');
        return ['--catalog-offset','0','--relation',JSON.stringify(value)];
      }
      if(!Object.values(input).every(n=>Number.isSafeInteger(n)&&n>=0))throw Error('Invalid catalog offset');
      return ['--catalog-offset',String(input.offset??0),'--sheet-offset',String(input.sheetOffset??0)];
    case 'analysis_get_api':
    case 'analysis_search_docs':
    case 'analysis_get_examples':
    case 'analysis_search_error':
      if(typeof input.query==='string' && input.query.length>schema.properties.query.maxLength){
        const max=schema.properties.query.maxLength;
        const suggestion=name==='analysis_get_api'?'Report':'tableRef';
        throw Error('query length '+input.query.length+' exceeds '+max+
          '. Search one component at a time. Remove terms instead of appending them. Example: '+JSON.stringify({query:suggestion}));
      }
      if(('engine' in input && (typeof input.engine!=='string'||!/^[a-z][a-z0-9_-]{0,31}$/.test(input.engine)))||
          typeof input.query!=='string'||!input.query.trim()||
          (name==='analysis_get_api'&&!/^[\p{L}\p{N}_. ]+(?:\(\))?$/u.test(input.query.trim())))
        throw Error('Specify a component and a short reference query');
      return ['--docs-stdin'];
    case 'analysis_discover': return ['--discover'];
    case 'analysis_profile':
      if(Object.keys(input).length===1){
        if(input.all===true) return ['--profile-all'];
        if(typeof input.dataset==='string' && input.dataset.length<=240 && input.dataset && !input.dataset.startsWith('-'))
          return ['--dataset',input.dataset];
      }
      throw Error('Specify one dataset or all:true');
    default:
      if(Buffer.byteLength(JSON.stringify(input))>65536) throw Error('Query exceeds 64 KiB');
      return [name==='analysis_query'?'--query-stdin':'--explore-stdin'];
  }
}
