import assert from 'node:assert/strict';
import test from 'node:test';
import {acceptsOpenCodeLocalAuthorization,openCodeLocalCredential} from '../src/opencode-local-auth.mjs';

test('OpenCode loopback broker requires the current Worker credential',()=>{
 assert.equal(acceptsOpenCodeLocalAuthorization(undefined),false);
 assert.equal(acceptsOpenCodeLocalAuthorization('Bearer worker-local'),false);
 assert.equal(acceptsOpenCodeLocalAuthorization('Bearer '+openCodeLocalCredential.replace(/^./,c=>c==='0'?'1':'0')),false);
 assert.equal(acceptsOpenCodeLocalAuthorization('Bearer '+openCodeLocalCredential),true);
});
