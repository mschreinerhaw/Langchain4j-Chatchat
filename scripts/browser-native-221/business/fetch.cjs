// No DNS or arbitrary egress. One pinned upstream per isolated deployment.
const https=require('node:https'),tls=require('node:tls'),net=require('node:net');
const {X509Certificate,createHash}=require('node:crypto');
const http=require('node:http');
const legacyAgent=new http.Agent({keepAlive:true,maxSockets:12});
function tunnel(){
 const socket=net.connect('/run/biz/upstream.sock');
 if(process.env.BROWSER_LEASE)socket.write(process.env.BROWSER_LEASE+'\n');
 return socket;
}
legacyAgent.createConnection=tunnel;
const agent=new https.Agent({keepAlive:true,maxSockets:12,maxCachedSessions:0});
agent.createConnection=(_,cb)=>{
 const sock=tunnel();
 const hostname=new URL(process.env.BROWSER_ORIGIN).hostname;
 const secure=tls.connect({socket:sock,host:hostname,servername:net.isIP(hostname)?undefined:hostname,
  rejectUnauthorized:!process.env.BROWSER_SPKI,ALPNProtocols:['http/1.1']});
 secure.setTimeout(15000,()=>secure.destroy(Error('Timeout')));
 let sent=false;
 secure.on('error',e=>{if(!sent){sent=true;cb(e);}});
 secure.once('secureConnect',()=>{
  try{
   const cert=new X509Certificate(secure.getPeerCertificate().raw);
   const digest=createHash('sha256').update(cert.publicKey.export({type:'spki',format:'der'})).digest('base64');
   if(process.env.BROWSER_SPKI?digest!==process.env.BROWSER_SPKI:tls.checkServerIdentity(hostname,secure.getPeerCertificate()))throw Error();
   sent=true;cb(null,secure);
  }catch{secure.destroy(Error('Certificate not assigned'));}
 });
};
module.exports=async q=>{
 const url=new URL(q.url()),legacy=url.protocol==='http:';
 if(url.origin!==process.env.BROWSER_ORIGIN||legacy&&new URL(process.env.BROWSER_HTTP_ENTRY).origin!==url.origin)throw Error('Origin not assigned');
 const headers=await q.allHeaders();
 for(const k of Object.keys(headers))if(k.startsWith(':')||['host','connection','proxy-authorization','transfer-encoding','content-length'].includes(k))delete headers[k];
 headers['accept-encoding']='identity';
 const data=q.postDataBuffer();
 if(data)headers['content-length']=String(data.length);
 return new Promise((resolve,reject)=>{
  const req=(legacy?http:https).request(q.url(),{agent:legacy?legacyAgent:agent,method:q.method(),headers},res=>{
   const chunks=[];let size=0;
   res.on('data',b=>{if((size+=b.length)>24000000)res.destroy(Error('Too large'));else chunks.push(b);});
   res.on('error',reject);
   res.on('end',()=>{
    const h={...res.headers};
    for(const k of ['transfer-encoding','connection','content-length','keep-alive'])delete h[k];
    if(h['set-cookie'])h['set-cookie']=h['set-cookie'].join('\n');
    resolve({status:res.statusCode,body:Buffer.concat(chunks),headers:h});
   });
  });
  req.setTimeout(18000,()=>req.destroy(Error('Upstream timeout')));
  req.on('error',reject);req.end(data||undefined);
 });
};
