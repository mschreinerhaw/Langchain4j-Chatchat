#!/usr/bin/env node
import {polarsDiagnostic} from './analysis-tools.mjs';
import {createConnection} from 'node:net';
import {once} from 'node:events';
import {frames,maxRequestBytes,shellEnvironment,writeBytes} from './oci-shell-wire.mjs';

const shellSocket='/run/runtime-os/oci-shell/execution.sock';
const connection=createConnection({path:shellSocket,allowHalfOpen:true});
connection.on('error',()=>{});
const signalStatus={SIGINT:130,SIGTERM:143,SIGHUP:129};
const fallback=' OCI Shell status unknown. Continue with authorized file tools or runtime_python_execute for computations. Do not replay the failed command.\n';
let stdin;
try{
 for(const [name,status] of Object.entries(signalStatus)){
  process.once(name,()=>{process.exitCode=status;connection.destroy();process.stdin.pause();});
 }
 await once(connection,'connect');
 const environment=Object.fromEntries(shellEnvironment.filter(key=>process.env[key]!==undefined)
  .map(key=>[key,process.env[key]]));
 const request=Buffer.from(JSON.stringify({liveness:true,argv:process.argv.slice(2),cwd:process.cwd(),environment})+'\n');
 if(request.length>maxRequestBytes)throw Error('Shell arguments exceed transport limit');
 await writeBytes(connection,request);
 stdin=process.stdin.pipe(connection);
 let exit, stderrTail='';
 let diagnostic;
 for await(const {channel,bytes} of frames(connection)){
  if(channel===4)continue;
  if(channel===3){if(exit!==undefined)throw Error('Duplicate Shell exit status');exit=bytes[0];continue;}
  if(exit!==undefined)throw Error('Shell output follows its exit status');
  if(channel===2 && !diagnostic){
   const text=stderrTail+bytes.toString();
   diagnostic=polarsDiagnostic(text);
   stderrTail=text.slice(-80);
  }
  await writeBytes(channel===1?process.stdout:process.stderr,bytes);
 }
 process.exitCode??=exit??125;
 if(exit!==0){
  if(diagnostic && exit!==undefined)process.stderr.write('\n'+diagnostic.check+'\n');
  const failure=exit===undefined?'OCI Shell disconnected before reporting an exit status.':'OCI Shell exited with code '+exit+'.';
  process.stderr.write('\n'+failure+(exit===undefined?fallback:'\n'));
 }
}catch(error){
 process.stderr.write('\nOCI Shell execution channel is unavailable ('+(error.code??error.message)+').'+fallback);
 process.exitCode??=125;
}finally{
 if(stdin)process.stdin.unpipe(connection);
 connection.destroy();
 process.stdin.pause();
}
