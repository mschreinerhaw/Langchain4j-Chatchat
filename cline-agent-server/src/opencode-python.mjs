import { execFile } from 'node:child_process';
import { lstat, realpath } from 'node:fs/promises';
import { resolve } from 'node:path';
import { createInterface } from 'node:readline';

const workspace = '/workspace';
const python = '/usr/local/bin/python3';
const safePath = path => typeof path === 'string' && path.length <= 512
  && path.split('/').every(part => /^[a-zA-Z0-9_-][a-zA-Z0-9_.-]*$/.test(part));
const tool = {
  name: 'execute',
  description: 'Run a workspace Python file or the bundled analysis_sdk CLI using the preinstalled analysis Python runtime. '
    + 'Use input/ for authorized snapshots and output/ for deliverables. Packages are already installed.',
  inputSchema: {
    type: 'object', additionalProperties: false,
    properties: {
      path: { type: 'string', description: 'Workspace-relative Python source file' },
      module: { type: 'string', enum: ['analysis_sdk'] },
      args: { type: 'array', items: { type: 'string' }, maxItems: 2,
        description: 'Optional SDK arguments: --help, --discover, --profile-all, --explore, --dataset <reference>, or --query-request work/<file>.json' },
    },
    oneOf: [{ required: ['path'], not: { anyOf: [{ required: ['module'] }, { required: ['args'] }] } },
      { required: ['module'], not: { required: ['path'] } }],
  },
};

async function pythonArguments(input) {
  if (input?.module === 'analysis_sdk' && !Object.hasOwn(input, 'path')) {
    const args = Object.hasOwn(input, 'args') ? input.args : [];
    if (!Array.isArray(args) || args.length > 2
        || args.some(value => typeof value !== 'string' || value.length > 512 || /[\u0000-\u001f]/.test(value)))
      throw Error('Invalid analysis_sdk arguments');
    const [option, value] = args;
    if (args.length === 0
        || args.length === 1 && ['--help', '--discover', '--profile-all', '--explore'].includes(option)
        || args.length === 2 && option === '--dataset' && value.length > 0 && !value.startsWith('-')
        || args.length === 2 && option === '--query-request' && safePath(value)
          && value.startsWith('work/') && value.endsWith('.json'))
      return ['-m', 'analysis_sdk', ...args];
    throw Error('Invalid analysis_sdk operation');
  }
  const path = input?.path;
  if (!safePath(path) || !path.endsWith('.py') || Object.hasOwn(input, 'module') || Object.hasOwn(input, 'args'))
    throw Error('Expected a workspace-relative Python source file');
  const file = resolve(workspace, path);
  try {
    const info = await lstat(file);
    if (await realpath(file) === file && info.isFile() && info.nlink === 1) return [file];
  } catch (error) {
    if (error.code === 'ENOENT' || error.code === 'ENOTDIR') throw Error('Python source file was not found in the workspace');
    if (error.code === 'EACCES' || error.code === 'EPERM') throw Error('Python source file is not readable');
    throw Error('Could not inspect the Python source file');
  }
  throw Error('Expected an unlinked regular Python source file');
}

function resultContent(result) {
  // A tool result reaches the model intact, including when execution failed.
  // The Worker projects the explicit failure independently of MCP transport status.
  return { content: [{ type: 'text', text: JSON.stringify(result) }] };
}

async function execute(input) {
  let args;
  try {
    args = await pythonArguments(input);
  } catch (error) {
    return resultContent({ status: 'FAILED', error: error.message, exitCode: null, stdout: '', stderr: '' });
  }
  return new Promise(resolveResult => {
    execFile(python, ['-I', '-B', ...args], {
      cwd: workspace, env: {
        PATH: '/usr/local/bin:/usr/bin:/bin', HOME: '/tmp', LANG: 'C.UTF-8',
        MPLBACKEND: 'Agg', MPLCONFIGDIR: '/tmp/matplotlib', MATPLOTLIBRC: '/opt/chatchat/matplotlib',
        OPENBLAS_NUM_THREADS: '1', OMP_NUM_THREADS: '1', MKL_NUM_THREADS: '1',
        POLARS_MAX_THREADS: '2', RAYON_NUM_THREADS: '2',
      },
      timeout: 120000, killSignal: 'SIGKILL', maxBuffer: 128 * 1024,
    }, (error, stdout, stderr) => {
      const exitCode = error ? Number.isInteger(error.code) ? error.code : null : 0;
      const failure = !error ? undefined :
        error.code === 'ERR_CHILD_PROCESS_STDIO_MAXBUFFER' ? 'Python exceeded the output limit' :
        error.killed ? 'Python exceeded the execution time limit' :
        error.signal ? 'Python was terminated by ' + error.signal :
        exitCode !== null ? 'Python exited with code ' + exitCode : 'Python interpreter could not start';
      resolveResult(resultContent({ exitCode, stdout, stderr,
        ...(failure ? { status: 'FAILED', error: failure } : {}),
        ...(error?.signal ? { signal: error.signal } : {}) }));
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
        result = await execute(request.params.arguments);
        break;
      default: send({ id: request.id, error: { code: -32601, message: 'Unknown method' } }); continue;
    }
    send({ id: request.id, result });
  } catch {
    if (request?.id !== undefined) send({ id: request.id, error: { code: -32602, message: 'Python tool request rejected' } });
  }
}
