import {createHash} from 'node:crypto';

// Per MCP process only. A page may depend on time or randomness, so require two
// matching screenshots and failures and permit an explicit fresh check.
export function browserRepeatGuard(now=Date.now){
 let last;
 const failures=new Map();
 return async function check({path,viewport,steps,projectSha256,fresh},execute){
  const selectors=steps.map(({action,selector,value})=>{
   if(action==='bars'&&typeof value==='string'){
    try{
     const parsed=JSON.parse(value);
     if(Array.isArray(parsed)&&parsed.every(Number.isFinite))value=JSON.stringify(parsed);
    }catch{/* Retain malformed input verbatim. */}
   }
   return [action,selector??'',value??null];
  });
  const key=createHash('sha256').update(JSON.stringify([projectSha256,path,viewport,selectors])).digest('hex');
  if(!fresh&&last?.key===key&&last.repeated&&now()-last.time<90000)
   return {status:'NOT_RUN',projectSha256,previousScreenshotSha256:last.sha256,
    errors:['Same check already failed twice. Change the project or steps, or set fresh=true to rerun.',last.error]};
  const prior=last;
  last=undefined;
  const result=await execute();
  if(result.status==='PASSED')failures.delete(key);
  if(result.status==='FAILED'&&result.sha256&&result.errors?.length){
   const error=result.errors[0];
   const repeated=prior?.key===key&&prior.sha256===result.sha256&&prior.error===error&&now()-prior.time<90000;
   const previous=failures.get(key);
   const same=previous?.sha256===result.sha256&&previous.error===error;
   const count=same?previous.count+1:1;
   last={key,time:now(),sha256:result.sha256,error,repeated,count,projectSha256};
   // Bounded evidence of a cycle. Always execute after switching revisions.
   failures.delete(key);
   failures.set(key,last);
   if(failures.size>32)failures.delete(failures.keys().next().value);
   if(repeated)return {...result,repeatedFailure:true};
   if(same&&prior&&prior.projectSha256!==projectSha256)
    return {...result,returnedToFailedRevision:true,matchingFailures:count};
  }
  return result;
 };
}
