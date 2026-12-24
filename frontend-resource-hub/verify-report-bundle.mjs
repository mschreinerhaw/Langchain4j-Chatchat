// Read-only verification. A local HTML artifact is never sent to the Hub.
import {readFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';
const [hub, htmlPath] = process.argv.slice(2);
if(!hub && !htmlPath) throw Error('Usage: node verify-report-bundle.mjs HUB_URL|- [report.html]');
const file = name=>readFile(new URL('./report-assets/spec2/'+name,import.meta.url));
const manifest=JSON.parse(await file('manifest.json'));
const sha=b=>createHash('sha256').update(b).digest('hex');
const get=async path=>{
  const r=await fetch(new URL(path,hub),{redirect:'error',signal:AbortSignal.timeout(10000)});
  assert.equal(r.status,200,path);
  return Buffer.from(await r.arrayBuffer());
};
const live=hub!=='-';
const version=manifest.resourceVersion;
assert.equal(version,'2-'+sha(JSON.stringify(manifest.files)).slice(0,16));
if(live){
  assert.deepEqual(JSON.parse(await get('/api/v1/report-spec')),manifest);
  const resources=JSON.parse(await get('/api/v1/resources'));
  const entry=resources.find(r=>r.id==='report-spec');
  assert.equal(entry?.version,version);
  for(const [name,digest] of Object.entries(manifest.files)){
    const path='/assets/spec2/'+name;
    assert.equal(entry.files.find(f=>f.path===path)?.sha256,digest,path);
    assert.equal(sha(await get(path)),digest,path);
  }
  for(const topic of JSON.parse(await file('components.json'))){
    const item=JSON.parse(await get('/api/v1/components/'+encodeURIComponent(topic.id)));
    assert.equal(item.resourceVersion,version,topic.id);
    for(const k of Object.keys(topic))assert.deepEqual(item[k],topic[k],topic.id+'.'+k);
  }
}
const html=htmlPath?await readFile(htmlPath,'utf8'):null;
for(const [name,digest] of Object.entries(manifest.files)){
  const data=await file(name);
  assert.equal(sha(data),digest,name);
  if(html!==null && ['report.js','report.css'].includes(name))assert.ok(html.includes(data.toString()),name);
}
if(html!==null){
  const match=html.match(/<script id="report-spec" type="application\/json">([^<]+)<\/script>/);
  assert.ok(match,'Missing ReportSpec payload');
  const plan=JSON.parse(match[1]);
  assert.equal(plan.version,2);
  assert.equal(plan.resourceVersion,version);
  if(html.includes('id="models"') && html.includes('<body class="financial-light"'))
    assert.ok(html.includes((await file('financial.js')).toString()),'financial.js');
}
console.log(JSON.stringify({resourceVersion:version,hubChecked:live,htmlSha256:html===null?null:sha(html)}));
