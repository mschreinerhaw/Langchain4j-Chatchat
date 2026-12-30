import {crc32} from 'node:zlib';

// One canonical ZIP STORE member. No decompression, extraction, path handling,
// extra members, encryption or untrusted offsets. Central and local headers must agree.
const filename=Buffer.from('replay.json');
export const limit=16*1024*1024;
export function pack(data:Buffer){
  if(data.length>limit)throw Error('size');
  const local=Buffer.alloc(30);
  local.writeUInt32LE(0x04034b50);
  local.writeUInt16LE(20,4);
  local.writeUInt16LE(33,12);
  local.writeUInt32LE(crc32(data),14);
  local.writeUInt32LE(data.length,18);
  local.writeUInt32LE(data.length,22);
  local.writeUInt16LE(filename.length,26);
  const directory=Buffer.alloc(46);
  directory.writeUInt32LE(0x02014b50);
  directory.writeUInt16LE(20,4);
  local.copy(directory,6,4,30);
  const end=Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50);
  end.writeUInt16LE(1,8);
  end.writeUInt16LE(1,10);
  end.writeUInt32LE(directory.length+filename.length,12);
  end.writeUInt32LE(local.length+filename.length+data.length,16);
  return Buffer.concat([local,filename,data,directory,filename,end]);
}
export function unpack(bytes:Buffer){
  const body=bytes.subarray(30+filename.length,bytes.length-68-filename.length);
  if(!body.length||!pack(body).equals(bytes))throw Error('invalid archive');
  return JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(body));
}
