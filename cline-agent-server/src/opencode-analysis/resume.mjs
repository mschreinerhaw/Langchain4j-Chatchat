import {progressStore} from '../analysis-progress.mjs';

if (process.getuid()!==10001 || process.cwd()!=='/workspace') process.exit(1);
const progress=await progressStore(process.argv[2],process.argv[3]);
const {files,dashboards,partial,drafts}=await progress.status();
const current=files.filter(f=>f.sha256 && !/^work\/preview-/.test(f.path))
  .sort((a,b)=>Number(!!b.browserHistory)-Number(!!a.browserHistory));
if(current.length || drafts.length){
  const summary={type:'analysis_progress',details:'runtime_python_status',partial,drafts:drafts.slice(0,3),
    dashboards:dashboards.slice(0,2).map(d=>({path:d.paths[0],sourceState:d.sourceState,checks:d.checks})),
    files:current.slice(0,6).map(({path,execution,sha256,browserHistory})=>({path,execution,sha256,browserHistory}))};
  if(drafts.length>3 || current.length>6 || dashboards.length>2) summary.partial=true;
  while(Buffer.byteLength(JSON.stringify(summary))>2400){
    summary.partial=true;
    if(summary.files.length)summary.files.pop();
    else if(summary.dashboards.length) summary.dashboards.pop();
    else summary.drafts.pop();
  }
  process.stdout.write(JSON.stringify(summary));
}
