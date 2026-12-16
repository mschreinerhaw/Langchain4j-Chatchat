import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { appendFile, copyFile, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { basename, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const verifier = '/opt/chatchat/verify-report-runtime.py';
const tool = fileURLToPath(new URL('./opencode-python.mjs', import.meta.url));
const directory = await mkdtemp('/workspace/python-runtime-check-');
const filename = 'verify.py';
try {
  const script = join(directory, filename);
  await copyFile(verifier, script);
  await appendFile(script, '\nimport sys\nprint(sys.executable)\n');
  await writeFile(join(directory, 'fail.py'), 'raise ValueError("verification diagnostic")\n');
  const large = join(directory, '大量 输出.py');
  await writeFile(large, 'import sys\nprint("甲"*60000)\nprint("x"*160000,file=sys.stderr)\n');
  const calls = [
    { path: basename(directory) + '/' + filename },
    { module: 'analysis_sdk', args: ['--help'] },
    { module: 'analysis_sdk', args: ['--workspace', '/tmp'] },
    { path: basename(directory) + '/fail.py' },
    { path: basename(directory) + '/missing.py' },
    { path: large },
    { path: directory + '/../escape.py' },
  ];
  const input = calls.map((args, index) => JSON.stringify({
    jsonrpc: '2.0', id: index + 1, method: 'tools/call',
    params: { name: 'execute', arguments: args },
  })).join('\n') + '\n';
  const output = execFileSync(process.execPath, [tool], { input, encoding: 'utf8', timeout: 90000 });
  const replies = output.trim().split('\n').map(line => JSON.parse(line));
  assert.deepEqual(replies.map(reply => reply.id), [1, 2, 3, 4, 5, 6, 7]);
  const [report, sdk] = replies.slice(0, 2).map(reply => JSON.parse(reply.result.content[0].text));
  assert.equal(report.exitCode, 0, report.stderr);
  assert.doesNotMatch(report.stderr, /Glyph \d+.*missing from font/i);
  assert.match(report.stdout, /dependency imports, pandas Markdown, both explicit templates and Chinese PNG verified/);
  assert.ok(report.stdout.trim().endsWith('/usr/local/bin/python3'));
  assert.equal(sdk.exitCode, 0, sdk.stderr);
  assert.match(sdk.stdout, /--profile-all/);
  const [invalid, failed, missing] = replies.slice(2).map(reply => JSON.parse(reply.result.content[0].text));
  assert.equal(invalid.status, 'FAILED');
  assert.match(invalid.error, /Invalid analysis_sdk operation/);
  assert.equal(failed.status, 'FAILED');
  assert.equal(failed.exitCode, 1);
  assert.match(failed.stderr, /ValueError: verification diagnostic/);
  assert.equal(missing.status, 'FAILED');
  assert.match(missing.error, /source file was not found/);
  const result = JSON.parse(replies[5].result.content[0].text);
  assert.equal(result.exitCode,0);
  for(const [stream,expected] of [['stdout','甲'.repeat(60000)],['stderr','x'.repeat(160000)]]){
    assert.ok(Buffer.byteLength(result[stream])<4400);
    const path = result[stream].match(/work\/python-[0-9a-f-]{36}-(?:stdout|stderr)\.txt/)[0];
    if(stream==='stdout'){
      const {createHash}=await import('node:crypto');
      const bytes=Buffer.from(expected+'\n');
      assert.deepEqual(result.stdoutFile,{path,bytes:bytes.length,sha256:createHash('sha256').update(bytes).digest('hex')});
    }
    const stored = join('/workspace',path);
    assert.equal(await readFile(stored,'utf8'),expected+'\n');
    await rm(stored);
  }
  assert.equal(JSON.parse(replies[6].result.content[0].text).status,'FAILED');
  console.log('OpenCode Python tool verified: integrated interpreter, analysis SDK, reporting and Chinese fonts');
} finally {
  await rm(directory, { recursive: true, force: true });
}
