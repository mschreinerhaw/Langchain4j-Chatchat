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
