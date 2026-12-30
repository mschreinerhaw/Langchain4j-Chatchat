import samples from './synthetic.json' with {type:'json'};
export {samples};
export const tools = [
  {type:'function',function:{name:'lookup',parameters:{type:'object',required:['city'],properties:{city:{type:'string'}},additionalProperties:false}}},
  {type:'function',function:{name:'python',parameters:{type:'object',required:['code'],properties:{code:{type:'string'},options:{type:'object'}},additionalProperties:false}}}
];
export function chunks(raw,seed) {
  if (!seed) return [raw];
  const out=[], points=[...raw];
  for(let i=0;i<points.length;) {
    seed=(Math.imul(seed,1664525)+1013904223)>>>0;
    const size=1+seed%13;
    out.push(points.slice(i,i+size).join(''));
    i+=size;
  }
  return out;
}
export function wire(sample,seed) {
  return chunks(sample.raw,seed).map(content=>({index:0,delta:{content},finish_reason:null}))
    .concat({index:0,delta:{},finish_reason:'stop'})
    .map(choice=>'data: '+JSON.stringify({model:'fixture',choices:[choice]})+'\n\n').join('')+'data: [DONE]\n\n';
}
