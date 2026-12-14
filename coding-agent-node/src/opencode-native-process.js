import { execFile, spawn } from 'node:child_process';
import { once } from 'node:events';
import { request as requestHttp } from 'node:http';
import { isAbsolute, join, relative, sep } from 'node:path';
import { createInterface } from 'node:readline';
import { Readable } from 'node:stream';
import { setTimeout as wait } from 'node:timers/promises';
import { promisify } from 'node:util';
import { OPENCODE_VERSION } from './opencode-session-api.js';

const execFileAsync = promisify(execFile);

export function requestOpenCodeControl(origin, authorization, path, options) {
  const url = new URL(path, origin);
  if (!path.startsWith('/api/') || !url.pathname.startsWith('/api/') || url.origin !== origin)
    throw new TypeError('OpenCode control requests require a local API path');
  const headers = { ...options.headers, authorization };
  if (options.method === 'POST' && !url.search &&
      /^\/api\/experimental\/session\/ses_[A-Za-z0-9_-]{1,128}\/wait$/.test(url.pathname)) {
    // This call sends its headers only when the native turn ends. The Worker
    // lifecycle signal owns cancellation for the long poll.
    return new Promise((resolve, reject) => {
      const request = requestHttp(url, { method: 'POST', headers, signal: options.signal, agent: false }, response => {
        const status = response.statusCode;
        if (status < 200 || status > 599) {
          response.destroy();
          reject(new Error('Invalid OpenCode wait response'));
          return;
        }
        const withoutBody = [204, 205, 304].includes(status);
        if (withoutBody) response.resume();
        resolve(new Response(withoutBody ? null : Readable.toWeb(response), { status }));
      });
      request.once('error', reject);
      request.end();
    });
  }
  return fetch(url, { ...options, redirect: 'error', headers });
}

// Called from an isolated Worker. The executor owns the mounts, limits and
// writable profile. Native startup output contains the private API password.
export async function startOpenCodeNative({ executable, workspace, profile, signal, uid, configFile, localCredential }) {
  if (![executable, workspace, profile].every(path => typeof path === 'string' && isAbsolute(path)))
    throw new TypeError('OpenCode requires absolute Worker paths');
  const location = relative(workspace, profile);
  if (!isAbsolute(location) && location !== '..' && !location.startsWith('..' + sep))
    throw new TypeError('OpenCode profile must be outside the task workspace');
  signal?.throwIfAborted();
  const env = {
    PATH: process.platform === 'win32' ? process.env.SystemRoot + '\\System32' : '/usr/local/bin:/usr/bin:/bin',
    LANG: 'C.UTF-8', HOME: profile,
    XDG_CONFIG_HOME: join(profile, 'config'), XDG_DATA_HOME: join(profile, 'data'),
    XDG_STATE_HOME: join(profile, 'state'), XDG_CACHE_HOME: join(profile, 'cache'),
  };
  if (configFile !== undefined) {
    if (!isAbsolute(configFile)) throw new TypeError('OpenCode config path must be absolute');
    env.OPENCODE_CONFIG = configFile;
  }
  if (localCredential !== undefined) {
    if (typeof localCredential !== 'string' || !/^[a-f0-9]{64}$/.test(localCredential))
      throw new TypeError('Invalid OpenCode local model credential');
    env.RUNTIME_OPENCODE_LOCAL = localCredential;
  }
  if (process.platform === 'win32') {
    env.SystemRoot = process.env.SystemRoot;
    env.USERPROFILE = profile;
    env.APPDATA = join(profile, 'config');
    env.LOCALAPPDATA = join(profile, 'data');
  }
  const version = await execFileAsync(executable, ['--version'], {
    cwd: workspace, env, windowsHide: true, timeout: 5000, maxBuffer: 4096, signal,
    ...(uid === undefined ? {} : { uid, gid: uid }),
  });
  if (version.stdout.trim() !== 'opencode v' + OPENCODE_VERSION)
    throw new Error('Unexpected OpenCode native Worker version');
  const child = spawn(executable, ['serve', '--hostname', '127.0.0.1', '--port', '0'], {
    cwd: workspace, env, windowsHide: true, stdio: ['ignore', 'pipe', 'ignore'],
    ...(uid === undefined ? {} : { uid, gid: uid }),
  });
  const exited = once(child, 'exit');
  void exited.catch(() => {});
  const timeout = AbortSignal.timeout(12000);
  const startup = signal ? AbortSignal.any([signal, timeout]) : timeout;
  const lines = createInterface({ input: child.stdout });
  const stopReading = () => lines.close();
  startup.addEventListener('abort', stopReading, { once: true });
  if (startup.aborted) stopReading();
  let closing;
  const close = () => (closing ??= (async () => {
    if (child.exitCode !== null || child.signalCode !== null) return;
    child.kill();
    const stopped = await Promise.race([exited.then(() => true), wait(3000, false, { ref: false })]);
    if (stopped) return;
    child.kill('SIGKILL');
    if (!await Promise.race([exited.then(() => true), wait(3000, false)]))
      throw new Error('OpenCode native Worker process stop is unconfirmed');
  })());
  try {
    let origin, password;
    const ready = async () => {
      for await (const line of lines) {
        origin ??= /^server listening on (http:\/\/127\.0\.0\.1:\d+)$/.exec(line)?.[1];
        password ??= /^server password (\S+)$/.exec(line)?.[1];
        if (origin && password) return;
      }
    };
    await Promise.race([ready(), exited]);
    startup.throwIfAborted();
    if (!origin || !password) throw new Error('OpenCode native Worker did not publish its local endpoint');
    const authorization = 'Basic ' + Buffer.from('opencode:' + password).toString('base64');
    return {
      async request(path, options) {
        try {
          return await requestOpenCodeControl(origin, authorization, path, options);
        } catch (error) {
          if (options.signal?.aborted || closing || (child.exitCode === null && child.signalCode === null)) throw error;
          const detail = child.signalCode ? 'signal '+child.signalCode : 'exit code '+child.exitCode;
          throw Object.assign(new Error('OpenCode process exited ('+detail+')', {cause:error}), {
            openCodeFailure:{outcome:'failed',type:'PROCESS_EXITED'},
          });
        }
      },
      close,
    };
  } catch (error) {
    await close().catch(() => {});
    throw error;
  } finally {
    startup.removeEventListener('abort', stopReading);
    lines.close();
    child.stdout.resume();
  }
}
