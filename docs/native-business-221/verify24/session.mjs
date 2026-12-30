import {startOpenCodeNative} from './src/opencode-native-process.js'
import {OpenCodeSessionApi,OPENCODE_VERSION} from './src/opencode-session-api.js'
import {mkdirSync} from 'node:fs'
import assert from 'node:assert/strict'
const workspace='/tmp/work',profile='/tmp/profile'
for (const d of [workspace,profile])mkdirSync(d)
const signal=AbortSignal.timeout(20000)
const options={workspace,profile,executable:'/opt/runtime-os/opencode/opencode',signal}
let id
for (let n=0;n<2;n++){
 const proc=await startOpenCodeNative(options)
 try {
 const api=new OpenCodeSessionApi(proc.request)
 if(!n)id=(await api.create({directory:workspace},signal)).data.id
 assert.match(id,/^ses_/)
 const session=await api.status(id,signal)
 assert.equal(session.data.id,id)
 console.log(OPENCODE_VERSION,n?'restore':'create', 'PASS')
 }finally{await proc.close()}
}
