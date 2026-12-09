import assert from 'node:assert/strict';
import test from 'node:test';
import { OpenCodeSessionApi } from '../../coding-agent-node/src/opencode-session-api.js';
import { readOpenCodeTurnText } from '../src/opencode-worker.mjs';

const assistant = (...parts) => ({
  type: 'assistant', content: parts.map(text => ({type: 'text', text})),
});
const user = id => ({id, type: 'user'});

test('OpenCode reads the bound turn across cursor pages and preserves native text order', async () => {
  const replies = [
    {data: [assistant('final'), {type: 'compaction'}], cursor: {next: 'cursor-2'}},
    {data: [assistant('first', 'second'), user('msg_bound'), assistant('old answer')], cursor: {next: 'unused'}},
  ];
  const paths = [];
  const api = new OpenCodeSessionApi(path => {
    paths.push(path);
    return Response.json(replies.shift());
  });
  assert.equal(await readOpenCodeTurnText(api, 'ses_test', 'msg_bound'), 'first\nsecond\nfinal');
  assert.deepEqual(paths, [
    '/api/session/ses_test/message?order=desc&limit=100',
    '/api/session/ses_test/message?limit=100&cursor=cursor-2',
  ]);
});

test('OpenCode does not attribute text to an older prompt when another user turn exists', async () => {
  const api = new OpenCodeSessionApi(() => Response.json({
    data: [assistant('new reply'), user('msg_other'), user('msg_bound')],
  }));
  await assert.rejects(readOpenCodeTurnText(api, 'ses_test', 'msg_bound'), /newer user message/);
});
