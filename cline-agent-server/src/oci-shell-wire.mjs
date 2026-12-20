export const maxRequestBytes=64*1024;
export const maxFrameBytes=16*1024*1024;
export const shellEnvironment=['PATH','HOME','LANG','LC_ALL','TERM','PYTHONDONTWRITEBYTECODE',
 'MPLBACKEND','MPLCONFIGDIR','MATPLOTLIBRC'];

export async function writeBytes(stream,bytes) {
 if(stream.destroyed)throw Error('Shell stream closed');
 await new Promise((resolve,reject)=>stream.write(bytes,error=>error?reject(error):resolve()));
}

export async function* frames(stream,docker=false) {
 const headerSize=docker?8:5;
 const header=Buffer.alloc(headerSize);
 let used=0,remaining=0,channel;
 for await(const input of stream){
  let offset=0;
  while(offset<input.length){
   if(!remaining){
    const count=Math.min(headerSize-used,input.length-offset);
    input.copy(header,used,offset,offset+count);used+=count;offset+=count;
    if(used!==headerSize)continue;
    channel=header[0];remaining=header.readUInt32BE(docker?4:1);used=0;
    if(remaining>maxFrameBytes||![1,2,...(docker?[]:[3,4])].includes(channel)||!remaining)
     throw Error('Invalid confined Shell stream frame');
    if(channel>=3&&remaining!==1)throw Error('Invalid Shell control frame');
   }
   const count=Math.min(remaining,input.length-offset);
   if(count){yield {channel,bytes:input.subarray(offset,offset+count)};offset+=count;remaining-=count;}
  }
 }
 if(used||remaining)throw Error('Confined Shell stream was truncated');
}

export async function writeFrame(stream,channel,bytes) {
 const header=Buffer.alloc(5);
 header[0]=channel;header.writeUInt32BE(bytes.length,1);
 // Never interleave a heartbeat between a header and its payload.
 await writeBytes(stream,Buffer.concat([header,bytes]));
}

export async function readShellRequest(iterator) {
 const chunks=[];
 let size=0;
 for(;;){
  const {value,done}=await iterator.next();
  if(done)throw Error('Missing confined Shell request');
  const newline=value.indexOf(10);
  const part=newline<0?value:value.subarray(0,newline);
  size+=part.length;
  if(size>maxRequestBytes)throw Error('Confined Shell request exceeds transport limit');
  chunks.push(part);
  if(newline>=0)return {request:JSON.parse(Buffer.concat(chunks,size).toString('utf8')),stdin:value.subarray(newline+1)};
 }
}
