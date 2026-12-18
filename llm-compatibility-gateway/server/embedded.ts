import { spawn, type ChildProcess } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { createInterface } from 'node:readline';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

let worker: ChildProcess | undefined;
let pending: Promise<{ url: string; token: string }> | undefined;
let stopping = false;
let retryAt = 0;

async function start() {
  const dir = mkdtempSync(join(tmpdir(), 'gateway-'));
  const token = randomBytes(32).toString('hex');
  let port = 0;
  const child = spawn('python3', ['-B', 'engine/worker.py'], {
    stdio: ['ignore', 'pipe', 'ignore'], env: { ENGINE_TOKEN: token, PATH: process.env.PATH, HOME: dir, LITELLM_LOCAL_MODEL_COST_MAP: 'True',
      LITELLM_TELEMETRY: 'False', PYTHONNOUSERSITE: '1' },
  });
  worker = child;
  createInterface({ input: child.stdout }).on('line', line => {
    if (!port && /^READY [0-9]{1,5}$/.test(line)) port = Number(line.slice(6));
  });
  child.once('error', () => { /* close also fires on spawn failure */ });
  child.once('close', () => {
    if (worker === child) {
      pending = worker = undefined;
      retryAt = Date.now() + 2000;
      if (!stopping) process.stderr.write('Embedded LiteLLM exited\n');
    }
    rmSync(dir, { recursive: true, force: true });
  });
  const deadline = Date.now() + 45_000;
  while (!stopping && worker === child && Date.now() < deadline) {
    if (port) return { url: 'http://127.0.0.1:' + port + '/chat', token };
    await delay(50);
  }
  child.kill('SIGKILL');
  throw new Error('Embedded LiteLLM unavailable');
}

export async function engineEndpoint() {
  if (stopping || Date.now() < retryAt) throw new Error('Embedded LiteLLM unavailable');
  return pending ??= start().catch(error => { pending = undefined; throw error; });
}

export function stopEngine() {
  stopping = true;
  const child = worker;
  if (child) {
    child.kill();
    setTimeout(() => child.kill('SIGKILL'), 5000).unref();
  }
}

export async function waitForEngine(signal: AbortSignal) {
  signal.throwIfAborted();
  let cancel!: () => void;
  const cancelled = new Promise<never>((_, reject) => {
    cancel = () => reject(signal.reason);
    signal.addEventListener('abort', cancel, { once: true });
  });
  try { return await Promise.race([engineEndpoint(), cancelled]); }
  finally { signal.removeEventListener('abort', cancel); }
}
