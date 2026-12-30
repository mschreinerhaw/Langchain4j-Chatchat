#!/bin/sh
# Exercise the real image without any external network or model credentials.
set -eu
name="gateway-http-test-$$"
docker run -d --network none --name "$name" --pull never \
  -e HTTP_MANAGED=true -e TLS_SELF_SIGNED=true -e TLS_SERVER_NAMES=127.0.0.1 \
  -e UPSTREAM_ALLOWED_ORIGINS=https://example.org -e ADMIN_PASSWORD="$(openssl rand -hex 18)" \
  -e CONFIG_ENCRYPTION_KEY="$(openssl rand -hex 32)" -e GATEWAY_API_KEY="$(openssl rand -hex 32)" "${1:?image}" >/dev/null
trap 'docker rm -fv "$name" >/dev/null' EXIT
for phase in enable disable closed; do
  for i in $(seq 1 20); do
    if docker exec "$name" node dist/server/health.js >/dev/null 2>&1; then break; fi
    sleep 1
  done
  docker exec -i "$name" node --input-type=module - "$phase" <<'JS'
import assert from 'node:assert/strict';
import https from 'node:https';
const phase=process.argv[2];
let cookie='';
function admin(path,method='GET',body) {
  return new Promise((resolve,reject)=>{
    const req=https.request({host:'127.0.0.1',port:18081,path:'/admin/'+path,method,
      rejectUnauthorized:false,headers:{cookie,'content-type':'application/json'}},res=>{
      let text='';
      res.on('data',b=>text+=b).on('end',()=>{
        if(res.headers['set-cookie']) cookie=res.headers['set-cookie'][0].split(';')[0];
        resolve({status:res.statusCode,data:JSON.parse(text)});
      });
    });
    req.on('error',reject).end(JSON.stringify(body));
  });
}
const toggle=(enabled,confirmPlaintext=enabled)=>admin('tls/http','PATCH',{enabled,confirmPlaintext});
const models=(headers={})=>fetch('http://127.0.0.1:18080/v1/models',{headers});
assert.equal((await toggle(true)).status,401);
assert.equal((await admin('login','POST',{password:process.env.ADMIN_PASSWORD})).status,200);
assert.equal(!!(await admin('tls')).data.httpPublicPort,phase==='disable');
if(phase!=='disable') await assert.rejects(models());
if(phase==='enable'){
  assert.equal((await toggle(true,false)).status,400);
  assert.equal((await toggle(true)).status,200);
}
if(phase!=='closed'){
  assert.equal((await models()).status,401);
  assert.equal((await models({authorization:'Bearer '+process.env.GATEWAY_API_KEY})).status,200);
}
if(phase==='disable'){
  assert.equal((await toggle(false)).status,200);
  await assert.rejects(models({connection:'close'}));
}
console.log(phase,'OK');
JS
  docker exec "$name" node dist/server/health.js
  if [ "$phase" != closed ]; then docker restart "$name" >/dev/null; fi
done
