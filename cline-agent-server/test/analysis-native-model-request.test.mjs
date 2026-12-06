import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {execFile} from 'node:child_process';
import {once} from 'node:events';
import {createServer} from 'node:http';
import {mkdtemp,mkdir,readFile,rm,writeFile} from 'node:fs/promises';
import {createRequire} from 'node:module';
import {tmpdir} from 'node:os';
import {dirname,join,resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {promisify} from 'node:util';
import test from 'node:test';
import {createAnalysisToolHooks} from '../scripts/analysis-tool-results.mjs';

const checkout=process.env.CLINE_TEST_UPSTREAM;
const manifest='input/data/0/data-supply-manifest.json';
const raw='PRIVATE_ROW_BODY_'.repeat(4500);
const toolNames=['read_files','search_codebase','editor','apply_patch','run_commands','python_execute','mcp__data__query'];

async function upstreamAgent(root) {
 const source=resolve(checkout);
 const pin=JSON.parse(await readFile(new URL('../upstream-pin.json',import.meta.url),'utf8'));
 const entry=pin.files.find(file=>file.path.endsWith('/agent-runtime.ts'));
 const runtime=join(source,entry.path);
 assert.equal(createHash('sha256').update(await readFile(runtime)).digest('hex'),entry.sha256);
 const require=createRequire(join(dirname(source),'fixture.cjs'));
 const {build}=require('esbuild');
 const shared=join(source,'sdk/packages/shared/src');
 const bundle=join(root,'native-loop.mjs');
 await build({
  stdin:{contents:`export {AgentRuntime} from ${JSON.stringify(runtime)};
    export {formatMessagesForAiSdk} from ${JSON.stringify(join(shared,'llms/ai-sdk-format.ts'))};`,resolveDir:source},
  outfile:bundle,bundle:true,platform:'node',format:'esm',
  plugins:[{name:'native-hook-test-dependencies',setup(builder){
   builder.onResolve({filter:/^@cline\/(shared|llms)$/},args=>({path:args.path,namespace:'fixture'}));
   builder.onLoad({filter:/.*/,namespace:'fixture'},args=>args.path==='@cline/shared'
    ?{resolveDir:shared,contents:[
      'export * from "./services/telemetry";',
      'export {estimateTokens} from "./llms/tokens";',
      'export {mergeModelOptions} from "./llms/model-options";',
      'export {TOOL_REJECTION_SUFFIX} from "./llms/tools";',
      'export {normalizeJsonLikeStringsForSchema} from "./parse/json";',
      'export {omitUndefinedValues} from "./parse/object";',
      'export {trimNonEmpty} from "./parse/string";',
    ].join('\n')}
    :{contents:'export const classifyProviderError = () => "unknown"; export const isRetryableProviderError = () => false; export function createGateway(){throw Error("Fixture must use its explicit model adapter");}'});
  }}],
 });
 return {...await import(pathToFileURL(bundle).href),bundle};
}

test('pinned Cline runtime sends first-use governed results across HTTP and restores their association',
 {skip:!checkout},async t=>{
 const root=await mkdtemp(join(tmpdir(),'native-model-request-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 const {AgentRuntime,formatMessagesForAiSdk,bundle}=await upstreamAgent(root);
 const calls=new Map();
 const gateway=createServer(async(req,res)=>{
  const chunks=[];
  for await(const chunk of req) chunks.push(chunk);
  const value=JSON.parse(Buffer.concat(chunks));
  const requests=calls.get(req.url)??[];
  requests.push(value);calls.set(req.url,requests);
  res.end(JSON.stringify({ok:true}));
 });
 gateway.listen(0,'127.0.0.1');await once(gateway,'listening');
 t.after(()=>new Promise(resolveClose=>gateway.close(resolveClose)));
 const analysisRoot=join(root,'analysis');
 const codingRoot=join(root,'coding');
 await mkdir(join(analysisRoot,'input','data','0'),{recursive:true});
 await mkdir(join(codingRoot,'input','data','0'),{recursive:true});
 await writeFile(join(analysisRoot,manifest),'{"datasets":[],"approvedMarker":"MIXED_READ_ALLOWED"}');
 for(const workspace of [analysisRoot,codingRoot]){
  await writeFile(join(workspace,'input/data/0/source.jsonl'),raw);
 }
 const inputs={read_files:{files:[{path:'input/data/0/source.jsonl'}]}};
 let nativeReads=0;
 const tools=workspace=>toolNames.map(name=>({name,description:'Native fixture tool',inputSchema:{type:'object'},
  async execute(input) {
   if(name==='read_files'){
    nativeReads++;
    if(input?.files?.some(file=>file.path===manifest)){
     assert.deepEqual(input.files,[{path:manifest,start_line:1,end_line:1}]);
     return [{query:join(workspace,manifest),result:'1 | '+await readFile(join(workspace,manifest),'utf8')}];
    }
    return readFile(join(workspace,'input/data/0/source.jsonl'),'utf8');
   }
   return ['editor','apply_patch'].includes(name)?'CODE_REPAIR_READY':raw;
  }}));
 function agent(id,hooks,steps,onRequest,toolInputs=inputs) {
  return new AgentRuntime({agentId:id,hooks,tools:tools(hooks?analysisRoot:codingRoot),model:{
   async stream(request) {
    const response=await fetch(`http://127.0.0.1:${gateway.address().port}/${id}`,{
     method:'POST',body:JSON.stringify({messages:formatMessagesForAiSdk(request.systemPrompt,request.messages)}),
     headers:{'content-type':'application/json'},
    });
    assert.equal(response.status,200);
    await response.arrayBuffer();
    await onRequest?.(request);
    const names=steps.shift()??[];
    return (async function*(){
     for(const name of names)yield {type:'tool-call-delta',toolCallId:id+'-'+name,toolName:name,input:toolInputs[name]??{}};
     if(!names.length)yield {type:'text-delta',text:'Done'};
     yield {type:'finish',reason:names.length?'tool-calls':'stop'};
    })();
   },
  }});
 }
 const [analysis,coding]=await Promise.all([
  agent('analysis',createAnalysisToolHooks(analysisRoot,manifest),[toolNames]).run('Analyze'),
  agent('coding',undefined,[toolNames]).run('Edit code'),
 ]);
 assert.equal(analysis.status,'completed');assert.equal(coding.status,'completed');
 assert.equal(nativeReads,1);
 const governed=JSON.stringify(calls.get('/analysis')[1]);
 const ordinary=JSON.stringify(calls.get('/coding')[1]);
 assert.doesNotMatch(governed,/PRIVATE_ROW_BODY_/);
 assert.match(governed,/BOUNDED_DIAGNOSTICS/);
 assert.doesNotMatch(governed,/\.runtime-tool-results/);
 assert.match(governed,/CODE_REPAIR_READY/);
 assert.match(ordinary,/PRIVATE_ROW_BODY_/);
 assert.doesNotMatch(ordinary,/BOUNDED_DIAGNOSTICS/);
 const mixed=await agent('mixed',createAnalysisToolHooks(analysisRoot,manifest),[['read_files']],undefined,{
  read_files:{files:[{path:'input/data/0/source.jsonl'},{path:manifest,start_line:1,end_line:1}]},
 }).run('Read the authorized lines');
 assert.equal(mixed.status,'completed');
 assert.equal(nativeReads,2);
 const mixedRequest=JSON.stringify(calls.get('/mixed')[1]);
 assert.match(mixedRequest,/MIXED_READ_ALLOWED/);
 assert.doesNotMatch(mixedRequest,/PRIVATE_ROW_BODY_|BOUNDED_DIAGNOSTICS/);
 assert.equal(await readFile(join(analysisRoot,'input/data/0/source.jsonl'),'utf8'),raw);
 for(const tool of toolNames)assert.match(governed,new RegExp('analysis-'+tool));
 const ref=analysis.messages.flatMap(msg=>msg.content)
  .find(part=>part.output?.tool==='run_commands')?.output.evidence;
 assert.ok(ref?.sha256);
 assert.equal(ref.path,undefined);
 assert.equal(JSON.parse(await readFile(join(analysisRoot,'.runtime-tool-results',ref.sha256+'.json'),'utf8')),raw);
 const history=join(root,'analysis-history.json');
 const persisted=JSON.stringify(analysis.messages);
 await writeFile(history,persisted,{mode:0o600});
 const restoreProgram=`
  import {readFile} from 'node:fs/promises';
  import {createHash} from 'node:crypto';
  import {pathToFileURL} from 'node:url';
  import assert from 'node:assert/strict';
  const [bundle,history,expectedHash,url]=process.argv.slice(1);
  const {AgentRuntime,formatMessagesForAiSdk}=await import(pathToFileURL(bundle).href);
  const bytes=await readFile(history);
  assert.equal(createHash('sha256').update(bytes).digest('hex'),expectedHash);
  const restored=new AgentRuntime({agentId:'restored',tools:[],model:{
   async stream(request) {
    const result=await fetch(url,{method:'POST',headers:{'content-type':'application/json'},
     body:JSON.stringify({messages:formatMessagesForAiSdk(request.systemPrompt,request.messages)})});
    assert.equal(result.status,200);
    await result.arrayBuffer();
    return (async function*(){
     yield {type:'text-delta',text:'Done'};
     yield {type:'finish',reason:'stop'};
    })();
   }
  }});
  restored.restore(JSON.parse(bytes));
  assert.equal((await restored.run('Continue analysis')).status,'completed');
 `;
 await promisify(execFile)(process.execPath,['--input-type=module','-e',restoreProgram,bundle,history,
  createHash('sha256').update(persisted).digest('hex'),`http://127.0.0.1:${gateway.address().port}/restored`],{timeout:10000});
 assert.equal(calls.get('/restored').length,1);
 const continued=JSON.stringify(calls.get('/restored')[0]);
 assert.doesNotMatch(continued,/PRIVATE_ROW_BODY_/);
 assert.ok(continued.includes(ref.sha256));
 const waiting=Promise.withResolvers();
 const interrupted=agent('cancelled',createAnalysisToolHooks(analysisRoot,manifest),[['run_commands']],request=>{
  if(calls.get('/cancelled').length!==2)return;
  waiting.resolve();
  return new Promise((_,reject)=>{
   if(request.signal.aborted){reject(request.signal.reason);return;}
   request.signal.addEventListener('abort',()=>reject(request.signal.reason),{once:true});
  });
 });
 const pending=interrupted.run('Run and cancel');
 await waiting.promise;
 interrupted.abort('Fixture cancellation');
 const cancelled=await pending;
 assert.equal(cancelled.status,'aborted');
 assert.equal(calls.get('/cancelled').length,2);
 assert.equal(JSON.parse(await readFile(join(analysisRoot,ref.path),'utf8')),raw);
 console.log(JSON.stringify({governedHttpBytes:Buffer.byteLength(governed),ordinaryHttpBytes:Buffer.byteLength(ordinary),
  restoredContainsEvidence:true,cancelledEvidencePreserved:true,ordinaryToolResultsPreserved:true,rawDataInGovernedRequest:false}));
});
