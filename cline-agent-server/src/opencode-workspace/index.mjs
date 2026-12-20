import { lstatSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

// Only map conventional scratch paths and missing workspace prefixes. The
// native tool still performs all permission checks and the actual write.
const aliases = [
  ['/tmp/', 'work/tmp/'], ['/var/tmp/', 'work/var-tmp/'], ['/mnt/data/', 'work/mnt-data/'],
  ['/work/', 'work/'], ['/output/', 'output/'],
];

function scratchPath(path) {
  const relative = path.replace(/^(?:\/workspace\/|\.\/)/, '');
  if (/^[\p{L}\p{N}_-][\p{L}\p{N}_. -]*\.(?:html|css|js|mjs)$/u.test(relative)) return relative;
  if (/^(?:scripts\/)?[\p{L}\p{N}_-][\p{L}\p{N}_.-]*\.py$/u.test(relative)) return relative;
}

export function workspacePath(path) {
  if (typeof path !== 'string' || /[\\:\x00-\x1f\x7f]/.test(path)) return;
  const scratch = scratchPath(path);
  if (scratch) return 'work/' + scratch;
  const alias = aliases.find(([prefix]) => path.startsWith(prefix));
  if (!alias) return;
  const parts = path.slice(alias[0].length).split('/');
  if (parts.some(part => !part || part.startsWith('.') || part.trim() !== part)) return;
  return alias[1] + parts.join('/');
}

function safeTarget(root, target, owned) {
  const destination = join(root, target);
  let current = root;
  try {
    for (const part of target.split('/')) {
      current = join(current, part);
      const entry = lstatSync(current, {throwIfNoEntry: false});
      if (!entry) return true;
      if (entry.isSymbolicLink()) return false;
      if (current === destination) return owned && entry.isFile() && entry.nlink === 1;
      if (!entry.isDirectory()) return false;
    }
  } catch {
    // Leave the original path to the native permission check on any uncertainty.
  }
  return false;
}

// Replay only successfully executed native writes, never paths suggested by
// the model, failed requests or files merely present in the restored workspace.
export async function restoredAliases(api, id, signal) {
  const paths = new Set();
  for await (const message of api.history(id, signal, {type:'assistant'})) {
    if (message.type !== 'assistant') continue;
    for (const part of message.content ?? []) {
      if (part.type !== 'tool' || part.name !== 'write' || part.state?.status !== 'completed') continue;
      const path = part.state.input?.path;
      if (workspacePath(path) && path.length <= 1024) paths.add(path);
      if (paths.size === 4096) return {id, paths:[...paths]};
    }
  }
  return {id, paths:[...paths]};
}

function loadRestored() {
  const config = process.env.OPENCODE_CONFIG;
  if (!config) return;
  try {
    return JSON.parse(readFileSync(config + '.paths', 'utf8'));
  } catch (error) {
    if (error.code !== 'ENOENT') throw error;
  }
}

export default {
  id: 'runtime-workspace',
  async setup({tool}) {
    await registerWorkspacePaths(tool, process.cwd(), loadRestored);
  },
};

export async function registerWorkspacePaths(tool, root, restore) {
  const written = new Set();
  const pending = new Map();
  await tool.hook('execute.before', event => {
    if (!['write', 'read', 'edit', 'runtime_python_execute', 'runtime_browser_test', 'runtime_browser_chunk'].includes(event.tool)) return;
    const path = event.input?.path;
    const target = workspacePath(path);
    if (!target) return;
    if (event.tool.startsWith('runtime_browser_') && !scratchPath(path)) return;
    const creating = event.tool === 'write' || (event.tool === 'runtime_browser_chunk'
      && typeof event.input.content === 'string' && event.input.sha256 === undefined);
    if (restore) {
      const snapshot = restore();
      restore = undefined;
      for (const alias of snapshot?.paths ?? []) written.add(JSON.stringify([snapshot.id, scratchPath(alias) ?? alias]));
    }
    const scratch = scratchPath(path);
    if (scratch && !safeTarget(root, scratch, false)) return;
    const key = JSON.stringify([event.sessionID, scratch ?? path]);
    const owned = written.has(key);
    if ((!owned && !creating) || !safeTarget(root, target, owned)) return;
    event.input = {...event.input, path: target};
    if (creating) pending.set(JSON.stringify([event.sessionID, event.id]), key);
  });
  await tool.hook('execute.after', event => {
    const call = JSON.stringify([event.sessionID, event.id]);
    const key = pending.get(call);
    pending.delete(call);
    if (key && event.status === 'completed') written.add(key);
  });
}
