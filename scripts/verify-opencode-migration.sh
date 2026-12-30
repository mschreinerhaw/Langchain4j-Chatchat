#!/bin/sh
# Pass images from the same daemon. Only the disposable volume is mutated.
set -eu
previous=${1:?previous worker image}
candidate=${2:?candidate worker image}
volume=$(docker volume create)
trap 'docker volume rm "$volume" >/dev/null' EXIT
run() {
  image=$1
  shift
  docker run --pull=never --network none --rm -i -v "$volume:/lab" \
    --entrypoint sh "$image" "$@"
}
docker run --pull=never --network none --rm --user 0 -v "$volume:/lab" \
  --entrypoint sh "$previous" -ec 'mkdir /lab/work /lab/profile && chown -R 10001:10001 /lab'
probe() {
  run "$1" -c 'cd /opt/runtime-os/coding-node/coding-agent-node && exec node --input-type=module - "$1"' sh "$2" <<'JS'
import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import {OpenCodeSessionApi, OPENCODE_VERSION} from './src/opencode-session-api.js';
import {startOpenCodeNative} from './src/opencode-native-process.js';
const signal=AbortSignal.timeout(30000);
const native=await startOpenCodeNative({executable:'/opt/runtime-os/opencode/opencode',
  workspace:'/lab/work', profile:'/lab/profile', localCredential:'a'.repeat(64), signal});
const api=new OpenCodeSessionApi(native.request);
const id='ses_'+'8'.repeat(32);
try {
  if(process.argv[2]==='create'){
    const {data}=await api.create({id,title:'Migration probe'},signal);
    await writeFile('/lab/previous',data.projectID);
    await api.call('/api/session/'+id+'/shell',{method:'POST',body:{command:'printf transfer-ok'},signal});
    await api.wait(id,signal);
  } else {
    // Resolving the new Git location can migrate the old project lazily.
    const sibling=(await api.create({title:'Current project'},signal)).data;
    const refreshed=(await api.status(id,signal)).data;
    assert.equal(refreshed.id,id);
    assert.equal(sibling.projectID,refreshed.projectID);
    assert.notEqual(refreshed.projectID,await readFile('/lab/previous','utf8'));
  }
  const history=await Array.fromAsync(api.history(id,signal,{type:'shell'}));
  assert.equal(history.length,1);
  assert.match(JSON.stringify(history),/transfer-ok/);
  console.log(OPENCODE_VERSION,process.argv[2],'history verified');
} finally { await native.close(); }
JS
}
probe "$previous" create
run "$candidate" -ec 'cd /lab/work
git init -q
git remote add origin https://example.invalid/test/ledger.git
git -c user.name=probe -c user.email=test@example.invalid commit --allow-empty -qm probe'
probe "$candidate" migrate
probe "$candidate" restart
