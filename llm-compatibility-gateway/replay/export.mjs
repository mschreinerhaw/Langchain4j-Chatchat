import upstream from './corpus/upstream.json' with {type:'json'};
import {business,declarations} from './business.mjs';
for(const sample of [...upstream,...business()]){
  const tools=declarations(sample.expected);
  console.log(JSON.stringify({...sample,tools,config:{tools:sample.format,allowToolText:!!sample.prose}}));
}
