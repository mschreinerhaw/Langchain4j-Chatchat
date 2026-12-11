import assert from 'node:assert/strict';
import test from 'node:test';
import { mkdir, mkdtemp, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { OpenCodeSessionApi } from '../../coding-agent-node/src/opencode-session-api.js';
import { permitsNativeBrokerRequest } from '../src/task-contract.mjs';
import { nativeImageAttachments, readOpenCodeTurnText } from '../src/opencode-worker.mjs';

test('native image prompts use only bounded files from the verified input inventory', async t => {
  const root = await mkdtemp(join(tmpdir(), 'native-image-test-'));
  t.after(() => rm(root, {recursive: true, force: true}));
  await mkdir(join(root, 'input/data/0'), { recursive: true });
  const path = 'input/data/0/chart sample.png';
  await writeFile(join(root, path), 'fixture');
  const manifest = join(root, 'input/manifest.json');
  const writeManifest = files => writeFile(manifest, JSON.stringify({schemaVersion: 'coding_node_input.v1', files}));
  await writeManifest([{ path, size: 7 }, { path, size: 7 },
    { path: 'input/data/0/large.jpg', size: 6 * 1024 * 1024 },
    { path: 'input/data/0/../external.png', size: 7 },
    { path: 'input/data/1/table.xlsx', size: 23 }]);
  const attachments = await nativeImageAttachments(root);
  assert.equal(attachments.length, 1);
  assert.equal(attachments[0].name, 'chart sample.png');
  assert.match(attachments[0].uri, /^file:.*\/input\/data\/0\/chart%20sample\.png$/);
  if (process.platform !== 'win32') {
    const linked = 'input/data/0/linked.png';
    await symlink(join(root, path), join(root, linked));
    await writeManifest([{ path: linked, size: 7 }]);
    await assert.rejects(nativeImageAttachments(root), /differs from the Native input inventory/);
  }
});

const assistant = (...parts) => ({
  type: 'assistant', content: parts.map(text => ({type: 'text', text})),
});
const user = id => ({id, type: 'user'});

test('OpenCode worker broker opens only the task-scoped read-only MCP route', () => {
  assert.equal(permitsNativeBrokerRequest({engineType: 'OPENCODE'}, 'POST', '/mcp'), false);
  const contract = {engineType: 'OPENCODE', runtimeTools: ['web_search', 'document_search', 'market_search']};
  assert.equal(permitsNativeBrokerRequest(contract, 'POST', '/mcp'), true);
  assert.equal(permitsNativeBrokerRequest(contract, 'GET', '/mcp'), false);
  assert.equal(permitsNativeBrokerRequest(contract, 'POST', '/execution-mcp'), false);
  assert.equal(permitsNativeBrokerRequest({engineType: 'OPENCODE', runtimeTools: ['execute_published_template']},
    'POST', '/mcp'), false);
});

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

test('OpenCode identifies a file admission rejection without exposing native error detail', async () => {
  const api = new OpenCodeSessionApi(() => Response.json({
    _tag: 'InvalidRequestError', field: 'files', message: 'unpublished path',
  }, { status: 400 }));
  await assert.rejects(api.prompt('ses_test', { text: 'Read the image' }), error =>
    error.nativeStatus === 400 && error.imageAdmissionRejected && !error.message.includes('unpublished'));
});
