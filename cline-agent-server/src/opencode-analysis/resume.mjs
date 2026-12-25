import {resumeSummary} from './summary.mjs';
import {progressStore} from '../analysis-progress.mjs';

if (process.getuid()!==10001 || process.cwd()!=='/workspace') process.exit(1);
const progress=await progressStore(process.argv[2],process.argv[3]);
if(process.argv[4]==='preview'){
  const matches=(await progress.recentQueries()).filter(r=>r.previewKey===process.argv[5] &&
    (!process.argv[6] || r.sqlKey===process.argv[6]));
  if(matches.length===1){
    const r=matches[0], hint=r.window?.hint;
    const live=hint?.resultTable && (await progress.recentQueries(hint)).some(q=>
      q.resultTable===hint.resultTable && (!hint.name || q.resultRef.path===hint.name));
    process.stdout.write(JSON.stringify({rows:r.rows,previewComplete:r.previewRows===r.rows,
      resultTable:r.resultTable,resultRef:r.resultRef.path,sampleScope:r.sampleScope||undefined,
      ...(r.previewRows<r.rows && r.resultRef.path.endsWith('.json')?
        {readRange:{tool:'runtime_python_files',operation:'content',name:r.resultRef.path,startRow:r.previewRows,rowCount:r.rows-r.previewRows}}:{}),
      pagination:hint?.resultTable&&!live?undefined:hint}));
  }
}else{
  const summary=resumeSummary(await progress.status());
  if(summary) process.stdout.write(summary);
}
