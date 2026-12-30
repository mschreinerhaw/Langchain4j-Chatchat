import {existsSync,readdirSync,readFileSync,statSync} from 'node:fs';
import {createRequire} from 'node:module';
import {nativeParser} from '../dist/server/protocol-observation.js';
import {replayField} from '../dist/server/field-replay.js';
import {parserName,replayPackage} from '../dist/server/replay-package.js';
import {limit} from '../dist/server/replay-zip.js';
const args=process.argv.slice(2);
const parser=parserName.parse(args.find(v=>v.startsWith('--parser='))?.slice(9));
const expected=args.find(v=>v.startsWith('--expect='))?.slice(9);
const files=args.filter(v=>!v.startsWith('--parser=')&&!v.startsWith('--expect='));
if(!files.length&&existsSync('replay/field')){
  for(const entry of readdirSync('replay/field',{withFileTypes:true}))
    if(entry.isFile()&&/\.(json|zip)$/i.test(entry.name))files.push('replay/field/'+entry.name);
}
let matched=0;
for(const [i,path] of files.entries()){
  try{
    const stat=statSync(path);
    if(!stat.isFile()||stat.size>limit+256)throw Error();
    if(path.toLowerCase().endsWith('.zip')){
      const rows=replayPackage(readFileSync(path),parser);
      console.log(JSON.stringify({input:i+1,rows}));
      for(const row of rows){
        if(!row.results.length&&expected)throw Error();
        for(const choice of row.results){
          if(choice.tested==='unavailable'||choice.current==='unavailable')throw Error();
          if(expected){
            if(choice.tested!==expected)throw Error();
          }else if(!parser){
            if(row.status<400&&!choice.matches)throw Error();
            if(row.status>=400&&choice.current.startsWith('calls/'))throw Error();
          }
        }
      }
      matched++;continue;
    }
    const {data,expected:baseline}=JSON.parse(readFileSync(path,'utf8'));
    if(nativeParser(data?.protocol?.tools)){
      const {Decoder}=createRequire(import.meta.url)(process.cwd()+'/native/gateway.node');
      if(typeof Decoder!=='function')throw Error();
    }
    const actual=replayField(data);
    if(actual!==baseline)throw Error();
    matched++;
  }catch{console.error('Invalid fixture or verdict changed at input #'+(i+1));process.exitCode=1;}
}
console.log(JSON.stringify({structuralFiles:files.length,matched}));
