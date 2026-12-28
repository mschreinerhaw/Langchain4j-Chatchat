import {existsSync,readdirSync,readFileSync,statSync} from 'node:fs';
import {createRequire} from 'node:module';
import {nativeParser} from '../dist/server/protocol-observation.js';
import {replayField} from '../dist/server/field-replay.js';
const files=process.argv.slice(2);
if(!files.length&&existsSync('replay/field')){
  for(const entry of readdirSync('replay/field',{withFileTypes:true}))
    if(entry.isFile()&&entry.name.endsWith('.json'))files.push('replay/field/'+entry.name);
}
let matched=0;
for(const [i,path] of files.entries()){
  try{
    const stat=statSync(path);
    if(!stat.isFile()||stat.size>4000000)throw Error();
    const {data,expected}=JSON.parse(readFileSync(path,'utf8'));
    if(nativeParser(data?.protocol?.tools)){
      const {Decoder}=createRequire(import.meta.url)(process.cwd()+'/native/gateway.node');
      if(typeof Decoder!=='function')throw Error();
    }
    const actual=replayField(data);
    if(actual!==expected)throw Error();
    matched++;
  }catch{console.error('Invalid fixture or verdict changed at input #'+(i+1));process.exitCode=1;}
}
console.log(JSON.stringify({structuralFiles:files.length,matched}));
