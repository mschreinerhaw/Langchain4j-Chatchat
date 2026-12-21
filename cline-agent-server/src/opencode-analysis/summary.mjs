// Keep the latest execution, computed data and browser evidence in view even with many chart assets.
export function resumeSummary({files,dashboards,partial,drafts,receipts=[]}) {
  const current=files.filter(f=>f.sha256 && !/^work\/preview-/.test(f.path));
  if(!current.length && !drafts.length) return;
  const groups=[
    current.filter(f=>f.execution).sort((a,b)=>rank(a)-rank(b)),
    current.filter(f=>/\.(csv|tsv|jsonl?|xlsx|parquet)$/i.test(f.path)),
    current.filter(f=>f.browserHistory),
    current.filter(f=>/\.(html?|md)$/i.test(f.path)),
  ];
  function rank(f) {
    const i=receipts.findIndex(r=>r.script===f.path);
    return i<0 ? receipts.length : i;
  }
  const ordered=new Set([...groups.map(g=>g[0]).filter(Boolean),...groups.flat(),...current]);
  const summary={type:'analysis_progress',details:'runtime_python_status',partial,drafts:[],dashboards:[],files:[]};
  const encode=()=>JSON.stringify(summary);
  function add(key,item) {
    summary[key].push(item);
    if(Buffer.byteLength(encode())>2400) { summary[key].pop(); summary.partial=true; }
  }
  for(const {path,execution,sha256,browserHistory} of ordered) {
    if(summary.files.length===6) break;
    add('files',{path,execution,sha256,browserHistory});
  }
  for(const d of dashboards.slice(0,2)) add('dashboards',{path:d.paths[0],sourceState:d.sourceState,checks:d.checks});
  for(const draft of drafts.slice(0,3)) add('drafts',draft);
  if(summary.files.length<current.length || summary.drafts.length<drafts.length ||
      summary.dashboards.length<dashboards.length) summary.partial=true;
  return encode();
}
