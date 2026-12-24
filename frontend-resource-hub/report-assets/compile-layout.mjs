import Handlebars from 'handlebars';
import {readFile, writeFile} from 'node:fs/promises';
const here = file => new URL(file,import.meta.url);
const engine = Handlebars.create();
// Only trusted sources and slot names reach Handlebars. Dataset content is
// escaped and substituted once by the SDK inside the isolated worker.
const sources = JSON.parse(await readFile(here('layout.hbs.json'),'utf8'));
for (const [name, text] of Object.entries(sources.partials)) engine.registerPartial(name,text);
const output = {};
for (const [key, template] of Object.entries(sources.layouts)) {
  output[key] = engine.compile(template,{strict:true})({slots:sources.slots});
}
const bytes = JSON.stringify(output,null,2)+'\n';
const target = here('spec2/layout.json');
if (process.argv.includes('--write-layout')) await writeFile(target,bytes);
else if (bytes !== (await readFile(target,'utf8')).replaceAll('\r\n','\n'))
  throw Error('Stale SDK layout. Run node report-assets/compile-layout.mjs --write-layout');

// Same immutable payload is copied into the isolated Worker and served by Hub.
import {createHash} from 'node:crypto';
const hash = data => createHash('sha256').update(data).digest('hex');
const files = {};
for (const name of ['components.json','financial.js','layout.json','report.css','report.js']) {
  files[name] = hash(await readFile(here('spec2/'+name)));
}
const digest = hash(JSON.stringify(files));
const manifest = JSON.stringify({protocol:2,resourceVersion:'2-'+digest.slice(0,16),files},null,2)+'\n';
const dest=here('spec2/manifest.json');
if(process.argv.includes('--write-layout')) await writeFile(dest,manifest);
else if(manifest!==(await readFile(dest,'utf8')).replaceAll('\r\n','\n'))
  throw Error('Stale ReportSpec manifest. Run node report-assets/compile-layout.mjs --write-layout');
