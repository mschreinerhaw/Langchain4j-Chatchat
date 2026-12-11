import { execFile } from 'node:child_process';
import { lstat, realpath } from 'node:fs/promises';
import { resolve } from 'node:path';
import { createInterface } from 'node:readline';

const workspace = '/workspace';
const tool = {
  name: 'execute',
  description: 'Run a Python source file in the authorized analysis workspace. Use input/ for snapshots and output/ for deliverables.',
  inputSchema: { type: 'object', properties: { path: { type: 'string', description: 'Workspace-relative Python file' } },
    required: ['path'], additionalProperties: false },
};

async function execute(path) {
  if (typeof path !== 'string' || path.length > 512 || !path.endsWith('.py') ||
      !path.split('/').every(part => /^[a-zA-Z0-9_-][a-zA-Z0-9_.-]*$/.test(part)))
    throw Error('Expected a workspace-relative Python source file');
  const file = resolve(workspace, path);
  const info = await lstat(file);
  if (await realpath(file) !== file || !info.isFile() || info.nlink !== 1)
    throw Error('Expected an unlinked regular Python source file');
  return new Promise(resolveResult => {
    execFile('/usr/local/bin/python3', ['-I', '-B', file], {
      cwd: workspace, env: {
        PATH: '/usr/local/bin:/usr/bin:/bin', HOME: '/tmp', LANG: 'C.UTF-8',
        MPLBACKEND: 'Agg', MPLCONFIGDIR: '/tmp/matplotlib', MATPLOTLIBRC: '/opt/chatchat/matplotlib',
        OPENBLAS_NUM_THREADS: '1', OMP_NUM_THREADS: '1',
      },
      timeout: 120000, killSignal: 'SIGKILL', maxBuffer: 128 * 1024,
    }, (error, stdout, stderr) => {
      const result = { exitCode: error ? Number.isInteger(error.code) ? error.code : null : 0,
        stdout, stderr, ...(error?.signal ? { signal: error.signal } : {}) };
      resolveResult({ content: [{ type: 'text', text: JSON.stringify(result) }], isError: !!error });
    });
  });
}

if (process.getuid?.() !== 10001) throw Error('Python tool requires the isolated Worker identity');
const input = createInterface({ input: process.stdin, crlfDelay: Infinity });
const send = value => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', ...value }) + '\n');
for await (const line of input) {
  let request;
  try {
    if (line.length > 64 * 1024) throw Error('Oversized Python tool request');
    request = JSON.parse(line);
    if (request.id === undefined) continue;
    let result;
    switch (request.method) {
      case 'initialize': result = { protocolVersion: '2025-03-26', capabilities: { tools: {} },
        serverInfo: { name: 'runtime-python', version: '1.0.0' } }; break;
      case 'ping': result = {}; break;
      case 'tools/list': result = { tools: [tool] }; break;
      case 'tools/call':
        if (request.params?.name !== tool.name) throw Error('Tool not available');
        result = await execute(request.params.arguments?.path);
        break;
      default: send({ id: request.id, error: { code: -32601, message: 'Unknown method' } }); continue;
    }
    send({ id: request.id, result });
  } catch {
    if (request?.id !== undefined) send({ id: request.id, error: { code: -32602, message: 'Python tool request rejected' } });
  }
}
