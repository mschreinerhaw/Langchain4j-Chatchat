// Replay signatures only. No SQL, credentials or original values.
import {readFileSync} from 'node:fs';
import {cycleObserver} from '../../../cline-agent-server/src/analysis-progress.mjs';
const steps=JSON.parse(readFileSync(new URL('./sequence.json',import.meta.url)));
const observe=cycleObserver();
const hits=[];
for(const [index,item] of steps.entries()){
  if(!item){observe('other',{},{});continue;}
  const [args,status,computation,resultTable,sha256,fields,rows,reason,observations,receipt,bound]=item;
  const resultRef={sha256};
  const evidence={resultTable,resultRef,fields,rows};
  const data={status,computation,rows,resultTable,resultRef,receipt,
    ...(status==='SKIPPED'?{analysisItem:{reason,observations,evidence:bound?evidence:null}}:{fields})};
  const cycle=observe('analysis_query',{sql:args},{content:[{text:JSON.stringify(data)}]});
  if(cycle)hits.push([index,cycle.period,cycle.completed.length]);
}
console.log(JSON.stringify(hits));
