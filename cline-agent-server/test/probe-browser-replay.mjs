// Run in an authorized Worker with a real approved offline artifact and an
// existing OCI preview socket. Input is a previously observed browser_test case.
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {readFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';

const args=JSON.parse(readFileSync(0,'utf8'));
const mcp=fileURLToPath(new URL('../src/opencode-browser.mjs',import.meta.url));
const child=spawn(process.execPath,[mcp,'--browser-only','--diagnostics','--codegen'],{stdio:['pipe','pipe','inherit']});
const messages=createInterface({input:child.stdout})[Symbol.asyncIterator]();
let id=0;
async function call(input){
 child.stdin.write(JSON.stringify({jsonrpc:'2.0',id:++id,method:'tools/call',params:{name:'test',arguments:input}})+'\n');
 const response=JSON.parse((await messages.next()).value);
 assert.equal(response.id,id);
 return response;
}
function receipt(message){
 assert.ok(message.result?.content?.[0],JSON.stringify(message.error));
 const info=JSON.parse(message.result.content[0].text);
 assert.equal(info.status,'PASSED',JSON.stringify(info.errors));
 assert.equal(info.nativeReplay?.status,'PASSED',JSON.stringify(info.nativeReplay));
 return info;
}
try{
 const first=receipt(await call(args));
 const replay=first.nativeReplay.replay;
 assert.match(replay,/^[0-9a-f]{64}$/);
 const input={path:args.path,viewport:args.viewport,replay};
 for(const invalid of [{...input,replay:'missing'},{...input,path:'work/other.html'},{...input,steps:args.steps}]){
  const result=await call(invalid);
  assert.match(result.error?.message??'',/verified session case/);
 }
 const again=receipt(await call(input));
 assert.equal(again.entrySha256,first.entrySha256);
 assert.equal(again.nativeReplay.replay,replay);
 assert.notEqual(again.screenshot,first.screenshot);
 console.log(JSON.stringify({entry:first.entrySha256,first:first.nativeReplay,again:again.nativeReplay,checks:args.steps.length}));
}finally{child.stdin.end();child.kill();}
