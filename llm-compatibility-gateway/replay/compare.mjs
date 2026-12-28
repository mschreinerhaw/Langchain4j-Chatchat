import {createRequire} from 'node:module';
import {isDeepStrictEqual} from 'node:util';
import {samples,tools,chunks} from './fixtures.mjs';
const addon=createRequire(import.meta.url)('../native/gateway.node');
if(!addon.compare) throw Error('Rebuild with --features compare');
const engine=process.argv[2];
if(!['symphony','tool-parser'].includes(engine)) throw Error('Specify symphony or tool-parser');
const schema=JSON.stringify(tools);
const times=[],cpu=process.cpuUsage();
const results=[];
for(const {format,raw,expected,reasoning} of samples) {
  let exact=0, thought=0, error;
  for(let seed=0;seed<101;seed++){
    const parts=chunks(raw,seed);
    const start=performance.now();
    try {
      let result,reason='';
      if(engine==='tool-parser') result=JSON.parse(addon.compare(format,parts,schema));
      else {
        const decoder=new addon.Decoder(format,schema);
        for (const part of [...parts,'']) {
          result=JSON.parse(decoder.feed(part,part===''));
          reason+=result.reasoning;
        }
      }
      if(reasoning && reason===reasoning) thought++;
      const calls=result.calls.map(([name,args])=>[name,JSON.parse(args)]);
      if(isDeepStrictEqual(calls,expected)) exact++;
      else error??=calls;
    }catch(e){error??=e.message;}
    times.push(performance.now()-start);
  }
  results.push({format,exact,attempts:101,reasoningExact:reasoning?thought:undefined,error});
}
times.sort((a,b)=>a-b);
console.log(JSON.stringify({engine,source:'synthetic',results,p50ms:times[202],p95ms:times[383],cpuUs:process.cpuUsage(cpu),maxRSSKiB:process.resourceUsage().maxRSS}));
